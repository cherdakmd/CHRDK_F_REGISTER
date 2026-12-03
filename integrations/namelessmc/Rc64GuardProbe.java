package ru.cherdakmd.namelessprobe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** CI-only probe: invokes the actual registered guard with a synthetic player. */
public final class Rc64GuardProbe extends JavaPlugin {
    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static Method method(Class<?> owner, String name, Class<?>... types) throws Exception {
        Method result = owner.getDeclaredMethod(name, types); result.setAccessible(true); return result;
    }
    private static void expectNameless(String label) {
        Command command=Bukkit.getServer().getCommandMap().getCommand(label);
        require(command instanceof PluginIdentifiableCommand, "No identifiable command: " + label);
        require("NamelessMC".equals(((PluginIdentifiableCommand)command).getPlugin().getName()), "Wrong owner: " + label);
    }
    private static void event(RegisteredListener listener, Player player, String command, boolean denied) throws Exception {
        var event=new PlayerCommandPreprocessEvent(player,command,new HashSet<>());
        listener.callEvent(event);
        require(event.isCancelled()==denied, "Unexpected guard decision for " + command.split(" ")[0]);
    }
    @Override public void onEnable() {
        Bukkit.getScheduler().runTask(this, () -> {
            try { runProbe(); getLogger().info("NAMLESS_RC64_GUARD_PROBE_PASS"); }
            catch (Throwable failure) { getLogger().severe("NAMLESS_RC64_GUARD_PROBE_FAILED: " + failure); }
        });
    }
    @SuppressWarnings("unchecked") private void runProbe() throws Exception {
        require(Bukkit.getPluginManager().isPluginEnabled("NamelessMC"),"NamelessMC not enabled");
        JavaPlugin core=(JavaPlugin)Bukkit.getPluginManager().getPlugin("CHRDK_Core");
        require(core!=null && core.isEnabled(),"Core not enabled");
        expectNameless("sitecheck"); expectNameless("nameless:sitecheck");
        expectNameless("site-register"); expectNameless("nameless:site-register");
        Command own=Bukkit.getServer().getCommandMap().getCommand("register");
        require(own instanceof PluginIdentifiableCommand
                && ((PluginIdentifiableCommand)own).getPlugin()==core, "CHRDK register collision");
        RegisteredListener guard=null;
        for (RegisteredListener listener : PlayerCommandPreprocessEvent.getHandlerList().getRegisteredListeners()) {
            if (listener.getPlugin()==core && listener.getListener().getClass().getName()
                    .equals("ru.cherdakmd.chrdkregister.NamelessCommandGuard")) guard=listener;
        }
        require(guard!=null,"Guard not registered");
        UUID id=UUID.randomUUID();
        Player player=(Player)Proxy.newProxyInstance(Player.class.getClassLoader(),new Class<?>[]{Player.class},(proxy,m,args)-> {
            return switch (m.getName()) {
                case "getName" -> "SyntheticAlice";
                case "getUniqueId" -> id;
                case "isOnline" -> true;
                case "getServer" -> Bukkit.getServer();
                case "getAddress" -> new InetSocketAddress("127.0.0.1",12345);
                case "equals" -> proxy==args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "SyntheticAlice";
                default -> {
                    Class<?> t=m.getReturnType();
                    if (t==boolean.class) yield false;
                    if (t==int.class) yield 0;
                    if (t==long.class) yield 0L;
                    if (t==double.class) yield 0.0d;
                    if (t==float.class) yield 0.0f;
                    yield null;
                }
            };
        });
        Object access=field(core,"accessManager"), store=field(access,"store");
        Class<?> storeType=store.getClass();
        boolean registered=(boolean)method(storeType,"registerPassword",String.class,UUID.class,String.class,String.class,long.class)
                .invoke(store,"SyntheticAlice",id,"local-ci-password","127.0.0.1",System.currentTimeMillis());
        require(registered,"Could not create disposable account");
        ((Set<UUID>)field(access,"authenticatedPlayers")).add(id); // Simulated IP-restored stage; not a real login.
        event(guard,player,"/sitecheck synthetic-code",true);
        event(guard,player,"/nameless:sitecheck synthetic-code",true);
        event(guard,player,"/site-register synthetic@example.invalid",true);
        event(guard,player,"/webverify synthetic-code",true);
        event(guard,player,"/register secret secret",false);
        Object proof=field(access,"namelessFreshLogin");
        synchronized (store) {
            require((boolean)method(storeType,"verifyPassword",String.class,String.class)
                    .invoke(store,"SyntheticAlice","local-ci-password"),"Password check failed");
            method(proof.getClass(),"passwordVerified",Player.class).invoke(proof,player);
        }
        method(proof.getClass(),"completed",Player.class).invoke(proof,player);
        event(guard,player,"/sitecheck synthetic-code",false);
        method(proof.getClass(),"clear",Player.class).invoke(proof,player);
        event(guard,player,"/sitecheck synthetic-code",true);
    }
}
