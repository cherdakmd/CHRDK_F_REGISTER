package ru.cherdakmd.chrdkgoals;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import ru.cherdakmd.chrdkregister.api.events.PlayerAuthCompletedEvent;

/** Conservative fallback when startup cannot establish who owns an item-tender intent. */
final class GoalFinanceLock implements Listener {
    @EventHandler(priority = EventPriority.MONITOR)
    public void onAuthenticated(PlayerAuthCompletedEvent event) { lock(event.getPlayer()); }

    void lockOnline() { for (var player : Bukkit.getOnlinePlayers()) lock(player); }

    private void lock(Player player) {
        if (player != null) player.kick(net.kyori.adventure.text.Component.text(
                "Общие цели: финансовый журнал недоступен. Требуется сверка перед входом."));
    }
}
