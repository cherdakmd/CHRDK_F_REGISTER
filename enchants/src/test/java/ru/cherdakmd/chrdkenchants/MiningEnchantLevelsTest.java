package ru.cherdakmd.chrdkenchants;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MiningEnchantLevelsTest {
    private static EnchantsConfig config(String disabled) {
        var yaml=new YamlConfiguration();
        if (disabled != null) yaml.set("enchants."+disabled+".enabled",false);
        return EnchantsConfig.parse(yaml,Logger.getAnonymousLogger());
    }
    @Test void registryConfigurationEquipmentAndLevelBoundsArePreserved() {
        var config=config(null);
        var decoded=EnchantCodec.decode("midas:10;fortunate:10;autosmelt:10;veinminer:10;excavator:10;unknown:1");
        for (String id : List.of("midas","fortunate","autosmelt","veinminer","excavator")) {
            var def=EnchantRegistry.byId(id);
            assertEquals(def.maxLevel(),MiningEnchantLevels.level("DIAMOND_PICKAXE",decoded,id,config),id);
            assertEquals(0,MiningEnchantLevels.level("DIAMOND_SWORD",decoded,id,config),id);
            assertEquals(0,MiningEnchantLevels.level("DIAMOND_PICKAXE",decoded,id,config(id)),id);
        }
        assertEquals(0,MiningEnchantLevels.level("DIAMOND_PICKAXE",decoded,"unknown",config));
        assertEquals(0,MiningEnchantLevels.level("DIAMOND_PICKAXE",Map.of(),"midas",config));
        assertEquals(0,MiningEnchantLevels.level("DIAMOND_PICKAXE",Map.of("midas",-1),"midas",config));
        assertEquals(1,MiningEnchantLevels.level("DIAMOND_SHOVEL",Map.of("excavator",1),"excavator",config));
        assertEquals(0,MiningEnchantLevels.level("DIAMOND_SHOVEL",Map.of("veinminer",1),"veinminer",config));
    }
    @Test void retainedSnapshotDoesNotFollowSubsequentMutationsAndConfigIsRechecked() {
        var source=new HashMap<>(Map.of("midas",1));
        var snapshot=Map.copyOf(source); source.put("midas",0);
        assertEquals(1,MiningEnchantLevels.level("DIAMOND_PICKAXE",snapshot,"midas",config(null)));
        assertEquals(0,MiningEnchantLevels.level("DIAMOND_PICKAXE",snapshot,"midas",config("midas")));
    }
    @Test void capturedBreakAndDropReadToolEnchantDataOnlyOnce() {
        var plugin=org.mockito.Mockito.mock(EnchantsPlugin.class);
        var items=org.mockito.Mockito.mock(EnchantItems.class);
        var api=org.mockito.Mockito.mock(ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.class);
        var player=org.mockito.Mockito.mock(org.bukkit.entity.Player.class);
        var inventory=org.mockito.Mockito.mock(org.bukkit.inventory.PlayerInventory.class);
        var tool=org.mockito.Mockito.mock(org.bukkit.inventory.ItemStack.class);
        var world=org.mockito.Mockito.mock(org.bukkit.World.class);
        var block=org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        var blockState=org.mockito.Mockito.mock(org.bukkit.block.BlockState.class);
        var location=org.mockito.Mockito.mock(org.bukkit.Location.class);
        var breaking=org.mockito.Mockito.mock(org.bukkit.event.block.BlockBreakEvent.class);
        var dropping=org.mockito.Mockito.mock(org.bukkit.event.block.BlockDropItemEvent.class);
        var origin=org.mockito.Mockito.mock(MiningOrigin.class);
        var tasks=new java.util.ArrayList<Runnable>();
        var listener=new ToolEffectsListener(plugin,origin,action -> { tasks.add(action); return () -> { }; });
        org.mockito.Mockito.when(plugin.items()).thenReturn(items);
        org.mockito.Mockito.when(plugin.config()).thenReturn(config(null));
        org.mockito.Mockito.when(plugin.coreApi()).thenReturn(api);
        org.mockito.Mockito.when(api.isAuthenticated(player)).thenReturn(true);
        org.mockito.Mockito.when(player.isOnline()).thenReturn(true);
        org.mockito.Mockito.when(player.getGameMode()).thenReturn(org.bukkit.GameMode.SURVIVAL);
        org.mockito.Mockito.when(player.hasPermission("chrdkenchants.use")).thenReturn(true);
        org.mockito.Mockito.when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        org.mockito.Mockito.when(player.getInventory()).thenReturn(inventory);
        org.mockito.Mockito.when(player.getWorld()).thenReturn(world);
        org.mockito.Mockito.when(player.getLocation()).thenReturn(location);
        org.mockito.Mockito.when(location.getDirection()).thenReturn(new org.bukkit.util.Vector(1,0,0));
        org.mockito.Mockito.when(inventory.getItemInMainHand()).thenReturn(tool);
        org.mockito.Mockito.when(tool.getAmount()).thenReturn(1);
        org.mockito.Mockito.when(tool.getType()).thenReturn(org.bukkit.Material.DIAMOND_PICKAXE);
        org.mockito.Mockito.when(tool.clone()).thenReturn(tool);
        org.mockito.Mockito.when(items.read(tool)).thenReturn(Map.of("midas",1));
        org.mockito.Mockito.when(world.getUID()).thenReturn(java.util.UUID.randomUUID());
        org.mockito.Mockito.when(world.isChunkLoaded(0,0)).thenReturn(true);
        org.mockito.Mockito.when(block.getWorld()).thenReturn(world);
        org.mockito.Mockito.when(block.getType()).thenReturn(org.bukkit.Material.STONE);
        org.mockito.Mockito.when(breaking.getPlayer()).thenReturn(player);
        org.mockito.Mockito.when(breaking.getBlock()).thenReturn(block);
        org.mockito.Mockito.when(breaking.isDropItems()).thenReturn(true);
        org.mockito.Mockito.when(dropping.getPlayer()).thenReturn(player);
        org.mockito.Mockito.when(dropping.getBlock()).thenReturn(block);
        org.mockito.Mockito.when(dropping.getBlockState()).thenReturn(blockState);
        org.mockito.Mockito.when(blockState.getType()).thenReturn(org.bukkit.Material.STONE);
        org.mockito.Mockito.when(dropping.getItems()).thenReturn(List.of());
        listener.onBlockBreak(breaking); assertEquals(1,tasks.size());
        listener.drops(dropping); tasks.removeFirst().run();
        org.mockito.Mockito.verify(items,org.mockito.Mockito.times(1)).read(tool);
    }
    @Test void listenerUsesOneReadAndRechecksPoliciesOnDeferredPaths() throws Exception {
        var text=Files.readString(Path.of("src/main/java/ru/cherdakmd/chrdkenchants/ToolEffectsListener.java"));
        assertEquals(1,text.split("plugin\\.items\\(\\)\\.read\\(",-1).length-1);
        assertTrue(text.contains("Map.copyOf(plugin.items().read(tool))"));
        assertTrue(text.contains("source.enchants, \"veinminer\""));
        assertTrue(text.contains("source.enchants, \"autosmelt\""));
        assertTrue(text.contains("source.enchants, \"midas\""));
        assertTrue(text.contains("source.generation == plugin.sourceGeneration()"));
        assertTrue(text.contains("PveEquipment.same(source.tool"));
    }
}
