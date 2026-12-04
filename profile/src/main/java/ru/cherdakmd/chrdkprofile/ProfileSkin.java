package ru.cherdakmd.chrdkprofile;

import java.net.URI;
import java.util.Map;
import java.util.regex.Pattern;
import org.bukkit.entity.Player;
import org.bukkit.profile.PlayerTextures;

/** Read the skin actually applied to the online Paper profile, never secrets. */
final class ProfileSkin {
    private static final Pattern PATH = Pattern.compile("/texture/([a-fA-F0-9]{32,64})");
    private ProfileSkin() { }

    static Map<String, String> read(Player player) {
        if (player == null) return Map.of();
        try {
            var profile = player.getPlayerProfile();
            var textures = profile == null ? null : profile.getTextures();
            var url = textures == null ? null : textures.getSkin();
            if (url == null) return Map.of();
            URI uri = url.toURI();
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || !"textures.minecraft.net".equalsIgnoreCase(uri.getHost())
                    || uri.getPort() != -1 || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) return Map.of();
            var path = PATH.matcher(uri.getRawPath());
            if (!path.matches()) return Map.of();
            String model = textures.getSkinModel() == PlayerTextures.SkinModel.SLIM ? "slim" : "classic";
            return Map.of("texture", path.group(1).toLowerCase(java.util.Locale.ROOT), "model", model);
        } catch (Exception | LinkageError ignored) { return Map.of(); }
    }
}
