package ru.cherdakmd.chrdkregister;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Experimental observations only: this is not a web login or an addon API. */
class VkWebStateTest {
    @TempDir Path folder;
    private VkSecondFactor broker() { return new VkSecondFactor(folder, Logger.getAnonymousLogger()); }
    private VkSecondFactor.Ticket ticket(VkSecondFactor factor, VkSecondFactor.Purpose purpose, long now) {
        var session=UUID.randomUUID();
        var issued=factor.issue("Alice",session,77,purpose,now);
        assertNotNull(issued);
        factor.delivered(issued.ticket,true);
        var verified=factor.verify("Alice",session,purpose,issued.code,now+1);
        assertNotNull(verified);
        return verified;
    }
    @Test void snapshotIsBoundToNameInstanceAndGeneration() {
        var factor=broker();
        var snapshot=factor.experimentalWebClear("Alice");
        assertNotNull(snapshot);
        assertTrue(factor.experimentalWebClearValid(snapshot,"ALICE"));
        assertFalse(factor.experimentalWebClearValid(snapshot,"Bob"));
        assertFalse(broker().experimentalWebClearValid(snapshot,"Alice"));
        assertFalse(snapshot.toString().contains("Alice"));
        assertNull(factor.experimentalWebClear(null));
        assertNull(factor.experimentalWebClear("bad name"));
        assertTrue(factor.commit(ticket(factor,VkSecondFactor.Purpose.ENABLE,1000)));
        assertNull(factor.experimentalWebClear("Alice"));
        assertFalse(factor.experimentalWebClearValid(snapshot,"Alice"));
        assertTrue(factor.commit(ticket(factor,VkSecondFactor.Purpose.DISABLE,31000)));
        assertFalse(factor.experimentalWebClearValid(snapshot,"Alice"));
        assertNotNull(factor.experimentalWebClear("Alice"));
    }
    @Test void corruptedVkStoreFailsClosed() throws Exception {
        Files.writeString(folder.resolve("vk-second-factor.json"),"broken");
        var factor=broker();
        assertNull(factor.experimentalWebClear("Alice"));
    }
    @Test void concurrentWriteDeniesAndFailurePermanentlyFaultsObservation() throws Exception {
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        var factor=new VkSecondFactor(folder,Logger.getAnonymousLogger(),(file,json) -> {
            entered.countDown();
            try { if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            return false;
        });
        var snapshot=factor.experimentalWebClear("Alice"); assertNotNull(snapshot);
        var ticket=ticket(factor,VkSecondFactor.Purpose.ENABLE,1000);
        try (var executor=Executors.newSingleThreadExecutor()) {
            var result=executor.submit(() -> factor.commit(ticket));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertFalse(factor.required("Alice")); // old game state is visible while disk write runs
                assertNull(factor.experimentalWebClear("Alice"));
                assertFalse(factor.experimentalWebClearValid(snapshot,"Alice"));
            } finally { release.countDown(); }
            assertFalse(result.get(5,TimeUnit.SECONDS));
        }
        assertFalse(factor.required("Alice")); // game behaviour unchanged
        assertNull(factor.experimentalWebClear("Alice"));
        assertFalse(factor.experimentalWebClearValid(snapshot,"Alice"));
    }
    @Test void successfulWriteInvalidatesSnapshotsAndPublishesRequiredState() throws Exception {
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        var factor=new VkSecondFactor(folder,Logger.getAnonymousLogger(),(file,json) -> {
            entered.countDown();
            try {
                if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("test timed out");
                Files.writeString(file,json);
                return true;
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
              catch (java.io.IOException e) { throw new AssertionError(e); }
        });
        var alice=factor.experimentalWebClear("Alice");
        var bob=factor.experimentalWebClear("Bob");
        var ticket=ticket(factor,VkSecondFactor.Purpose.ENABLE,1000);
        try (var executor=Executors.newSingleThreadExecutor()) {
            var result=executor.submit(() -> factor.commit(ticket));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertNull(factor.experimentalWebClear("Alice"));
                assertNull(factor.experimentalWebClear("Bob"));
            } finally { release.countDown(); }
            assertTrue(result.get(5,TimeUnit.SECONDS));
        }
        assertNull(factor.experimentalWebClear("Alice"));
        assertFalse(factor.experimentalWebClearValid(alice,"Alice"));
        assertFalse(factor.experimentalWebClearValid(bob,"Bob"));
        assertNotNull(factor.experimentalWebClear("Bob"));
        assertNull(broker().experimentalWebClear("Alice"));
    }
    @Test void thrownWriterAlsoFaultsObservation() {
        var factor=new VkSecondFactor(folder,Logger.getAnonymousLogger(),(file,json) -> { throw new IllegalStateException("disk"); });
        var snapshot=factor.experimentalWebClear("Alice");
        var ticket=ticket(factor,VkSecondFactor.Purpose.ENABLE,1000);
        assertThrows(IllegalStateException.class, () -> factor.commit(ticket));
        assertNull(factor.experimentalWebClear("Alice"));
        assertFalse(factor.experimentalWebClearValid(snapshot,"Alice"));
    }
}
