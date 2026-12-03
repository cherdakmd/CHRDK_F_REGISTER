package ru.cherdakmd.chrdkregister;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.bukkit.entity.Player;

/** Connection-local, short-lived evidence used only for Nameless player commands. */
final class NamelessFreshLogin {
    private static final long LIFETIME = TimeUnit.MINUTES.toNanos(5);
    private static final int LIMIT = 4096;
    private final RegistrationStore store;
    private final LongSupplier clock;
    // All access is protected by the store monitor, including the actual password check.
    private final Map<Player, Entry> entries = new IdentityHashMap<>();

    private static final class Entry {
        final String name;
        final UUID id;
        final long issued;
        RegistrationStore.ExperimentalGameCredential credential;
        boolean complete;
        Entry(Player player, RegistrationStore.ExperimentalGameCredential credential, long issued) {
            this.name = player.getName(); this.id = player.getUniqueId();
            this.issued = issued; this.credential = credential;
        }
    }

    NamelessFreshLogin(RegistrationStore store) { this(store, System::nanoTime); }
    NamelessFreshLogin(RegistrationStore store, LongSupplier clock) {
        this.store = java.util.Objects.requireNonNull(store);
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    // Caller holds the store lock across successful password check/registration and this call.
    void passwordVerified(Player player) {
        requireStoreLock();
        entries.remove(player);
        if (!player.isOnline() || entries.size() >= LIMIT) return;
        var credential = store.experimentalGameCredential(player.getName(), player.getUniqueId());
        if (credential != null) entries.put(player, new Entry(player, credential, clock.getAsLong()));
    }

    // Must be called after every required factor and admission check succeeds.
    void completed(Player player) {
        synchronized (store) {
            Entry entry = entries.get(player);
            if (valid(player, entry)) entry.complete = true;
            else entries.remove(player);
        }
    }

    boolean allowed(Player player, boolean admitted) {
        synchronized (store) {
            Entry entry = entries.get(player);
            if (!valid(player, entry)) {
                entries.remove(player);
                return false;
            }
            return admitted && entry.complete;
        }
    }

    // Enrollment changes the security revision. Preserve only a currently valid pending
    // password proof, under the same store lock as the successful factor change.
    boolean pendingBeforeEnrollment(Player player) {
        requireStoreLock();
        Entry entry = entries.get(player);
        return valid(player, entry) && !entry.complete;
    }
    void enrollmentSucceeded(Player player, boolean eligible) {
        requireStoreLock();
        Entry entry = entries.get(player);
        if (!eligible || entry == null) { entries.remove(player); return; }
        entry.credential = store.experimentalGameCredential(player.getName(), player.getUniqueId());
        if (!valid(player, entry)) entries.remove(player);
    }

    void clear(Player player) { synchronized (store) { entries.remove(player); } }
    void clearUuid(UUID id, Player pendingToPreserve) {
        synchronized (store) {
            entries.entrySet().removeIf(e -> e.getValue().id.equals(id)
                    && !(e.getKey() == pendingToPreserve && !e.getValue().complete));
        }
    }
    void clearAll() { synchronized (store) { entries.clear(); } }

    private boolean valid(Player player, Entry entry) {
        if (player == null || entry == null || !player.isOnline()
                || !entry.name.equals(player.getName()) || !entry.id.equals(player.getUniqueId())) return false;
        long elapsed = clock.getAsLong() - entry.issued;
        return elapsed >= 0 && elapsed < LIFETIME
                && store.experimentalGameCredentialValid(entry.credential, entry.name, entry.id);
    }
    private void requireStoreLock() {
        if (!Thread.holdsLock(store)) throw new IllegalStateException("Core store lock required");
    }
}
