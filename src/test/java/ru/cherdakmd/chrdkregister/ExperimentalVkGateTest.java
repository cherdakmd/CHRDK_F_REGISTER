package ru.cherdakmd.chrdkregister;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentalVkGateTest {
    @TempDir Path root;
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
