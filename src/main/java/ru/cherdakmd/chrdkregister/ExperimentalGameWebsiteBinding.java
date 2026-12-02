package ru.cherdakmd.chrdkregister;

import java.util.Objects;
import org.bukkit.entity.Player;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/**
 * Test-only bridge from a freshly authenticated, exact game connection to the
 * Core-owned website identity. Not registered as a command, endpoint or addon.
 * Must be called on the game thread. This class does not issue or display codes,
 * or make the experimental identity/persistence safe for production.
 */
final class ExperimentalGameWebsiteBinding {
    private final RegistrationStore store;
    private final AccessManager access;
    private final ExperimentalGameBindings game;
    ExperimentalGameWebsiteBinding(RegistrationStore store,AccessManager access,ExperimentalGameBindings game) {
        this.store=Objects.requireNonNull(store); this.access=Objects.requireNonNull(access); this.game=Objects.requireNonNull(game);
    }
    CoreWebGateway.Principal principalFor(Player player) {
        if (player==null || !player.isOnline()) return null;
        synchronized (store) {
            if (access.getStage(player)!=AccessManager.PlayerStage.AUTHENTICATED) return null;
            var identity=store.experimentalAppealIdentityFromGame(game.completedFor(player));
            return identity==null ? null : new CoreWebGateway.Principal(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.epoch());
        }
    }
}
