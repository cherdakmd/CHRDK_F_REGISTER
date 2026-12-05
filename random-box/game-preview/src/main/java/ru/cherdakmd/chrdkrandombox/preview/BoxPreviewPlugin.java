package ru.cherdakmd.chrdkrandombox.preview;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;
import ru.cherdakmd.chrdkrandombox.RouletteFrames;

import java.util.List;
import java.util.UUID;

/** Demo only. Never grants keys, runs an actual draw, or delivers anything. */
public final class BoxPreviewPlugin extends JavaPlugin implements Listener {
    private static final int SIZE = 54, BUTTON = 49, FIRST_REEL = 19;
    private static final List<String> FILLER = List.of("coins", "artifact", "curse", "experience", "item", "curse");
    private static final String FIXED_DEMO = "artifact";

    private static final class PreviewHolder implements InventoryHolder {
        private final UUID owner;
        private Inventory inventory;
        private boolean spinning;
        private boolean closed;
        private BukkitTask task;
        private PreviewHolder(UUID owner) { this.owner=owner; }
        @Override public @NotNull Inventory getInventory() { return inventory; }
        private void cancel() { closed=true; spinning=false; if (task!=null) { task.cancel(); task=null; } }
    }

    @Override public void onEnable() {
        getServer().getPluginManager().registerEvents(this,this);
        getLogger().warning("Только ДЕМО: ключи, деньги и награды не существуют; не ставьте на рабочий сервер.");
    }
    @Override public void onDisable() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof PreviewHolder holder) {
                holder.cancel(); player.closeInventory();
            }
        }
    }
    @Override public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!command.getName().equalsIgnoreCase("boxpreview")) return false;
        if (!(sender instanceof Player player)) { sender.sendMessage("Только игрок на тестовом сервере."); return true; }
        if (!player.hasPermission("chrdkboxpreview.use")) { player.sendMessage(Component.text("Нет доступа к демонстрации.",NamedTextColor.RED)); return true; }
        open(player); return true;
    }
    private void open(Player player) {
        var holder=new PreviewHolder(player.getUniqueId());
        holder.inventory=Bukkit.createInventory(holder,SIZE,Component.text("✦ Рандом-бокс • ДЕМО",NamedTextColor.DARK_PURPLE));
        var blank=icon(Material.BLACK_STAINED_GLASS_PANE," ",NamedTextColor.DARK_GRAY);
        for (int i=0;i<SIZE;i++) holder.inventory.setItem(i,blank);
        holder.inventory.setItem(4,icon(Material.BOOK,"ТОЛЬКО ДЕМО • Призы не выдаются",NamedTextColor.YELLOW));
        holder.inventory.setItem(13,icon(Material.HOPPER,"▼ Результат по центру ▼",NamedTextColor.GOLD));
        holder.inventory.setItem(31,icon(Material.HOPPER,"▲ Результат по центру ▲",NamedTextColor.GOLD));
        holder.inventory.setItem(BUTTON,icon(Material.ENDER_CHEST,"Запустить демонстрацию",NamedTextColor.LIGHT_PURPLE));
        render(holder,RouletteFrames.build(FIXED_DEMO,FILLER).get(0));
        player.openInventory(holder.inventory);
    }
    private static ItemStack icon(Material material, String name, NamedTextColor color) {
        var item=new ItemStack(material); ItemMeta meta=item.getItemMeta();
        if (meta!=null) { meta.displayName(Component.text(name,color)); item.setItemMeta(meta); }
        return item;
    }
    private static ItemStack decoration(String id) {
        return switch (id) {
            case "coins" -> icon(Material.GOLD_NUGGET,"Демо: монеты",NamedTextColor.GOLD);
            case "artifact" -> icon(Material.AMETHYST_SHARD,"Демо: артефакт",NamedTextColor.LIGHT_PURPLE);
            case "curse" -> icon(Material.SPIDER_EYE,"Демо: проклятие",NamedTextColor.RED);
            case "experience" -> icon(Material.EXPERIENCE_BOTTLE,"Демо: опыт",NamedTextColor.GREEN);
            default -> icon(Material.CHEST,"Демо: предмет",NamedTextColor.AQUA);
        };
    }
    private static void render(PreviewHolder holder, RouletteFrames.Frame frame) {
        for (int i=0;i<RouletteFrames.WINDOW;i++) holder.inventory.setItem(FIRST_REEL+i,decoration(frame.icons().get(i)));
    }
    private void frame(Player player, PreviewHolder holder, List<RouletteFrames.Frame> frames, int index) {
        if (holder.closed || !player.isOnline() || player.getOpenInventory().getTopInventory().getHolder()!=holder) { holder.cancel(); return; }
        render(holder,frames.get(index));
        if (index==frames.size()-1) {
            holder.spinning=false; holder.task=null;
            holder.inventory.setItem(BUTTON,icon(Material.ENDER_CHEST,"Демо завершено • приз не выдан",NamedTextColor.YELLOW));
            player.sendMessage(Component.text("Демо: призы и ключи не выдаются. Можно запустить снова.",NamedTextColor.YELLOW));
            return;
        }
        holder.task=Bukkit.getScheduler().runTaskLater(this,() -> frame(player,holder,frames,index+1),frames.get(index).delayTicks());
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof PreviewHolder holder)) return;
        // Cancel all clicks, including player-inventory shift clicks, number keys and double clicks.
        boolean previouslyCancelled=event.isCancelled();
        event.setCancelled(true);
        if (previouslyCancelled || !(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())
                || !player.hasPermission("chrdkboxpreview.use") || event.getRawSlot()!=BUTTON || holder.spinning || holder.closed) return;
        holder.spinning=true;
        holder.inventory.setItem(BUTTON,icon(Material.CLOCK,"Демо: рулетка вращается",NamedTextColor.YELLOW));
        frame(player,holder,RouletteFrames.build(FIXED_DEMO,FILLER),0);
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof PreviewHolder) event.setCancelled(true);
    }
    @EventHandler
    public void close(InventoryCloseEvent event) {
        if (event.getInventory().getHolder() instanceof PreviewHolder holder) holder.cancel();
    }
}
