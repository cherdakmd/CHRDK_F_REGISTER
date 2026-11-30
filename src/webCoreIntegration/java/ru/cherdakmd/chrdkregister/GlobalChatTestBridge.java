package ru.cherdakmd.chrdkregister;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TEST ONLY: deliberately unsafe event/thread-local adapter, never a production API. */
public final class GlobalChatTestBridge implements AutoCloseable {
    private final AccessManager access = mock(AccessManager.class);
    private final RegistrationStore store = mock(RegistrationStore.class);
    private final GlobalChatCandidates pending = new GlobalChatCandidates(16, Duration.ofSeconds(5), System::nanoTime);
    private final ThreadLocal<AsyncChatEvent> activeEvent = new ThreadLocal<>();
    private final ChatService chat;
    private final BiConsumer<String, String> sink;

    public GlobalChatTestBridge(BiConsumer<String, String> sink) {
        this.sink = sink;
        when(access.store()).thenReturn(store);
        when(access.getStage(any(Player.class))).thenReturn(AccessManager.PlayerStage.AUTHENTICATED);
        when(access.audit()).thenReturn(mock(AuditLog.class));
        when(store.getMute(anyString(), anyLong())).thenReturn(Optional.empty());
        YamlConfiguration config = new YamlConfiguration();
        config.set("chat.enabled", true);
        config.set("chat.default-channel", "local");
        config.set("chat.cooldown-seconds", 0);
        config.set("chat.block-duplicates", false);
        config.set("chat.anti-caps", false);
        config.set("chat.mention-highlight", false);
        config.set("chat.mention-sound", false);
        config.set("chat.chat-log.enabled", false);
        config.set("chat.filter.enabled", true);
        config.set("chat.filter.mode", "replace");
        config.set("chat.filter.words", List.of("badword"));
        config.set("chat.filter.notify-admins", false);
        chat = new ChatService(null, access, ChatConfig.fromBukkitConfig(config), mock(Messages.class), Logger.getAnonymousLogger());
        // An existing listener runs at NORMAL: the surrounding harness only correlates it with
        // a simulated later check. It is intentionally NOT a real Bukkit plugin registration.
        chat.registerGlobalChatListener("web-test-only", (name, text) -> pending.captureGlobal(activeEvent.get(), text));
    }
    public void normal(AsyncChatEvent event) {
        if (event.isCancelled()) return; // Bukkit's ignoreCancelled behavior
        activeEvent.set(event);
        try { chat.onAsyncChat(event); } finally { activeEvent.remove(); }
    }
    public void monitor(AsyncChatEvent event) {
        var candidate = pending.finish(event);
        if (candidate != null) sink.accept(candidate.playerName(), candidate.filteredText());
    }
    public void setAuthenticated(boolean value) {
        when(access.getStage(any(Player.class))).thenReturn(value ? AccessManager.PlayerStage.AUTHENTICATED : AccessManager.PlayerStage.NEEDS_LOGIN);
    }
    public void setMuted(boolean value) {
        var mute = new RegistrationStore.MuteEntry();
        mute.until = System.currentTimeMillis() + 60_000;
        when(store.getMute(anyString(), anyLong())).thenReturn(value ? Optional.of(mute) : Optional.empty());
    }
    @Override public void close() { chat.unregisterGlobalChatListener("web-test-only"); pending.close(); activeEvent.remove(); }
}
