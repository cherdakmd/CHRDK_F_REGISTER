package ru.cherdakmd.chrdkregister;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.command.Command;
import org.bukkit.command.FormattedCommandAlias;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NamelessCommandGuardTest {
    @Test void guardsOwnedCommandsIncludingAliasesWithoutBlockingCoreRegister() {
        var registry=new HashMap<String,Command>();
        var aliases=new HashMap<String,String[]>();
        Command nameless=mock(Command.class, withSettings().extraInterfaces(PluginIdentifiableCommand.class));
        Plugin plugin=mock(Plugin.class); when(plugin.getName()).thenReturn("NamelessMC");
        when(((PluginIdentifiableCommand)nameless).getPlugin()).thenReturn(plugin);
        registry.put("verify",nameless); registry.put("nameless:verify",nameless);
        registry.put("nameless:register",nameless); registry.put("custom-link",nameless);
        Command core=mock(Command.class); registry.put("register",core);
        FormattedCommandAlias alias=mock(FormattedCommandAlias.class);
        when(alias.getName()).thenReturn("linksite"); registry.put("linksite",alias);
        aliases.put("linksite",new String[]{"nameless:verify $1"});
        var guard=new NamelessCommandGuard(p -> false,registry::get,() -> aliases);
        assertTrue(guard.mayReachNameless("/verify SECRET"));
        assertTrue(guard.mayReachNameless("/nameless:verify SECRET"));
        assertTrue(guard.mayReachNameless("/custom-link SECRET"));
        assertTrue(guard.mayReachNameless("/nameless:register test@example.invalid"));
        assertTrue(guard.mayReachNameless("/linksite SECRET"));
        assertFalse(guard.mayReachNameless("/register password password"));
        assertFalse(guard.mayReachNameless("/unknown"));
        Player player=mock(Player.class);
        var denied=new PlayerCommandPreprocessEvent(player,"/verify SECRET",new java.util.HashSet<>());
        guard.onCommand(denied); assertTrue(denied.isCancelled());
        var coreRegister=new PlayerCommandPreprocessEvent(player,"/register password password",new java.util.HashSet<>());
        guard.onCommand(coreRegister); assertFalse(coreRegister.isCancelled());
        var allowedGuard=new NamelessCommandGuard(p -> true,registry::get,() -> aliases);
        var allowed=new PlayerCommandPreprocessEvent(player,"/verify SECRET",new java.util.HashSet<>());
        allowedGuard.onCommand(allowed); assertFalse(allowed.isCancelled());
    }
    @Test void uncertainAliasAndResolutionFailureFailClosed() {
        var alias=mock(FormattedCommandAlias.class);
        when(alias.getName()).thenReturn("dynamic");
        var guard=new NamelessCommandGuard(p -> false,name -> alias,Map::of);
        assertTrue(guard.mayReachNameless("/dynamic x"));
        var cycle=new NamelessCommandGuard(p -> false,name -> alias,
                () -> Map.of("dynamic",new String[]{"dynamic $1"}));
        assertTrue(cycle.mayReachNameless("/dynamic x"));
        var failed=new NamelessCommandGuard(p -> false,name -> { throw new IllegalStateException(); },Map::of);
        assertTrue(failed.mayReachNameless("/verify x"));
    }
    @Test void defaultAndNamespacedVerifyCodesAreMaskedInSupportedLogLines() {
        String ordinary="Alice issued server command: /verify private-code";
        String namespaced="Alice issued server command: /nameless:verify private-code";
        assertFalse(LogMasker.mask(ordinary).contains("private-code"));
        assertFalse(LogMasker.mask(namespaced).contains("private-code"));
        assertEquals("Alice issued server command: /hello world", LogMasker.mask("Alice issued server command: /hello world"));
    }

}
