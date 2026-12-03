package ru.cherdakmd.chrdkregister;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.command.FormattedCommandAlias;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

/**
 * Player-command boundary for NamelessMC 3.4.2. Trusted plugins and the server
 * console can call the API directly and are outside this boundary.
 */
final class NamelessCommandGuard implements Listener {
    private final Predicate<Player> freshLogin;
    private final Function<String, Command> commands;
    private final Supplier<Map<String, String[]>> aliases;

    NamelessCommandGuard(Predicate<Player> freshLogin, Function<String, Command> commands,
                         Supplier<Map<String, String[]>> aliases) {
        this.freshLogin = freshLogin; this.commands = commands; this.aliases = aliases;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        // No code or arguments are logged or retained. Resolve the actually registered
        // command rather than blocking the name /register used by CHRDK itself.
        if (!mayReachNameless(event.getMessage())) return;
        boolean allowed;
        try { allowed = freshLogin.test(event.getPlayer()); }
        catch (RuntimeException failure) { allowed = false; }
        if (allowed) return;
        event.setCancelled(true);
        event.getPlayer().sendMessage(Component.text(
                "Для привязки сайта нужен недавний вход по паролю. Введите /logout, "
                + "затем войдите заново и при необходимости подтвердите 2FA."));
    }

    boolean mayReachNameless(String raw) {
        try {
            return inspect(raw, new HashSet<>(), new int[]{32}, 0);
        } catch (RuntimeException failure) {
            // An unavailable command map/alias resolver must not open the boundary.
            return true;
        }
    }

    private boolean inspect(String raw, Set<String> path, int[] remaining, int depth) {
        String root = GuardPolicy.token(raw);
        if (root.isEmpty() || root.contains("$") || depth > 8 || --remaining[0] < 0) return true;
        if (!path.add(root)) return true;
        try {
            Command command = commands.apply(root);
            if (command == null) return false;
            if (command instanceof PluginIdentifiableCommand identifiable
                    && identifiable.getPlugin() != null
                    && "NamelessMC".equalsIgnoreCase(identifiable.getPlugin().getName())) return true;
            if (!(command instanceof FormattedCommandAlias)) return false;
            String[] expansions = null;
            for (var entry : aliases.get().entrySet()) {
                if (GuardPolicy.token(entry.getKey()).equals(GuardPolicy.token(command.getName()))) {
                    expansions = entry.getValue(); break;
                }
            }
            // Unknown alias internals, empty expansion or dynamically selected root: deny.
            if (expansions == null || expansions.length == 0) return true;
            for (String expansion : expansions) {
                if (inspect(expansion, path, remaining, depth + 1)) return true;
            }
            return false;
        } finally {
            path.remove(root);
        }
    }
}
