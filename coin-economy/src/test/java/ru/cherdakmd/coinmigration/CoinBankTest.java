package ru.cherdakmd.coinmigration;

import java.util.UUID;

import static ru.cherdakmd.coinmigration.CoinBank.Kind;
import static ru.cherdakmd.coinmigration.CoinBank.Status;

/**
 * Изолированные тесты банка монет: арифметика в сотых, обязательства,
 * квитанции, лимиты и защита от повторов. Не читает и не пишет реальные данные.
 */
public final class CoinBankTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void invalid(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException | ArithmeticException expected) { return; }
        throw new AssertionError("expected refusal");
    }

    public static void main(String[] args) {
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID(), carol = UUID.randomUUID();
        CoinBank bank = new CoinBank();
        check(bank.available(), "bank available");
        check(bank.balanceMinor(alice) == 0, "missing account is zero");
        check(bank.account(alice) == null, "missing account is null");

        // Депозиты и списания в сотых.
        check(bank.commit(bank.prepareDeposit(alice, 12_3400)) == Status.OK, "deposit commits");
        check(bank.balanceMinor(alice) == 12_3400, "deposit exact hundredths");
        check(bank.commit(bank.prepareDeposit(alice, 1)) == Status.OK, "tiny deposit");
        check(bank.balanceMinor(alice) == 12_3401, "tiny deposit exact");
        check(bank.commit(bank.prepareWithdraw(alice, 3400)) == Status.OK, "withdraw commits");
        check(bank.balanceMinor(alice) == 120_001, "withdraw exact");

        // Счётчик депозитов/списаний накапливаются.
        check(bank.account(alice).deposited() == 12_3401, "deposited counter");
        check(bank.account(alice).withdrawn() == 3400, "withdrawn counter");

        // Обязательство блокирует счёт и не меняет деньги до применения.
        bank.commit(bank.prepareDeposit(bob, 1000));
        var intent = bank.prepareWithdraw(bob, 400);
        check(intent != null, "withdraw intent prepared");
        check(bank.locked(bob), "account locked while obligation pending");
        check(bank.balanceMinor(bob) == 1000, "pending obligation does not change balance");
        check(bank.prepareDeposit(bob, 1) == null, "second obligation refused at prepare");
        check(bank.commit(intent) == Status.OK, "withdraw commits");
        check(bank.balanceMinor(bob) == 600, "withdraw applied");
        check(!bank.locked(bob), "account unlocked after commit");

        // Повтор того же обязательства не начисляет снова.
        check(bank.commit(intent) == Status.LOCKED, "replayed obligation refused");
        check(bank.balanceMinor(bob) == 600, "replay does not double credit");

        // Перевод с комиссией: комиссия сжигается, не зачисляется никому.
        check(bank.commit(bank.prepareDeposit(bob, 2_000_000)) == Status.OK, "bob funds before transfer");
        check(bank.balanceMinor(bob) == 2_000_600, "bob balance before transfer");
        check(bank.commit(bank.prepareTransfer(bob, alice, 100_000, 10)) == Status.OK, "transfer commits");
        check(bank.balanceMinor(bob) == 2_000_600 - 100_000, "transfer debits full amount");
        check(bank.balanceMinor(alice) == 120_001 + 90_000, "transfer credits net amount");
        check(bank.account(bob).sent() == 10_0000, "sent counter");
        check(bank.account(alice).received() == 90_000, "received counter");

        // Предусмотрение перевода без изменений.
        long aliceBefore = bank.balanceMinor(alice);
        var preview = bank.previewTransfer(alice, carol, 50_000, 20);
        check(preview.ok() && preview.taxMinor() == 10_000 && preview.creditedMinor() == 40_000, "preview tax and net");
        check(preview.fromBalanceMinor() == aliceBefore - 50_000, "preview shows resulting balance");
        check(bank.balanceMinor(alice) == aliceBefore, "preview does not change balance");

        // Недостаток средств, само-перевод, нулевая сумма и невалидная комиссия.
        check(bank.previewTransfer(bob, alice, 2_000_000, 0).status() == Status.NOT_ENOUGH, "not enough funds");
        check(bank.previewTransfer(alice, alice, 100, 0).status() == Status.SELF_TRANSFER, "self transfer refused");
        check(bank.previewTransfer(alice, carol, 0, 0).status() == Status.INVALID_AMOUNT, "zero amount refused");
        check(bank.previewTransfer(alice, carol, 100, 51).status() == Status.INVALID_AMOUNT, "tax above limit refused");

        // Лимит: превышение отклоняется, остаток не обрезается.
        long huge = CoinBank.MAX_BALANCE_MINOR + 1;
        check(bank.prepareDeposit(carol, huge) == null, "deposit above limit refused at prepare");
        check(bank.balanceMinor(carol) == 0, "refused deposit does not change balance");
        bank.open(carol, "Carol");
        check(bank.commit(bank.prepareDeposit(carol, CoinBank.MAX_BALANCE_MINOR)) == Status.OK, "limit boundary deposit");
        check(bank.balanceMinor(carol) == CoinBank.MAX_BALANCE_MINOR, "limit boundary balance");
        check(bank.prepareDeposit(carol, 1) == null, "one hundredth over limit refused");
        check(bank.balanceMinor(carol) == CoinBank.MAX_BALANCE_MINOR, "limit never truncated");

        // Списание с лимитом: после списания разрешается депозит на место.
        check(bank.commit(bank.prepareWithdraw(carol, 100)) == Status.OK, "withdraw from limit account");
        check(bank.commit(bank.prepareDeposit(carol, 100)) == Status.OK, "refill after withdraw");
        check(bank.balanceMinor(carol) == CoinBank.MAX_BALANCE_MINOR, "refilled to limit");

        // Объёмный перевод на полный лимит получателя отклоняется.
        check(bank.previewTransfer(alice, carol, 1, 0).status() == Status.LIMIT_EXCEEDED, "transfer over target limit refused");

        // Квитанции фиксируют последовательность; повторная операция идёт вперёд.
        check(bank.receipt(alice).sequence() == 3, "alice has three receipts");
        check(bank.receipt(bob).sequence() == 4, "bob has four receipts");
        check(bank.receipt(carol).sequence() == 3, "carol has three receipts");

        // Топы и общая сумма.
        check(bank.top(1).get(0).owner() == carol, "top account is limit holder");
        check(bank.top(1).get(0).balanceMinor() == CoinBank.MAX_BALANCE_MINOR, "top balance");
        check(bank.totalMinor() > CoinBank.MAX_BALANCE_MINOR, "total sums accounts");

        // Невалидные данные в записях отклоняются.
        invalid(() -> new CoinBank.Intent(UUID.randomUUID(), alice, 0, Kind.DEPOSIT, 100, 0, null, 0, 0));
        invalid(() -> new CoinBank.Intent(UUID.randomUUID(), alice, 1, Kind.DEPOSIT, 0, 0, null, 0, 0));
        invalid(() -> new CoinBank.Intent(UUID.randomUUID(), alice, 1, Kind.DEPOSIT, 100, -1, null, 0, 0));
        invalid(() -> new CoinBank.Intent(UUID.randomUUID(), alice, 1, Kind.DEPOSIT, 100, 0, null, 0, 60));
        invalid(() -> new CoinBank.Account(alice, "x", -1, 0, 0, 0, 0));
        invalid(() -> new CoinBank.Account(alice, "x", CoinBank.MAX_BALANCE_MINOR + 1, 0, 0, 0, 0));
        invalid(() -> new CoinBank.Receipt(0, UUID.randomUUID(), Kind.DEPOSIT, 100));

        // Недоступность: отказ без применения.
        CoinBank down = new CoinBank();
        check(down.commit(new CoinBank.Intent(UUID.randomUUID(), alice, 1, Kind.DEPOSIT, 100, 0, null, 0, 0))
                == Status.LOCKED, "commit on unknown intent is refused");

        System.out.println("Coin bank: exact hundredths, obligations, receipts, limits and replay protection OK");
    }
}
