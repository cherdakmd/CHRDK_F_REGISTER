package ru.cherdakmd.coinmigration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Read-only arithmetic model, NOT a migration and NOT a bank or production data reader. */
public final class BalancePreview {
    public static final long OLD_MAX_DIAMONDS = 1_000_000_000L;
    public static final long MINOR_PER_UNIT = 100L;
    public static final long COINS_PER_DIAMOND = 100L;

    public record OldAccount(UUID owner, long wholeDiamonds, int hundredths) {
        public OldAccount {
            Objects.requireNonNull(owner);
            if (wholeDiamonds < 0 || wholeDiamonds > OLD_MAX_DIAMONDS || hundredths < 0 || hundredths > 99
                    || (wholeDiamonds == OLD_MAX_DIAMONDS && hundredths != 0))
                throw new IllegalArgumentException("invalid legacy balance");
        }
    }
    public record Report(Map<UUID, Long> coinsInHundredths, long totalCoinsInHundredths) {
        public Report { coinsInHundredths = Map.copyOf(coinsInHundredths); }
    }
    /** Exact conversion: 0.01 old diamond = 1.00 coin, no rounding. */
    public static long convert(OldAccount account, long targetLimitMinor) {
        Objects.requireNonNull(account);
        if (targetLimitMinor < 0) throw new IllegalArgumentException("negative target limit");
        long oldMinor = Math.addExact(Math.multiplyExact(account.wholeDiamonds(), MINOR_PER_UNIT), account.hundredths());
        long coinsMinor = Math.multiplyExact(oldMinor, COINS_PER_DIAMOND);
        if (coinsMinor > targetLimitMinor) throw new IllegalArgumentException("new balance exceeds target limit");
        return coinsMinor;
    }
    /** Fails completely on duplicate owner, overflow or one invalid/out-of-limit account. No data is written. */
    public static Report preview(List<OldAccount> accounts, long targetLimitMinor) {
        Objects.requireNonNull(accounts);
        if (targetLimitMinor < 0) throw new IllegalArgumentException("negative target limit");
        Map<UUID, Long> values = new LinkedHashMap<>();
        long sum = 0;
        for (OldAccount account : accounts) {
            long value = convert(account, targetLimitMinor);
            if (values.putIfAbsent(account.owner(), value) != null) throw new IllegalArgumentException("duplicate owner");
            sum = Math.addExact(sum, value);
        }
        return new Report(values, sum);
    }
    private BalancePreview() { }
}
