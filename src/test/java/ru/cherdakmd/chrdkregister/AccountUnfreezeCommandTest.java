package ru.cherdakmd.chrdkregister;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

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
}
