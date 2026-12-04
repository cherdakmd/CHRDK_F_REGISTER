package ru.cherdakmd.chrdkprofile;

import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.entity.Player;
import org.bukkit.profile.PlayerTextures;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class ProfileSkinTest {
    @Test void publishesOnlyMojangTextureHashAndModel() throws Exception {
        var player = mock(Player.class);
        var profile = mock(PlayerProfile.class);
        var textures = mock(PlayerTextures.class);
        when(player.getPlayerProfile()).thenReturn(profile);
        when(profile.getTextures()).thenReturn(textures);
        String hash = "a".repeat(64);
        when(textures.getSkin()).thenReturn(URI.create("http://textures.minecraft.net/texture/" + hash).toURL());
        when(textures.getSkinModel()).thenReturn(PlayerTextures.SkinModel.SLIM);
        assertEquals(Map.of("texture", hash, "model", "slim"), ProfileSkin.read(player));
        for (String unsafe : new String[]{
                "https://evil.example/texture/" + hash,
                "https://textures.minecraft.net.evil.example/texture/" + hash,
                "https://textures.minecraft.net:443/texture/" + hash,
                "https://textures.minecraft.net/texture/" + hash + "?x=secret",
                "https://textures.minecraft.net/texture/" + hash + "/../../secrets",
                "https://textures.minecraft.net/texture/notahash"}) {
            when(textures.getSkin()).thenReturn(URI.create(unsafe).toURL());
            assertTrue(ProfileSkin.read(player).isEmpty(), unsafe);
        }
        when(textures.getSkin()).thenReturn(null);
        assertTrue(ProfileSkin.read(player).isEmpty());
    }
}
