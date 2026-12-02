package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TotpReplayJournalTest {
    @TempDir Path directory;
    final UUID alice=UUID.randomUUID(), bob=UUID.randomUUID();

    @Test void durableHighWaterSurvivesReopenAndDoesNotContainIdentityOrSecrets() throws Exception {
        try (var journal=TotpReplayJournal.createNew(directory)) {
            assertEquals(-1, journal.lastUsed(alice));
            assertTrue(journal.advance(alice, 123));
            assertFalse(journal.advance(alice, 123));
            assertFalse(journal.advance(alice, 122));
            assertTrue(journal.advance(bob, 42));
            assertThrows(IllegalArgumentException.class, () -> journal.advance(alice, -1));
        }
        String raw=Files.readString(directory.resolve("totp-replay.log"));
        assertFalse(raw.contains(alice.toString()));
        try (var journal=TotpReplayJournal.openExisting(directory)) {
            assertEquals(123, journal.lastUsed(alice)); assertEquals(42, journal.lastUsed(bob));
            assertFalse(journal.advance(alice, 123)); assertTrue(journal.advance(alice, 124));
        }
        try (var journal=TotpReplayJournal.openExisting(directory)) { assertEquals(124, journal.lastUsed(alice)); }
    }
    @Test void cannotSilentlyReplaceMissingOrExistingJournal() throws Exception {
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
        try (var journal=TotpReplayJournal.createNew(directory)) { assertTrue(journal.advance(alice, 1)); }
        byte[] before=Files.readAllBytes(directory.resolve("totp-replay.log"));
        assertThrows(IOException.class, () -> TotpReplayJournal.createNew(directory));
        assertArrayEquals(before, Files.readAllBytes(directory.resolve("totp-replay.log")));
    }
    @Test void processLockAndConcurrentReplaysAreRejected() throws Exception {
        try (var journal=TotpReplayJournal.createNew(directory); var executor=Executors.newFixedThreadPool(8)) {
            assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
            var start=new CountDownLatch(1); var results=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0; i<8; i++) results.add(executor.submit(() -> { start.await(); return journal.advance(alice, 99); }));
            start.countDown(); int accepted=0;
            for (var result : results) if (result.get(5, TimeUnit.SECONDS)) accepted++;
            assertEquals(1, accepted);
        }
    }
    @Test void partialWritePoisonsInstanceAndCorruptTailFailsClosedAfterReopen() throws Exception {
        try (var journal=new TotpReplayJournal(directory, true, 1024, (channel, buffer) -> {
            channel.write(ByteBuffer.wrap(new byte[]{'x','y'}));
            throw new IOException("simulated write failure");
        })) {
            assertThrows(IOException.class, () -> journal.advance(alice, 1));
            assertThrows(IOException.class, () -> journal.advance(bob, 1));
            assertThrows(IOException.class, () -> journal.lastUsed(alice));
        }
        byte[] corrupt=Files.readAllBytes(directory.resolve("totp-replay.log"));
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
        assertArrayEquals(corrupt, Files.readAllBytes(directory.resolve("totp-replay.log")));
    }
    @Test void alteredOrTruncatedRecordsAreRejected() throws Exception {
        try (var journal=TotpReplayJournal.createNew(directory)) { assertTrue(journal.advance(alice, 1)); }
        var path=directory.resolve("totp-replay.log"); byte[] original=Files.readAllBytes(path);
        Files.write(path, java.util.Arrays.copyOf(original, original.length-1));
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
        String tampered=new String(original, StandardCharsets.US_ASCII).replace("|1|", "|2|");
        Files.writeString(path, tampered);
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
        Files.write(path, original, StandardOpenOption.TRUNCATE_EXISTING);
        try (var journal=TotpReplayJournal.openExisting(directory)) { assertEquals(1, journal.lastUsed(alice)); }
    }
    @Test void capacityAndMissingFilesFailClosedWithoutOverwriting() throws Exception {
        try (var journal=new TotpReplayJournal(directory, true, 256, (channel, buffer) -> {
            while (buffer.hasRemaining()) channel.write(buffer);
        })) {
            assertTrue(journal.advance(alice, 1));
            assertThrows(IOException.class, () -> journal.advance(alice, 2));
            assertThrows(IOException.class, () -> journal.lastUsed(alice));
        }
        try (var journal=TotpReplayJournal.openExisting(directory)) { assertEquals(1, journal.lastUsed(alice)); }
        Files.delete(directory.resolve("totp-replay.log"));
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
    }
    @Test void refusesJournalFileSymlink() throws Exception {
        Path original=directory.resolve("elsewhere"); Files.writeString(original, "DO NOT CHANGE");
        try { Files.createSymbolicLink(directory.resolve("totp-replay.log"), original); }
        catch (UnsupportedOperationException | java.nio.file.FileSystemException unavailable) { return; }
        assertThrows(IOException.class, () -> TotpReplayJournal.openExisting(directory));
        assertEquals("DO NOT CHANGE", Files.readString(original));
    }
    @Test void deletionWhileOpenFailsClosedEvenIfOriginalFileReturns() throws Exception {
        Path file=directory.resolve("totp-replay.log"), saved=directory.resolve("saved");
        try (var journal=TotpReplayJournal.createNew(directory)) {
            assertTrue(journal.advance(alice,1)); Files.move(file,saved);
            assertThrows(IOException.class,() -> journal.advance(alice,2));
            Files.move(saved,file); assertThrows(IOException.class,() -> journal.lastUsed(alice));
        }
        try (var journal=TotpReplayJournal.openExisting(directory)) { assertEquals(1,journal.lastUsed(alice)); }
    }
    @Test void sameSizeReplacementWhileOpenIsDetectedAndPoisonsInstance() throws Exception {
        Path file=directory.resolve("totp-replay.log"), saved=directory.resolve("saved"), replacement=directory.resolve("replacement");
        try (var journal=TotpReplayJournal.createNew(directory)) {
            assertTrue(journal.advance(alice,1)); Files.write(replacement,Files.readAllBytes(file));
            Files.move(file,saved); Files.move(replacement,file);
            assertThrows(IOException.class,() -> journal.lastUsed(alice));
            Files.delete(file); Files.move(saved,file);
            assertThrows(IOException.class,() -> journal.advance(alice,2));
        }
    }
    @Test void sameSizeInPlaceDamageIsDetectedBeforeAcceptingNextCode() throws Exception {
        Path file=directory.resolve("totp-replay.log");
        try (var journal=TotpReplayJournal.createNew(directory)) {
            assertTrue(journal.advance(alice,1)); byte[] good=Files.readAllBytes(file), bad=good.clone();
            bad[bad.length-2]^=1; Files.write(file,bad);
            assertThrows(IOException.class,() -> journal.advance(alice,2));
            Files.write(file,good); assertThrows(IOException.class,() -> journal.lastUsed(alice));
        }
    }

}
