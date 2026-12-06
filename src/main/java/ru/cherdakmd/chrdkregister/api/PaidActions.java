package ru.cherdakmd.chrdkregister.api;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import ru.cherdakmd.chrdkregister.Messages;
import java.io.IOException;
import java.util.*;
import java.util.function.*;

/** Main-thread адаптер оплаты услуг. Не запускает повторно услугу после неизвестного исхода. */
public final class PaidActions {
    private final JavaPlugin plugin;
    private final Supplier<ChrdkRegisterApi> api;
    private final LegacyPaidActionCurrency legacyCurrency;
    private final Supplier<Messages> messages;
    private final String source;
    private final boolean bankOnly;
    private final PaidActionStore store;
    private final ChargeJournal journal;
    /** An unverified startup never silently adopts a later bank; restart/reconciliation is required. */
    private final boolean startupDeferred;
    private int refundCursor;
    // Only the narrowly guarded legacy upgrade may write while the public
    // service is paused; this does not make the service itself available.
    private boolean upgradingLegacy;
    private boolean legacyWarning;
    public PaidActions(JavaPlugin plugin, Supplier<ChrdkRegisterApi> api, Supplier<Messages> messages, String source) throws IOException {
        this(plugin,api,messages,source,false);
    }
    /** @param bankOnly true prevents any physical-item tender for this service namespace. */
    public PaidActions(JavaPlugin plugin, Supplier<ChrdkRegisterApi> api, Supplier<Messages> messages, String source, boolean bankOnly) throws IOException {
        this.plugin=plugin; this.api=api; this.legacyCurrency=new LegacyPaidActionCurrency(api); this.messages=messages; this.source=source;
        this.bankOnly=bankOnly||BankCharge.bankOnlySource(source);
        var core=legacyCurrency.current();
        startupDeferred=core==null;
        store=new PaidActionStore(plugin.getDataFolder().toPath(),!startupDeferred);
        if(!startupDeferred) {
            if(!legacyCurrency.matches(core)) throw new IOException("Bank currency context changed while opening paid source");
            UUID external=core instanceof IncomeSourceLineageProvider provider?provider.incomeSourceLineage(source):null;
            if(!legacyCurrency.matches(core)) throw new IOException("Bank currency context changed while reading source lineage");
            reconcileLineage(plugin.getDataFolder().toPath(),source,store,external,plugin.getLogger()::info);
            if(!legacyCurrency.matches(core)) throw new IOException("Bank currency context changed while reconciling source lineage");
        }
        journal=new ChargeJournal(plugin.getDataFolder().toPath(),source,store.lineage(),!startupDeferred);
        if (journal.pending()!=null && !ChargeInventory.valid(journal.pending())) throw new IOException("Неверный предметный план услуги");
        if(!startupDeferred&&!legacyCurrency.matches(core)) throw new IOException("Bank currency context changed while opening journal");
        store.bindWriteFence(() -> !startupDeferred && legacyCurrency.current()!=null);
        store.bind(() -> startupDeferred || legacyCurrency.current()==null || !upgradingLegacy && paused());
        if(startupDeferred) plugin.getLogger().warning("Источник "+source+": валюта банка не подтверждена при запуске; журнал не создан, требуется сверка и перезапуск.");
        recover(null);
    }
    /** До первого обязательства пустой журнал вправе принять зарегистрированный lineage банка.
     *  Идентичность bank-charge.json обязана следовать за paid-actions.json: иначе повторное
     *  открытие журнала видит несогласованные lineage и останавливает модуль (отказ Claims 2.0.3).
     *  Любые финансовые обязательства запрещают переопознание и оставляют fail-closed поведение. */
    public static void reconcileLineage(java.nio.file.Path folder, String source, PaidActionStore store, UUID external, Consumer<String> log) throws IOException {
        boolean storePristine=store.healthy()&&store.actions().isEmpty()&&store.refunds().isEmpty()&&store.resolutions().isEmpty();
        UUID recorded=ChargeJournal.recordedLineage(folder);
        if(recorded!=null&&!recorded.equals(store.lineage())) {
            if(!storePristine||external==null||!ChargeJournal.adoptLineage(folder,source,external))
                throw new IOException("Повреждён bank-charge.json; не удаляйте журнал");
            store.adoptLineage(external);
            if(log!=null) log.accept("Источник "+source+": принят lineage банка; финансовых обязательств не было, значения сохранены.");
            return;
        }
        if(storePristine&&external!=null&&!external.equals(store.lineage())&&ChargeJournal.adoptLineage(folder,source,external)) {
            store.adoptLineage(external);
            if(log!=null) log.accept("Источник "+source+": принят lineage банка; финансовых обязательств не было, значения сохранены.");
        }
    }
    public PaidActionStore store() { return store; }
    public boolean paused() { return !store.minor() || storagePaused(); }
    private boolean storagePaused() {
        if (startupDeferred || !store.healthy() || !journal.healthy() || journal.pending()!=null) return true;
        var core=legacyCurrency.current(); if(core==null) return true;
        long bankSequence=core.bankChargeSequence(source,store.lineage());
        return !legacyCurrency.matches(core)||sequenceMismatchRequiresPause(store.registered(), bankSequence, journal.nextSequence()-1, registrationRecoverable());
    }
    /** Only a complete, empty receipt snapshot permits automatic unit upgrade.
     * Existing untagged receipts are ambiguous: never guess their units. */
    private boolean upgradeLegacyIfSafe() throws IOException {
        if (store.minor()) return true;
        if (storagePaused()) return false;
        var core=legacyCurrency.current();
        if (core==null) return false;
        boolean available=core.incomeSourceAvailable(source,store.lineage());
        if(!legacyCurrency.matches(core)) return false;
        if (!available) {
            if (!registrationRecoverable() || !core.registerIncomeSource(source,store.lineage()) || !legacyCurrency.matches(core)) return false;
        }
        if (core.bankChargeSequence(source,store.lineage()) != journal.nextSequence()-1 || !legacyCurrency.matches(core)) return false;
        var receipts=core.incomeSourceReceipts(source,store.lineage());
        if(!legacyCurrency.matches(core)) return false;
        if (receipts==null || !receipts.isEmpty()) {
            if (!legacyWarning) {
                legacyWarning=true;
                plugin.getLogger().warning("Источник " + source + ": старые возвраты приостановлены; требуется сверка единиц банковых квитанций. Не удаляйте журналы.");
            }
            return false;
        }
        synchronized (store) {
            upgradingLegacy=true;
            try { store.enableMinor(); } finally { upgradingLegacy=false; }
        }
        legacyWarning=false;
        return true;
    }
    /** Незарегистрированный источник можно заново зарегистрировать только при пустом локальном журнале.
     * Положительная последовательность банка никогда не является потерянным ACK: локальная история утрачена. */
    public static boolean sequenceMismatchRequiresPause(boolean registered, long bankSequence, long localSequence, boolean registrationRecoverable) {
        return registered && bankSequence != localSequence && !(bankSequence == -1 && registrationRecoverable);
    }
    /** Ни оплата, ни refund/resolution ещё не существовали: потерян только ACK/lineage. */
    private boolean registrationRecoverable() { return registrationRecoverable(store,journal); }
    public static boolean registrationRecoverable(PaidActionStore store,ChargeJournal journal) {
        return store.healthy()&&journal.healthy()&&journal.pending()==null&&journal.nextSequence()==1
                &&store.actions().isEmpty()&&store.refunds().isEmpty()&&store.resolutions().isEmpty();
    }
    public boolean occupied(UUID player) { return paused() || store.occupied(player); }
    private void say(CommandSender p,String key,Object...args) { messages.get().send(p,"finance.service-"+key,args); }
    private boolean ready() throws IOException {
        var core=legacyCurrency.current(); if (core==null || paused() || !legacyCurrency.matches(core)) return false;
        boolean available=core.incomeSourceAvailable(source,store.lineage());
        if(!legacyCurrency.matches(core)) return false;
        if (available) { store.markRegistered(); return legacyCurrency.matches(core); }
        if (!registrationRecoverable()||!core.registerIncomeSource(source,store.lineage())||!legacyCurrency.matches(core)) return false;
        store.markRegistered(); return legacyCurrency.matches(core);
    }
    private boolean eligible(Player p) {
        var core=api.get(); return p!=null && p.isOnline() && !p.isDead() && !p.hasMetadata("NPC") && core!=null && core.isAuthenticated(p)
                && (p.getGameMode()==GameMode.SURVIVAL || p.getGameMode()==GameMode.ADVENTURE);
    }
    private boolean pay(Player payer,long price,Supplier<String> preview) throws IOException {
        if (!eligible(payer)) { say(payer,"mode"); return false; }
        if (!ready()) { say(payer,"wait"); return false; }
        var core=legacyCurrency.current(); if(core==null) { say(payer,"wait"); return false; }
        var before=ChargeInventory.copy(payer.getInventory().getStorageContents());
        var quote=core.diamondRate();
        var plan=store.minor()
                ?(bankOnly?ChargeInventory.planMinorBankOnly(before,price,core.spendableBankBalanceMinor(payer.getUniqueId()),quote.rateBps())
                    :ChargeInventory.planMinor(before,price,core.spendableBankBalanceMinor(payer.getUniqueId()),quote.rateBps()))
                :(bankOnly?ChargeInventory.planBankOnly(before,price,core.spendableBankBalance(payer.getUniqueId()))
                    :ChargeInventory.plan(before,price,core.spendableBankBalance(payer.getUniqueId())));
        if(!legacyCurrency.matches(core)) { say(payer,"wait"); return false; }
        if (plan==null) { say(payer,"insufficient","cost",store.minor()?DiamondMoney.format(price):price); return false; }
        String afterState=preview.get();
        if(!legacyCurrency.matches(core)) { say(payer,"wait"); return false; }
        var payment=store.minor()?journal.prepareMinor(payer.getUniqueId(),price,plan.debit(),plan.cash(),plan.change(),quote.rateBps(),ChargeInventory.encode(before),ChargeInventory.encode(plan.after()),store.snapshot(),afterState)
                :journal.prepare(payer.getUniqueId(),price,plan.debit(),plan.cash(),plan.change(),ChargeInventory.encode(before),ChargeInventory.encode(plan.after()),store.snapshot(),afterState);
        if(!legacyCurrency.matches(core)) { if(plan.cash()>0) lock(payer); say(payer,"wait"); return false; }
        core.commitBankCharge(payer,payment,before);
        var decision=ChargeInventory.recover(journal,core,payer,store,()->legacyCurrency.matches(core));
        if (decision==ChargeRecovery.Decision.ROLLBACK) { say(payer,"refused"); return false; }
        if (decision==ChargeRecovery.Decision.WAIT || decision==ChargeRecovery.Decision.CONFLICT) {
            if (plan.cash()>0) lock(payer); say(payer,"wait"); return false;
        }
        return true;
    }
    /** Вызвать только ПОСЛЕ warmup, безопасной точки и проверок прав/мира. false включает отменённый Bukkit teleport. */
    public boolean perform(Player payer,Player actor,int price,String kind,String payload,BooleanSupplier operation) {
        if (!eligible(payer) || !eligible(actor)) { if (payer!=null) say(payer,"mode"); return false; }
        if (occupied(payer.getUniqueId()) || occupied(actor.getUniqueId())) { say(payer,"wait"); return false; }
        if (price<1 || price>1_000_000) { say(payer,"refused"); return false; }
        try {
            var core=legacyCurrency.current(); if(core==null) { say(payer,"wait"); return false; }
            int charged=store.minor()?Math.toIntExact(core.diamondRate().scaleMinor(price*100L)):price;
            if(!legacyCurrency.matches(core)) { say(payer,"wait"); return false; }
            var a=new PaidActionStore.Action(UUID.randomUUID(),payer.getUniqueId(),actor.getUniqueId(),charged,kind,payload,PaidActionStore.Phase.READY);
            if (!pay(payer,charged,()->store.preview(a))) return false;
            if(!legacyCurrency.matches(core)) { say(payer,"wait"); return false; }
            boolean success=execute(store,a.id(),operation,()->legacyCurrency.matches(core));
            if (!success) { flushRefunds(); say(payer,"refunding","cost",store.minor()?DiamondMoney.format(charged):price); }
            return success;
        } catch (Exception error) { failure(payer,error); return false; }
    }
    /** Исполнитель production-пути; исключение native вызова оставляет durable EXECUTING. */
    public static boolean execute(PaidActionStore store, UUID id, BooleanSupplier operation) throws IOException {
        return execute(store,id,operation,()->true);
    }
    /** If context changes after EXECUTING, preserve the ambiguous durable reservation. */
    public static boolean execute(PaidActionStore store, UUID id, BooleanSupplier operation, BooleanSupplier context) throws IOException {
        if(!context.getAsBoolean()) throw new IllegalStateException("Неизвестная валюта услуги");
        if (!store.begin(id)) return false;
        if(!context.getAsBoolean()) throw new IllegalStateException("Контекст услуги изменился после EXECUTING");
        boolean success=operation.getAsBoolean();
        if(!context.getAsBoolean()) throw new IllegalStateException("Контекст услуги изменился после native вызова");
        if (!store.finish(id,success)) throw new IllegalStateException("Потерян резерв услуги");
        return success;
    }
    /** Позиция сохраняется до закрытия резерва. Исключение saveData остаётся неизвестным исходом, не false. */
    public static boolean teleport(Player actor, org.bukkit.Location target) {
        if (!actor.teleport(target)) return false;
        actor.saveData(); return true;
    }
    /** Доменная запись (платный sethome) публикуется атомарно внутри source, без второго JSON. */
    public boolean putValue(Player payer,int price,String key,String value) {
        try {
            if (occupied(payer.getUniqueId())) { say(payer,"wait"); return false; }
            if (price==0) { store.putValue(key,value); return true; }
            var core=legacyCurrency.current(); if(core==null) { say(payer,"wait"); return false; }
            long charged=store.minor()?core.diamondRate().scaleMinor(price*100L):price;
            if(!legacyCurrency.matches(core)) { say(payer,"wait"); return false; }
            return pay(payer,charged,()->store.previewValue(key,value));
        } catch (Exception error) { failure(payer,error); return false; }
    }
    /** API 31: ежедневная оплата/взыскание с offline UUID, без чтения playerdata и без предметной доплаты. */
    public boolean putGuildBankValue(UUID payer, int price, String key, String value, boolean collectingDebt) {
        try {
            if (!source.equals("guilds") || payer == null || price < 1 || price > 1_000_000 || occupied(payer) || !ready()) return false;
            var core=legacyCurrency.current(); if(core==null) return false;
            String empty = ChargeInventory.encode(new org.bukkit.inventory.ItemStack[36]);
            var quote=core.diamondRate();
            long charged=store.minor()?quote.scaleMinor(price*100L):price;
            String before=store.snapshot(),after=store.previewValue(key,value);
            if(!legacyCurrency.matches(core)) return false;
            var payment=store.minor()?journal.prepareMinor(payer,charged,charged,0,0,quote.rateBps(),empty,empty,before,after)
                    :journal.prepare(payer,price,price,0,0,empty,empty,before,after);
            if(!legacyCurrency.matches(core)) return false;
            core.commitGuildBankCharge(payment, collectingDebt);
            var decision = ChargeInventory.recover(journal, core, null, store,()->legacyCurrency.matches(core));
            return decision == ChargeRecovery.Decision.COMPLETE;
        } catch (Exception error) { failure(null, error); return false; }
    }

    /** API 19: снятие из коллективного источника — только в банк, без предметной выдачи.
     * После успешного source replace ошибка доставки не отменяет уже созданное обязательство. */
    public boolean creditValue(Player player, String key, String value, long amount) {
        try {
            if (!eligible(player)) { say(player,"mode"); return false; }
            if (occupied(player.getUniqueId()) || !ready()) { say(player,"wait"); return false; }
            store.creditValue(key,value,player.getUniqueId(),amount);
        } catch (Exception error) { failure(player,error); return false; }
        try { flushRefunds(); }
        catch (Exception error) { plugin.getLogger().log(java.util.logging.Level.SEVERE,"Выплата сохранена и ожидает доставки в банк",error); }
        return true;
    }
    public boolean recover(Player player) {
        try {
            var p=journal.pending();
            if(startupDeferred) {
                if(player!=null && p!=null && p.payment().payer().equals(player.getUniqueId()) && p.payment().cash()>0) lock(player);
                return false;
            }
            var core=legacyCurrency.current();
            var decision=ChargeInventory.recover(journal,core,player,store,()->legacyCurrency.matches(core));
            if (decision==ChargeRecovery.Decision.WAIT || decision==ChargeRecovery.Decision.CONFLICT) {
                if (player!=null && p!=null && p.payment().payer().equals(player.getUniqueId()) && p.payment().cash()>0) lock(player);
                return false;
            }
            if (!legacyCurrency.matches(core) || storagePaused() || !upgradeLegacyIfSafe() || !legacyCurrency.matches(core)) return false;
            // Upgrade before any refund; otherwise a whole-unit receipt may
            // later be interpreted as minor units and paid a second time.
            // READY proves the native call never began; it may be refunded.
            for (var a:store.actions()) if (a.phase()==PaidActionStore.Phase.READY) {
                if(!legacyCurrency.matches(core)) return false;
                store.refundReady(a.id());
            }
            if(!legacyCurrency.matches(core)) return false;
            flushRefunds(); return legacyCurrency.matches(core);
        } catch (Exception error) { failure(player,error); return false; }
    }
    /** Явный операторский отказ от потерянной истории, только для нового журнала генератора.
     * Это не доказательство исхода платежа и не выполняет услугу или возврат. */
    public boolean rebaseLostGeneratorHistory(UUID transaction, String operator) throws IOException {
        if(startupDeferred) return false;
        var core=legacyCurrency.current(); if(core==null) return false;
        return rebaseLostGeneratorHistory(source, store, journal, core, transaction, operator, plugin.getLogger(),
                () -> !startupDeferred && legacyCurrency.matches(core));
    }
    /** Compatibility entry point; unlike the instance method it has no prior Core binding across calls. */
    public static boolean rebaseLostGeneratorHistory(String source, PaidActionStore store, ChargeJournal journal,
            ChrdkRegisterApi core, UUID transaction, String operator, java.util.logging.Logger logger) throws IOException {
        var currency=new LegacyPaidActionCurrency(() -> core);
        return rebaseLostGeneratorHistory(source, store, journal, core, transaction, operator, logger,
                () -> currency.matches(core));
    }
    private static boolean rebaseLostGeneratorHistory(String source, PaidActionStore store, ChargeJournal journal,
            ChrdkRegisterApi core, UUID transaction, String operator, java.util.logging.Logger logger,
            BooleanSupplier currencyMatches) throws IOException {
        if (!"generator-upgrades".equals(source) || core == null || transaction == null || operator == null || operator.isBlank()
                || !currencyMatches.getAsBoolean()) return false;
        var pending = journal.pending();
        if (pending == null || !pending.payment().transaction().equals(transaction)) return false;
        var payment = pending.payment();
        if (!store.healthy() || !journal.healthy() || !store.registered() || !store.actions().isEmpty()
                || !store.refunds().isEmpty() || !store.resolutions().isEmpty() || !store.values().isEmpty()
                || !store.snapshot().equals(pending.beforeState()) || journal.nextSequence() != 1) return false;
        if (!core.personalBankAvailable() || !currencyMatches.getAsBoolean()) return false;
        if (!core.incomeSourceAvailable(source, store.lineage()) || !currencyMatches.getAsBoolean()) return false;
        if (core.bankChargeStatus(payment) != BankCharge.Status.CONFLICT || !currencyMatches.getAsBoolean()) return false;
        long sequence = core.bankChargeSequence(source, store.lineage());
        if (!currencyMatches.getAsBoolean() || sequence <= payment.sequence() || sequence == Long.MAX_VALUE) return false;
        logger.warning("Ручное согласование утерянной истории генератора: оператор=" + operator
                + ", transaction=" + transaction + ", bankSequence=" + sequence
                + "; исход платежа неизвестен, услуга и возврат не выполняются. Архив: bank-charge-lost-" + transaction + ".json");
        if (!currencyMatches.getAsBoolean()) return false;
        journal.archiveAndRebase(payment, sequence);
        logger.warning("Согласование журнала генератора завершено: transaction=" + transaction + ", bankSequence=" + sequence);
        return true;
    }
    public void tick() { if (store.healthy() && journal.healthy()) recover(null); }
    public void flushRefunds() throws IOException {
        if (!ready()) return;
        var core=legacyCurrency.current(); if(core==null) return;
        var rows=new ArrayList<>(store.refunds().entrySet()); if (rows.isEmpty()) return;
        for (int i=0;i<Math.min(16,rows.size());i++) {
            if(!legacyCurrency.matches(core)) return;
            var row=rows.get(Math.floorMod(refundCursor++,rows.size()));
            core.creditEntitlementMinor(source,store.lineage(),row.getKey().toString(),row.getKey(),row.getValue());
            if(!legacyCurrency.matches(core)) return;
        }
    }
    public boolean admin(CommandSender sender,String[] args) {
        try {
            if (args.length==1 && args[0].equalsIgnoreCase("recover")) {
                var p=journal.pending(); recover(p==null || p.payment().cash()==0 ? null:Bukkit.getPlayer(p.payment().payer()));
                say(sender,paused()?"wait":"checked"); return true;
            }
            if (args.length==1 && args[0].equalsIgnoreCase("finance")) {
                if (journal.pending()!=null) say(sender,"payment","id",journal.pending().payment().transaction(),"payer",journal.pending().payment().payer());
                for (var a:store.actions()) say(sender,"action","id",a.id(),"payer",a.payer(),"actor",a.actor(),"price",a.price(),"phase",a.phase(),"kind",a.kind(),"target",a.payload());
                say(sender,"status","count",store.actions().size(),"paused",paused()); return true;
            }
            if (args.length>0 && args[0].equalsIgnoreCase("resolve")) {
                if (args.length!=4 || !args[3].equalsIgnoreCase("confirm") || !(args[2].equalsIgnoreCase("success") || args[2].equalsIgnoreCase("refund"))) { say(sender,"resolve-usage"); return true; }
                boolean success=args[2].equalsIgnoreCase("success");
                if (store.resolve(UUID.fromString(args[1]),success,sender.getName())) {
                    plugin.getLogger().warning("Ручная сверка услуги: " + sender.getName()+" / "+args[1]+" / "+args[2]); flushRefunds(); say(sender,"checked");
                } else say(sender,"refused");
                return true;
            }
            return false;
        } catch (Exception error) { plugin.getLogger().log(java.util.logging.Level.SEVERE,"Ошибка проверки оплаченной услуги",error); say(sender,"wait"); return true; }
    }
    private void failure(Player p,Exception error) {
        plugin.getLogger().log(java.util.logging.Level.SEVERE,"Оплаченная услуга приостановлена; резерв/журнал не сброшены",error);
        var pending=journal.pending();
        if (p!=null && (!journal.healthy() || pending!=null && pending.payment().cash()>0 && pending.payment().payer().equals(p.getUniqueId()))) lock(p);
        if (p!=null) say(p,"wait");
    }
    private void lock(Player p) {
        net.kyori.adventure.text.Component reason=net.kyori.adventure.text.Component.text("Незавершённая предметная оплата: нужна сверка банка. Повторите вход после восстановления.");
        try { reason=messages.get().get("finance.service-lock"); } catch (RuntimeException ignored) { }
        p.kick(reason);
    }
}
