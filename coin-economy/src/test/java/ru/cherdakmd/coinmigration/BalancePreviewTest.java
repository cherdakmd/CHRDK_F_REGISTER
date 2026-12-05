package ru.cherdakmd.coinmigration;

import java.util.List;
import java.util.UUID;
import static ru.cherdakmd.coinmigration.BalancePreview.*;

public final class BalancePreviewTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void invalid(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException | ArithmeticException expected) { return; }
        throw new AssertionError("expected refusal");
    }
    public static void main(String[] args) {
        UUID a=UUID.randomUUID(), b=UUID.randomUUID();
        long targetLimit=100_000_000_000L; // Existing numerical ceiling: 1 billion displayed units.
        check(convert(new OldAccount(a,0,1),targetLimit)==100,"0.01 diamond is exactly one coin");
        check(convert(new OldAccount(a,12,34),targetLimit)==123_400,"12.34 diamonds become 1234 coins");
        check(convert(new OldAccount(a,10_000_000,0),targetLimit)==targetLimit,"ceiling boundary");
        invalid(() -> convert(new OldAccount(a,10_000_000,1),targetLimit));
        invalid(() -> new OldAccount(a,1,-1));
        invalid(() -> new OldAccount(a,0,100));
        invalid(() -> new OldAccount(a,-1,0));
        invalid(() -> new OldAccount(a,OLD_MAX_DIAMONDS + 1,0));
        check(convert(new OldAccount(a,OLD_MAX_DIAMONDS,99),Long.MAX_VALUE)==10_000_000_009_900L,"legacy accepted balance fractional edge");
        invalid(() -> convert(new OldAccount(a,0,0),-1));
        var report=preview(List.of(new OldAccount(a,12,34),new OldAccount(b,0,1)),targetLimit);
        check(report.totalCoinsInHundredths()==123_500 && report.coinsInHundredths().get(a)==123_400,"aggregate");
        invalid(() -> preview(List.of(new OldAccount(a,1,0),new OldAccount(a,2,0)),targetLimit));
        invalid(() -> preview(List.of(new OldAccount(a,1,0),new OldAccount(b,10_000_001,0)),targetLimit));
        try { report.coinsInHundredths().put(a,0L); throw new AssertionError("mutable report"); }
        catch (UnsupportedOperationException expected) { }
        System.out.println("Coin migration preview: exact 100:1 conversion, bounds and duplicate-owner refusal OK");
    }
}
