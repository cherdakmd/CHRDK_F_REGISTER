package ru.cherdakmd.chrdkregister;

import java.util.Objects;
import java.util.Set;

/**
 * Internal experimental observation of AccessManager's actual VK factor and
 * queued writes. Not a web login, delivery mechanism, or addon API. The owner
 * must call begin before scheduling every VK state write and end after it stops.
 */
final class ExperimentalVkGate {
    private final VkSecondFactor factor;
    private final Set<String> pending;
    private long generation;
    private boolean uncertain;
    ExperimentalVkGate(VkSecondFactor factor,Set<String> pending) {
        this.factor=Objects.requireNonNull(factor); this.pending=Objects.requireNonNull(pending);
    }
    static final class Change {
        private final ExperimentalVkGate owner;
        private final String name;
        private boolean ended;
        private Change(ExperimentalVkGate owner,String name) { this.owner=owner; this.name=name; }
    }
    static final class Clear {
        private final ExperimentalVkGate owner;
        private final String name;
        private final long generation;
        private final VkSecondFactor.ExperimentalWebClear factor;
        private Clear(ExperimentalVkGate owner,String name,long generation,VkSecondFactor.ExperimentalWebClear factor) {
            this.owner=owner; this.name=name; this.generation=generation; this.factor=factor;
        }
        @Override public String toString() { return "ExperimentalVkClear[redacted]"; }
    }
    /** Short in-memory operation, before the async write is enqueued. */
    synchronized Change begin(String name) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}")) return null;
        String key=VkSecondFactor.key(name);
        if (!pending.add(key)) return null;
        // Saturation denies future observations but must not stop game VK changes.
        if (generation!=Long.MAX_VALUE) generation++;
        return new Change(this,key);
    }
    synchronized void end(Change change) {
        if (change==null || change.owner!=this || change.ended) return;
        change.ended=true; pending.remove(change.name);
    }
    synchronized void schedulingFailed(Change change) {
        // The scheduler may have accepted work before throwing: never infer safety.
        // Keep the game pending flag until the task itself ends; if none was queued,
        // the conservative block lasts until restart, as it did before this observer.
        if (change!=null && change.owner==this) uncertain=true;
    }
    Clear snapshot(String name) {
        final long observed;
        final VkSecondFactor.ExperimentalWebClear clear;
        synchronized (this) {
            if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || uncertain || generation==Long.MAX_VALUE || pending.contains(VkSecondFactor.key(name))) return null;
            clear=factor.experimentalWebClear(name); observed=generation;
            if (clear==null) return null;
        }
        // This can perform disk I/O: never hold the game-facing queue lock here.
        if (!factor.experimentalWebFileIntact()) return null;
        synchronized (this) {
            if (uncertain || observed!=generation || generation==Long.MAX_VALUE || pending.contains(VkSecondFactor.key(name))
                    || !factor.experimentalWebClearValid(clear,name)) return null;
            return new Clear(this,VkSecondFactor.key(name),generation,clear);
        }
    }
    boolean valid(Clear clear,String name) {
        synchronized (this) { if (!validInMemory(clear,name)) return false; }
        if (!factor.experimentalWebFileIntact()) return false;
        synchronized (this) { return validInMemory(clear,name); }
    }
    private boolean validInMemory(Clear clear,String name) {
        return clear!=null && clear.owner==this && name!=null && name.matches("[A-Za-z0-9_]{1,16}")
                && clear.name.equals(VkSecondFactor.key(name)) && !uncertain && generation!=Long.MAX_VALUE
                && clear.generation==generation && !pending.contains(clear.name)
                && factor.experimentalWebClearValid(clear.factor,name);
    }
}
