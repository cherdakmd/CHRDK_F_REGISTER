package ru.cherdakmd.chrdkprofile;

import org.bukkit.plugin.java.JavaPlugin;

/** Publishes only a named, read-only PlaceholderAPI projection; no HTTP listener. */
public final class ProfilePlugin extends JavaPlugin {
    private ProfileExpansion expansion;
    private BlockStatisticSampler blocks;
    @Override public void onEnable() {
        blocks = new BlockStatisticSampler();
        getServer().getPluginManager().registerEvents(blocks, this);
        getServer().getScheduler().runTaskTimer(this, blocks, 1L, 1L);
        expansion = new ProfileExpansion(this);
        if (!expansion.register()) {
            getLogger().severe("CHRDK profile PlaceholderAPI identifier is already in use; disabling the profile plugin.");
            getServer().getPluginManager().disablePlugin(this);
        }
    }
    Long blocksMined(org.bukkit.entity.Player player) {
        return blocks == null ? null : blocks.get(player, System.nanoTime());
    }
    @Override public void onDisable() {
        if (expansion != null) { expansion.unregister(); expansion = null; }
        if (blocks != null) { blocks.clear(); blocks = null; }
    }
}
