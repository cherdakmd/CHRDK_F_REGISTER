package ru.cherdakmd.chrdkregister;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * Test-only command-shaped handler; NOT registered in plugin.yml or lifecycle.
 * Caller supplies no code or password in command arguments. Even private game
 * messages can appear in client logs or be intercepted by other plugins; this is
 * not proven safe for production delivery. Only call on the game thread.
 */
final class ExperimentalGameLinkCodeCommand implements AutoCloseable {
    private static final long INTERVAL=Duration.ofSeconds(60).toNanos();
    private static final int MAX_KEYS=1000;
    private final ExperimentalGameWebsiteBinding game;
    private final ExperimentalSeparateWebsiteCredentials site;
    private final LongSupplier clock;
    private final Map<UUID,Long> last=new HashMap<>();
    private boolean closed;
    ExperimentalGameLinkCodeCommand(ExperimentalGameWebsiteBinding game,ExperimentalSeparateWebsiteCredentials site,LongSupplier clock) {
        this.game=Objects.requireNonNull(game); this.site=Objects.requireNonNull(site); this.clock=Objects.requireNonNull(clock);
    }
    synchronized void execute(CommandSender sender,String[] args) {
        if (closed || sender==null) return;
        if (!(sender instanceof Player player)) { sender.sendMessage("Код привязки доступен только игроку в игре."); return; }
        if (args==null || args.length!=0) {
            player.sendMessage("Используйте команду без аргументов. Не вводите пароль или код в команду."); return;
        }
        var principal=game.principalFor(player);
        if (principal==null) { player.sendMessage("Сначала полностью войдите в игровой аккаунт."); return; }
        long now=clock.getAsLong();
        var previous=last.get(principal.accountId());
        if (previous!=null && (now-previous<0 || now-previous<INTERVAL)) {
            player.sendMessage("Подождите перед повторным запросом кода."); return;
        }
        last.entrySet().removeIf(entry -> now-entry.getValue()>=INTERVAL && now-entry.getValue()>=0);
        if (last.size()>=MAX_KEYS) { player.sendMessage("Сейчас нельзя выдать код. Попробуйте позже."); return; }
        String code;
        try { code=site.issueForAuthenticatedGamePlayer(principal); }
        catch (RuntimeException unavailable) { code=null; }
        if (code==null) { player.sendMessage("Сейчас нельзя выдать код. Попробуйте позже."); return; }
        last.put(principal.accountId(),now);
        try {
            if (!player.isOnline()) { site.revokePending(principal.accountId()); return; }
            player.sendMessage("Код привязки сайта: " + code);
            player.sendMessage("Код действует до 5 минут, одноразовый. Не сообщайте его другим игрокам.");
        } catch (RuntimeException deliveryFailed) {
            site.revokePending(principal.accountId());
        }
    }
    @Override public synchronized void close() { closed=true; last.clear(); }
}
