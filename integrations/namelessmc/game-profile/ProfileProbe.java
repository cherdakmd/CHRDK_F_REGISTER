package ru.cherdakmd.profileprobe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import me.clip.placeholderapi.PlaceholderAPI;
import com.google.gson.JsonObject;
import net.kyori.adventure.audience.Audience;
import java.lang.reflect.InvocationTargetException;
import java.util.List;

/** CI-only synthetic player; deliberately not a game-client or website test. */
public final class ProfileProbe extends JavaPlugin {
    private static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target);
    }
    private static Object inheritedField(Object target, String name) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try { Field f = c.getDeclaredField(name); f.setAccessible(true); return f.get(target); }
            catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
    private static Method method(Class<?> c, String name, Class<?>... types) throws Exception {
        Method m = c.getDeclaredMethod(name, types); m.setAccessible(true); return m;
    }
    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            try { runProbe(); getLogger().info("CHRDK_PROFILE_PROBE_PASS"); }
            catch (Throwable t) { getLogger().severe("CHRDK_PROFILE_PROBE_FAIL: " + t); }
        });
    }
    @SuppressWarnings("unchecked") private void runProbe() throws Exception {
        for (String name : new String[]{"PlaceholderAPI", "CHRDK_Core", "CHRDK_Ranks", "CHRDK_Skills", "CHRDK_Achievements", "ChrdkProfileBridge", "NamelessMC"}) {
            check(Bukkit.getPluginManager().isPluginEnabled(name), name + " not enabled");
        }
        String name = "ProfileTest";
        UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (proxy, m, args) -> switch (m.getName()) {
            case "getName" -> name;
            case "getUniqueId" -> id;
            case "getPlayer" -> proxy;
            case "isOnline" -> true;
            case "hasMetadata" -> false;
            case "getServer" -> Bukkit.getServer();
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> name;
            default -> {
                Class<?> t = m.getReturnType();
                if (t == boolean.class) yield false;
                if (t == int.class) yield 0;
                if (t == long.class) yield 0L;
                if (t == double.class) yield 0d;
                if (t == float.class) yield 0f;
                yield null;
            }
        });
        JavaPlugin core = (JavaPlugin) Bukkit.getPluginManager().getPlugin("CHRDK_Core");
        Object access = field(core, "accessManager"), store = field(access, "store");
        boolean registered = (boolean) method(store.getClass(), "registerPassword", String.class, UUID.class, String.class, String.class, long.class)
                .invoke(store, name, id, "local-ci-password", "127.0.0.1", System.currentTimeMillis());
        check(registered, "Could not register synthetic user");
        String before = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check("unavailable".equals(before), "Unauthenticated user was not denied: " + before);
        ((Set<UUID>) field(access, "authenticatedPlayers")).add(id); // intentionally synthetic auth
        String after = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check(after.startsWith("{") && after.contains("\"v\":1") && after.contains("\"achievements\":0"), "No actual gameplay projection: " + after);
        check(!after.contains(name) && !after.contains(id.toString()) && !after.contains("password"), "Unexpected private field");
        check(after.contains("\"blocks_mined\":0") && after.contains("\"mob_kills\":0")
                && after.contains("\"playtime_seconds\":0"), "Missing Bukkit statistics in synthetic capture: " + after);

        // Drive the actual NamelessMC 3.4.2 registered Bukkit player providers with
        // a synthetic player and compare the placeholder field to PAPI's value.
        Object nameless = Bukkit.getPluginManager().getPlugin("NamelessMC");
        Object instance = inheritedField(nameless, "plugin");
        Object config = instance.getClass().getMethod("config").invoke(instance);
        ClassLoader loader = nameless.getClass().getClassLoader();
        Class<?> configuration = loader.loadClass("com.namelessmc.plugin.common.ConfigurationHandler");
        Class<?> wrapper = loader.loadClass("com.namelessmc.plugin.bukkit.audiences.BukkitNamelessPlayer");
        Object wrapped = wrapper.getConstructor(configuration, Audience.class, Player.class).newInstance(config, Audience.empty(), player);
        List<?> groups = (List<?>) inheritedField(instance, "reloadables");
        Object sender = null;
        for (Object group : groups) for (Object item : (List<?>) group) {
            if (item.getClass().getName().equals("com.namelessmc.plugin.paper.PaperDataSender")) sender = item;
        }
        check(sender != null, "Real Nameless sender not registered");
        List<?> providers = (List<?>) inheritedField(sender, "playerInfoProviders");
        check(providers != null, "Real Nameless sender not loaded");
        JsonObject payload = new JsonObject();
        for (Object provider : providers) {
            for (Method candidate : provider.getClass().getDeclaredMethods()) {
                if (!candidate.getName().equals("addInfoToJson") || candidate.getParameterCount() != 2) continue;
                candidate.setAccessible(true);
                try { candidate.invoke(provider, payload, wrapped); }
                catch (InvocationTargetException ignored) { /* other providers need a real Bukkit player */ }
            }
        }
        check(payload.has("placeholders"), "Nameless did not produce player placeholders");
        JsonObject placeholders = payload.getAsJsonObject("placeholders");
        check(placeholders.has("chrdkprofile_snapshot"), "Nameless omitted profile placeholder");
        check(after.equals(placeholders.get("chrdkprofile_snapshot").getAsString()), "Nameless altered profile payload");
    }
}
