package ru.cherdakmd.chrdkprofile;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import me.clip.placeholderapi.PlaceholderAPI;
import org.bukkit.Bukkit;
import org.bukkit.Statistic;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.RebirthCountProvider;

/** Only explicitly approved game statistics. Unknown data is omitted, not guessed. */
final class ProfileExtras {
    private static final Map<String, Statistic> COUNTERS = Map.of(
            "mob_kills", Statistic.MOB_KILLS,
            "player_kills", Statistic.PLAYER_KILLS,
            "deaths", Statistic.DEATHS,
            "fish_caught", Statistic.FISH_CAUGHT,
            "animals_bred", Statistic.ANIMALS_BRED,
            "jumps", Statistic.JUMP);
    private static final Set<String> PAID_RANKS = Set.of("wanderer", "pathfinder", "keeper", "patron", "founder");
    private static final Set<String> GUILD_ROLES = Set.of("leader", "officer", "member");
    private ProfileExtras() { }

    static Map<String, Object> capture(Player player, ChrdkRegisterApi core, RebirthCountProvider rebirths) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (player == null || core == null) return data;
        Map<String, Integer> stats = new LinkedHashMap<>();
        for (var item : COUNTERS.entrySet()) {
            try {
                int n = player.getStatistic(item.getValue());
                if (n >= 0) stats.put(item.getKey(), n);
            } catch (RuntimeException | LinkageError ignored) { /* unknown counter */ }
        }
        // Bukkit stores mined blocks per material. If any lookup fails, omit the
        // total rather than presenting a partial sum as complete.
        try {
            var blocks = java.util.Arrays.stream(Material.values())
                    .filter(material -> !material.isLegacy() && material.isBlock() && !material.isAir()).toList();
            data.put("blocks_mined", minedBlocks(player, blocks));
        } catch (RuntimeException | LinkageError ignored) { /* incomplete tally */ }
        if (!stats.isEmpty()) data.put("statistics", stats);
        try {
            int ticks = player.getStatistic(Statistic.PLAY_ONE_MINUTE);
            if (ticks >= 0) data.put("playtime_seconds", ticks / 20);
        } catch (RuntimeException | LinkageError ignored) { /* unknown playtime */ }
        try {
            if (rebirths != null) {
                var count = rebirths.rebirths(player);
                if (count.isPresent() && count.getAsInt() >= 0 && count.getAsInt() <= 1000000) data.put("rebirths", count.getAsInt());
            }
        } catch (RuntimeException | LinkageError ignored) { /* no fake zero */ }
        try {
            String id = core.rankId(player.getName());
            if (id != null && PAID_RANKS.contains(id)) data.put("paid_rank", id);
        } catch (RuntimeException | LinkageError ignored) { /* optional API */ }
        try {
            var guildPlugin = Bukkit.getPluginManager().getPlugin("CHRDK_Guilds");
            if (guildPlugin != null && guildPlugin.isEnabled()) {
                String enabled = PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_enabled%");
                String name = PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_name%");
                String role = PlaceholderAPI.setPlaceholders(player, "%chrdkguilds_rank_id%");
                if ("true".equalsIgnoreCase(enabled) && name != null && role != null
                        && !name.isBlank() && name.length() <= 32 && name.codePoints().noneMatch(Character::isISOControl)
                        && !name.contains("%") && GUILD_ROLES.contains(role.toLowerCase(Locale.ROOT))) {
                    data.put("guild", Map.of("name", name, "role", role.toLowerCase(Locale.ROOT)));
                }
            }
        } catch (RuntimeException | LinkageError ignored) { /* independent optional plugin */ }
        return data;
    }

    static long minedBlocks(Player player, Iterable<Material> blocks) {
        long total = 0;
        for (Material material : blocks) {
            int value = player.getStatistic(Statistic.MINE_BLOCK, material);
            if (value < 0) throw new IllegalStateException("invalid block statistic");
            total = Math.addExact(total, value);
        }
        return total;
    }
}
