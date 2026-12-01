package ru.cherdakmd.chrdkweb;

import org.bukkit.plugin.java.JavaPlugin;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;

/** Loaded only when the loopback test is explicitly enabled and Core is present. */
final class LocalWebBootstrap {
    private LocalWebBootstrap() { }
    static LocalWebRuntime open(JavaPlugin plugin,CommunityStore store,String origin) {
        var core=plugin.getServer().getServicesManager().load(CoreWebGateway.class);
        if (core==null) throw new IllegalStateException("Local Core web service unavailable");
        return new LocalWebRuntime(core,store,origin);
    }
}
