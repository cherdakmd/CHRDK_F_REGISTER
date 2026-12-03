package ru.cherdakmd.chrdkprofile;

import org.bukkit.plugin.java.JavaPlugin;

/** Publishes only a named, read-only PlaceholderAPI projection; no HTTP listener. */
public final class ProfilePlugin extends JavaPlugin {
    private ProfileExpansion expansion;
    @Override public void onEnable() {
        expansion = new ProfileExpansion(this);
        if (!expansion.register()) {
            getLogger().severe("CHRDK profile PlaceholderAPI identifier is already in use; disabling the profile plugin.");
            getServer().getPluginManager().disablePlugin(this);
        }
    }
    @Override public void onDisable() {
        if (expansion != null) { expansion.unregister(); expansion = null; }
    }
}
