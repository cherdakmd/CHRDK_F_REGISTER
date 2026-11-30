package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GlobalChatBufferTest {
    @Test void capacityExpiryAndImmutableSnapshot() {
        var time = new AtomicLong();
        try (var buffer = new GlobalChatBuffer(2, Duration.ofSeconds(10), time::get)) {
            assertTrue(buffer.append("Alice", "Привет"));
            time.set(Duration.ofSeconds(1).toNanos());
            assertTrue(buffer.append("Bob", "😀 <b>text</b>"));
            var old = buffer.snapshot();
            assertThrows(UnsupportedOperationException.class, () -> old.clear());
            assertTrue(buffer.append("Cara", "third"));
            assertEquals(2, buffer.snapshot().size());
            assertEquals("Bob", buffer.snapshot().getFirst().playerName());
            assertEquals("Alice", old.getFirst().playerName());
            time.set(Duration.ofSeconds(11).toNanos());
            assertTrue(buffer.snapshot().isEmpty());
        }
    }
    @Test void rejectsMalformedInputWithoutChangingBuffer() {
        try (var buffer = new GlobalChatBuffer(2, Duration.ofMinutes(1))) {
            assertTrue(buffer.append("Alice_1", "hello"));
            assertFalse(buffer.append(null, "hi"));
            assertFalse(buffer.append("bad name", "hi"));
            assertFalse(buffer.append("Player", null));
            assertFalse(buffer.append("Player", "  "));
            assertFalse(buffer.append("Player", "\nsecret"));
            assertFalse(buffer.append("Player", "a\u0000b"));
            assertFalse(buffer.append("Player", "\uD800"));
            assertFalse(buffer.append("Player", "\uDC00"));
            assertFalse(buffer.append("Player", "x".repeat(2049)));
            assertEquals(1, buffer.snapshot().size());
        }
    }
    @Test void counterWrapAndClose() {
        var time = new AtomicLong(Long.MAX_VALUE - 5);
        var buffer = new GlobalChatBuffer(1, Duration.ofNanos(10), time::get);
        assertTrue(buffer.append("Alice", "hello"));
        time.set(Long.MIN_VALUE + 2);
        assertEquals(1, buffer.snapshot().size());
        time.set(Long.MIN_VALUE + 4);
        assertTrue(buffer.snapshot().isEmpty());
        assertTrue(buffer.append("Alice", "again"));
        buffer.close(); buffer.close();
        assertTrue(buffer.snapshot().isEmpty());
        assertFalse(buffer.append("Alice", "after close"));
    }
    @Test void rejectsInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new GlobalChatBuffer(0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new GlobalChatBuffer(1001, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new GlobalChatBuffer(1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new GlobalChatBuffer(1, Duration.ofDays(2)));
    }
    @Test void concurrentAppendsRemainBoundedAndSnapshotsAreConsistent() throws Exception {
        try (var buffer = new GlobalChatBuffer(100, Duration.ofMinutes(1)); var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var jobs = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) {
                int thread = i;
                jobs.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < 100; j++) {
                        assertTrue(buffer.append("Player" + thread, "message " + j));
                        assertTrue(buffer.snapshot().size() <= 100);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var job : jobs) job.get(5, TimeUnit.SECONDS);
            assertEquals(100, buffer.snapshot().size());
        }
    }
}
