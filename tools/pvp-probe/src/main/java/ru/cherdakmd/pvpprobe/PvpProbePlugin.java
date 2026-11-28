package ru.cherdakmd.pvpprobe;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Test-only plugin. It is deliberately disabled unless explicitly opted in at JVM startup. */
public final class PvpProbePlugin extends JavaPlugin {
    private final ConsentLedger consent=new ConsentLedger();
    private DamageProbe probe;

    @Override public void onEnable() {
        if (!Boolean.getBoolean("chrdk.pvp-probe")) {
            getLogger().warning("TEST PLUGIN DISABLED: requires -Dchrdk.pvp-probe=true on an isolated server.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        probe=new DamageProbe(consent, task -> getServer().getScheduler().runTask(this,task),
                getLogger()::info, System::nanoTime);
        getServer().getPluginManager().registerEvents(probe,this);
        getLogger().warning("TEST-ONLY DAMAGE PROBE ENABLED: never use with production data.");
    }

    @Override public void onDisable() { if (probe!=null) probe.close(); }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("pvpprobe") || probe==null) return false;
        if (args.length==1 && args[0].equalsIgnoreCase("accept-8-4")) {
            if (!(sender instanceof Player player) || !player.isOnline()
                    || !player.getWorld().getName().startsWith("pvp_probe_") || !player.getWorld().getPVP()) {
                sender.sendMessage("Consent requires a player in a PvP-enabled pvp_probe_ test world."); return true;
            }
            consent.grant(player.getUniqueId(),player.getWorld().getUID(),System.nanoTime());
            sender.sendMessage("Single-use consent recorded for 2 minutes: the test can deal 8 then 4 damage points. Use only disposable test data.");
            return true;
        }
        if (args.length==3 && args[0].equalsIgnoreCase("run")) {
            if (!sender.hasPermission("chrdk.pvpprobe.run")) { sender.sendMessage("No permission."); return true; }
            sender.sendMessage(probe.start(Bukkit.getPlayerExact(args[1]),Bukkit.getPlayerExact(args[2])));
            return true;
        }
        sender.sendMessage("TEST ONLY: /pvpprobe accept-8-4 consents to one 8+4 damage test; /pvpprobe run <attacker> <target> starts it after both consent. Never use on a live server.");
        return true;
    }
}
