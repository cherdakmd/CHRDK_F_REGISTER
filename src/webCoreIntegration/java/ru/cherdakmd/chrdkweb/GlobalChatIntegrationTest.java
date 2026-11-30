package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.GlobalChatTestBridge;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Offline integration only. Mocks do not simulate Bukkit's actual event dispatch or delivery. */
class GlobalChatIntegrationTest {
    private static final class Event {
        final AsyncChatEvent value = mock(AsyncChatEvent.class);
        final Player player = mock(Player.class);
        final World world = mock(World.class);
        final Set<Audience> viewers = new HashSet<>();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicReference<Component> message;
        final AtomicReference<ChatRenderer> renderer = new AtomicReference<>(mock(ChatRenderer.class));
        Event(String text) {
            message = new AtomicReference<>(Component.text(text));
            viewers.add(player);
            when(player.getName()).thenReturn("Alice");
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            when(player.getWorld()).thenReturn(world);
            when(world.getName()).thenReturn("world");
            when(value.getPlayer()).thenReturn(player);
            when(value.message()).thenAnswer(inv -> message.get());
            when(value.renderer()).thenAnswer(inv -> renderer.get());
            doAnswer(inv -> { renderer.set(inv.getArgument(0)); return null; }).when(value).renderer(any(ChatRenderer.class));
            when(value.viewers()).thenReturn(viewers);
            when(value.isCancelled()).thenAnswer(inv -> cancelled.get());
            doAnswer(inv -> { cancelled.set(inv.getArgument(0)); return null; }).when(value).setCancelled(anyBoolean());
        }
    }
    private static String request(int port, String method, String path) throws Exception {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    @Test void coreChannelAndModerationReachReadOnlyHttpSnapshot() throws Exception {
        try (var buffer = new GlobalChatBuffer(10, Duration.ofMinutes(5));
             var bridge = new GlobalChatTestBridge((name, text) -> assertTrue(buffer.append(name, text)));
             var server = new ReadOnlyHttpServer(InetAddress.getLoopbackAddress(), 0, target -> ChatHttp.route(buffer, target))) {
            server.start();
            var global = new Event("!hello badword <b>world</b>");
            bridge.normal(global.value); bridge.monitor(global.value);
            var local = new Event("local secret");
            bridge.normal(local.value); bridge.monitor(local.value);
            String response = request(server.port(), "GET", "/api/chat");
            assertTrue(response.startsWith("HTTP/1.1 200"));
            var messages = JsonParser.parseString(response.split("\\r\\n\\r\\n", 2)[1]).getAsJsonObject().getAsJsonArray("messages");
            assertEquals(1, messages.size());
            assertEquals("Alice", messages.get(0).getAsJsonObject().get("playerName").getAsString());
            assertEquals("hello ******* <b>world</b>", messages.get(0).getAsJsonObject().get("text").getAsString());
            assertFalse(response.contains("local secret"));
            assertTrue(request(server.port(), "POST", "/api/chat").startsWith("HTTP/1.1 405"));
            assertTrue(request(server.port(), "GET", "/api/chat?extra=1").startsWith("HTTP/1.1 400"));
        }
    }
    @Test void cancellationOrChangesBeforeMonitorAreNotCopied() {
        try (var buffer = new GlobalChatBuffer(10, Duration.ofMinutes(1));
             var bridge = new GlobalChatTestBridge(buffer::append)) {
            var before = new Event("!cancel before"); before.cancelled.set(true);
            bridge.normal(before.value); bridge.monitor(before.value);
            var after = new Event("!cancel after"); bridge.normal(after.value); after.cancelled.set(true); bridge.monitor(after.value);
            var edited = new Event("!old"); bridge.normal(edited.value); edited.message.set(Component.text("!new")); bridge.monitor(edited.value);
            var audienceChanged = new Event("!viewers"); bridge.normal(audienceChanged.value); audienceChanged.viewers.clear(); bridge.monitor(audienceChanged.value);
            var rendererChanged = new Event("!renderer"); bridge.normal(rendererChanged.value); rendererChanged.renderer.set(mock(ChatRenderer.class)); bridge.monitor(rendererChanged.value);
            assertTrue(buffer.snapshot().isEmpty());
        }
    }
    @Test void unauthenticatedOrMutedGamePlayerDoesNotReachBuffer() {
        try (var buffer = new GlobalChatBuffer(10, Duration.ofMinutes(1));
             var bridge = new GlobalChatTestBridge(buffer::append)) {
            bridge.setAuthenticated(false);
            var denied = new Event("!not logged in"); bridge.normal(denied.value); bridge.monitor(denied.value);
            bridge.setAuthenticated(true); bridge.setMuted(true);
            var muted = new Event("!muted player"); bridge.normal(muted.value); bridge.monitor(muted.value);
            assertTrue(muted.cancelled.get());
            assertTrue(buffer.snapshot().isEmpty());
        }
    }
    @Test void testProvesWhyMonitorCandidatesCannotYetBePublic() {
        try (var buffer = new GlobalChatBuffer(10, Duration.ofMinutes(1));
             var bridge = new GlobalChatTestBridge(buffer::append)) {
            // Only the sender is present: there is no proof that earlier handlers left this global
            // message publicly visible. The candidate guard cannot know why the set is restricted.
            var restricted = new Event("!restricted earlier");
            bridge.normal(restricted.value); bridge.monitor(restricted.value);
            assertEquals(1, buffer.snapshot().size());
            // A later MONITOR handler could still cancel: consuming here has no way to undo publication.
            restricted.cancelled.set(true);
            assertEquals("restricted earlier", buffer.snapshot().getFirst().text());
        }
    }
}
