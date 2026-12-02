package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Disposable Core with mocked Bukkit; no real command or public website. */
class ExperimentalGameLinkCodeCommandTest {
    @TempDir Path root;
    @Test void onlyFullyAuthenticatedExactPlayerGetsOneUseCodeAndCooldown() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        try (var cp=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
            when(player.getUniqueId()).thenReturn(gameId); when(player.isOnline()).thenReturn(true);
            var access=mock(AccessManager.class); when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.NEEDS_LOGIN);
            var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings()); game.join(player);
            var bridge=new ExperimentalGameWebsiteBinding(store,access,game); var clock=new AtomicLong();
            try (var site=new ExperimentalSeparateWebsiteCredentials(store,p -> p!=null && store.experimentalAppealIdentityValid(
                        new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch())));
                 var command=new ExperimentalGameLinkCodeCommand(bridge,site,clock::get)) {
                var console=mock(CommandSender.class); command.execute(console,new String[0]);
                verify(console).sendMessage(contains("только игроку"));
                command.execute(player,new String[0]);
                verify(player).sendMessage(contains("полностью войдите"));
                synchronized(store) { assertTrue(store.verifyPassword("Alice","synthetic-game-password")); game.passwordVerified(player); }
                when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED); game.completed(player);
                command.execute(player,new String[]{"do-not-repeat-this"});
                verify(player).sendMessage(contains("без аргументов"));
                command.execute(player,new String[0]);
                var messages=ArgumentCaptor.forClass(String.class); verify(player,atLeastOnce()).sendMessage(messages.capture());
                String line=messages.getAllValues().stream().filter(s -> s.startsWith("Код привязки сайта: ")).findFirst().orElseThrow();
                String code=line.substring("Код привязки сайта: ".length()); assertEquals(32,code.length());
                assertTrue(site.bind(code,"Alice","separate-website-password"));
                assertFalse(site.bind(code,"Alice","another-website-password"));
                assertNotNull(site.authenticate("Alice","separate-website-password"));
                command.execute(player,new String[0]); verify(player).sendMessage(contains("Подождите"));
                clock.set(java.time.Duration.ofSeconds(60).toNanos());
                command.execute(player,new String[0]); verify(player,times(2)).sendMessage(startsWith("Код привязки сайта: "));
                var sentCodes=ArgumentCaptor.forClass(String.class);
                verify(player,atLeastOnce()).sendMessage(sentCodes.capture());
                String second=sentCodes.getAllValues().stream().filter(s -> s.startsWith("Код привязки сайта: "))
                        .reduce((a,b) -> b).orElseThrow().substring("Код привязки сайта: ".length());
                game.disconnect(player); clock.set(java.time.Duration.ofSeconds(120).toNanos());
                command.execute(player,new String[0]); verify(player,times(2)).sendMessage(contains("полностью войдите"));
                command.close(); command.close();
                assertFalse(site.bind(second,"Alice","replacement-website-password"));
                command.execute(player,new String[0]); verify(player,times(2)).sendMessage(startsWith("Код привязки сайта: "));
            }
        }
    }
    @Test void failedDeliveryRevokesCode() throws Exception {
        UUID gameId=UUID.randomUUID(); var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        assertTrue(store.registerPassword("Alice",gameId,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        try (var cp=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var player=mock(Player.class); when(player.getName()).thenReturn("Alice");
            when(player.getUniqueId()).thenReturn(gameId); when(player.isOnline()).thenReturn(true);
            var access=mock(AccessManager.class); when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
            var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings()); game.join(player);
            synchronized(store) { assertTrue(store.verifyPassword("Alice","synthetic-game-password")); game.passwordVerified(player); }
            game.completed(player);
            var bridge=new ExperimentalGameWebsiteBinding(store,access,game); var captured=new AtomicLong();
            var sent=new java.util.concurrent.atomic.AtomicReference<String>();
            doAnswer(invocation -> { sent.set(invocation.getArgument(0)); throw new IllegalStateException("delivery failed"); })
                    .when(player).sendMessage(startsWith("Код привязки сайта: "));
            try (var site=new ExperimentalSeparateWebsiteCredentials(store,p -> p!=null && store.experimentalAppealIdentityValid(
                        new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch())));
                 var command=new ExperimentalGameLinkCodeCommand(bridge,site,captured::get)) {
                command.execute(player,new String[0]);
                assertNotNull(sent.get()); String code=sent.get().substring("Код привязки сайта: ".length());
                assertFalse(site.bind(code,"Alice","separate-website-password"));
            }
        }
    }
    @Test void closeRevokesBothRecentAndOlderUnexpiredCodes() throws Exception {
        var store=new RegistrationStore(root.resolve("core"),Logger.getAnonymousLogger());
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();
        assertTrue(store.registerPassword("Alice",a,"synthetic-game-password","",1_800_000_000_000L));
        assertTrue(store.registerPassword("Bob",b,"synthetic-game-password","",1_800_000_000_000L)); store.flushBlocking();
        try (var cp=store.provisionWebSecurityState(root.resolve("checkpoint"));
             var replay=TotpReplayBootstrap.provision(store,root.resolve("replay"))) {
            var alice=mock(Player.class); when(alice.getName()).thenReturn("Alice"); when(alice.getUniqueId()).thenReturn(a); when(alice.isOnline()).thenReturn(true);
            var bob=mock(Player.class); when(bob.getName()).thenReturn("Bob"); when(bob.getUniqueId()).thenReturn(b); when(bob.isOnline()).thenReturn(true);
            var access=mock(AccessManager.class); when(access.getStage(alice)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED); when(access.getStage(bob)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
            var game=new ExperimentalGameBindings(store,new ExperimentalProfileBindings());
            for (var player:java.util.List.of(alice,bob)) {
                game.join(player);
                synchronized(store) { assertTrue(store.verifyPassword(player.getName(),"synthetic-game-password")); game.passwordVerified(player); }
                game.completed(player);
            }
            var clock=new AtomicLong(); var bridge=new ExperimentalGameWebsiteBinding(store,access,game);
            try (var site=new ExperimentalSeparateWebsiteCredentials(store,p -> p!=null && store.experimentalAppealIdentityValid(
                        new RegistrationStore.ExperimentalAppealIdentity(p.accountId(),p.playerName(),p.revision(),p.epoch())));
                 var command=new ExperimentalGameLinkCodeCommand(bridge,site,clock::get)) {
                command.execute(alice,new String[0]);
                clock.set(java.time.Duration.ofSeconds(61).toNanos()); command.execute(bob,new String[0]);
                var aliceMessages=ArgumentCaptor.forClass(String.class); verify(alice,atLeastOnce()).sendMessage(aliceMessages.capture());
                var bobMessages=ArgumentCaptor.forClass(String.class); verify(bob,atLeastOnce()).sendMessage(bobMessages.capture());
                String prefix="Код привязки сайта: ";
                String codeA=aliceMessages.getAllValues().stream().filter(m -> m.startsWith(prefix)).findFirst().orElseThrow().substring(prefix.length());
                String codeB=bobMessages.getAllValues().stream().filter(m -> m.startsWith(prefix)).findFirst().orElseThrow().substring(prefix.length());
                command.close();
                assertFalse(site.bind(codeA,"Alice","separate-website-password"));
                assertFalse(site.bind(codeB,"Bob","separate-website-password"));
            }
        }
    }

}
