package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentalVkGateTest {
    @TempDir Path root;
    static final String EMPTY="{\"schema\":1,\"accounts\":{}}";
    @BeforeEach void explicitFixtureState() throws Exception {
        Files.writeString(root.resolve("vk-second-factor.json"),EMPTY);
    }
    @Test void queueStartInvalidatesPriorEvidenceEvenIfChangeNeverCommits() {
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger());
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        var other=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        var before=gate.snapshot("Alice"); assertNotNull(before);
        assertFalse(before.toString().contains("Alice")); assertTrue(gate.valid(before,"ALICE"));
        assertFalse(other.valid(before,"Alice")); assertFalse(gate.valid(before,"Bob"));
        var change=gate.begin("alice"); assertNotNull(change);
        assertNull(gate.begin("ALICE")); assertNull(gate.snapshot("Alice")); assertFalse(gate.valid(before,"Alice"));
        gate.end(change); assertFalse(gate.valid(before,"Alice"));
        var after=gate.snapshot("Alice"); assertNotNull(after);
        var newChange=gate.begin("Alice"); gate.end(change); // stale end cannot remove new in-flight write
        assertNull(gate.snapshot("Alice")); gate.end(newChange);
        assertFalse(gate.valid(after,"Alice")); assertNotNull(gate.snapshot("Alice"));
    }
    @Test void lossOrTamperingRevokesAndRestorationDoesNotReviveEvidence() throws Exception {
        var path=root.resolve("vk-second-factor.json");
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger());
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        var before=gate.snapshot("Alice"); assertNotNull(before);
        Files.delete(path);
        assertFalse(gate.valid(before,"Alice"));
        Files.writeString(path,EMPTY);
        assertFalse(gate.valid(before,"Alice")); assertNull(gate.snapshot("Alice"));
        // A clean new instance can observe the explicitly restored file, not old tokens.
        var restarted=new ExperimentalVkGate(new VkSecondFactor(root,Logger.getAnonymousLogger()),ConcurrentHashMap.newKeySet());
        assertNotNull(restarted.snapshot("Alice")); assertFalse(restarted.valid(before,"Alice"));
        Files.writeString(path,"{\"schema\":1,\"accounts\":{\"alice\":77}}");
        assertNull(restarted.snapshot("Alice"));
    }
    @Test void missingAtStartupIsNotSilentlyInitializedByLaterWrite() throws Exception {
        var path=root.resolve("vk-second-factor.json"); Files.delete(path);
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger());
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        assertFalse(factor.required("Alice")); // game behavior remains unchanged
        assertNull(gate.snapshot("Alice"));
        Files.writeString(path,EMPTY);
        assertNull(gate.snapshot("Alice"));
    }
    @Test void unreadableAndNonRegularFileAreDeniedUntilRestart() throws Exception {
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger(),(path,json) -> true,path -> { throw new java.io.IOException("offline"); });
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        assertNull(gate.snapshot("Alice"));
        var path=root.resolve("vk-second-factor.json");
        Files.delete(path); Files.createDirectory(path);
        var restarted=new ExperimentalVkGate(new VkSecondFactor(root,Logger.getAnonymousLogger()),ConcurrentHashMap.newKeySet());
        assertNull(restarted.snapshot("Alice"));
    }
    @Test void slowDiskObservationNeverHoldsGameQueueLock() throws Exception {
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger(),(path,json) -> true,path -> {
            entered.countDown();
            try { if (!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("timeout"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new java.io.IOException(e); }
            return Files.readAllBytes(path);
        });
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var observed=pool.submit(() -> gate.snapshot("Alice"));
            try {
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                var change=pool.submit(() -> gate.begin("Alice")).get(2,java.util.concurrent.TimeUnit.SECONDS);
                assertNotNull(change); gate.end(change);
            } finally { release.countDown(); }
            assertNull(observed.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertNotNull(gate.snapshot("Alice"));
        }
    }
    @Test void ambiguousSchedulerFailurePermanentlyFaultsObservation() {
        var factor=new VkSecondFactor(root,Logger.getAnonymousLogger());
        var gate=new ExperimentalVkGate(factor,ConcurrentHashMap.newKeySet());
        var before=gate.snapshot("Alice"); var change=gate.begin("Alice");
        gate.schedulingFailed(change);
        assertFalse(gate.valid(before,"Alice")); assertNull(gate.snapshot("Alice")); assertNull(gate.snapshot("Bob"));
        // Game VK changes can still be scheduled; the observer stays fail-closed.
        assertNull(gate.begin("Alice")); // uncertain scheduled work remains pending
        var next=gate.begin("Bob"); assertNotNull(next); gate.end(next); assertNull(gate.snapshot("Bob"));
    }
}
