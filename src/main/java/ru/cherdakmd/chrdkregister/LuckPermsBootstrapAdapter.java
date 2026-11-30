package ru.cherdakmd.chrdkregister;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.WeightNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import ru.cherdakmd.chrdkregister.LuckPermsBootstrap.GroupSpec;
import ru.cherdakmd.chrdkregister.LuckPermsBootstrap.GroupStatus;
import ru.cherdakmd.chrdkregister.LuckPermsBootstrap.SetupResult;

/** Loaded only when LuckPerms is available; the Core facade must not link its API eagerly. */
final class LuckPermsBootstrapAdapter {
    private final LuckPermsBootstrap owner;
    private final ExternalHooks hooks;
    private final Supplier<PluginConfig> config;
    LuckPermsBootstrapAdapter(LuckPermsBootstrap owner, ExternalHooks hooks, Supplier<PluginConfig> config) {
        this.owner=owner; this.hooks=hooks; this.config=config;
    }
    /** Создать/достроить все группы схемы (асинхронно). */
    public CompletableFuture<SetupResult> setup() {
        LuckPerms api = hooks.luckPerms().orElseThrow(
                () -> new IllegalStateException("LuckPerms не зарегистрирован"));
        List<String> groups = new ArrayList<>();
        int[] created = {0};
        int[] nodes = {0};
        // Правила самих плагинов берём у установленных плагинов (без хардкода):
        // для default — все chrdk*.use, для admin — все chrdk*.admin
        java.util.Set<String> discovered = LuckPermsBootstrap.discoverChrdkPerms();
        String bypassNode = config.get().lpSocialBypassPermission();
        java.util.List<String> usePerms = LuckPermsBootstrap.withoutBypass(
                LuckPermsBootstrap.mergeUnique(LuckPermsBootstrap.defaultPermissions(), LuckPermsBootstrap.splitDiscovered(discovered, ".use")), bypassNode);
        java.util.List<String> adminPerms = LuckPermsBootstrap.withoutBypass(
                LuckPermsBootstrap.mergeUnique(LuckPermsBootstrap.adminPermissions(), LuckPermsBootstrap.splitDiscovered(discovered, ".admin")), bypassNode);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (GroupSpec spec : owner.scheme()) {
            java.util.List<String> resolved = switch (spec.name()) {
                case "default" -> usePerms;
                case "admin" -> adminPerms;
                default -> spec.permissions();
            };
            GroupSpec effective = new GroupSpec(spec.name(), spec.weight(), spec.parent(), resolved);
            chain = chain.thenCompose(ignored -> applySpec(api, effective, groups, created, nodes));
        }
        return chain.thenApply(ignored -> new SetupResult(List.copyOf(groups), created[0], nodes[0]));
    }

    /** Текущее состояние групп схемы (асинхронно). */
    public CompletableFuture<List<GroupStatus>> status() {
        LuckPerms api = hooks.luckPerms().orElseThrow(
                () -> new IllegalStateException("LuckPerms не зарегистрирован"));
        List<CompletableFuture<GroupStatus>> futures = new ArrayList<>();
        for (GroupSpec spec : owner.scheme()) {
            futures.add(api.getGroupManager().loadGroup(spec.name()).thenApply(opt -> {
                if (opt.isEmpty()) {
                    return new GroupStatus(spec.name(), false, 0, 0);
                }
                var group = opt.get();
                int weight = group.getWeight().orElse(0);
                int perms = (int) group.getNodes().stream()
                        .filter(node -> !node.getKey().startsWith("weight.")
                                && !node.getKey().startsWith("prefix.")
                                && !node.getKey().startsWith("suffix.")
                                && !node.getKey().startsWith("group."))
                        .count();
                return new GroupStatus(spec.name(), true, weight, perms);
            }));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .thenApply(ignored -> futures.stream().map(CompletableFuture::join).toList());
    }

    /** Создать группу при отсутствии и выставить вес, родителя и права. */
    private CompletableFuture<Void> applySpec(LuckPerms api, GroupSpec spec,
                                              List<String> groups, int[] created, int[] nodes) {
        return api.getGroupManager().loadGroup(spec.name()).thenCompose(opt -> {
            groups.add(spec.name());
            if (opt.isEmpty()) {
                created[0]++;
            }
            CompletableFuture<?> ensure = opt.isPresent()
                    ? CompletableFuture.completedFuture(opt.get())
                    : api.getGroupManager().createAndLoadGroup(spec.name());
            return ensure.thenCompose(group -> api.getGroupManager().modifyGroup(spec.name(), live -> {
                live.data().clear(node -> node.getKey().startsWith("weight."));
                live.data().add(WeightNode.builder(spec.weight()).build());
                nodes[0]++;
                if (spec.parent() != null && !"default".equals(spec.name())) {
                    live.data().add(InheritanceNode.builder(spec.parent()).build());
                    nodes[0]++;
                }
                for (String permission : spec.permissions()) {
                    String key = permission.trim().toLowerCase(Locale.ROOT);
                    if (key.isEmpty()) {
                        continue;
                    }
                    live.data().add(Node.builder(key).build());
                    nodes[0]++;
                }
                // Защита команд: обычный игрок — явный запрет, админ — явное разрешение.
                if (config.get().lpCommandProtect()) {
                    if ("default".equals(spec.name())) {
                        for (String key : owner.commandProtect()) {
                            live.data().add(Node.builder(key).value(false).build());
                            nodes[0]++;
                        }
                    } else if ("admin".equals(spec.name())) {
                        for (String key : owner.commandProtect()) {
                            live.data().add(Node.builder(key).value(true).build());
                            nodes[0]++;
                        }
                    }
                }
            }).exceptionally(error -> {
                throw new CompletionException(new IllegalStateException(
                        "Не удалось настроить группу '" + spec.name() + "': " + error.getMessage(), error));
            }));
        });
    }

    /** Добавить или снять встроенную группу модератора по нику, включая офлайн-игрока. */
    public CompletableFuture<Void> setModerator(String playerName, boolean add) {
        LuckPerms api = hooks.luckPerms().orElseThrow(
                () -> new IllegalStateException("LuckPerms не зарегистрирован"));
        return api.getUserManager().lookupUniqueId(playerName).thenCompose(uuid ->
                api.getUserManager().modifyUser(uuid, user -> {
                    Node node = Node.builder("group." + LuckPermsBootstrap.MODERATOR_GROUP).build();
                    if (add) {
                        user.data().add(node);
                    } else {
                        user.data().remove(node);
                    }
                }));
    }

    /** Проверить фактическую LP-группу модератора, включая офлайн-хранилище. */
    public CompletableFuture<Boolean> hasModeratorGroup(String playerName) {
        LuckPerms api = hooks.luckPerms().orElseThrow(
                () -> new IllegalStateException("LuckPerms не зарегистрирован"));
        return api.getUserManager().lookupUniqueId(playerName)
                .thenCompose(uuid -> api.getUserManager().loadUser(uuid))
                .thenApply(user -> user.getNodes().stream().anyMatch(node ->
                        node.getKey().equalsIgnoreCase("group." + LuckPermsBootstrap.MODERATOR_GROUP) && node.getValue()));
    }

    /** Нужна ли группа проходки подсказка: LuckPerms есть, а группа (настроенная) не создана. */
    public CompletableFuture<Boolean> passGroupMissing() {
        LuckPerms api = hooks.luckPerms().orElse(null);
        if (api == null) {
            return CompletableFuture.completedFuture(false);
        }
        String configured = config.get().passGroup();
        if (configured == null || configured.isBlank()) {
            return CompletableFuture.completedFuture(false); // синк выключен — не приставать
        }
        return api.getGroupManager().loadGroup(configured.trim())
                .thenApply(java.util.Optional::isEmpty)
                .exceptionally(error -> false);
    }
}
