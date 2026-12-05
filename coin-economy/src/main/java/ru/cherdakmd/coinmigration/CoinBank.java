package ru.cherdakmd.coinmigration;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Изолированная модель банка монет: чистая арифметика, обязательства и
 * квитанции. Не присоединена к реальному банку, файлам, плагину или сети.
 *
 * <p>Все суммы хранятся в целых сотых монет (minor units): 1234,00 монеты —
 * это {@code 123_400}. Никаких {@code double} и плавающей точки. Операции
 * проверяются полностью до применения; переполнение, повтор или неоднозначность
 * отклоняются, остатки никогда не обрезаются.</p>
 *
 * <p>Модель повторяет протокол реально существующего банка: операция сначала
 * создаёт <b>обязательство</b> ({@link Intent}), которое блокирует счёт и
 * фиксирует состояние «до», а применение создаёт <b>квитанцию</b>
 * ({@link Receipt}). Повторное применение того же обязательства не начисляет
 * деньги снова. Эпоха валюты фиксирует, что все операции ведутся в монетах
 * текущей эпохи; смена эпохи — это отдельный согласованный шаг.</p>
 */
public final class CoinBank {

    /** Эпоха валюты модели. Смена эпохи требует отдельного согласованного шага. */
    public static final String EPOCH = "coins-v1";
    /** Верхняя граница счёта в сотых: 1 000 000 000,00 монеты. Старый лимит в единицах не подходит. */
    public static final long MAX_BALANCE_MINOR = 100_000_000_000L;
    public static final long MINOR_PER_UNIT = 100L;

    public enum Kind { DEPOSIT, WITHDRAW, TRANSFER }

    public enum Status {
        OK, UNAVAILABLE, UNKNOWN_ACCOUNT, SELF_TRANSFER, INVALID_AMOUNT,
        NOT_ENOUGH, LIMIT_EXCEEDED, LOCKED
    }

    /** Счёт в сотых монет. */
    public record Account(UUID owner, String name, long balanceMinor,
                          long deposited, long withdrawn, long sent, long received) {
        public Account {
            Objects.requireNonNull(owner);
            if (balanceMinor < 0 || balanceMinor > MAX_BALANCE_MINOR
                    || deposited < 0 || withdrawn < 0 || sent < 0 || received < 0)
                throw new IllegalArgumentException("invalid account counters");
        }
    }

    /** Счёт с именем для вывода. */
    public record Entry(UUID owner, String name, long balanceMinor) {
    }

    /** Обязательство: подготовленная, но ещё не применённая операция. */
    public record Intent(UUID transaction, UUID owner, long sequence, Kind kind,
                         long amountMinor, long beforeMinor,
                         UUID toOwner, long toBeforeMinor, int taxPercent) {
        public Intent {
            Objects.requireNonNull(transaction);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(kind);
            if (sequence < 1 || amountMinor < 1 || amountMinor > MAX_BALANCE_MINOR)
                throw new IllegalArgumentException("invalid intent");
            if (beforeMinor < 0 || beforeMinor > MAX_BALANCE_MINOR)
                throw new IllegalArgumentException("invalid intent before balance");
            if (taxPercent < 0 || taxPercent > 50)
                throw new IllegalArgumentException("invalid tax percent");
            if (kind == Kind.TRANSFER) {
                Objects.requireNonNull(toOwner);
                if (toBeforeMinor < 0 || toBeforeMinor > MAX_BALANCE_MINOR)
                    throw new IllegalArgumentException("invalid intent target before balance");
            } else if (toOwner != null || toBeforeMinor != 0)
                throw new IllegalArgumentException("non-transfer intent with target");
        }
        public boolean transfer() { return kind == Kind.TRANSFER; }
    }

    /** Квитанция о применённой операции. */
    public record Receipt(long sequence, UUID transaction, Kind kind, long amountMinor) {
        public Receipt {
            if (sequence < 1 || amountMinor < 1) throw new IllegalArgumentException("invalid receipt");
            Objects.requireNonNull(transaction);
            Objects.requireNonNull(kind);
        }
    }

    public record TransferResult(Status status, long amountMinor, long taxMinor, long creditedMinor,
                                 long fromBalanceMinor, long toBalanceMinor) {
        public boolean ok() { return status == Status.OK; }
        static TransferResult failed(Status status, long amountMinor) {
            return new TransferResult(status, amountMinor, 0L, 0L, 0L, 0L);
        }
    }

    private final Map<UUID, Account> accounts = new LinkedHashMap<>();
    private final Map<UUID, Intent> pending = new LinkedHashMap<>();
    private final Map<UUID, Receipt> receipts = new LinkedHashMap<>();
    private boolean available = true;

    public synchronized boolean available() { return available; }

    /** Счёт игрока или {@code null}. */
    public synchronized Account account(UUID owner) {
        return owner == null ? null : accounts.get(owner);
    }

    public synchronized long balanceMinor(UUID owner) {
        Account account = account(owner);
        return account == null ? 0L : account.balanceMinor();
    }

    /** Сумма всех счётов — для сводки; переполнение при суммировании — отказ. */
    public synchronized long totalMinor() {
        long sum = 0L;
        for (Account account : accounts.values()) sum = Math.addExact(sum, account.balanceMinor());
        return sum;
    }

    public synchronized boolean locked(UUID owner) {
        return owner != null && pending.containsKey(owner);
    }

    /** Открыть счёт и зафиксировать ник. Не меняет деньги. */
    public synchronized Account open(UUID owner, String name) {
        if (!available || owner == null) return null;
        Account account = accounts.computeIfAbsent(owner, key -> new Account(key, "", 0L, 0L, 0L, 0L, 0L));
        String clean = sanitize(name);
        if (!clean.isEmpty() && !clean.equals(account.name()))
            account = new Account(owner, clean, account.balanceMinor(), account.deposited(),
                    account.withdrawn(), account.sent(), account.received());
        return account;
    }

    /* --------------------------- подготовка (обязательства) --------------------------- */

    /** Подготовить зачисление. Счёт блокируется до применения. */
    public synchronized Intent prepareDeposit(UUID owner, long amountMinor) {
        return prepare(owner, Kind.DEPOSIT, amountMinor, null, 0);
    }

    /** Подготовить списание; проверяет доступный остаток. */
    public synchronized Intent prepareWithdraw(UUID owner, long amountMinor) {
        return prepare(owner, Kind.WITHDRAW, amountMinor, null, 0);
    }

    /** Подготовить перевод с комиссией; проверяет остатки и лимиты обоих счётов. */
    public synchronized Intent prepareTransfer(UUID from, UUID to, long amountMinor, int taxPercent) {
        return prepare(from, Kind.TRANSFER, amountMinor, to, taxPercent);
    }

    private Intent prepare(UUID owner, Kind kind, long amountMinor, UUID to, int taxPercent) {
        if (!available) return null;
        if (owner == null || amountMinor <= 0 || amountMinor > MAX_BALANCE_MINOR) return null;
        if (pending.containsKey(owner)) return null; // уже есть неприменённое обязательство
        if (kind == Kind.TRANSFER) {
            if (to == null || to.equals(owner)) return null;
            if (taxPercent < 0 || taxPercent > 50) return null;
        }
        long before = balanceMinor(owner);
        if (kind == Kind.DEPOSIT) {
            if (before > MAX_BALANCE_MINOR - amountMinor) return null;
        } else if (kind == Kind.WITHDRAW) {
            if (before < amountMinor) return null;
        } else {
            long tax = taxOf(amountMinor, taxPercent);
            long credited = amountMinor - tax;
            if (credited <= 0) return null;
            if (before < amountMinor) return null;
            long targetBefore = balanceMinor(to);
            if (targetBefore > MAX_BALANCE_MINOR - credited) return null;
            Intent intent = new Intent(UUID.randomUUID(), owner, nextSequence(owner), kind,
                    amountMinor, before, to, targetBefore, taxPercent);
            pending.put(owner, intent);
            return intent;
        }
        Intent intent = new Intent(UUID.randomUUID(), owner, nextSequence(owner), kind,
                amountMinor, before, null, 0L, 0);
        pending.put(owner, intent);
        return intent;
    }

    private long nextSequence(UUID owner) {
        Receipt old = receipts.get(owner);
        return old == null ? 1L : old.sequence() + 1L;
    }

    /* --------------------------------- применение --------------------------------- */

    /**
     * Применить подготовленное обязательство. Повтор того же обязательства
     * не начисляет деньги снова. Отказ при переполнении, изменении состояния или
     * несовпадении состояния «до».
     */
    public synchronized Status commit(Intent intent) {
        if (!available || intent == null) return Status.UNAVAILABLE;
        Intent current = pending.get(intent.owner());
        if (current == null || !current.equals(intent)) return Status.LOCKED;
        // Зачисление может открывать счёт; списание и перевод требуют существующий счёт.
        Account account = account(intent.owner());
        if (account == null && intent.kind() != Kind.DEPOSIT) return Status.UNKNOWN_ACCOUNT;
        if (account == null) account = new Account(intent.owner(), "", 0L, 0L, 0L, 0L, 0L);
        // Состояние «до» должно совпадать: иначе операция была прервана или изменена.
        if (account.balanceMinor() != intent.beforeMinor()) return Status.LOCKED;

        if (intent.kind() == Kind.DEPOSIT) {
            long after = Math.addExact(intent.beforeMinor(), intent.amountMinor());
            if (after > MAX_BALANCE_MINOR) return Status.LIMIT_EXCEEDED;
            accounts.put(account.owner(), new Account(account.owner(), account.name(), after,
                    Math.addExact(account.deposited(), intent.amountMinor()),
                    account.withdrawn(), account.sent(), account.received()));
        } else if (intent.kind() == Kind.WITHDRAW) {
            long after = intent.beforeMinor() - intent.amountMinor();
            if (after < 0) return Status.NOT_ENOUGH;
            accounts.put(account.owner(), new Account(account.owner(), account.name(), after,
                    account.deposited(), Math.addExact(account.withdrawn(), intent.amountMinor()),
                    account.sent(), account.received()));
        } else {
            long tax = taxOf(intent.amountMinor(), intent.taxPercent());
            long credited = intent.amountMinor() - tax;
            if (credited <= 0) return Status.INVALID_AMOUNT;
            long after = intent.beforeMinor() - intent.amountMinor();
            Account target = account(intent.toOwner());
            if (target == null) return Status.UNKNOWN_ACCOUNT;
            if (target.balanceMinor() != intent.toBeforeMinor()) return Status.LOCKED;
            if (target.balanceMinor() > MAX_BALANCE_MINOR - credited) return Status.LIMIT_EXCEEDED;
            accounts.put(account.owner(), new Account(account.owner(), account.name(), after,
                    account.deposited(), Math.addExact(account.withdrawn(), intent.amountMinor()),
                    Math.addExact(account.sent(), intent.amountMinor()), account.received()));
            accounts.put(target.owner(), new Account(target.owner(), target.name(),
                    Math.addExact(target.balanceMinor(), credited),
                    Math.addExact(target.deposited(), credited), target.withdrawn(),
                    target.sent(), Math.addExact(target.received(), credited)));
        }
        pending.remove(intent.owner());
        receipts.put(intent.owner(),
                new Receipt(intent.sequence(), intent.transaction(), intent.kind(), intent.amountMinor()));
        return Status.OK;
    }

    private static long taxOf(long amountMinor, int percent) {
        if (percent == 0) return 0L;
        return Math.multiplyExact(amountMinor, percent) / 100L;
    }

    /* ------------------------------ прямой расчёт ------------------------------ */

    /** Только расчёт перевода: не создаёт счёта, не меняет деньги и не пишет файл. */
    public synchronized TransferResult previewTransfer(UUID from, UUID to, long amountMinor, int taxPercent) {
        if (!available || locked(from) || locked(to)) return TransferResult.failed(Status.UNAVAILABLE, amountMinor);
        if (from == null || to == null) return TransferResult.failed(Status.UNKNOWN_ACCOUNT, amountMinor);
        if (from.equals(to)) return TransferResult.failed(Status.SELF_TRANSFER, amountMinor);
        if (amountMinor <= 0 || amountMinor > MAX_BALANCE_MINOR) return TransferResult.failed(Status.INVALID_AMOUNT, amountMinor);
        if (taxPercent < 0 || taxPercent > 50) return TransferResult.failed(Status.INVALID_AMOUNT, amountMinor);
        long fromBalance = balanceMinor(from);
        if (fromBalance < amountMinor) return TransferResult.failed(Status.NOT_ENOUGH, amountMinor);
        long tax = taxOf(amountMinor, taxPercent);
        long credited = amountMinor - tax;
        if (credited <= 0) return TransferResult.failed(Status.INVALID_AMOUNT, amountMinor);
        long toBalance = balanceMinor(to);
        if (toBalance > MAX_BALANCE_MINOR - credited) return TransferResult.failed(Status.LIMIT_EXCEEDED, amountMinor);
        return new TransferResult(Status.OK, amountMinor, tax, credited,
                fromBalance - amountMinor, toBalance + credited);
    }

    /** Текущая квитанция по счёту или {@code null}. */
    public synchronized Receipt receipt(UUID owner) {
        return owner == null ? null : receipts.get(owner);
    }

    public synchronized int accountCount() {
        return accounts.size();
    }

    /** Топ-счётов по остатку: только ненулевые, порядок — убывание. */
    public synchronized List<Entry> top(int limit) {
        List<Account> rows = new ArrayList<>(accounts.values());
        rows.sort(Comparator.comparingLong(Account::balanceMinor).reversed());
        List<Entry> out = new ArrayList<>();
        for (Account account : rows) {
            if (account.balanceMinor() <= 0 || out.size() >= Math.clamp(limit, 1, 100)) break;
            out.add(new Entry(account.owner(),
                    account.name().isBlank() ? account.owner().toString() : account.name(),
                    account.balanceMinor()));
        }
        return List.copyOf(out);
    }

    private static String sanitize(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        return trimmed.length() > 16 ? trimmed.substring(0, 16) : trimmed;
    }
}
