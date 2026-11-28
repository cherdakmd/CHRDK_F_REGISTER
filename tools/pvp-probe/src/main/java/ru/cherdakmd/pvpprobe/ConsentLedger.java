package ru.cherdakmd.pvpprobe;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Main-thread, single-use, world-bound consent. Times are monotonic nanoseconds. */
final class ConsentLedger {
    private static final long TTL = 120_000_000_000L;
    private record Consent(UUID world, long at) { }
    private final Map<UUID, Consent> entries = new HashMap<>();

    void grant(UUID player, UUID world, long now) { entries.put(player, new Consent(world, now)); }
    void revoke(UUID player) { entries.remove(player); }
    void clear() { entries.clear(); }

    boolean consume(UUID attacker, UUID target, UUID world, long now) {
        if (attacker == null || target == null || attacker.equals(target) || world == null) return false;
        Consent first = entries.get(attacker), second = entries.get(target);
        if (!valid(first, world, now) || !valid(second, world, now)) return false;
        entries.remove(attacker);
        entries.remove(target);
        return true;
    }

    private static boolean valid(Consent consent, UUID world, long now) {
        if (consent == null || !world.equals(consent.world())) return false;
        long age = now - consent.at();
        return age >= 0 && age < TTL;
    }
}
