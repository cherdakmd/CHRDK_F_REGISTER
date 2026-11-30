package ru.cherdakmd.chrdkregister;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class AccountUnfreezeCommandTest {
    @Test void unfreezeRequiresAdminAuthenticatedAndExplicitConfirmation() {
        var plugin=mock(RegisterPlugin.class);
        var messages=mock(Messages.class);
        when(plugin.messages()).thenReturn(messages);
        var access=mock(AccessManager.class);
        var store=mock(RegistrationStore.class);
        when(access.store()).thenReturn(store);
        var handler=new RegisterCommandHandler(plugin,access);
        var command=mock(Command.class);
        when(command.getName()).thenReturn("pass");
        var player=mock(Player.class);
        when(player.getName()).thenReturn("Admin");
        when(player.hasPermission("chrdkregister.admin")).thenReturn(true);
        when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.NEEDS_LOGIN);
        assertTrue(handler.onCommand(player,command,"pass",new String[]{"unfreeze","Alice","confirm"}));
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.NEEDS_2FA);
        assertTrue(handler.onCommand(player,command,"pass",new String[]{"unfreeze","Alice","confirm"}));
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        when(access.getStage(player)).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
        assertTrue(handler.onCommand(player,command,"pass",new String[]{"unfreeze","Alice"}));
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        var ordinary=mock(CommandSender.class);
        assertTrue(handler.onCommand(ordinary,command,"pass",new String[]{"unfreeze","Alice","confirm"}));
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        when(store.isLoginFrozen("Alice")).thenReturn(true);
        when(access.setLoginFrozen("Alice",false,"admin:Admin")).thenReturn(true);
        assertTrue(handler.onCommand(player,command,"pass",new String[]{"unfreeze","Alice","confirm"}));
        verify(access).setLoginFrozen("Alice",false,"admin:Admin");
    }
    @Test void consoleMustConfirmAndCannotUnfreezeAnUnfrozenAccount() {
        var plugin=mock(RegisterPlugin.class);
        when(plugin.messages()).thenReturn(mock(Messages.class));
        var access=mock(AccessManager.class);
        var store=mock(RegistrationStore.class);
        when(access.store()).thenReturn(store);
        var handler=new RegisterCommandHandler(plugin,access);
        var command=mock(Command.class); when(command.getName()).thenReturn("pass");
        var console=mock(CommandSender.class);
        when(console.hasPermission("chrdkregister.admin")).thenReturn(true);
        when(console.getName()).thenReturn("CONSOLE");
        when(store.isLoginFrozen("Alice")).thenReturn(true);
        for (String[] args : new String[][]{
                {"unfreeze", "Alice", "no"}, {"unfreeze", "Alice", "confirm", "extra"},
                {"unfreeze", "bad-name", "confirm"}, {"unfreeze"}}) {
            assertTrue(handler.onCommand(console,command,"pass",args));
        }
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        assertTrue(handler.onCommand(console,command,"pass",new String[]{"unfreeze","Nobody","confirm"}));
        verify(access,never()).setLoginFrozen(anyString(),anyBoolean(),anyString());
        when(access.setLoginFrozen("Alice",false,"admin:CONSOLE")).thenReturn(true);
        assertTrue(handler.onCommand(console,command,"pass",new String[]{"unfreeze","Alice","confirm"}));
        verify(access).setLoginFrozen("Alice",false,"admin:CONSOLE");
    }

    @Test void unfreezeKeepsPasswordAndTotpAcrossReload(@TempDir Path dir) throws Exception {
        var store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        long now = 1_800_000_000_000L;
        assertTrue(store.registerPassword("Alice", UUID.randomUUID(), "Secret123!", "192.0.2.1", now, 0));
        String secret = TotpService.generateSecret();
        assertTrue(store.enableTotp("Alice", secret, TotpService.getTimeStep(now) - 1, now));
        assertTrue(store.setLoginFrozen("Alice", true, now));
        assertTrue(store.setLoginFrozen("Alice", false, now + 1));
        store.flushBlocking();
        var reloaded = new RegistrationStore(dir, Logger.getAnonymousLogger());
        assertFalse(reloaded.isLoginFrozen("Alice"));
        assertTrue(reloaded.verifyPassword("Alice", "Secret123!"));
        assertTrue(reloaded.isTotpEnabled("Alice"));
        String code = TotpService.generateCode(secret, now);
        assertTrue(reloaded.verifyTotp("Alice", code, now, 1));
        assertFalse(reloaded.verifyTotp("Alice", code, now, 1));
    }

}
