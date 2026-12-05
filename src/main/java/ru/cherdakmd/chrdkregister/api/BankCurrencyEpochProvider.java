package ru.cherdakmd.chrdkregister.api;

/**
 * Optional read-only capability, separate from the stable ChrdkRegisterApi.
 * Addons must treat a missing capability, null, or an unrecognized value as
 * unavailable, not as permission to issue money. Called on the Bukkit main thread.
 *
 * This is the running bank implementation's denomination, not proof of the origin,
 * integrity, freshness or coordinated recovery of its data. In particular, old
 * binaries do not enforce the marker and an untagged restored file can be wrong.
 * This capability alone does not authorize registration, credit, or migration.
 */
public interface BankCurrencyEpochProvider {
    /** The current Core only handles legacy untagged diamond-denominated data. */
    String LEGACY_DIAMONDS = "diamonds-v0";
    /** Proposed identifier for a future coin bank; this version never reports it. */
    String COINS_V1 = "coins-v1";

    /** Current denomination, or null if unavailable, disabled or not on the main thread. */
    String bankCurrencyEpoch();
}
