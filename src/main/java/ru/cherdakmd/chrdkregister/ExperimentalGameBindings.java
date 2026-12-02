package ru.cherdakmd.chrdkregister;

import java.util.IdentityHashMap;
import java.util.Map;
import org.bukkit.entity.Player;

/**
 * Test-only observer of the real game authentication flow. Not installed during
 * normal startup, not an addon API, not persistent and not web authorization.
 * Only a fresh password/registration on this exact Player connection qualifies.
 * IP-session restoration never qualifies, even if it happens to request TOTP.
 */
final class ExperimentalGameBindings {
    private final RegistrationStore store;
    private final ExperimentalProfileBindings bindings;
    private final Map<Player, Pending> pending = new IdentityHashMap<>();
    private final Map<Player, ExperimentalProfileBindings.Identity> completed = new IdentityHashMap<>();
    private static final int MAX_PENDING = 4096;
    private static final class Pending {
        final ExperimentalProfileBindings.Ticket ticket;
        RegistrationStore.ExperimentalGameCredential credential;
        Pending(ExperimentalProfileBindings.Ticket ticket) { this.ticket=ticket; }
    }
    ExperimentalGameBindings(RegistrationStore store, ExperimentalProfileBindings bindings) {
        this.store=java.util.Objects.requireNonNull(store); this.bindings=java.util.Objects.requireNonNull(bindings);
    }
    synchronized void join(Player player) {
        if (player == null) return;
        disconnect(player);
        if (pending.size() >= MAX_PENDING) return;
        bindings.begin(player.getName(), player.getUniqueId()).ifPresent(ticket -> pending.put(player,new Pending(ticket)));
    }
    /** Core monitor is held from the real password check through this callback. */
    synchronized void passwordVerified(Player player) {
        if (!Thread.holdsLock(store)) throw new IllegalStateException("Core monitor required");
        Pending attempt=pending.get(player);
        if (attempt != null) attempt.credential=store.experimentalGameCredential(player.getName(),player.getUniqueId());
    }
    /**
     * Bridge exactly the mandatory TOTP enrollment performed by AccessManager.
     * Validate the password evidence before enabling the factor and refresh it only
     * for this successful security revision change, under the same Core monitor.
     * This never manufactures evidence for IP-session restoration or a stale attempt.
     * The game operation still runs even if the experimental observation is refused.
     */
    boolean enableRequiredTotp(Player player, String secret, long step, long now) {
        synchronized (store) {
            synchronized (this) {
                Pending attempt=pending.get(player);
                boolean eligible=attempt != null && store.experimentalGameCredentialValid(
                        attempt.credential,player.getName(),player.getUniqueId());
                boolean enabled=store.enableTotp(player.getName(),secret,step,now);
                if (enabled && eligible)
                    attempt.credential=store.experimentalGameCredential(player.getName(),player.getUniqueId());
                return enabled;
            }
        }
    }
    /** Only called after the game's completed-auth path, never on IP session restore. */
    void completed(Player player) {
        synchronized (store) {
            synchronized (this) {
                Pending attempt=pending.remove(player);
                if (attempt == null) return;
                if (!player.isOnline() || !store.experimentalGameCredentialValid(attempt.credential,player.getName(),player.getUniqueId())) {
                    bindings.abandon(attempt.ticket); return;
                }
                if (bindings.confirm(attempt.ticket,attempt.credential) && completed.size()<MAX_PENDING) {
                    var identity=bindings.resolve(player.getName()).orElse(null);
                    if (identity!=null) completed.put(player,identity);
                }
            }
        }
    }
    /** Exact Player connection and Core monitor required; never usable as web session evidence. */
    synchronized ExperimentalProfileBindings.Identity completedFor(Player player) {
        if (!Thread.holdsLock(store)) throw new IllegalStateException("Core monitor required");
        if (player==null || !player.isOnline()) return null;
        var identity=completed.get(player);
        return identity!=null && identity.name().equals(player.getName()) && identity.id().equals(player.getUniqueId())
                && bindings.resolve(identity.name()).orElse(null)==identity
                && store.experimentalGameCredentialValid(identity.credential(),identity.name(),identity.id()) ? identity : null;
    }
    synchronized void disconnect(Player player) {
        completed.remove(player);
        Pending attempt=pending.remove(player);
        if (attempt != null) bindings.abandon(attempt.ticket);
    }
    synchronized void close() {
        for (Pending attempt : pending.values()) bindings.abandon(attempt.ticket);
        pending.clear();
        completed.clear();
    }
}
