package ru.cherdakmd.profileprobe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.Material;
import org.bukkit.Statistic;
import java.util.function.Function;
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
        for (String name : new String[]{"PlaceholderAPI", "CHRDK_Core", "CHRDK_Ranks", "CHRDK_Skills", "CHRDK_Achievements", "CHRDK_Guilds", "SkinsRestorer", "ChrdkProfileBridge", "NamelessMC"}) {
            check(Bukkit.getPluginManager().isPluginEnabled(name), name + " not enabled");
        }
        String name = "ProfileTest";
        UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        // A synthetic player delegates statistics to the actual server implementation,
        // backed by an isolated ServerStatsCounter, not a fake map or a real user.
        Class<?> counterClass = Class.forName("net.minecraft.stats.ServerStatsCounter");
        Object minecraftServer = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
        Object counter = null;
        for (var constructor : counterClass.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 2 && types[0].isInstance(minecraftServer) && types[1] == java.nio.file.Path.class) {
                constructor.setAccessible(true);
                counter = constructor.newInstance(minecraftServer, getDataFolder().toPath().resolve("synthetic-stats.json"));
                break;
            }
        }
        check(counter != null, "Cannot construct disposable real statistics counter: " + java.util.Arrays.toString(counterClass.getDeclaredConstructors()));
        Object actualCounter = counter;
        Class<?> craftStatistic = Class.forName("org.bukkit.craftbukkit.CraftStatistic");
        Class<?> serverPlayer = Class.forName("net.minecraft.server.level.ServerPlayer");
        Method setBlock = craftStatistic.getMethod("setStatistic", counterClass, Statistic.class, Material.class, int.class, serverPlayer);
        Method setGeneral = craftStatistic.getMethod("setStatistic", counterClass, Statistic.class, int.class, serverPlayer);
        Method getBlock = craftStatistic.getMethod("getStatistic", counterClass, Statistic.class, Material.class);
        Method getGeneral = craftStatistic.getMethod("getStatistic", counterClass, Statistic.class);
        setBlock.invoke(null, counter, Statistic.MINE_BLOCK, Material.STONE, 12, null);
        setBlock.invoke(null, counter, Statistic.MINE_BLOCK, Material.DIRT, 8, null);
        setGeneral.invoke(null, counter, Statistic.MOB_KILLS, 17, null);
        setGeneral.invoke(null, counter, Statistic.PLAY_ONE_MINUTE, 72000, null);
        var appliedProfile = new com.destroystokyo.paper.profile.PlayerProfile[]{Bukkit.createProfile(id, name)};
        String skinHash = "a".repeat(64);
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (proxy, m, args) -> switch (m.getName()) {
            case "getName" -> name;
            case "getUniqueId" -> id;
            case "getPlayer" -> proxy;
            case "isOnline" -> true;
            case "hasMetadata" -> false;
            case "getServer" -> Bukkit.getServer();
            case "getPlayerProfile" -> appliedProfile[0];
            case "setPlayerProfile" -> { appliedProfile[0] = (com.destroystokyo.paper.profile.PlayerProfile) args[0]; yield null; }
            case "getStatistic" -> args.length == 1
                    ? getGeneral.invoke(null, actualCounter, args[0])
                    : getBlock.invoke(null, actualCounter, args[0], args[1]);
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
        // Use the actual installed SkinsRestorer 15.12.6 Paper applier on a disposable Player.
        var skins = Bukkit.getPluginManager().getPlugin("SkinsRestorer");
        ClassLoader skinLoader = skins.getClass().getClassLoader();
        Class<?> skinProperty = skinLoader.loadClass("net.skinsrestorer.api.property.SkinProperty");
        String skinJson = "{\"textures\":{\"SKIN\":{\"url\":\"https://textures.minecraft.net/texture/" + skinHash + "\",\"metadata\":{\"model\":\"slim\"}}}}";
        String encoded = java.util.Base64.getEncoder().encodeToString(skinJson.getBytes(StandardCharsets.UTF_8));
        Object property = skinProperty.getMethod("of", String.class, String.class).invoke(null, encoded, "synthetic-signature");
        Class<?> skinApplier = skinLoader.loadClass("net.skinsrestorer.bukkit.paper.PaperSkinApplier");
        skinApplier.getMethod("applySkin", Player.class, skinProperty).invoke(null, player, property);
        check(player.getPlayerProfile().getTextures().getSkin() != null, "SkinsRestorer did not apply texture");
        JavaPlugin core = (JavaPlugin) Bukkit.getPluginManager().getPlugin("CHRDK_Core");
        Object access = field(core, "accessManager"), store = field(access, "store");
        boolean registered = (boolean) method(store.getClass(), "registerPassword", String.class, UUID.class, String.class, String.class, long.class)
                .invoke(store, name, id, "local-ci-password", "127.0.0.1", System.currentTimeMillis());
        check(registered, "Could not register synthetic user");
        String before = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check("unavailable".equals(before), "Unauthenticated user was not denied: " + before);
        ((Set<UUID>) field(access, "authenticatedPlayers")).add(id); // intentionally synthetic auth
        // Populate the published Guilds plugin's durable store using a detached transaction.
        // No production users, economy, or files are touched.
        Object guilds = Bukkit.getPluginManager().getPlugin("CHRDK_Guilds");
        ClassLoader guildLoader = guilds.getClass().getClassLoader();
        Class<?> guildClass = guildLoader.loadClass("ru.cherdakmd.chrdkguilds.Guild");
        Object guild = guildClass.getConstructor(String.class, String.class, String.class, UUID.class, long.class)
                .newInstance("ci-guild", "North", "NR", id, System.currentTimeMillis());
        Object guildStore = field(guilds, "store");
        Method add = method(guildStore.getClass(), "add", guildClass);
        Function<Object,Object> createGuild = copy -> {
            try { add.invoke(copy, guild); return Boolean.TRUE; }
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        };
        Object guildResult = method(guildStore.getClass(), "transaction", Function.class, Object.class)
                .invoke(guildStore, createGuild, Boolean.FALSE);
        check(Boolean.TRUE.equals(guildResult), "Failed to populate disposable guild");
        Object bridge = Bukkit.getPluginManager().getPlugin("ChrdkProfileBridge");
        Object blockSampler = field(bridge, "blocks");
        Method sampleBlocks = method(blockSampler.getClass(), "sample", Player.class, long.class);
        sampleBlocks.invoke(blockSampler, player, System.nanoTime());
        String after = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check(after.startsWith("{") && after.contains("\"v\":1") && after.contains("\"achievements\":0"), "No actual gameplay projection: " + after);
        check(!after.contains(name) && !after.contains(id.toString()) && !after.contains("password"), "Unexpected private field");
        check(after.contains("\"blocks_mined\":20") && after.contains("\"mob_kills\":17")
                && after.contains("\"playtime_seconds\":3600"), "Missing real Bukkit statistics in synthetic capture: " + after);
        check(after.contains("\"texture\":\"" + skinHash + "\"") && after.contains("\"model\":\"slim\""), "Applied profile skin missing: " + after);
        check(after.contains("\"name\":\"North\"") && after.contains("\"role\":\"leader\""), "Guild missing: " + after);
        long start = System.nanoTime();
        for (int i = 0; i < 30; i++) sampleBlocks.invoke(blockSampler, player, System.nanoTime());
        long nanos = System.nanoTime() - start;
        getLogger().info("CHRDK_PROFILE_PROBE_BENCH 30 block samples total_ms=" + (nanos / 1_000_000.0)
                + " avg_ms=" + (nanos / 30_000_000.0) + " (synthetic server, not production capacity)");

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
        // Apply another property with the real applier. This is a synthetic transition,
        // not proof of SkinsRestorer's live command/reset or its configured storage.
        String newHash = "b".repeat(64);
        String classicJson = "{\"textures\":{\"SKIN\":{\"url\":\"https://textures.minecraft.net/texture/" + newHash + "\"}}}";
        Object classicProperty = skinProperty.getMethod("of", String.class, String.class).invoke(null,
                java.util.Base64.getEncoder().encodeToString(classicJson.getBytes(StandardCharsets.UTF_8)), "synthetic-signature");
        skinApplier.getMethod("applySkin", Player.class, skinProperty).invoke(null, player, classicProperty);
        String changed = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check(changed.contains("\"texture\":\"" + newHash + "\"") && changed.contains("\"model\":\"classic\"")
                && !changed.contains(skinHash), "Changed classic skin did not replace slim skin: " + changed);
        appliedProfile[0] = Bukkit.createProfile(id, name); // emulate a profile with no skin, not a live reset command
        String absent = PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%");
        check(!absent.contains("\"skin\"") && !absent.contains(newHash), "Absent skin retained stale field: " + absent);
        ((Set<UUID>) field(access, "authenticatedPlayers")).remove(id);
        check("unavailable".equals(PlaceholderAPI.setPlaceholders(player, "%chrdkprofile_snapshot%")), "Lost authentication retained snapshot");
    }
}
