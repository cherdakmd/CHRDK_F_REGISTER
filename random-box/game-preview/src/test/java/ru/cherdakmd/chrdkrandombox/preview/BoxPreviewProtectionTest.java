package ru.cherdakmd.chrdkrandombox.preview;

import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.mockito.Mockito.*;

/** Mock-based protection tests, not a Minecraft client/server integration test. */
final class BoxPreviewProtectionTest {
    private static InventoryHolder previewHolder(UUID owner) throws Exception {
        Class<?> type=Class.forName("ru.cherdakmd.chrdkrandombox.preview.BoxPreviewPlugin$PreviewHolder");
        var constructor=type.getDeclaredConstructor(UUID.class); constructor.setAccessible(true);
        return (InventoryHolder)constructor.newInstance(owner);
    }
    private static InventoryView view(InventoryHolder holder) {
        Inventory inventory=mock(Inventory.class); when(inventory.getHolder()).thenReturn(holder);
        InventoryView view=mock(InventoryView.class); when(view.getTopInventory()).thenReturn(inventory);
        return view;
    }
    @Test void cancelsClicksInBothInventoriesForPreview() throws Exception {
        var event=mock(InventoryClickEvent.class); var previewView=view(previewHolder(UUID.randomUUID()));
        when(event.getView()).thenReturn(previewView);
        var plugin=mock(BoxPreviewPlugin.class, CALLS_REAL_METHODS);
        plugin.click(event);
        verify(event).setCancelled(true);
    }
    @Test void cancelsDragAndLeavesOtherInventoriesAlone() throws Exception {
        var event=mock(InventoryDragEvent.class); var previewView=view(previewHolder(UUID.randomUUID()));
        when(event.getView()).thenReturn(previewView);
        var plugin=mock(BoxPreviewPlugin.class, CALLS_REAL_METHODS);
        plugin.drag(event); verify(event).setCancelled(true);
        var other=mock(InventoryDragEvent.class); var otherHolder=mock(InventoryHolder.class); var otherView=view(otherHolder);
        when(other.getView()).thenReturn(otherView);
        plugin.drag(other); verify(other,never()).setCancelled(anyBoolean());
    }
    @Test void wrongOwnerCannotStartAnimation() throws Exception {
        var event=mock(InventoryClickEvent.class); var previewView=view(previewHolder(UUID.randomUUID()));
        when(event.getView()).thenReturn(previewView);
        Player player=mock(Player.class); when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(event.getWhoClicked()).thenReturn(player); when(event.getRawSlot()).thenReturn(49);
        var plugin=mock(BoxPreviewPlugin.class, CALLS_REAL_METHODS); plugin.click(event);
        verify(event).setCancelled(true); verify(player,never()).hasPermission(anyString());
    }
}
