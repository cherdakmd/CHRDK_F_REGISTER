package ru.cherdakmd.chrdkregister;


import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Авто-настройка LuckPerms по схеме CHRDK ({@code /pass luckperms setup|status}).
 *
 * <p>Схема создаётся идемпотентно — повторный запуск только достраивает:
 * {@code default} — база для всех (права {@code chrdk*.use} всех аддонов), {@code pass} —
 * наследует default и собирает кастомные права проходки
 * ({@code integrations.pass-group-permissions}), выдаётся автоматически через
 * {@link LuckPermsPassSync} при активной проходке; {@code moderator} — ограниченные
 * права модерации без управления ролями; {@code admin} — все {@code chrdk*.admin}.</p>
 */
public final class LuckPermsBootstrap {

    public static final String MODERATOR_GROUP = "moderator";
    private static final List<String> MODERATOR_PERMS = List.of(
            "chrdkregister.admin.panel",
            "chrdkregister.chat.mute",
            "chrdkregister.admin.audit"
    );

    /** Базовые права игрока — все аддоны семейства (.use из их plugin.yml). Держать синхронно при новых аддонах. */
    private static final List<String> DEFAULT_PERMS = List.of(
            "chrdkregister.menu",
            "chrdkregister.automessage.receive",
            "chrdkartifacts.use",
            "chrdkbp.use",
            "chrdkclaims.use",
            "chrdkgoals.use",
            "chrdkcosmetics.use",
            "chrdkdaily.use",
            "chrdkshop.use",
            "chrdkenchants.use",
            "chrdkranks.use",
            "chrdktele.use"
    );

    /** Админские права семейства + модераторские права чата. */
    private static final List<String> ADMIN_PERMS = List.of(
            "chrdkregister.admin",
            "chrdkregister.admin.panel",
            "chrdkregister.admin.moderators",
            "chrdkregister.admin.audit",
            GuardSettings.TRUSTED_PERMISSION,
            "chrdkregister.chat.color",
            "chrdkregister.chat.bypass",
            "chrdkregister.chat.socialspy",
            "chrdkregister.chat.clear",
            "chrdkregister.chat.broadcast",
            "chrdkregister.chat.mute",
            "chrdkregister.chat.history",
            "chrdkartifacts.admin",
            "chrdkbp.admin",
            "chrdkclaims.admin",
            "chrdkgoals.admin",
            "chrdkdaily.admin",
            "chrdkshop.admin",
            "chrdkenchants.admin",
            "chrdkranks.admin",
            "chrdktele.admin"
    );

    /** Описание одной группы схемы: имя, вес, родитель, список нод-прав. */
    public record GroupSpec(String name, int weight, String parent, List<String> permissions) { }

    /** Итог setup: по группам — создана (true) или уже была; и сколько прав выставлено/идемпотентно подтверждено. */
    public record SetupResult(List<String> groups, int createdCount, int nodeCount) { }

    /** Строка статуса одной группы. */
    public record GroupStatus(String name, boolean exists, int weight, int permissionNodes) { }

    private final ExternalHooks hooks;
    private final Supplier<PluginConfig> config;

    public LuckPermsBootstrap(ExternalHooks hooks, Supplier<PluginConfig> config) {
        this.hooks = java.util.Objects.requireNonNull(hooks, "Initialize ExternalHooks before LuckPermsBootstrap");
        this.config = config;
    }

    /** Облегчённый конструктор для тестов: без LuckPerms-хука; setup/status не вызываются. */
    LuckPermsBootstrap(Supplier<PluginConfig> config) {
        this.hooks = null;
        this.config = config;
    }

    /** Есть ли LuckPerms (провайдер зарегистрирован). */
    public boolean available() {
        return hooks != null && hooks.luckPerms().isPresent();
    }

    /**
     * Команды, не нужные обычному игроку: в default выставляются ЯВНО выключенными
     * (value=false) — защита и от wildcard-выдач других плагинов, — а в admin те же
     * узлы возвращаются включёнными (вес admin 100 перекрывает default 0).
     */
    private static final List<String> COMMAND_PROTECT = List.of(
            "bukkit.command.plugins",
            "bukkit.command.version",
            "bukkit.command.about",
            "bukkit.command.timings",
            "bukkit.command.reload",
            "bukkit.command.restart",
            "minecraft.command.op",
            "minecraft.command.deop",
            "minecraft.command.stop",
            "minecraft.command.whitelist",
            "minecraft.command.ban",
            "minecraft.command.ban-ip",
            "minecraft.command.pardon",
            "minecraft.command.pardon-ip",
            "minecraft.command.kick"
    );

    /** Имя группы проходки: настроенное integrations.pass-group, иначе предлагаемое «pass». */
    public String passGroupName() {
        String group = config.get().passGroup();
        return group == null || group.isBlank() ? "pass" : group.trim();
    }

    /** Полная схема из конфига (имена/права подстраиваются). */
    public List<GroupSpec> scheme() {
        List<GroupSpec> specs = new ArrayList<>();
        specs.add(new GroupSpec("default", 0, null, DEFAULT_PERMS));
        specs.add(new GroupSpec(passGroupName(), 10, "default",
                withoutRetiredSocial(withoutBypass(List.copyOf(config.get().passGroupPermissions()),
                        config.get().lpSocialBypassPermission()))));
        List<String> moderatorPerms = config.get().lpModeratorSocialspy()
                ? mergeUnique(MODERATOR_PERMS, List.of("chrdkregister.chat.socialspy"))
                : MODERATOR_PERMS;
        specs.add(new GroupSpec(MODERATOR_GROUP, 50, "default", moderatorPerms));
        specs.add(new GroupSpec("admin", 100, "default", ADMIN_PERMS));
        // Группы товаров каталога: вес выше проходки, но ниже админа. Права товара
        // («+8 домов» и подобные) выдаются вместе с группой на срок покупки.
        for (ShopProduct product : config.get().shop().products()) {
            if (!product.hasGroup()) {
                continue;
            }
            String name = product.group().toLowerCase(Locale.ROOT);
            boolean taken = name.equals("default") || name.equals("admin")
                    || name.equals(passGroupName().toLowerCase(Locale.ROOT))
                    || specs.stream().anyMatch(spec -> spec.name().equalsIgnoreCase(name));
            if (taken) {
                continue;
            }
            specs.add(new GroupSpec(name, 20, "default", withoutRetiredSocial(product.permissions())));
        }
        return List.copyOf(specs);
    }

    public CompletableFuture<SetupResult> setup() {
        return adapter().setup();
    }
    static List<String> defaultPermissions() { return DEFAULT_PERMS; }
    static List<String> adminPermissions() { return ADMIN_PERMS; }

    /** Все зарегистрированные на сервере узлы chrdk* (из plugin.yml аддонов) — lower-case, без дублей. */
    static java.util.Set<String> discoverChrdkPerms() {
        java.util.Set<String> result = new java.util.TreeSet<>();
        try {
            org.bukkit.Bukkit.getPluginManager().getPermissions().forEach(permission -> {
                String key = permission.getName() == null ? "" : permission.getName().toLowerCase(Locale.ROOT);
                if (key.startsWith("chrdk")) {
                    result.add(key);
                }
            });
        } catch (Throwable ignored) {
            // тестовое окружение без Bukkit — вернём пустое
        }
        return result;
    }

    /** Выборка chrdk*-узлов из набора по суффиксу (.use/.admin), lower-case. */
    static java.util.List<String> splitDiscovered(java.util.Set<String> keys, String suffix) {
        java.util.List<String> result = new ArrayList<>();
        for (String key : keys) {
            String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
            if (normalized.startsWith("chrdk") && normalized.endsWith(suffix)
                    && !RetiredAddons.permission(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }

    /** Старые настройки не создают новые права снятой интеграции; существующие права не удаляются. */
    static List<String> withoutRetiredSocial(List<String> keys) {
        return keys.stream().filter(key -> {
            String normalized = key.trim().toLowerCase(Locale.ROOT);
            return !normalized.startsWith("chrdkvk.") && !normalized.startsWith("chrdksocial.")
                    && !normalized.startsWith("chrdkmax.");
        }).toList();
    }

    /** Сохраняет прежнюю защиту от выдачи пользовательского узла bypass при настройке групп. */
    static java.util.List<String> withoutBypass(java.util.List<String> keys, String bypassNode) {
        String node = bypassNode == null ? "" : bypassNode.trim().toLowerCase(Locale.ROOT);
        if (node.isEmpty()) return keys;
        return keys.stream().filter(key -> !node.equalsIgnoreCase(key.trim())).toList();
    }

    /** Объединение базового списка с обнаруженным (без дублей, регистронезависимо). */
    static java.util.List<String> mergeUnique(java.util.List<String> base, java.util.Collection<String> extra) {
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(base);
        for (String key : extra) {
            if (key != null && !key.isBlank()) {
                merged.add(key.trim().toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(merged);
    }

    public CompletableFuture<List<GroupStatus>> status() {
        return adapter().status();
    }

    /** Весь deny-лист: встроенный + доп. узлы из integrations.lp-deny-extra. */
    java.util.List<String> commandProtect() {
        java.util.List<String> extra = config.get().lpDenyExtra();
        if (extra.isEmpty()) {
            return COMMAND_PROTECT;
        }
        java.util.List<String> merged = new java.util.ArrayList<>(COMMAND_PROTECT);
        for (String permission : extra) {
            if (permission != null && !permission.isBlank()) {
                merged.add(permission.trim().toLowerCase(Locale.ROOT));
            }
        }
        return merged;
    }

    private LuckPermsBootstrapAdapter adapter() {
        if (!available()) throw new IllegalStateException("LuckPerms не зарегистрирован");
        return new LuckPermsBootstrapAdapter(this, hooks, config);
    }
    public CompletableFuture<Void> setModerator(String playerName, boolean add) {
        return adapter().setModerator(playerName, add);
    }
    public CompletableFuture<Boolean> hasModeratorGroup(String playerName) {
        return adapter().hasModeratorGroup(playerName);
    }
    public CompletableFuture<Boolean> passGroupMissing() {
        return available() ? adapter().passGroupMissing() : CompletableFuture.completedFuture(false);
    }

}
