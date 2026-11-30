package ru.cherdakmd.chrdkregister;

import java.time.Duration;
import java.util.UUID;
import java.util.logging.Logger;
import net.luckperms.api.node.Node;

/** Optional LuckPerms operations; callers check the service before loading this class. */
final class LuckPermsGroupAdapter {
    private LuckPermsGroupAdapter() { }

    static void syncPass(ExternalHooks hooks, UUID uuid, String group, boolean add, String playerName, Logger logger) {
        var luckPerms=hooks.luckPerms().orElse(null);
        if (luckPerms==null) return;
        luckPerms.getUserManager().modifyUser(uuid, user -> {
            var node=Node.builder(LuckPermsPassSync.groupNodeName(group)).build();
            if (add) user.data().add(node); else user.data().remove(node);
        }).exceptionally(error -> {
            logger.warning("LuckPerms: не удалось " + (add ? "выдать" : "снять")
                    + " группу " + group + " игроку " + playerName + ": " + error.getMessage());
            return null;
        });
    }

    static void grantShop(ExternalHooks hooks, UUID uuid, String group, long millis, String playerName, Logger logger) {
        var luckPerms=hooks.luckPerms().orElse(null);
        if (luckPerms==null) return;
        String nodeKey="group." + group;
        luckPerms.getUserManager().modifyUser(uuid, user -> {
            user.data().clear(node -> node.getKey().equalsIgnoreCase(nodeKey));
            user.data().add(Node.builder(nodeKey).expiry(Duration.ofMillis(millis)).build());
        }).exceptionally(error -> {
            logger.warning("LuckPerms: не удалось выдать группу " + group + " игроку " + playerName + ": " + error.getMessage());
            return null;
        });
    }

    static void removeShop(ExternalHooks hooks, UUID uuid, String group, String playerName, Logger logger) {
        var luckPerms=hooks.luckPerms().orElse(null);
        if (luckPerms==null) return;
        String nodeKey="group." + group;
        luckPerms.getUserManager().modifyUser(uuid, user ->
                user.data().clear(node -> node.getKey().equalsIgnoreCase(nodeKey)))
                .exceptionally(error -> {
                    logger.warning("LuckPerms: не удалось снять группу " + group + " у " + playerName + ": " + error.getMessage());
                    return null;
                });
    }
}
