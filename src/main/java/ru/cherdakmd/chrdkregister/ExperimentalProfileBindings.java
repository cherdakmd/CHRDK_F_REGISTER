package ru.cherdakmd.chrdkregister;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Isolated in-memory experiment, never installed by normal startup, an addon API, or HTTP.
 * A caller must invoke confirm only after every applicable authentication factor
 * AND admission check succeeded for the connection represented by the ticket.
 * A ticket is not authentication evidence. The caller must invalidate on every
 * security/account change and synchronize publication with those changes.
 * Never use this experimental map to authenticate a web session.
 */
final class ExperimentalProfileBindings {
    private static final int MAX_ENTRIES = 4096;
    private final int capacity;
    private final Map<String, Entry> entries = new HashMap<>();
    private final Map<UUID, String> owners = new HashMap<>();
    // Conflicts fail the entire experiment closed for this instance; restart is not recovery.
    private boolean faulted;

    ExperimentalProfileBindings() { this(MAX_ENTRIES); }
    ExperimentalProfileBindings(int capacity) {
        if (capacity < 1 || capacity > MAX_ENTRIES) throw new IllegalArgumentException("invalid capacity");
        this.capacity = capacity;
    }

    // Intentionally opaque: knowledge of the name and UUID cannot manufacture a ticket.
    static final class Ticket {
        private final String key;
        private final String name;
        private final UUID id;
        private Ticket(String key, String name, UUID id) { this.key = key; this.name = name; this.id = id; }
    }

    record Identity(String name, UUID id, UUID epoch, RegistrationStore.ExperimentalGameCredential credential) {
        @Override public String toString() { return "Identity[redacted]"; }
    }
    private static final class Entry {
        private Ticket pending;
        private Identity confirmed;
    }

    /** Call only for a real connection. Supersedes older pending attempts for this name. */
    synchronized Optional<Ticket> begin(String name, UUID id) {
        if (faulted || !validName(name) || id == null) return Optional.empty();
        String key = key(name);
        Entry entry = entries.get(key);
        if (entry == null) {
            if (entries.size() >= capacity) return Optional.empty();
            entry = new Entry();
            entries.put(key, entry);
        }
        Ticket ticket = new Ticket(key, name, id);
        entry.pending = ticket;
        return Optional.of(ticket);
    }

    /** Model-only confirmation. A binding without Core evidence cannot authorize a web proof. */
    synchronized boolean confirm(Ticket ticket) { return confirm(ticket, null); }

    /** Must be called only by a trusted, fully authenticated admission path under the Core monitor. */
    synchronized boolean confirm(Ticket ticket, RegistrationStore.ExperimentalGameCredential credential) {
        if (faulted || ticket == null) return false;
        Entry entry = entries.get(ticket.key);
        if (entry == null || entry.pending != ticket) return false;
        entry.pending = null; // Every attempt is single-use, even when refused.
        Identity old = entry.confirmed;
        String owner = owners.get(ticket.id);
        if ((old != null && !old.id().equals(ticket.id)) || (owner != null && !owner.equals(ticket.key))) {
            // A conflict must not be turned into an automatic transfer or ambiguous profile.
            faulted = true;
            entries.clear();
            owners.clear();
            return false;
        }
        entry.confirmed = new Identity(ticket.name, ticket.id, UUID.randomUUID(), credential);
        owners.put(ticket.id, ticket.key);
        return true;
    }

    /** Discard an unsuccessful connection without removing an earlier confirmed binding. */
    synchronized void abandon(Ticket ticket) {
        if (faulted || ticket == null) return;
        Entry entry = entries.get(ticket.key);
        if (entry == null || entry.pending != ticket) return;
        entry.pending = null;
        if (entry.confirmed == null) entries.remove(ticket.key);
    }

    /** Both the current binding and any in-flight attempt are invalidated. */
    synchronized void invalidate(String name) {
        if (faulted || !validName(name)) return;
        String key = key(name);
        Entry entry = entries.remove(key);
        if (entry != null && entry.confirmed != null) owners.remove(entry.confirmed.id(), key);
    }

    synchronized Optional<Identity> resolve(String name) {
        if (faulted || !validName(name)) return Optional.empty();
        Entry entry = entries.get(key(name));
        return entry == null ? Optional.empty() : Optional.ofNullable(entry.confirmed);
    }

    synchronized boolean faulted() { return faulted; }
    private static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9_]{1,16}");
    }
    private static String key(String name) { return name.toLowerCase(Locale.ROOT); }
}
