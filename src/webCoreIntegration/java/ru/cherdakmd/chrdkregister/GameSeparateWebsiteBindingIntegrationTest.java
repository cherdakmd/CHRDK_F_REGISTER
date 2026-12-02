package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Disposable real Core + mock game connection + test-only site journal. No HTTP or plugin lifecycle. */
class GameSeparateWebsiteBindingIntegrationTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private static CoreWebGateway.Principal principal(RegistrationStore.ExperimentalAppealIdentity identity) {
        return identity==null ? null : new CoreWebGateway.Principal(identity.accountId(),identity.playerName(),identity.securityRevision(),identity.epoch());
    }
    private static boolean valid(RegistrationStore store,CoreWebGateway.Principal principal) {
        return principal!=null && store.experimentalAppealIdentityValid(new RegistrationStore.ExperimentalAppealIdentity(
                principal.accountId(),principal.playerName(),principal.revision(),principal.epoch()));
    }
    @Test void bindFromGameThenLoginAfterCoreRestartWithoutGamePasswordOrGameLogin() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",NOW)); store.flushBlocking();
        UUID siteId; String pending;
        try (var checkpoint=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.createNew(root.resolve("website"));
             var site=new ExperimentalSeparateWebsiteCredentials(store,p -> valid(store,p),journal,
                     id -> principal(store.experimentalAppealIdentityForBoundId(id)))) {
            var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
            when(player.getUniqueId()).thenReturn(gameId); when(player.isOnline()).thenReturn(true);
            var access=mock(AccessManager.class); when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.NEEDS_LOGIN);
            var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings());
            var bridge=new ExperimentalGameWebsiteBinding(store,access,game); game.join(player);
            assertNull(bridge.principalFor(player));
            synchronized (store) { assertTrue(store.verifyPassword("Alice","synthetic-game-password")); game.passwordVerified(player); }
            when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED); game.completed(player);
            var gamePrincipal=bridge.principalFor(player); assertNotNull(gamePrincipal);
            siteId=gamePrincipal.accountId(); assertNotEquals(gameId,siteId);
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(gamePrincipal),"separate-website-password"));
            assertNull(site.authenticate("Alice","synthetic-game-password"));
            assertNotNull(site.authenticate("Alice","separate-website-password"));
            pending=site.issueForAuthenticatedGamePlayer(gamePrincipal);
        }
        var reopened=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        try (var checkpoint=reopened.openWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.openRequired(reopened,root.resolve("replay"));
             var journal=ExperimentalWebsiteCredentialJournal.openExisting(root.resolve("website"));
             var site=new ExperimentalSeparateWebsiteCredentials(reopened,p -> valid(reopened,p),journal,
                     id -> principal(reopened.experimentalAppealIdentityForBoundId(id)))) {
            assertFalse(site.bind(pending,"replacement-website-password"));
            var evidence=site.authenticate("Alice","separate-website-password"); assertNotNull(evidence);
            assertEquals(siteId,evidence.principal().accountId());
            assertTrue(reopened.resetPassword("Alice"));
            assertFalse(site.valid(evidence)); assertNull(site.authenticate("Alice","separate-website-password"));
        }
    }
}
