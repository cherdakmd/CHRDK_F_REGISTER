package ru.cherdakmd.chrdkprofile;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import ru.cherdakmd.chrdkachievements.ChrdkAchievementsApi;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;
import ru.cherdakmd.chrdkregister.api.RebirthCountProvider;
import ru.cherdakmd.chrdkranks.ChrdkRanksApi;
import ru.cherdakmd.chrdkskills.ChrdkSkillsApi;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class ProfileExpansion extends PlaceholderExpansion {
    private final ProfilePlugin plugin;
    ProfileExpansion(ProfilePlugin plugin) { this.plugin = plugin; }
    @Override public @NotNull String getIdentifier() { return "chrdkprofile"; }
    @Override public @NotNull String getAuthor() { return "cherdakmd"; }
    @Override public @NotNull String getVersion() { return plugin.getDescription().getVersion(); }
    @Override public boolean persist() { return true; }

    @Override public @Nullable String onRequest(OfflinePlayer input, @NotNull String params) {
        if (!params.equals("snapshot")) return null;
        if (!Bukkit.isPrimaryThread() || input == null) return ProfileSnapshot.UNAVAILABLE;
        Player player = input.getPlayer();
        if (player == null || !player.isOnline() || player.hasMetadata("NPC")) return ProfileSnapshot.UNAVAILABLE;
        String name = player.getName();
        // This installation of NamelessMC uses api.offline-uuids=true. Never label
        // data obtained for a different server UUID as belonging to that website UUID.
        if (name == null || !name.matches("[A-Za-z0-9_]{3,16}")) return ProfileSnapshot.UNAVAILABLE;
        UUID offline = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        if (!offline.equals(player.getUniqueId()) || !input.getUniqueId().equals(player.getUniqueId())) return ProfileSnapshot.UNAVAILABLE;
        try {
            var services = Bukkit.getServicesManager();
            var core = services.load(ChrdkRegisterApi.class);
            if (core == null || !core.isAuthenticated(player)) return ProfileSnapshot.UNAVAILABLE;
            var extras = ProfileExtras.capture(player, core, services.load(RebirthCountProvider.class), plugin.blocksMined(player));
            var skin = ProfileSkin.read(player);
            if (!skin.isEmpty()) extras.put("skin", skin);
            return ProfileSnapshot.build(player.getUniqueId(), services.load(ChrdkRanksApi.class),
                    services.load(ChrdkSkillsApi.class), services.load(ChrdkAchievementsApi.class), extras);
        } catch (RuntimeException | LinkageError e) {
            return ProfileSnapshot.UNAVAILABLE;
        }
    }
}
