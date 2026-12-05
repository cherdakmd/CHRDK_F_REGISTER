<?php
declare(strict_types=1);

/**
 * Pure policy prototype. NOT wired to a site, database, or game server.
 * Amounts are whole coins after the planned economy migration; no side effects.
 * Do not use against the current diamond-denominated production bank.
 */
final class ChrdkSiteRewardPolicy {
    public const REGISTRATION = 10000;
    public const INTERVAL_SECONDS = 86400;
    public const STREAK_LIMIT_SECONDS = 172800;
    private const AMOUNTS = [
        1000, 1100, 1200, 1300, 1400, 1500, 1600, 1700, 1800, 1900,
        2000, 2100, 2200, 2300, 2400, 2500, 2600, 2700, 2900, 3100,
        3400, 3900, 4700, 6300, 9000, 13900, 22300, 36600, 60600, 100000,
    ];
    // Proposals use IDs from the published RC.64 catalog, not vanilla lookalikes.
    // A caller MUST enforce durable milestone uniqueness per cycle before delivery.
    private const ARTIFACTS = [
        1 => 'dyhanie-gor',
        5 => 'nochnoj-svetlyak',
        7 => 'ruka-rudokopa',
        14 => 'kamen-stojkosti',
        30 => 'oskolok-vechnosti',
    ];

    public static function artifactForDay(int $day): ?string {
        if ($day < 1 || $day > count(self::AMOUNTS)) throw new InvalidArgumentException('Invalid reward day');
        return self::ARTIFACTS[$day] ?? null;
    }

    public static function amount(int $day): int {
        if ($day < 1 || $day > count(self::AMOUNTS)) throw new InvalidArgumentException('Invalid reward day');
        return self::AMOUNTS[$day - 1];
    }

    /**
     * A day can be claimed at exactly +24h; the streak survives exactly +48h
     * and resets beyond that. A completed 30-day cycle starts again at day 1.
     * null means no earlier daily claim; registration is a separate entitlement.
     * Invalid or future timestamps must fail closed, not reset reward history.
     *
     * @return array{available: bool, day: int, amount: int, wait_seconds: int, reset: bool}
     */
    public static function evaluate(?int $lastTime, int $lastDay, int $now): array {
        if ($now < 0 || ($lastTime === null && $lastDay !== 0)
            || ($lastTime !== null && ($lastTime < 0 || $lastTime > $now || $lastDay < 1 || $lastDay > 30))) {
            throw new InvalidArgumentException('Invalid or inconsistent reward state');
        }
        if ($lastTime === null) return self::result(true, 1, 0, false);
        $elapsed = $now - $lastTime;
        $nextDay = $lastDay === 30 ? 1 : $lastDay + 1;
        if ($elapsed < self::INTERVAL_SECONDS) return self::result(false, $nextDay, self::INTERVAL_SECONDS - $elapsed, false);
        if ($elapsed > self::STREAK_LIMIT_SECONDS) return self::result(true, 1, 0, true);
        return self::result(true, $nextDay, 0, false);
    }

    private static function result(bool $available, int $day, int $wait, bool $reset): array {
        return ['available' => $available, 'day' => $day, 'amount' => self::amount($day), 'wait_seconds' => $wait, 'reset' => $reset];
    }
}
