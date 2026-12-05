package ru.cherdakmd.chrdkregister;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import ru.cherdakmd.chrdkregister.api.AuctionPayment;
import ru.cherdakmd.chrdkregister.api.BankCharge;
import ru.cherdakmd.chrdkregister.api.ShopExchange;
import ru.cherdakmd.chrdkregister.api.ClaimExchange;
import ru.cherdakmd.chrdkregister.api.DiamondMoney;
import ru.cherdakmd.chrdkregister.api.DiamondExchangePolicy;
import ru.cherdakmd.chrdkregister.storage.StorageIo;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Алмазный банк: счёт каждого игрока в {@code bank.json}.
 *
 * <p>Формат файла: {@code {"schema":1,"accounts":{"<uuid>":{"name":"Steve",
 * "balance":120,"deposited":300,"withdrawn":180,"sent":0,"received":0,
 * "updated":1690000000000}}}. Баланс — целое число алмазов; дробных сумм в
 * экономике сервера нет, поэтому и здесь нет {@code double}.</p>
 *
 * <p>Класс чистый (Gson + NIO, без Bukkit), мутации синхронизированы и идут
 * только с главного потока; запись — дебаунс: {@link #saveNow()} вызывает
 * периодическая асинхронная задача, {@link #flush()} — выключение плагина.
 * Финансовые intents/receipts сохраняются синхронно force+atomic replace.
 * Обычные счётчики без финансового протокола сохраняются штатным autosave.
 * Барьер записи выполняется потоком {@link StorageIo} с ограничением
 * ожидания: если операция ещё не начиналась, она отклоняется без карантина;
 * при таймауте начатой записи исход неизвестен и банк останавливается по
 * fail-closed сценарию (карантин до restart).</p>
 *
 * <p>Ник — не ключ: игрок может сменить имя, счёт остаётся. Индекс ников нужен
 * только для {@code /pay <ник>} офлайн-игроку и {@code /bal <ник>}; он
 * пересобирается из счетов при загрузке (свежая запись побеждает).</p>
 */
public final class BankStore {

    /** Версия формата файла. */
    public static final int SCHEMA_VERSION = 10;
    /** Верхняя граница счёта: защита от переполнения и «бесконечных» начислений. */
    public static final long MAX_BALANCE = 1_000_000_000L;

    /** Счёт игрока. Поля не финальные: Gson заполняет их напрямую. */
    public static final class Account {
        public String name = "";
        public long balance;
        /** 0..99 сотых алмаза; legacy balance и все старые API остаются целыми. */
        public int minor;
        public long deposited;
        public long withdrawn;
        public long sent;
        public long received;
        public long updated;
        public boolean legacyShopImported;
        public long legacyShopAmount;

        public Account copy() {
            Account copy = new Account();
            copy.name = name;
            copy.balance = balance;
            copy.minor = minor;
            copy.deposited = deposited;
            copy.withdrawn = withdrawn;
            copy.sent = sent;
            copy.received = received;
            copy.updated = updated;
            copy.legacyShopImported = legacyShopImported;
            copy.legacyShopAmount = legacyShopAmount;
            return copy;
        }
    }

    /** Строка топа: имя и баланс. */
    public record Entry(UUID id, String name, long balance) {
    }

    /** Итог перевода: статус и фактически списанные/зачисленные суммы. */
    public enum Status {
        OK,
        UNAVAILABLE,
        UNKNOWN_PLAYER,
        SELF_TRANSFER,
        INVALID_AMOUNT,
        NOT_ENOUGH,
        LIMIT_EXCEEDED,
        COOLDOWN
    }

    public record TransferResult(Status status, long amount, long tax, long credited,
                                 long fromBalance, long toBalance) {
        public boolean ok() {
            return status == Status.OK;
        }

        static TransferResult failed(Status status, long amount) {
            return new TransferResult(status, amount, 0L, 0L, 0L, 0L);
        }
    }

    private static final class Envelope {
        int schema = SCHEMA_VERSION;
        Map<String, Account> accounts = new LinkedHashMap<>();
        Map<UUID,BankCash.Intent> cashPending=new LinkedHashMap<>();
        Map<UUID,BankCash.Receipt> cashReceipts=new LinkedHashMap<>();
        Map<UUID,String> shopSaleRemainders=new LinkedHashMap<>();
        Map<UUID,ShopExchange> shopSettlements=new LinkedHashMap<>();
        Map<UUID,ClaimExchange> claimSettlements=new LinkedHashMap<>();
        Map<String, ClaimsImport> claimsImports = new LinkedHashMap<>();
        Map<String, BankCharge> chargeSettlements = new LinkedHashMap<>();
        Map<String, UUID> chargeWitnesses = new LinkedHashMap<>();
        Map<String, UUID> entitlementSources = new LinkedHashMap<>();
        Map<String, Entitlement> entitlementCredits = new LinkedHashMap<>();
        Map<UUID, AuctionImport> auctionImports = new LinkedHashMap<>();
        Map<UUID, AuctionPayment> auctionSettlements = new LinkedHashMap<>();
        DiamondExchangePolicy.Snapshot marketSnapshot = new DiamondExchangePolicy.Snapshot(0,0,0,0,0,0,0,1_000_000,20);
        int marketRateBps = DiamondExchangePolicy.BASE_BPS;
        long marketUpdated;
    }

    private final Map<UUID,BankCash.Intent> cashPending=new LinkedHashMap<>();
    private final Map<UUID,BankCash.Receipt> cashReceipts=new LinkedHashMap<>();
    private final Map<UUID,String> shopSaleRemainders=new LinkedHashMap<>();
    public synchronized String shopSaleRemainder(UUID owner) { return available && owner != null ? shopSaleRemainders.getOrDefault(owner,ru.cherdakmd.chrdkregister.api.ShopSaleRemainder.ZERO) : null; }
    private final Map<UUID,ShopExchange> shopSettlements=new LinkedHashMap<>();
    private final Map<UUID,ClaimExchange> claimSettlements=new LinkedHashMap<>();
    synchronized java.util.List<BankCash.Intent> cashPendingSnapshot() { return java.util.List.copyOf(cashPending.values()); }
    synchronized int cashPendingCount() { return cashPending.size(); }
    synchronized int cashReceiptCount() { return cashReceipts.size(); }
    synchronized BankCash.Intent cashPending(UUID id) { return cashPending.get(id); }
    synchronized BankCash.Receipt cashReceipt(UUID id) { return cashReceipts.get(id); }
    private java.util.function.ToLongFunction<UUID> debtReserve = owner -> 0;
    synchronized void debtReserve(java.util.function.ToLongFunction<UUID> reserve) { debtReserve = java.util.Objects.requireNonNull(reserve); }
    public synchronized long reservedDebt(UUID owner) {
        try { long debt = debtReserve.applyAsLong(owner); return debt < 0 ? MAX_BALANCE : Math.min(MAX_BALANCE, debt); }
        catch (RuntimeException | LinkageError error) { return MAX_BALANCE; }
    }
    public synchronized long spendableBalance(UUID owner) { return Math.max(0, balance(owner) - reservedDebt(owner)); }
    public synchronized long balanceMinor(UUID owner) {
        var account=accounts.get(owner); if(!available||owner==null) return -1;
        if(account==null) return 0;
        return Math.addExact(Math.multiplyExact(balance(owner),100L),account.minor);
    }
    public synchronized long spendableBalanceMinor(UUID owner) {
        return Math.max(0,balanceMinor(owner)-Math.multiplyExact(reservedDebt(owner),100L));
    }
    public synchronized String balanceText(UUID owner) {
        long value=balanceMinor(owner); return value<0?"—":ru.cherdakmd.chrdkregister.api.DiamondMoney.format(value);
    }
    public synchronized boolean cashLocked(UUID id) { return cashPending.containsKey(id); }
    synchronized void quarantineCash() { available=false; }
    synchronized BankCash.Intent prepareCash(UUID owner,String name,BankCash.Kind kind,long amount,int blockWorth,int selected,long request,String before,String after) {
        if(!available||owner==null||cashLocked(owner)||kind==BankCash.Kind.SHOP
                || kind==BankCash.Kind.WITHDRAW && spendableBalance(owner)<amount) return null;
        var old=cashReceipts.get(owner); long sequence=old==null?1:old.sequence()+1;
        var intent=new BankCash.Intent(UUID.randomUUID(),owner,sequence,kind,amount,balance(owner),blockWorth,selected,request,before,after);
        if(!intent.valid()) return null;
        var next=envelope(); var account=next.accounts.computeIfAbsent(owner.toString(),id->new Account());
        String clean=sanitize(name); if(!clean.isBlank()) account.name=clean;
        next.cashPending.put(owner,intent);
        return publishAuction(next)?intent:null;
    }
    synchronized boolean finishCash(BankCash.Intent intent) {
        if(!available||intent==null) return false;
        var receipt=cashReceipts.get(intent.owner());
        if(receipt!=null&&receipt.matches(intent)&&!cashLocked(intent.owner())) return true;
        if(!intent.equals(cashPending.get(intent.owner()))||balance(intent.owner())!=intent.beforeBalance()) return false;
        if(intent.minorDelta()!=0&&balanceMinor(intent.owner())!=intent.beforeBalanceMinor()) return false;
        if(intent.shop()!=null && intent.shop().carriesRemainder() && !intent.shop().remainderBefore().equals(shopSaleRemainder(intent.owner()))) return false;
        var next=envelope(); var account=next.accounts.get(intent.owner().toString());
        if(intent.shop()!=null && intent.shop().carriesRemainder()) {
            if(ru.cherdakmd.chrdkregister.api.ShopSaleRemainder.ZERO.equals(intent.shop().remainderAfter())) next.shopSaleRemainders.remove(intent.owner());
            else next.shopSaleRemainders.put(intent.owner(),intent.shop().remainderAfter());
        }
        if(intent.minorDelta()!=0) adjustMinor(account,intent.minorDelta());
        else if(intent.shop()!=null && intent.shop().fractional()) adjustMinor(account,intent.shop().credit()-intent.shop().debit());
        else if(intent.shop()!=null) { adjust(account,-intent.shop().debit()); adjust(account,intent.shop().credit()); }
        else adjust(account,intent.afterBalance()-intent.beforeBalance());
        next.cashPending.remove(intent.owner()); next.cashReceipts.put(intent.owner(),new BankCash.Receipt(intent.sequence(),intent.transaction(),intent.kind(),intent.amount()));
        if(intent.shop()!=null) next.shopSettlements.put(intent.shop().market(),intent.shop());
        return publishAuction(next);
    }
    synchronized BankCash.Intent prepareMarketCash(UUID owner,String name,BankCash.Kind kind,long items,long minorDelta,int blockWorth,int selected,long request,String before,String after) {
        if(!available||owner==null||cashLocked(owner)||(kind!=BankCash.Kind.DEPOSIT&&kind!=BankCash.Kind.WITHDRAW&&kind!=BankCash.Kind.CLAIM_FUND)) return null;
        long beforeMinor=balanceMinor(owner);
        if(beforeMinor<0||minorDelta==0||(kind==BankCash.Kind.DEPOSIT||kind==BankCash.Kind.CLAIM_FUND)&&(minorDelta<0||beforeMinor>MAX_BALANCE*100L-minorDelta)
                ||kind==BankCash.Kind.WITHDRAW&&(minorDelta>=0||spendableBalanceMinor(owner)<-minorDelta)) return null;
        var old=cashReceipts.get(owner);long sequence=old==null?1:old.sequence()+1;
        var intent=new BankCash.Intent(UUID.randomUUID(),owner,sequence,kind,items,balance(owner),blockWorth,selected,request,before,after,null,beforeMinor,minorDelta);
        if(!intent.valid()) return null;
        var next=envelope();var account=next.accounts.computeIfAbsent(owner.toString(),id->new Account());String clean=sanitize(name);if(!clean.isBlank())account.name=clean;
        next.cashPending.put(owner,intent);
        next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted()+(minorDelta>0?minorDelta:0),
                marketSnapshot.burned()+(minorDelta<0?-minorDelta:0),marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),
                marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        return publishAuction(next)?intent:null;
    }

    public synchronized boolean registerShop(UUID market) { return registerIncomeSource("diamond-shop",market); }
    /** Read-only доказательство, что существующий market ещё не имеет банковских операций. */
    public synchronized long shopSequence(UUID market) {
        if(!available||market==null||!market.equals(entitlementSources.get("diamond-shop"))) return -1;
        for(var intent:cashPending.values()) if(intent.shop()!=null&&market.equals(intent.shop().market())) return -1;
        var old=shopSettlements.get(market); return old==null?0:old.sequence();
    }
    public synchronized ShopExchange.Status shopStatus(ShopExchange t) {
        if(!available||t==null||!t.valid()||!t.market().equals(entitlementSources.get("diamond-shop"))) return ShopExchange.Status.UNAVAILABLE;
        var old=shopSettlements.get(t.market());
        if(old!=null&&old.sequence()>=t.sequence()) return old.equals(t)?ShopExchange.Status.COMMITTED:ShopExchange.Status.CONFLICT;
        for(var pending:cashPending.values()) if(pending.shop()!=null&&pending.shop().market().equals(t.market())) return pending.shop().equals(t)?ShopExchange.Status.PREPARED:ShopExchange.Status.CONFLICT;
        if(t.sequence()!=(old==null?1:old.sequence()+1)) return ShopExchange.Status.CONFLICT;
        if(t.carriesRemainder() && !t.remainderBefore().equals(shopSaleRemainder(t.owner()))) return ShopExchange.Status.CONFLICT;
        return cashLocked(t.owner())?ShopExchange.Status.UNAVAILABLE:ShopExchange.Status.MISSING;
    }
    synchronized boolean prepareShop(ShopExchange t,String name) {
        if(shopStatus(t)!=ShopExchange.Status.MISSING) return false;
        if(t.fractional()) {
            long balance=balanceMinor(t.owner());
            if(balance<t.debit()||balance-t.debit()>MAX_BALANCE*100L-t.credit()||spendableBalanceMinor(t.owner())<t.debit()) return false;
        } else if(!t.fits(balance(t.owner()))||spendableBalance(t.owner())<t.debit()) return false;
        var receipt=cashReceipts.get(t.owner());
        var intent=new BankCash.Intent(t.transaction(),t.owner(),receipt==null?1:receipt.sequence()+1,BankCash.Kind.SHOP,t.money(),balance(t.owner()),1,-1,t.money(),t.before(),t.after(),t);
        if(!intent.valid()) return false;
        var next=envelope(); var account=next.accounts.computeIfAbsent(t.owner().toString(),id->new Account());
        String clean=sanitize(name); if(!clean.isBlank()) account.name=clean;
        next.cashPending.put(t.owner(),intent); return publishAuction(next);
    }

    public synchronized boolean claimSourceRegistered(UUID lineage) { return incomeSourceAvailable("claim-land",lineage); }
    public synchronized boolean registerClaimSource(UUID lineage) { return registerIncomeSource("claim-land",lineage); }
    /** Durable committed sequence for the one registered Claims lineage; -1 means unavailable or foreign. */
    public synchronized long claimSequence(UUID lineage) {
        if(!available||lineage==null||!lineage.equals(entitlementSources.get("claim-land"))) return -1L;
        var old=claimSettlements.get(lineage); return old==null?0L:old.sequence();
    }
    public synchronized ClaimExchange.Status claimStatus(ClaimExchange t) {
        if(!available||t==null||!t.valid()||!claimSourceRegistered(t.lineage())) return ClaimExchange.Status.UNAVAILABLE;
        var old=claimSettlements.get(t.lineage());
        if(old!=null&&old.sequence()>=t.sequence()) return old.equals(t)?ClaimExchange.Status.COMMITTED:ClaimExchange.Status.CONFLICT;
        if(t.sequence()!=(old==null?1:old.sequence()+1)) return ClaimExchange.Status.CONFLICT;
        for(var id:t.deltas().keySet()) if(!accounts.containsKey(id)||cashLocked(id)) return ClaimExchange.Status.UNAVAILABLE;
        return ClaimExchange.Status.MISSING;
    }
    public synchronized ClaimExchange.Status commitClaim(ClaimExchange t) {
        var status=claimStatus(t); if(status!=ClaimExchange.Status.MISSING) return status;
        for(var e:t.deltas().entrySet()) {
            long balance=t.minor()?balanceMinor(e.getKey()):balance(e.getKey());long limit=t.minor()?MAX_BALANCE*100L:MAX_BALANCE;
            long available=t.minor()?spendableBalanceMinor(e.getKey()):spendableBalance(e.getKey());
            if(balance+e.getValue()<0||balance+e.getValue()>limit||e.getValue()<0&&available < -e.getValue()) return ClaimExchange.Status.MISSING;
        }
        var next=envelope(); t.deltas().forEach((id,delta)->{if(t.minor())adjustMinor(next.accounts.get(id.toString()),delta);else adjust(next.accounts.get(id.toString()),delta);});
        next.claimSettlements.put(t.lineage(),t); return publishAuction(next)?ClaimExchange.Status.COMMITTED:ClaimExchange.Status.UNAVAILABLE;
    }

    private final Map<String, BankCharge> chargeSettlements = new LinkedHashMap<>();
    private final Map<String, UUID> chargeWitnesses = new LinkedHashMap<>();
    public record Entitlement(UUID owner, long credited, long base) {
        public Entitlement(UUID owner,long credited) { this(owner,credited,-1); }
    }
    private final Map<String, UUID> entitlementSources = new LinkedHashMap<>();
    private final Map<String, Entitlement> entitlementCredits = new LinkedHashMap<>();
    public record AuctionImport(UUID market, long amount) { }
    private final Map<UUID, AuctionImport> auctionImports = new LinkedHashMap<>();
    private final Map<UUID, AuctionPayment> auctionSettlements = new LinkedHashMap<>();
    private DiamondExchangePolicy.Snapshot marketSnapshot = new DiamondExchangePolicy.Snapshot(0,0,0,0,0,0,0,1_000_000,20);
    private int marketRateBps = DiamondExchangePolicy.BASE_BPS;
    private long marketUpdated;
    public synchronized int diamondRateBps() { return marketRateBps; }
    public synchronized DiamondExchangePolicy.Quote diamondRate() {
        var calculated=DiamondExchangePolicy.quote(marketSnapshot,marketRateBps);
        return new DiamondExchangePolicy.Quote(marketRateBps,calculated.demandBps(),calculated.inflationBps(),
                calculated.emissionBps(),calculated.activityBps(),calculated.turnoverBps());
    }
    public synchronized DiamondExchangePolicy.Quote revalueMarket(long onlinePlayers,long now) {
        if(!available) return diamondRate();
        if(now-marketUpdated<300_000L) return diamondRate();
        long circulation=0,active=0;
        for(var account:accounts.values()) { circulation=Math.addExact(circulation,Math.multiplyExact(account.balance,100L)+account.minor); if(now-account.updated<7*86_400_000L) active++; }
        marketSnapshot=new DiamondExchangePolicy.Snapshot(circulation,marketSnapshot.minted(),marketSnapshot.burned(),
                marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),active,Math.max(0,onlinePlayers),1_000_000,20);
        marketRateBps=DiamondExchangePolicy.quote(marketSnapshot,marketRateBps).rateBps(); marketUpdated=now; dirty=true;
        return diamondRate();
    }
    private synchronized void marketFlow(long minted,long burned,long shop,long auction) {
        marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted()+Math.max(0,minted),
                marketSnapshot.burned()+Math.max(0,burned),marketSnapshot.shopTurnover()+Math.max(0,shop),
                marketSnapshot.auctionTurnover()+Math.max(0,auction),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),
                marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts()); dirty=true;
    }
    public record ClaimsImport(UUID player, long amount) { }
    private final Map<String, ClaimsImport> claimsImports = new LinkedHashMap<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    @FunctionalInterface interface WriteCheckpoint { void afterReplace() throws IOException; }
    private final WriteCheckpoint checkpoint;
    private final StorageIo io;
    private final Path file;
    private final Logger logger;
    private final Map<UUID, Account> accounts = new LinkedHashMap<>();
    private final Map<String, UUID> byName = new LinkedHashMap<>();
    private boolean dirty;
    private boolean available = true;
    public synchronized boolean available() { return available; }

    public BankStore(Path dataFolder, Logger logger) {
        this(dataFolder, logger, () -> { });
    }
    BankStore(Path dataFolder, Logger logger, WriteCheckpoint checkpoint) {
        this(dataFolder, logger, checkpoint, StorageIo.shared());
    }
    BankStore(Path dataFolder, Logger logger, WriteCheckpoint checkpoint, StorageIo io) {
        this.file = dataFolder.resolve("bank.json"); this.logger = logger; this.checkpoint = checkpoint;
        this.io = Objects.requireNonNull(io, "io");
    }

    public Path file() {
        return file;
    }

    /* --------------------------------- загрузка -------------------------------- */

    public synchronized void load() {
        if (!Files.exists(file)) return;
        if (!Files.isRegularFile(file)) { available = false; logger.severe("[bank] bank.json не является файлом; банк остановлен"); return; }
        try {
            var document = BankJson.read(file);
            ru.cherdakmd.chrdkregister.api.FinanceNumbers.requireIntegral(document);
            if (!document.isJsonObject() || !document.getAsJsonObject().has("accounts")
                    || !document.getAsJsonObject().get("accounts").isJsonObject()) throw new IllegalArgumentException("Нет таблицы банковских счетов");
            var object = document.getAsJsonObject();
            // This version only understands untagged legacy diamond data. Never
            // silently treat an explicitly tagged future currency as diamonds,
            // even if its schema was mistakenly kept at a legacy version.
            // Leave the file untouched: an unsupported epoch is not corruption.
            if (object.has("currencyEpoch")) {
                available = false;
                logger.severe("[bank] Обнаружена неизвестная денежная эпоха; банк остановлен без изменения файла. Нужна совместимая версия и сверка.");
                return;
            }
            if(object.has("schema")&&(!object.get("schema").isJsonPrimitive()||!object.get("schema").getAsJsonPrimitive().isNumber())) throw new IllegalArgumentException("bank schema type");
            int schema = object.has("schema") ? object.get("schema").getAsBigDecimal().intValueExact() : 1;
            if (schema != 1 && schema != 2 && schema != 3 && schema != 4 && schema != 5 && schema != 6 && schema != 7 && schema != 8 && schema != 9 && schema != SCHEMA_VERSION) throw new IllegalArgumentException("Неизвестная схема банка");
            if (schema >= 2) for (String key : java.util.List.of("claimsImports", "auctionImports", "auctionSettlements"))
                if (!object.has(key) || !object.get(key).isJsonObject()) throw new IllegalArgumentException("Нет таблицы " + key);
            if (schema >= 3) for (String key : java.util.List.of("entitlementSources", "entitlementCredits"))
                if (!object.has(key) || !object.get(key).isJsonObject()) throw new IllegalArgumentException("Нет таблицы " + key);
            if (schema >= 4) for (String key : java.util.List.of("chargeSettlements", "chargeWitnesses"))
                if (!object.has(key) || !object.get(key).isJsonObject()) throw new IllegalArgumentException("Нет таблицы " + key);
            if(schema>=5) for(String field:java.util.List.of("cashPending","cashReceipts")) {
                if(!object.has(field)||!object.get(field).isJsonObject()) throw new IllegalArgumentException("missing "+field);
                for(var entry:object.getAsJsonObject(field).entrySet()) {
                    ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(entry.getKey());
                    var row=entry.getValue().getAsJsonObject();
                    for(String number:field.equals("cashPending")?java.util.List.of("sequence","amount","beforeBalance","blockWorth","selected","request"):java.util.List.of("sequence","amount")) {
                        var value=row.get(number); if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("cash numeric type");
                        if(number.equals("blockWorth")||number.equals("selected")) value.getAsBigDecimal().intValueExact();
                    }
                    for(String text:field.equals("cashPending")?java.util.List.of("transaction","owner","kind","before","after"):java.util.List.of("transaction","kind")) {
                        var value=row.get(text); if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("cash text type");
                    }
                    ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(row.get("transaction").getAsString());
                    if(field.equals("cashPending")) ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(row.get("owner").getAsString());
                }
            } else if(object.has("cashPending")||object.has("cashReceipts")) throw new IllegalArgumentException("downgraded cash schema");
            if(schema>=6) {
                if(!object.has("shopSettlements")||!object.get("shopSettlements").isJsonObject()) throw new IllegalArgumentException("missing shopSettlements");
                for(var entry:object.getAsJsonObject("shopSettlements").entrySet()) { ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(entry.getKey()); ShopExchange.requireJson(entry.getValue().getAsJsonObject()); }
                for(var entry:object.getAsJsonObject("cashPending").entrySet()) { var row=entry.getValue().getAsJsonObject(); if(row.has("shop")) ShopExchange.requireJson(row.getAsJsonObject("shop")); }
            } else {
                if(object.has("shopSettlements")) throw new IllegalArgumentException("downgraded shop schema");
                if(schema>=5) for(var entry:object.getAsJsonObject("cashPending").entrySet()) if(entry.getValue().getAsJsonObject().has("shop")) throw new IllegalArgumentException("old shop intent");
            }
            if(schema>=7) {
                if(!object.has("claimSettlements")||!object.get("claimSettlements").isJsonObject()) throw new IllegalArgumentException("missing claimSettlements");
                for(var e:object.getAsJsonObject("claimSettlements").entrySet()) { ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(e.getKey()); ClaimExchange.requireJson(e.getValue().getAsJsonObject()); }
            } else {
                if(object.has("claimSettlements")) throw new IllegalArgumentException("downgraded claim schema");
                if(schema>=5) for(var e:object.getAsJsonObject("cashPending").entrySet()) if("CLAIM_FUND".equals(e.getValue().getAsJsonObject().get("kind").getAsString())) throw new IllegalArgumentException("old claim funding intent");
                if(schema>=5) for(var e:object.getAsJsonObject("cashReceipts").entrySet()) if("CLAIM_FUND".equals(e.getValue().getAsJsonObject().get("kind").getAsString())) throw new IllegalArgumentException("old claim funding receipt");
            }
            if(schema>=8) {
                if(!object.has("shopSaleRemainders") || !object.get("shopSaleRemainders").isJsonObject()) throw new IllegalArgumentException("missing shop sale remainders");
                for(var e:object.getAsJsonObject("shopSaleRemainders").entrySet()) {
                    ru.cherdakmd.chrdkregister.api.MilestoneMigration.uuid(e.getKey());
                    var v=e.getValue(); if(!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString() || !ru.cherdakmd.chrdkregister.api.ShopSaleRemainder.valid(v.getAsString()) || "0/1".equals(v.getAsString())) throw new IllegalArgumentException("shop sale remainder");
                }
            } else if(object.has("shopSaleRemainders") && !object.getAsJsonObject("shopSaleRemainders").isEmpty()) throw new IllegalArgumentException("downgraded sale remainder schema");
            if(schema<10 && (object.has("marketSnapshot") || object.has("marketRateBps"))) throw new IllegalArgumentException("downgraded market");
            if(schema<9) {
                if(object.has("shopSettlements")) for(var e:object.getAsJsonObject("shopSettlements").entrySet()) if(e.getValue().getAsJsonObject().has("fractional")) throw new IllegalArgumentException("downgraded fractional shop");
                for(var e:object.getAsJsonObject("accounts").entrySet()) if(e.getValue().getAsJsonObject().has("minor")&&e.getValue().getAsJsonObject().get("minor").getAsInt()!=0) throw new IllegalArgumentException("downgraded minor balance");
            }
            // API43 fractional receipts predate frozen rateBps; their historical quote was exactly 1.00.
            if(schema==9) {
                if(object.has("shopSettlements")) for(var row:object.getAsJsonObject("shopSettlements").entrySet()) {
                    var shop=row.getValue().getAsJsonObject();if(shop.has("fractional")&&shop.get("fractional").getAsBoolean()&&!shop.has("rateBps"))shop.addProperty("rateBps",DiamondExchangePolicy.BASE_BPS);
                }
                for(var row:object.getAsJsonObject("cashPending").entrySet()) {
                    var pending=row.getValue().getAsJsonObject();if(!pending.has("shop")||pending.get("shop").isJsonNull())continue;
                    var shop=pending.getAsJsonObject("shop");if(shop.has("fractional")&&shop.get("fractional").getAsBoolean()&&!shop.has("rateBps"))shop.addProperty("rateBps",DiamondExchangePolicy.BASE_BPS);
                }
            }
            Envelope envelope = GSON.fromJson(document, Envelope.class);
            if(envelope.marketSnapshot!=null) marketSnapshot=envelope.marketSnapshot;
            marketRateBps=Math.clamp(envelope.marketRateBps,DiamondExchangePolicy.MIN_BPS,DiamondExchangePolicy.MAX_BPS);
            marketUpdated=Math.max(0,envelope.marketUpdated);
            entitlementSources.clear(); entitlementCredits.clear();
            if (envelope.entitlementSources != null) for (var row : envelope.entitlementSources.entrySet()) {
                if (!validIncomeSource(row.getKey()) || row.getValue() == null) throw new IllegalArgumentException("Неверный источник доходов");
                entitlementSources.put(row.getKey(), row.getValue());
            }
            if (envelope.entitlementCredits != null) for (var row : envelope.entitlementCredits.entrySet()) {
                var key = row.getKey(); var receipt = row.getValue(); int separator = key == null ? -1 : key.indexOf(':');
                if (separator <= 0 || !entitlementSources.containsKey(key.substring(0, separator))
                        || !validIncomeKey(key.substring(separator + 1)) || receipt == null || receipt.owner() == null || receipt.credited() < 0)
                    throw new IllegalArgumentException("Неверная квитанция дохода");
                if(schema<10) receipt=new Entitlement(receipt.owner(),Math.multiplyExact(receipt.credited(),100L),receipt.credited());
                if(receipt.base()<-1||receipt.base()>MAX_BALANCE) throw new IllegalArgumentException("Неверный базовый счётчик дохода");
                entitlementCredits.put(key, receipt);
            }
            chargeSettlements.clear();
            if (envelope.chargeSettlements != null) for (var row : envelope.chargeSettlements.entrySet()) {
                var payment = row.getValue();
                if (payment == null || !payment.valid() || !payment.source().equals(row.getKey())
                        || !payment.lineage().equals(entitlementSources.get(row.getKey()))) throw new IllegalArgumentException("Неверная квитанция расхода");
                chargeSettlements.put(row.getKey(), payment);
            }
            if (envelope == null || envelope.accounts == null) throw new IllegalArgumentException("Пустой денежный файл");
            claimsImports.clear();
            if (envelope.claimsImports != null) for (var row : envelope.claimsImports.entrySet()) {
                var receipt = row.getValue();
                if (row.getKey() == null || normalize(row.getKey()).isEmpty() || normalize(row.getKey()).length() > 16 || receipt == null || receipt.player() == null
                        || receipt.amount() < 0 || receipt.amount() > MAX_BALANCE) throw new IllegalArgumentException("Неверная квитанция казны");
                if (claimsImports.put(normalize(row.getKey()), receipt) != null) throw new IllegalArgumentException("Повтор имени казны");
            }
            auctionImports.clear(); auctionSettlements.clear();
            if (envelope.auctionImports != null) for (var row : envelope.auctionImports.entrySet()) {
                var receipt = row.getValue();
                if (row.getKey() == null || receipt == null || receipt.market() == null || receipt.amount() < 0 || receipt.amount() > MAX_BALANCE)
                    throw new IllegalArgumentException("Неверная квитанция аукциона");
                auctionImports.put(row.getKey(), receipt);
            }
            if (envelope.auctionSettlements != null) for (var row : envelope.auctionSettlements.entrySet()) {
                var payment = row.getValue();
                if (row.getKey() == null || payment == null || !payment.valid() || !row.getKey().equals(payment.market()))
                    throw new IllegalArgumentException("Неверный счётчик платежей аукциона");
                auctionSettlements.put(row.getKey(), payment);
            }
            List<Map.Entry<UUID, Account>> rows = new ArrayList<>();
            for (Map.Entry<String, Account> raw : envelope.accounts.entrySet()) {
                UUID id = parseUuid(raw.getKey());
                Account account = raw.getValue();
                if (id == null || account == null) throw new IllegalArgumentException("Неверный банковский UUID/счёт");
                account.name = sanitize(account.name);
                if (account.balance < 0 || account.balance > MAX_BALANCE || account.minor < 0 || account.minor > 99) throw new IllegalArgumentException("Неверный банковский баланс");
                account.deposited = Math.max(0L, account.deposited);
                account.withdrawn = Math.max(0L, account.withdrawn);
                account.sent = Math.max(0L, account.sent);
                account.received = Math.max(0L, account.received);
                accounts.put(id, account);
                rows.add(Map.entry(id, account));
            }
            chargeWitnesses.clear();
            if (envelope.chargeWitnesses != null) for (var row : envelope.chargeWitnesses.entrySet()) {
                int colon = row.getKey() == null ? -1 : row.getKey().indexOf(':');
                if (colon < 1 || row.getValue() == null || !entitlementSources.containsKey(row.getKey().substring(0, colon))
                        || !accounts.containsKey(UUID.fromString(row.getKey().substring(colon + 1)))
                        || !UUID.fromString(row.getKey().substring(colon + 1)).toString().equals(row.getKey().substring(colon + 1))) throw new IllegalArgumentException("Неверная метка playerdata");
                chargeWitnesses.put(row.getKey(), row.getValue());
            }
            for (var payment : chargeSettlements.values()) {
                if (!accounts.containsKey(payment.payer())) throw new IllegalArgumentException("Расход без счёта");
                if (payment.cash() > 0 && !payment.transaction().equals(chargeWitnesses.get(payment.source() + ":" + payment.payer())))
                    throw new IllegalArgumentException("Предметная оплата без метки playerdata");
            }
            claimSettlements.clear();
            if(envelope.claimSettlements!=null) for(var e:envelope.claimSettlements.entrySet()) {
                var t=e.getValue(); if(t==null||!t.valid()||!e.getKey().equals(t.lineage())||!t.lineage().equals(entitlementSources.get("claim-land"))||!accounts.keySet().containsAll(t.deltas().keySet())) throw new IllegalArgumentException("claim receipt");
                claimSettlements.put(e.getKey(),t);
            }
            shopSaleRemainders.clear();
            if(envelope.shopSaleRemainders!=null) for(var e:envelope.shopSaleRemainders.entrySet()) {
                if(!accounts.containsKey(e.getKey())) throw new IllegalArgumentException("remainder without account");
                shopSaleRemainders.put(e.getKey(),e.getValue());
            }
            shopSettlements.clear();
            if(envelope.shopSettlements!=null) for(var entry:envelope.shopSettlements.entrySet()) {
                var t=entry.getValue(); if(t==null||!t.valid()||!entry.getKey().equals(t.market())||!t.market().equals(entitlementSources.get("diamond-shop"))||!accounts.containsKey(t.owner())) throw new IllegalArgumentException("shop receipt");
                if(t.carriesRemainder() && !t.remainderAfter().equals(shopSaleRemainder(t.owner()))) throw new IllegalArgumentException("shop settled remainder");
                shopSettlements.put(entry.getKey(),t);
            }
            cashPending.clear(); cashReceipts.clear();
            if(envelope.cashReceipts!=null) for(var entry:envelope.cashReceipts.entrySet()) {
                if(entry.getKey()==null||entry.getValue()==null||!entry.getValue().valid()||!accounts.containsKey(entry.getKey())) throw new IllegalArgumentException("cash receipt");
                cashReceipts.put(entry.getKey(),entry.getValue());
            }
            if(envelope.cashPending!=null) for(var entry:envelope.cashPending.entrySet()) {
                var intent=entry.getValue(); var receipt=cashReceipts.get(entry.getKey());
                if(intent==null||!intent.valid()||!intent.owner().equals(entry.getKey())||!accounts.containsKey(entry.getKey())
                        ||intent.beforeBalance()!=balance(entry.getKey())||intent.sequence()!=(receipt==null?1:receipt.sequence()+1)
                        ||receipt!=null&&receipt.transaction().equals(intent.transaction())) throw new IllegalArgumentException("cash pending");
                if(intent.shop()!=null) {
                    var old=shopSettlements.get(intent.shop().market());
                    if(intent.shop().carriesRemainder() && !intent.shop().remainderBefore().equals(shopSaleRemainder(intent.owner()))) throw new IllegalArgumentException("shop remainder intent");
                    if(!intent.shop().market().equals(entitlementSources.get("diamond-shop"))||intent.shop().sequence()!=(old==null?1:old.sequence()+1)) throw new IllegalArgumentException("shop intent sequence");
                    for(var other:cashPending.values()) if(other.shop()!=null&&other.shop().market().equals(intent.shop().market())) throw new IllegalArgumentException("duplicate market pending");
                }
                cashPending.put(entry.getKey(),intent);
            }
            for (var receipt : entitlementCredits.values()) if (!accounts.containsKey(receipt.owner())) throw new IllegalArgumentException("Доход без счёта");
            for (var receipt : claimsImports.values()) if (!accounts.containsKey(receipt.player())) throw new IllegalArgumentException("Квитанция казны без счёта");
            for (var id : auctionImports.keySet()) if (!accounts.containsKey(id)) throw new IllegalArgumentException("Импорт аукциона без счёта");
            for (var payment : auctionSettlements.values()) if (!accounts.containsKey(payment.buyer()) || !accounts.containsKey(payment.seller())
                    || !auctionImported(payment.buyer(), payment.market()) || !auctionImported(payment.seller(), payment.market()))
                throw new IllegalArgumentException("Платёж аукциона без счёта/миграционной квитанции");
            // Индекс ников: свежая запись (updated) побеждает старую.
            rows.sort(Comparator.comparingLong((Map.Entry<UUID, Account> row) -> row.getValue().updated));
            for (Map.Entry<UUID, Account> row : rows) {
                if (!row.getValue().name.isBlank()) {
                    byName.put(normalize(row.getValue().name), row.getKey());
                }
            }
            logger.info("[bank] Загружено счетов: " + accounts.size()
                    + ", в обороте " + total() + " алмазов.");
        } catch (Exception exception) {
            available = false;
            // Битый файл не должен превращаться в пустой: сохраняем копию и блокируем изменения.
            logger.severe("[bank] Не удалось прочитать " + file + ": " + exception.getMessage()
                    + " — файл сохранён рядом как bank.json.corrupt");
            try {
                Files.copy(file, file.resolveSibling("bank.json.corrupt"),
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // копия — диагностика, а не критичный путь
            }
        }
    }

    /* ---------------------------------- запросы -------------------------------- */

    /** Счёт игрока или {@code null}, если он ещё не открывал банк. */
    public synchronized Account account(UUID id) {
        return id == null ? null : accounts.get(id);
    }

    /** Счёт по нику (без учёта регистра) или {@code null}. */
    public synchronized Account accountByName(String name) {
        UUID id = idByName(name);
        return id == null ? null : accounts.get(id);
    }

    /** UUID по нику (без учёта регистра) или {@code null}. */
    public synchronized UUID idByName(String name) {
        String key = normalize(name);
        return key.isEmpty() ? null : byName.get(key);
    }

    public synchronized boolean knows(UUID id) { return id != null && accounts.containsKey(id); }

    public synchronized long balance(UUID id) {
        Account account = account(id);
        return account == null ? 0L : account.balance;
    }

    public synchronized long balanceOf(String name) {
        Account account = accountByName(name);
        return account == null ? 0L : account.balance;
    }

    public synchronized long sentOf(UUID id) {
        Account account = account(id);
        return account == null ? 0L : account.sent;
    }

    public synchronized long receivedOf(UUID id) {
        Account account = account(id);
        return account == null ? 0L : account.received;
    }

    public synchronized int accountCount() {
        return accounts.size();
    }

    public record PersonalStats(long balance, long deposited, long withdrawn, long sent, long received) { }
    public synchronized PersonalStats personalStats(UUID id) {
        var a = account(id);
        return a == null ? new PersonalStats(0,0,0,0,0) : new PersonalStats(a.balance,a.deposited,a.withdrawn,a.sent,a.received);
    }
    public record Health(boolean available, int accounts, long total, long topTen, int pending, int receipts) { }
    public synchronized Health health() {
        long largest = top(10).stream().mapToLong(Entry::balance).sum();
        return new Health(available,accounts.size(),total(),largest,cashPending.size(),cashReceipts.size());
    }
    /** Только расчёт: не создаёт счета, не меняет имена/счётчики и не пишет файл. */
    public synchronized TransferResult previewTransfer(UUID from, UUID to, long amount, int taxPercent) {
        if (!available || cashLocked(from) || cashLocked(to)) return TransferResult.failed(Status.UNAVAILABLE,amount);
        if (from == null || to == null) return TransferResult.failed(Status.UNKNOWN_PLAYER,amount);
        if (from.equals(to)) return TransferResult.failed(Status.SELF_TRANSFER,amount);
        if (amount < 1 || amount > MAX_BALANCE) return TransferResult.failed(Status.INVALID_AMOUNT,amount);
        if (spendableBalance(from) < amount) return TransferResult.failed(Status.NOT_ENOUGH,amount);
        long tax = amount * Math.clamp(taxPercent,0,50) / 100L;
        long net = amount - tax;
        if (balance(to) > MAX_BALANCE-net) return TransferResult.failed(Status.LIMIT_EXCEEDED,amount);
        return new TransferResult(Status.OK,amount,tax,net,balance(from)-amount,balance(to)+net);
    }

    /** Сумма всех счетов — для сводки администратора. */
    public synchronized long total() {
        long sum = 0L;
        for (Account account : accounts.values()) {
            sum += account.balance;
        }
        return sum;
    }

    /** Топ по балансу: только ненулевые счета, порядок — убывание. */
    public synchronized List<Entry> top(int limit) {
        int size = Math.clamp(limit, 1, 100);
        List<Map.Entry<UUID, Account>> rows = new ArrayList<>(accounts.entrySet());
        rows.sort(Comparator.comparingLong((Map.Entry<UUID, Account> row) -> row.getValue().balance)
                .reversed()
                .thenComparing(row -> row.getValue().name, String.CASE_INSENSITIVE_ORDER));
        List<Entry> out = new ArrayList<>(size);
        for (Map.Entry<UUID, Account> row : rows) {
            if (row.getValue().balance <= 0L || out.size() >= size) {
                break;
            }
            out.add(new Entry(row.getKey(), row.getValue().name.isBlank() ? row.getKey().toString() : row.getValue().name, row.getValue().balance));
        }
        return List.copyOf(out);
    }

    /* --------------------------------- мутации --------------------------------- */

    /**
     * Гарантирует, что счёт существует, и обновляет ник.
     *
     * @return счёт игрока (создаётся при первом обращении)
     */
    public synchronized Account open(UUID id, String name) {
        if (id == null) {
            return null;
        }
        Account account = accounts.computeIfAbsent(id, key -> new Account());
        String clean = sanitize(name);
        if (!clean.isEmpty() && !clean.equalsIgnoreCase(account.name)) {
            if (!account.name.isBlank()) {
                byName.remove(normalize(account.name), id);
            }
            account.name = clean;
            byName.put(normalize(clean), id);
            dirty = true;
        }
        account.updated = System.currentTimeMillis();
        return account;
    }

    /**
     * Зачисление на счёт.
     *
     * @return новый баланс или {@code -1}, если счёт переполнился
     */
    /** Exact minor credit used by market-priced income. Returns the full minor balance or -1. */
    public synchronized long depositMinor(UUID id,String name,long amount,boolean marketPriced) {
        if(!available||id==null||amount<=0||cashLocked(id)||balanceMinor(id)>MAX_BALANCE*100L-amount) return -1L;
        var next=envelope(); var account=next.accounts.computeIfAbsent(id.toString(),key->new Account());
        String clean=sanitize(name); if(!clean.isBlank()) account.name=clean;
        adjustMinor(account,amount); next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),
                marketSnapshot.minted()+(marketPriced?amount:0),marketSnapshot.burned(),marketSnapshot.shopTurnover(),
                marketSnapshot.auctionTurnover(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),
                marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        return publishAuction(next)?balanceMinor(id):-1L;
    }
    public synchronized boolean withdrawMinor(UUID id,long amount,boolean burned) {
        if(!available||id==null||amount<=0||cashLocked(id)||spendableBalanceMinor(id)<amount) return false;
        var next=envelope(); adjustMinor(next.accounts.get(id.toString()),-amount);
        next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted(),
                marketSnapshot.burned()+(burned?amount:0),marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),
                marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        return publishAuction(next);
    }
    public synchronized TransferResult transferMinor(UUID from,String fromName,UUID to,String toName,long amount,int taxPercent) {
        if(!available||from==null||to==null||cashLocked(from)||cashLocked(to)) return TransferResult.failed(Status.UNAVAILABLE,amount);
        if(from.equals(to)) return TransferResult.failed(Status.SELF_TRANSFER,amount);
        if(amount<=0||taxPercent<0||taxPercent>50) return TransferResult.failed(Status.INVALID_AMOUNT,amount);
        if(!accounts.containsKey(to)) return TransferResult.failed(Status.UNKNOWN_PLAYER,amount);
        long tax=java.math.BigDecimal.valueOf(amount).multiply(java.math.BigDecimal.valueOf(taxPercent))
                .divide(java.math.BigDecimal.valueOf(100),0,java.math.RoundingMode.HALF_UP).longValue();
        long credited=amount-tax;
        if(credited<=0||spendableBalanceMinor(from)<amount) return TransferResult.failed(Status.NOT_ENOUGH,amount);
        if(balanceMinor(to)>MAX_BALANCE*100L-credited) return TransferResult.failed(Status.LIMIT_EXCEEDED,amount);
        var next=envelope(); var source=next.accounts.get(from.toString()); var target=next.accounts.get(to.toString());
        String clean=sanitize(fromName);if(!clean.isBlank())source.name=clean;
        adjustMinor(source,-amount); adjustMinor(target,credited);
        next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted(),marketSnapshot.burned()+tax,
                marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),
                marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        if(!publishAuction(next)) return TransferResult.failed(Status.UNAVAILABLE,amount);
        return new TransferResult(Status.OK,amount,tax,credited,balanceMinor(from),balanceMinor(to));
    }
    /** Atomic minor deltas for guild/claim treasuries and other server-side markets. */
    public synchronized boolean exchangeAccountsMinor(Map<UUID,Long> deltas,Runnable commit) {
        if(!available||deltas==null||deltas.isEmpty()||deltas.size()>8||commit==null) return false;
        for(var e:deltas.entrySet()) {
            if(e.getKey()==null||e.getValue()==null||cashLocked(e.getKey())) return false;
            long next=balanceMinor(e.getKey())+e.getValue();
            if(next<0||next>MAX_BALANCE*100L||e.getValue()<0&&spendableBalanceMinor(e.getKey()) < -e.getValue()) return false;
        }
        commit.run(); var next=envelope();
        deltas.forEach((id,delta)->adjustMinor(next.accounts.computeIfAbsent(id.toString(),key->new Account()),delta));
        // Внешний callback уже мог изменить состояние; даже отсутствие записи
        // банка здесь не доказывает безопасность повторного выполнения сделки.
        return publishAuction(next, true);
    }

    public synchronized long deposit(UUID id, String name, long amount) {
        if (!available || cashLocked(id)) return -1L;
        if (id == null || amount <= 0L) {
            return balance(id);
        }
        Account account = open(id, name);
        if (account.balance > MAX_BALANCE - amount) {
            return -1L;
        }
        account.balance += amount;
        account.deposited += amount;
        account.updated = System.currentTimeMillis();
        dirty = true;
        return account.balance;
    }

    /**
     * Списание со счёта.
     *
     * @return {@code true}, если денег хватило
     */
    public synchronized boolean withdraw(UUID id, long amount) {
        if (!available || cashLocked(id)) return false;
        if (id == null || amount <= 0L) {
            return false;
        }
        Account account = accounts.get(id);
        if (account == null || spendableBalance(id) < amount) {
            return false;
        }
        account.balance -= amount;
        account.withdrawn += amount;
        account.updated = System.currentTimeMillis();
        dirty = true;
        return true;
    }

    /**
     * Прямая установка баланса администратором (с учётом верхней границы).
     *
     * @return фактический баланс после операции
     */
    public synchronized long setBalance(UUID id, String name, long balance) {
        if (!available || cashLocked(id)) return balance(id);
        Account account = open(id, name);
        long clamped = Math.clamp(balance, 0L, MAX_BALANCE);
        if (clamped > account.balance) {
            account.deposited += clamped - account.balance;
        } else {
            account.withdrawn += account.balance - clamped;
        }
        account.balance = clamped;
        account.updated = System.currentTimeMillis();
        dirty = true;
        return clamped;
    }

    /**
     * Перевод между счетами. Комиссия вычитается из суммы перевода и не
     * зачисляется никому — это «сожжённые» алмазы, а не доход сервера.
     */
    public synchronized TransferResult transfer(UUID from, String fromName, UUID to, String toName,
                                                long amount, int taxPercent) {
        if (!available || cashLocked(from) || cashLocked(to)) return TransferResult.failed(Status.UNAVAILABLE, amount);
        if (from == null || to == null) {
            return TransferResult.failed(Status.UNKNOWN_PLAYER, amount);
        }
        if (from.equals(to)) {
            return TransferResult.failed(Status.SELF_TRANSFER, amount);
        }
        if (amount <= 0L) {
            return TransferResult.failed(Status.INVALID_AMOUNT, amount);
        }
        Account source = accounts.computeIfAbsent(from, key -> new Account());
        if (!source.name.isBlank()) {
            byName.put(normalize(source.name), from);
        } else {
            String clean = sanitize(fromName);
            if (!clean.isEmpty()) {
                source.name = clean;
            }
        }
        Account target = accounts.computeIfAbsent(to, key -> new Account());
        String targetName = sanitize(toName);
        if (target.name.isBlank() && !targetName.isEmpty()) {
            target.name = targetName;
            byName.put(normalize(targetName), to);
        }
        if (spendableBalance(from) < amount) {
            return TransferResult.failed(Status.NOT_ENOUGH, amount);
        }
        int percent = Math.clamp(taxPercent, 0, 50);
        long tax = percent == 0 ? 0L : amount * percent / 100L;
        long credited = amount - tax;
        if (credited <= 0L) {
            return TransferResult.failed(Status.INVALID_AMOUNT, amount);
        }
        if (target.balance > MAX_BALANCE - credited) {
            return TransferResult.failed(Status.LIMIT_EXCEEDED, amount);
        }
        long now = System.currentTimeMillis();
        source.balance -= amount;
        source.sent += amount;
        source.updated = now;
        target.balance += credited;
        target.received += credited;
        target.updated = now;
        dirty = true;
        return new TransferResult(Status.OK, amount, tax, credited, source.balance, target.balance);
    }

    /** Казна раньше была по нику: глобальная квитанция не даёт повторить импорт под другим UUID. */
    public synchronized boolean importLegacyClaims(UUID id, String name, long amount) {
        String source = normalize(name);
        if (!available || cashLocked(id) || id == null || source.isEmpty() || source.length() > 16 || amount < 0 || amount > MAX_BALANCE) return false;
        var receipt = claimsImports.get(source);
        if (receipt != null) return receipt.player().equals(id);
        if(balance(id)>MAX_BALANCE-amount) return false;
        var next=envelope(); var account=next.accounts.computeIfAbsent(id.toString(),key->new Account());
        String clean=sanitize(name); if(!clean.isBlank()) account.name=clean;
        adjust(account,amount); next.claimsImports.put(source,new ClaimsImport(id,amount));
        if(!publishAuction(next)) return false;
        claimsImports.clear(); claimsImports.putAll(next.claimsImports); return true;
    }

    /** Одна main-thread сделка нескольких личных счетов: сначала проверяем ВСЕ пределы. */
    public synchronized boolean exchangeAccounts(Map<UUID, Long> deltas, Runnable commit) {
        if (!available || deltas == null || deltas.isEmpty() || deltas.size() > 8 || commit == null) return false;
        for (var entry : deltas.entrySet()) {
            Long delta = entry.getValue();
            if (cashLocked(entry.getKey()) || entry.getKey() == null || delta == null || delta < -MAX_BALANCE || delta > MAX_BALANCE
                    || delta < 0 && spendableBalance(entry.getKey()) < -delta) return false;
            long next = balance(entry.getKey()) + delta;
            if (next < 0 || next > MAX_BALANCE) return false;
        }
        commit.run(); // Только подготовленный storage-setter, без команд/событий.
        for (var entry : deltas.entrySet()) {
            var account = open(entry.getKey(), ""); long delta = entry.getValue();
            account.balance += delta;
            if (delta > 0) account.deposited += delta; else account.withdrawn -= delta;
            account.updated = System.currentTimeMillis();
        }
        dirty = true; return true;
    }

    /** Баланс и квитанция в одном bank.json: повторное чтение старого shop-data не начисляет деньги снова. */
    public synchronized boolean legacyShopImported(UUID id) { var a=accounts.get(id); return available&&a!=null&&a.legacyShopImported; }
    public synchronized boolean importLegacyShop(UUID id, long amount) {
        if (!available || cashLocked(id) || id == null || amount < 0 || amount > MAX_BALANCE) return false;
        var account=accounts.get(id); if(account!=null&&account.legacyShopImported) return true;
        if(balance(id)>MAX_BALANCE-amount) return false;
        var next=envelope(); var a=next.accounts.computeIfAbsent(id.toString(),key->new Account());
        adjust(a,amount); a.legacyShopAmount=amount; a.legacyShopImported=true;
        return publishAuction(next);
    }

    /** Проверяем деньги до inventoryCommit; callback обязан откатить собственный снимок при исключении. */
    public synchronized boolean exchange(UUID id, String name, long debit, long credit, Runnable inventoryCommit) {
        if (!available || cashLocked(id) || id == null || inventoryCommit == null || debit < 0 || credit < 0 || debit > MAX_BALANCE || credit > MAX_BALANCE) return false;
        var account = open(id, name);
        if (spendableBalance(id) < debit || account.balance - debit > MAX_BALANCE - credit) return false;
        inventoryCommit.run(); // Не вызывает событий/команд; исключение не меняет деньги.
        account.balance = account.balance - debit + credit;
        account.withdrawn += debit; account.deposited += credit;
        account.updated = System.currentTimeMillis(); dirty = true; return true;
    }

    /** Последняя предметная оплата каждого источника для владельца; null — банк не может дать авторитетный ответ. */
    public synchronized Map<String, UUID> chargeWitnesses(UUID owner) {
        if (!available || owner == null) return null;
        var result = new LinkedHashMap<String, UUID>(); String suffix = ":" + owner;
        chargeWitnesses.forEach((key, value) -> { if (key.endsWith(suffix)) result.put(key.substring(0, key.length() - suffix.length()), value); });
        return Map.copyOf(result);
    }
    public synchronized long bankChargeSequence(String source, UUID lineage) {
        if (!incomeSourceAvailable(source,lineage)) return -1L;
        var last=chargeSettlements.get(source); return last==null ? 0L:last.sequence();
    }
    public synchronized BankCharge.Status bankChargeStatus(BankCharge payment) {
        if (!available) return BankCharge.Status.UNAVAILABLE;
        if (payment == null || !payment.valid()) return BankCharge.Status.CONFLICT;
        if (!incomeSourceAvailable(payment.source(), payment.lineage())) return BankCharge.Status.UNAVAILABLE;
        var last = chargeSettlements.get(payment.source());
        if (payment.equals(last)) return BankCharge.Status.COMMITTED;
        return payment.sequence() == (last == null ? 1 : last.sequence() + 1) ? BankCharge.Status.MISSING : BankCharge.Status.CONFLICT;
    }
    /** Расход и банковская сдача одним файлом с high-water квитанцией. */
    public synchronized boolean settleCharge(BankCharge payment) { return settleCharge(payment, false); }
    synchronized boolean settleCharge(BankCharge payment, boolean collectingDebt) {
        if (collectingDebt && (payment == null || !"guilds".equals(payment.source()) || payment.cash()!=0 || payment.change()!=0)) return false;
        var status = bankChargeStatus(payment);
        if (status == BankCharge.Status.COMMITTED) return true;
        if (status != BankCharge.Status.MISSING) return false;
        if(cashLocked(payment.payer())) return false;
        if(payment.minor()) {
            long after=balanceMinor(payment.payer())-payment.debit()+payment.change();
            if(!collectingDebt&&spendableBalanceMinor(payment.payer())<payment.debit()||balanceMinor(payment.payer())<payment.debit()||after<0||after>MAX_BALANCE*100L)return false;
            var next=envelope();adjustMinor(next.accounts.computeIfAbsent(payment.payer().toString(),ignored->new Account()),-payment.debit()+payment.change());
            next.chargeSettlements.put(payment.source(),payment);if(payment.cash()>0)next.chargeWitnesses.put(payment.source()+":"+payment.payer(),payment.transaction());
            next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted(),marketSnapshot.burned()+payment.price()-payment.change(),
                    marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
            return publishAuction(next);
        }
        long balance = balance(payment.payer());
        if (balance < payment.debit() || !collectingDebt && spendableBalance(payment.payer()) < payment.debit()
                || balance - payment.debit() + payment.change() > MAX_BALANCE) return false;
        var next = envelope();
        adjust(next.accounts.computeIfAbsent(payment.payer().toString(), ignored -> new Account()), -payment.debit() + payment.change());
        next.chargeSettlements.put(payment.source(), payment);
        if (payment.cash() > 0) next.chargeWitnesses.put(payment.source() + ":" + payment.payer(), payment.transaction());
        return publishAuction(next);
    }

    private static boolean validIncomeSource(String source) { return source != null && source.matches("[a-z][a-z0-9-]{0,47}"); }
    private static boolean validIncomeKey(String key) { return key != null && key.matches("[a-z0-9_-]{1,80}"); }
    public synchronized boolean incomeSourceAvailable(String source, UUID lineage) {
        return available && validIncomeSource(source) && lineage != null && lineage.equals(entitlementSources.get(source));
    }
    /** Уже зарегистрированный lineage источника; null — источник ещё не закреплён или банк недоступен. */
    public synchronized UUID incomeSourceLineage(String source) {
        return available && validIncomeSource(source) ? entitlementSources.get(source) : null;
    }
    public synchronized boolean registerIncomeSource(String source, UUID lineage) {
        if (!available || !validIncomeSource(source) || lineage == null) return false;
        var existing = entitlementSources.get(source);
        if (existing != null) return existing.equals(lineage);
        var next = envelope(); next.entitlementSources.put(source, lineage); return publishAuction(next);
    }
    /** Complete source/owner receipt snapshot, or null when lineage or bank is unavailable. */
    public synchronized Map<String, Long> incomeReceipts(String source, UUID lineage, UUID owner) {
        if (owner == null || !incomeSourceAvailable(source, lineage)) return null;
        String prefix = source + ":";
        Map<String, Long> result = new LinkedHashMap<>();
        for (var row : entitlementCredits.entrySet()) {
            if (row.getKey().startsWith(prefix) && owner.equals(row.getValue().owner()))
                result.put(row.getKey().substring(prefix.length()), row.getValue().credited());
        }
        return Map.copyOf(result);
    }
    /** Snapshot for every owner: needed to detect a source journal rolled back behind another player's payout. */
    public synchronized Map<UUID, Map<String, Long>> incomeSourceReceipts(String source, UUID lineage) {
        if (!incomeSourceAvailable(source, lineage)) return null;
        String prefix = source + ":";
        Map<UUID, Map<String, Long>> result = new LinkedHashMap<>();
        for (var row : entitlementCredits.entrySet()) {
            if (row.getKey().startsWith(prefix))
                result.computeIfAbsent(row.getValue().owner(), ignored -> new LinkedHashMap<>())
                        .put(row.getKey().substring(prefix.length()), row.getValue().credited());
        }
        result.replaceAll((owner, receipts) -> Map.copyOf(receipts));
        return Map.copyOf(result);
    }
    /** Возвращает подтверждённую накопительную сумму; -1 означает неизвестность/конфликт, НЕ ноль. */
    public synchronized long creditedEntitlement(String source, UUID lineage, String key, UUID owner) {
        if (!available || !validIncomeSource(source) || !validIncomeKey(key) || lineage == null || owner == null) return -1;
        var registered = entitlementSources.get(source);
        if (!lineage.equals(registered)) return -1;
        var receipt = entitlementCredits.get(source + ":" + key);
        return receipt == null ? 0 : receipt.owner().equals(owner) ? receipt.credited() : -1;
    }
    /** Награда BP целиком или никак: receipt фиксирует первую сумму, повтор её не увеличивает. */
    public synchronized ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant grantBattlePassMoneyOnce(
            UUID owner, long diamonds, String receipt) {
        var failed = ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FAILED;
        if (!available || owner == null || diamonds <= 0 || diamonds > MAX_BALANCE
                || receipt == null || !receipt.matches("bp:[a-f0-9]{64}")) return failed;
        String source = "battlepass-rewards", key = source + ":" + receipt.replace(':', '_');
        UUID lineage = UUID.nameUUIDFromBytes("CHRDK:BattlePass:money:v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID registered = entitlementSources.get(source);
        if (!lineage.equals(registered)) return failed;
        Entitlement previous = entitlementCredits.get(key);
        if (previous != null) return previous.owner().equals(owner)
                ? ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ALREADY : failed;
        if (cashLocked(owner)) return failed;
        if (balance(owner) > MAX_BALANCE - diamonds)
            return ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FULL;
        var next = envelope();
        adjust(next.accounts.computeIfAbsent(owner.toString(), ignored -> new Account()), diamonds);
        next.entitlementSources.put(source, lineage);
        next.entitlementCredits.put(key, new Entitlement(owner, diamonds));
        return publishAuction(next) ? ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ADDED : failed;
    }

    public synchronized ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant grantBattlePassMoneyMinorOnce(
            UUID owner,long minor,String receipt) {
        var failed=ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FAILED;
        if(!available||owner==null||minor<=0||minor>MAX_BALANCE*100L||receipt==null||!receipt.matches("bp:[a-f0-9]{64}")) return failed;
        String source="battlepass-rewards",key=source+":"+receipt.replace(':','_');
        UUID lineage=UUID.nameUUIDFromBytes("CHRDK:BattlePass:money:v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if(!lineage.equals(entitlementSources.get(source))) return failed;
        Entitlement previous=entitlementCredits.get(key);
        if(previous!=null) return previous.owner().equals(owner)&&previous.credited()==minor
                ?ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ALREADY:failed;
        if(cashLocked(owner)) return failed;
        if(balanceMinor(owner)>MAX_BALANCE*100L-minor) return ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FULL;
        var next=envelope(); adjustMinor(next.accounts.computeIfAbsent(owner.toString(),ignored->new Account()),minor);
        next.entitlementSources.put(source,lineage); next.entitlementCredits.put(key,new Entitlement(owner,minor));
        next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted()+minor,marketSnapshot.burned(),
                marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),
                marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        return publishAuction(next)?ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ADDED:failed;
    }

    /** Источник — долговечный монотонный total, не расходуемый кошелёк. Кредитуется только delta. */
    public synchronized boolean creditEntitlement(String source, UUID lineage, String key, UUID owner, long total) {
        long credited = creditedEntitlement(source, lineage, key, owner);
        if (credited < 0 || total < credited || total < 0) return false;
        long delta = total - credited;
        if (total == credited && entitlementCredits.containsKey(source + ":" + key)) return true;
        if(cashLocked(owner)) return false;
        long accepted = Math.min(delta, MAX_BALANCE - balance(owner));
        if (delta > 0 && accepted == 0) return false;
        var next = envelope();
        var account = next.accounts.computeIfAbsent(owner.toString(), ignored -> new Account());
        adjust(account, accepted);
        next.entitlementSources.put(source, lineage);
        next.entitlementCredits.put(source + ":" + key, new Entitlement(owner, credited + accepted));
        return publishAuction(next) && accepted == delta;
    }

    public synchronized boolean creditEntitlementMinor(String source,UUID lineage,String key,UUID owner,long total) {
        long credited=creditedEntitlement(source,lineage,key,owner);if(credited<0||total<credited||total<0||cashLocked(owner))return false;
        long delta=total-credited;if(delta==0&&entitlementCredits.containsKey(source+":"+key))return true;
        if(balanceMinor(owner)>MAX_BALANCE*100L-delta)return false;
        var next=envelope();adjustMinor(next.accounts.computeIfAbsent(owner.toString(),ignored->new Account()),delta);
        next.entitlementSources.put(source,lineage);next.entitlementCredits.put(source+":"+key,new Entitlement(owner,total));
        return publishAuction(next);
    }

    /**
     * Непереоцениваемая компенсация замороженного остатка буста. Квитанция и
     * баланс сохраняются одной барьерной записью; повтор другого владельца или
     * суммы не считается успехом. Вызывающий обязан сначала долговечно сохранить
     * собственный intent и не уменьшать остаток до подтверждения банка.
     */
    synchronized ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant creditBoostCompensationOnce(
            UUID owner, UUID transaction, long minor) {
        var failed = ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FAILED;
        if (!available || owner == null || transaction == null || minor <= 0 || minor > MAX_BALANCE * 100L) return failed;
        String source = "boost-compensation";
        UUID lineage = UUID.nameUUIDFromBytes("CHRDK:boost-compensation:v1".getBytes(StandardCharsets.UTF_8));
        UUID registered = entitlementSources.get(source);
        if (registered != null && !registered.equals(lineage)) return failed;
        String key = source + ":" + transaction;
        var previous = entitlementCredits.get(key);
        if (previous != null) return previous.owner().equals(owner) && previous.credited() == minor && previous.base() == -1
                ? ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ALREADY : failed;
        if (cashLocked(owner) || marketSnapshot.minted() > Long.MAX_VALUE - minor) return failed;
        if (balanceMinor(owner) > MAX_BALANCE * 100L - minor)
            return ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.FULL;
        var next = envelope();
        adjustMinor(next.accounts.computeIfAbsent(owner.toString(), ignored -> new Account()), minor);
        next.entitlementSources.put(source, lineage);
        next.entitlementCredits.put(key, new Entitlement(owner, minor));
        next.marketSnapshot = new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(), marketSnapshot.minted() + minor,
                marketSnapshot.burned(), marketSnapshot.shopTurnover(), marketSnapshot.auctionTurnover(),
                marketSnapshot.activeAccounts(), marketSnapshot.onlinePlayers(), marketSnapshot.targetCirculation(), marketSnapshot.targetActiveAccounts());
        return publishAuction(next) ? ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ADDED : failed;
    }

    /** New base-unit delta is converted once at the current quote; credited history is never revalued. */
    public synchronized boolean creditMarketEntitlement(String source,UUID lineage,String key,UUID owner,long total) {
        if(total<0||total>MAX_BALANCE||creditedEntitlement(source,lineage,key,owner)<0||cashLocked(owner))return false;
        String id=source+":"+key;var previous=entitlementCredits.get(id);long base=previous==null?0:previous.base();
        if(base<0||base>total)return false;
        long deltaBase=total-base;if(deltaBase==0&&previous!=null)return true;
        long delta=diamondRate().scaleMinor(Math.multiplyExact(deltaBase,100L));
        long credited=previous==null?0:previous.credited();
        if(delta<0||credited>MAX_BALANCE*100L-delta||balanceMinor(owner)>MAX_BALANCE*100L-delta)return false;
        var next=envelope();adjustMinor(next.accounts.computeIfAbsent(owner.toString(),ignored->new Account()),delta);
        next.entitlementSources.put(source,lineage);next.entitlementCredits.put(id,new Entitlement(owner,Math.addExact(credited,delta),total));
        next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted()+delta,marketSnapshot.burned(),
                marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
        return publishAuction(next);
    }
    public synchronized long creditedEntitlementBase(String source,UUID lineage,String key,UUID owner) {
        if(creditedEntitlement(source,lineage,key,owner)<0)return -1;var receipt=entitlementCredits.get(source+":"+key);
        return receipt==null?0:receipt.base();
    }

    /** Синхронный once-import. Источник заморожен в одном конкретном рынке. */
    public synchronized boolean importLegacyAuction(UUID market, UUID owner, long amount) {
        if (!available || cashLocked(owner) || market == null || owner == null || amount < 0 || amount > MAX_BALANCE) return false;
        var previous = auctionImports.get(owner);
        if (previous != null) return previous.equals(new AuctionImport(market, amount));
        if (balance(owner) > MAX_BALANCE - amount) return false;
        var next = envelope();
        var account = next.accounts.computeIfAbsent(owner.toString(), ignored -> new Account());
        account.balance += amount; account.deposited = counter(account.deposited, amount); account.updated = System.currentTimeMillis();
        next.auctionImports.put(owner, new AuctionImport(market, amount));
        return publishAuction(next);
    }

    /** Только следующая последовательность может быть новой. Старые попытки — конфликт, не повторное начисление. */
    public synchronized AuctionPayment.Status auctionPaymentStatus(AuctionPayment payment) {
        if (!available) return AuctionPayment.Status.UNAVAILABLE;
        if (payment == null || !payment.valid()) return AuctionPayment.Status.CONFLICT;
        if (!auctionImported(payment.buyer(), payment.market()) || !auctionImported(payment.seller(), payment.market())) return AuctionPayment.Status.CONFLICT;
        var last = auctionSettlements.get(payment.market());
        if (last != null && last.equals(payment)) return AuctionPayment.Status.COMMITTED;
        long next = last == null ? 1 : last.sequence() + 1;
        return payment.sequence() == next ? AuctionPayment.Status.MISSING : AuctionPayment.Status.CONFLICT;
    }

    private boolean auctionImported(UUID owner, UUID market) {
        var receipt = auctionImports.get(owner); return receipt != null && receipt.market().equals(market);
    }
    /** Банк+квитанция сохраняются ДО изменения storage/публикации товара. Исключение записи блокирует банк до restart. */
    public synchronized boolean settleAuction(AuctionPayment payment) {
        var status = auctionPaymentStatus(payment);
        if (status == AuctionPayment.Status.COMMITTED) return true;
        if (status != AuctionPayment.Status.MISSING) return false;
        if (!auctionImports.containsKey(payment.buyer()) || !auctionImports.containsKey(payment.seller())
                || !auctionImports.get(payment.buyer()).market().equals(payment.market())
                || !auctionImports.get(payment.seller()).market().equals(payment.market())) return false;
        if(cashLocked(payment.buyer())||cashLocked(payment.seller())) return false;
        if(payment.minor()) {
            long after=balanceMinor(payment.buyer())-payment.debit()+payment.change();
            if(spendableBalanceMinor(payment.buyer())<payment.debit()||after>MAX_BALANCE*100L
                    ||balanceMinor(payment.seller())>MAX_BALANCE*100L-(payment.price()-payment.fee())) return false;
            var next=envelope();adjustMinor(next.accounts.get(payment.buyer().toString()),-payment.debit()+payment.change());
            adjustMinor(next.accounts.get(payment.seller().toString()),payment.price()-payment.fee());
            next.auctionSettlements.put(payment.market(),payment);
            next.marketSnapshot=new DiamondExchangePolicy.Snapshot(marketSnapshot.circulation(),marketSnapshot.minted(),marketSnapshot.burned()+payment.fee(),
                    marketSnapshot.shopTurnover(),marketSnapshot.auctionTurnover()+payment.price(),marketSnapshot.activeAccounts(),marketSnapshot.onlinePlayers(),
                    marketSnapshot.targetCirculation(),marketSnapshot.targetActiveAccounts());
            return publishAuction(next);
        }
        long buyerAfter = balance(payment.buyer()) - payment.debit() + payment.change();
        if (spendableBalance(payment.buyer()) < payment.debit() || buyerAfter > MAX_BALANCE
                || balance(payment.seller()) > MAX_BALANCE - (payment.price() - payment.fee())) return false;
        var next = envelope();
        adjust(next.accounts.get(payment.buyer().toString()), -payment.debit() + payment.change());
        adjust(next.accounts.get(payment.seller().toString()), payment.price() - payment.fee());
        next.auctionSettlements.put(payment.market(), payment);
        return publishAuction(next);
    }

    private static long counter(long current, long add) { return current > Long.MAX_VALUE - add ? Long.MAX_VALUE : current + add; }
    private static void adjustMinor(Account account,long delta) {
        long total=Math.addExact(Math.multiplyExact(account.balance,100L),Math.addExact(account.minor,delta));
        account.balance=Math.floorDiv(total,100L); account.minor=(int)Math.floorMod(total,100L);
        if(delta>=0) account.deposited=counter(account.deposited,DiamondMoney.ceilWhole(delta));
        else account.withdrawn=counter(account.withdrawn,DiamondMoney.ceilWhole(-delta));
        account.updated=System.currentTimeMillis();
    }
    private static void adjust(Account account, long delta) {
        account.balance += delta;
        if (delta >= 0) account.deposited = counter(account.deposited, delta); else account.withdrawn = counter(account.withdrawn, -delta);
        account.updated = System.currentTimeMillis();
    }
    private boolean publishAuction(Envelope next) { return publishAuction(next, false); }

    private boolean publishAuction(Envelope next, boolean priorExternalCommit) {
        try { writeStrict(next); }
        catch (StorageIo.StallException stall) {
            if (!stall.started() && !priorExternalCommit) {
                // Достоверно ничего не записано этим вызовом: финоперация
                // отклонена, но неизвестного банковского commit не возникло.
                logger.warning("[bank] Финансовая операция отклонена: " + stall.getMessage());
                return false;
            }
            available = false;
            logger.severe("[bank] Финансовая операция требует сверки; банк остановлен до проверки/restart: "
                    + stall.getMessage() + (priorExternalCommit ? "; внешний callback уже выполнен" : ""));
            return false;
        }
        catch (IOException | RuntimeException error) {
            available = false;
            logger.severe("[bank] Неоднозначный сбой финансовой записи; банк остановлен до проверки/restart: " + error.getMessage());
            return false;
        }
        claimSettlements.clear(); claimSettlements.putAll(next.claimSettlements);
        shopSaleRemainders.clear(); shopSaleRemainders.putAll(next.shopSaleRemainders);
        shopSettlements.clear(); shopSettlements.putAll(next.shopSettlements);
        cashPending.clear(); cashPending.putAll(next.cashPending); cashReceipts.clear(); cashReceipts.putAll(next.cashReceipts);
        accounts.clear(); next.accounts.forEach((id, account) -> accounts.put(UUID.fromString(id), account));
        chargeSettlements.clear(); chargeSettlements.putAll(next.chargeSettlements);
        chargeWitnesses.clear(); chargeWitnesses.putAll(next.chargeWitnesses);
        entitlementSources.clear(); entitlementSources.putAll(next.entitlementSources);
        entitlementCredits.clear(); entitlementCredits.putAll(next.entitlementCredits);
        auctionImports.clear(); auctionImports.putAll(next.auctionImports);
        auctionSettlements.clear(); auctionSettlements.putAll(next.auctionSettlements);
        marketSnapshot=next.marketSnapshot; marketRateBps=next.marketRateBps; marketUpdated=next.marketUpdated;
        byName.clear(); accounts.forEach((id,account)->{if(!account.name.isBlank()) byName.put(normalize(account.name),id);});
        dirty = false; return true;
    }

    /* -------------------------------- сохранение ------------------------------- */

    public synchronized boolean isDirty() {
        return dirty;
    }

    public synchronized boolean hasAccounts() {
        return !accounts.isEmpty();
    }

    private Envelope envelope() {
        var envelope = new Envelope();
        envelope.claimSettlements.putAll(claimSettlements);
        envelope.shopSaleRemainders.putAll(shopSaleRemainders);
        envelope.shopSettlements.putAll(shopSettlements);
        envelope.cashPending.putAll(cashPending); envelope.cashReceipts.putAll(cashReceipts);
        accounts.forEach((id, account) -> envelope.accounts.put(id.toString(), account.copy()));
        envelope.claimsImports.putAll(claimsImports);
        envelope.chargeSettlements.putAll(chargeSettlements);
        envelope.chargeWitnesses.putAll(chargeWitnesses);
        envelope.entitlementSources.putAll(entitlementSources); envelope.entitlementCredits.putAll(entitlementCredits);
        envelope.auctionImports.putAll(auctionImports); envelope.auctionSettlements.putAll(auctionSettlements);
        envelope.marketSnapshot=marketSnapshot; envelope.marketRateBps=marketRateBps; envelope.marketUpdated=marketUpdated;
        return envelope;
    }
    private void writeStrict(Envelope envelope) throws IOException {
        io.run(() -> writeStrictNow(envelope));
    }

    /** Durable-замена (временный файл, force, атомарная замена, force каталога); выполняется потоком StorageIo. */
    private void writeStrictNow(Envelope envelope) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling("bank.json.tmp");
        String json=GSON.toJson(envelope); if(json.getBytes(StandardCharsets.UTF_8).length>64*1024*1024) throw new IOException("bank capacity");
        Files.writeString(temp, json, StandardCharsets.UTF_8);
        try (var channel = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        checkpoint.afterReplace();
        try (var directory = java.nio.channels.FileChannel.open(file.getParent(), java.nio.file.StandardOpenOption.READ)) { directory.force(true); }
    }
    /** Синхронизировано с durable-платежами: устаревший async-снимок не перезапишет квитанцию.
     *  Задержка диска не останавливает банк: снимок остаётся dirty и повторится следующим циклом. */
    public synchronized void saveNow() {
        if (!available || !dirty) return;
        try { writeStrict(envelope()); dirty = false; }
        catch (StorageIo.StallException stall) {
            logger.warning("[bank] Диск не ответил вовремя, снимок отложен: " + stall.getMessage());
        }
        catch (IOException | RuntimeException error) { available = false; logger.severe("[bank] Запись остановлена: " + error.getMessage()); }
    }
    public synchronized String snapshotJson() { return GSON.toJson(envelope()); }

    /** Запись без сетевой задержки: используется при выключении плагина. */
    public synchronized void flush() {
        saveNow();
    }

    /* --------------------------------- утилиты --------------------------------- */

    static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private static String sanitize(String name) {
        if (name == null) {
            return "";
        }
        String trimmed = name.trim();
        return trimmed.length() > 16 ? trimmed.substring(0, 16) : trimmed;
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (RuntimeException exception) {
            return null;
        }
    }
}
