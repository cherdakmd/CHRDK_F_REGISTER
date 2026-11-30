package ru.cherdakmd.chrdkregister;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GlobalChatCandidatesTest {
    private final AtomicLong time = new AtomicLong();
    private final AsyncChatEvent event = mock(AsyncChatEvent.class);
    private final Player player = mock(Player.class);
    private final ChatRenderer renderer = mock(ChatRenderer.class);
    private final Audience audience = mock(Audience.class);
    private final Set<Audience> viewers = new HashSet<>();

    private void setup() {
        viewers.add(audience);
        when(event.getPlayer()).thenReturn(player);
        when(player.getName()).thenReturn("Alice");
        when(event.message()).thenReturn(Component.text("!original"));
        when(event.renderer()).thenReturn(renderer);
        when(event.viewers()).thenReturn(viewers);
    }
    private GlobalChatCandidates candidates() { return new GlobalChatCandidates(2, Duration.ofSeconds(5), time::get); }

    @Test void acceptsOnlyTheSameUnchangedEventAndConsumesOnce() {
        setup();
        try (var guard = candidates()) {
            assertTrue(guard.captureGlobal(event, "moderated text"));
            assertNull(guard.finish(mock(AsyncChatEvent.class)));
            var result = guard.finish(event);
            assertNotNull(result);
            assertEquals("Alice", result.playerName());
            assertEquals("moderated text", result.filteredText());
            assertFalse(result.toString().contains("moderated text"));
            assertNull(guard.finish(event));
        }
    }
    @Test void cancellationChangesAndEmptyAudienceAreRejected() {
        setup();
        try (var guard = candidates()) {
            assertTrue(guard.captureGlobal(event, "text"));
            when(event.isCancelled()).thenReturn(true);
            assertNull(guard.finish(event));
            assertFalse(guard.captureGlobal(event, "text"));
            when(event.isCancelled()).thenReturn(false);
            assertTrue(guard.captureGlobal(event, "text"));
            when(event.message()).thenReturn(Component.text("changed"));
            assertNull(guard.finish(event));
            when(event.message()).thenReturn(Component.text("!original"));
            assertTrue(guard.captureGlobal(event, "text"));
            when(event.renderer()).thenReturn(mock(ChatRenderer.class));
            assertNull(guard.finish(event));
            when(event.renderer()).thenReturn(renderer);
            assertTrue(guard.captureGlobal(event, "text"));
            viewers.add(mock(Audience.class));
            assertNull(guard.finish(event));
            viewers.clear();
            assertFalse(guard.captureGlobal(event, "text"));
        }
    }
    @Test void rejectMalformedOrAmbiguousCaptureAndFailClosedOnErrors() {
        setup();
        try (var guard = candidates()) {
            assertFalse(guard.captureGlobal(event, "\nsecret"));
            assertFalse(guard.captureGlobal(event, "\uD800"));
            assertFalse(guard.captureGlobal(event, "x".repeat(2049)));
            assertTrue(guard.captureGlobal(event, "text"));
            assertFalse(guard.captureGlobal(event, "text"));
            assertNull(guard.finish(event));
            assertTrue(guard.captureGlobal(event, "text"));
            when(event.viewers()).thenThrow(new IllegalStateException("bad audience"));
            assertNull(guard.finish(event));
            assertFalse(guard.captureGlobal(event, "text"));
        }
    }
    @Test void expirationCapacityAndClose() {
        setup();
        var guard = new GlobalChatCandidates(1, Duration.ofSeconds(5), time::get);
        assertTrue(guard.captureGlobal(event, "text"));
        var second = mock(AsyncChatEvent.class);
        assertFalse(guard.captureGlobal(second, "text"));
        time.set(Duration.ofSeconds(5).toNanos());
        assertNull(guard.finish(event));
        assertTrue(guard.captureGlobal(event, "text"));
        guard.close(); guard.close();
        assertNull(guard.finish(event));
        assertFalse(guard.captureGlobal(event, "text"));
    }
    @Test void elapsedTimeHandlesNanoCounterWrap() {
        setup();
        time.set(Long.MAX_VALUE - 5);
        try (var guard = new GlobalChatCandidates(1, Duration.ofNanos(10), time::get)) {
            assertTrue(guard.captureGlobal(event, "text"));
            time.set(Long.MIN_VALUE + 2);
            assertNotNull(guard.finish(event));
            time.set(Long.MAX_VALUE - 5);
            assertTrue(guard.captureGlobal(event, "text"));
            time.set(Long.MIN_VALUE + 4);
            assertNull(guard.finish(event));
        }
    }
}
