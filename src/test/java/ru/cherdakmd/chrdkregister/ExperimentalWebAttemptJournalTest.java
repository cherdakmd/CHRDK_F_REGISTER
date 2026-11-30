package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentalWebAttemptJournalTest {
    @TempDir Path dir;
    static final long NOW=1_800_000_000_000L;
    final InetAddress ip=InetAddress.getByAddress(new byte[]{(byte)192,0,2,1});
    final InetAddress other=InetAddress.getByAddress(new byte[]{(byte)192,0,2,2});
    ExperimentalWebAttemptJournalTest() throws java.net.UnknownHostException { }

    @Test void accountBudgetSurvivesRestartAndCountsSuccessesEqually() throws Exception {
        try (var j=ExperimentalWebAttemptJournal.createNew(dir)) {
            for(int i=0;i<5;i++) assertTrue(j.reserve(i%2==0 ? "Alice" : "ALICE",i%2==0 ? ip : other,NOW+i));
            assertFalse(j.reserve("alice",other,NOW+5));
            assertFalse(j.reserve("Alice",ip,NOW-1));
        }
        String raw=Files.readString(dir.resolve("web-attempts.log"));
        assertFalse(raw.contains("Alice")); assertFalse(raw.contains("192.0.2.1"));
        try (var j=ExperimentalWebAttemptJournal.openExisting(dir)) {
            assertFalse(j.reserve("alice",ip,NOW+5));
            assertTrue(j.reserve("Alice",ip,NOW+600_000));
            assertFalse(j.reserve("Alice",ip,NOW+599_999));
        }
    }
    @Test void addressBudgetCannotBeBypassedByChangingNames() throws Exception {
        try (var j=ExperimentalWebAttemptJournal.createNew(dir)) {
            for(int i=0;i<20;i++) assertTrue(j.reserve("Player"+i,ip,NOW));
            assertFalse(j.reserve("Another",ip,NOW));
            assertTrue(j.reserve("Another",other,NOW));
            assertTrue(j.reserve("Another",ip,NOW+600_000));
        }
    }
    @Test void globalBudgetAppliesAcrossManyAccountsAndAddressesAfterRestart() throws Exception {
        try (var j=ExperimentalWebAttemptJournal.createNew(dir)) {
            for(int i=0;i<1000;i++) {
                var source=InetAddress.getByAddress(new byte[]{(byte)198,51,100,(byte)(i/20)});
                assertTrue(j.reserve("Player"+i,source,NOW));
            }
            assertFalse(j.reserve("Extra",other,NOW));
        }
        try (var j=ExperimentalWebAttemptJournal.openExisting(dir)) {
            assertFalse(j.reserve("Extra",other,NOW+1));
            assertTrue(j.reserve("Extra",other,NOW+600_000));
        }
    }
    @Test void parallelRequestsCannotOverspendTheBudget() throws Exception {
        try (var j=ExperimentalWebAttemptJournal.createNew(dir); var pool=Executors.newFixedThreadPool(12)) {
            assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
            var start=new CountDownLatch(1); var futures=new ArrayList<java.util.concurrent.Future<Boolean>>();
            for(int i=0;i<40;i++) futures.add(pool.submit(() -> { start.await(); return j.reserve("Alice",ip,NOW); }));
            start.countDown(); int accepted=0;
            for(var f:futures) if(f.get(10,TimeUnit.SECONDS)) accepted++;
            assertEquals(5,accepted);
        }
        try (var j=ExperimentalWebAttemptJournal.openExisting(dir)) { assertFalse(j.reserve("Alice",ip,NOW+1)); }
    }
    @Test void corruptMissingAndDuplicateFilesFailClosed() throws Exception {
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
        try (var j=ExperimentalWebAttemptJournal.createNew(dir)) { assertTrue(j.reserve("Alice",ip,NOW)); }
        Path file=dir.resolve("web-attempts.log"); byte[] original=Files.readAllBytes(file);
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.createNew(dir));
        assertArrayEquals(original,Files.readAllBytes(file));
        Files.write(file,java.util.Arrays.copyOf(original,original.length-1));
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
        String changed=new String(original,java.nio.charset.StandardCharsets.US_ASCII).replace(Long.toString(NOW),Long.toString(NOW+1));
        Files.writeString(file,changed);
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
        Files.write(file,original);
        try (var j=ExperimentalWebAttemptJournal.openExisting(dir)) { assertTrue(j.reserve("Bob",other,NOW+1)); }
    }
    @Test void partialWritePoisonsCurrentInstanceAndTailCannotReopen() throws Exception {
        try (var j=new ExperimentalWebAttemptJournal(dir,true,1024,(channel,buffer) -> {
            channel.write(ByteBuffer.wrap(new byte[]{'x','y'})); throw new IOException("simulated failure");
        })) {
            assertThrows(IOException.class,() -> j.reserve("Alice",ip,NOW));
            assertThrows(IOException.class,() -> j.reserve("Bob",other,NOW));
            assertThrows(IOException.class,j::ensureUsable);
        }
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
    }
    @Test void capacityAndSymlinksFailClosed() throws Exception {
        try (var j=new ExperimentalWebAttemptJournal(dir,true,256,(channel,buffer) -> { while(buffer.hasRemaining()) channel.write(buffer); })) {
            assertTrue(j.reserve("Alice",ip,NOW));
            assertThrows(IOException.class,() -> j.reserve("Bob",other,NOW));
            assertThrows(IOException.class,j::ensureUsable);
        }
        Path file=dir.resolve("web-attempts.log"); Files.delete(file);
        Path target=dir.resolve("target"); Files.writeString(target,"untouched");
        try { Files.createSymbolicLink(file,target); }
        catch(UnsupportedOperationException | java.nio.file.FileSystemException unavailable) { return; }
        assertThrows(IOException.class,() -> ExperimentalWebAttemptJournal.openExisting(dir));
        assertEquals("untouched",Files.readString(target));
    }
}
