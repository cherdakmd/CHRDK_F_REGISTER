package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Local prototype persistence. NOT an authorization layer: no method in this class is
 * exposed to HTTP for writes. A future caller must supply a verified Core identity.
 */
final class CommunityStore implements Closeable {
    private static final Gson GSON = new Gson();
    private static final int SCHEMA = 1, MAX_BYTES = 4_000_000, MAX_TOPICS = 2000, MAX_REPLIES = 100, MAX_FEEDBACK = 2000;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private final Path directory, file;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private Snapshot state;
    private boolean closed;

    record Identity(UUID accountId, String playerName) {
        Identity { if (accountId == null || playerName == null || !NAME.matcher(playerName).matches()) throw new IllegalArgumentException("Invalid account identity"); }
    }
    record Reply(String id, String authorId, String author, String body, String createdAt) { }
    record Topic(String id, String authorId, String author, String title, String body, String createdAt, List<Reply> replies) { }
    record Feedback(String id, String authorId, String author, String body, String createdAt) { }
    record Snapshot(int schema, List<Topic> topics, List<Feedback> feedback) { }
    // Public representation is explicit: no feedback, account UUIDs or hidden fields.
    record PublicReply(String author, String body, String createdAt) { }
    record PublicTopic(String id, String author, String title, String body, String createdAt, List<PublicReply> replies) { }
    record PublicForum(List<PublicTopic> topics) { }

    CommunityStore(Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        Files.createDirectories(this.directory);
        if (!Files.isDirectory(this.directory)) throw new IOException("Not a directory");
        restrict(this.directory, true);
        this.file = this.directory.resolve("community.json");
        lockChannel = FileChannel.open(this.directory.resolve("community.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        try {
            restrict(this.directory.resolve("community.lock"), false);
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("Community data already in use");
            lock = acquired;
            state = load();
        } catch (IOException | RuntimeException error) {
            if (acquired != null) acquired.release();
            lockChannel.close();
            if (error instanceof IOException ioe) throw ioe;
            throw new IOException("Could not open community data", error);
        }
    }

    synchronized String publicJson() throws IOException {
        ensureOpen();
        List<PublicTopic> result = new ArrayList<>();
        for (int i = state.topics().size() - 1; i >= 0 && result.size() < 50; i--) {
            Topic t = state.topics().get(i);
            List<PublicReply> replies = t.replies().stream().map(r -> new PublicReply(r.author(), r.body(), r.createdAt())).toList();
            result.add(new PublicTopic(t.id(), t.author(), t.title(), t.body(), t.createdAt(), replies));
        }
        return GSON.toJson(new PublicForum(result));
    }
    synchronized String createTopic(Identity actor, String title, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); title = validText(title, 120); body = validText(body, 4000);
        if (state.topics().size() >= MAX_TOPICS) throw new IOException("Forum capacity reached");
        var topics = new ArrayList<>(state.topics());
        Topic topic = new Topic(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), title, body, Instant.now().toString(), List.of());
        topics.add(topic); save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback())); return topic.id();
    }
    synchronized void addReply(Identity actor, String topicId, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); body = validText(body, 4000); requireUuid(topicId);
        var topics = new ArrayList<>(state.topics());
        for (int i=0; i<topics.size(); i++) {
            Topic t = topics.get(i);
            if (!t.id().equals(topicId)) continue;
            if (t.replies().size() >= MAX_REPLIES) throw new IOException("Topic capacity reached");
            var replies = new ArrayList<>(t.replies());
            replies.add(new Reply(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), body, Instant.now().toString()));
            topics.set(i, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies)));
            save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback())); return;
        }
        throw new IOException("Topic not found");
    }
    synchronized String addFeedback(Identity actor, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); body = validText(body, 4000);
        if (state.feedback().size() >= MAX_FEEDBACK) throw new IOException("Feedback capacity reached");
        var items = new ArrayList<>(state.feedback());
        Feedback item = new Feedback(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), body, Instant.now().toString());
        items.add(item); save(new Snapshot(SCHEMA, state.topics(), List.copyOf(items))); return item.id();
    }
    // No read method for feedback is currently exposed through HTTP; admin UI needs authorization first.

    private Snapshot load() throws IOException {
        if (!Files.exists(file)) return new Snapshot(SCHEMA, List.of(), List.of());
        if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) throw new IOException("Invalid community file");
        try {
            Snapshot value = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Snapshot.class);
            validate(value);
            return value;
        } catch (JsonParseException | IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid community data; refusing to start", e); }
    }
    private static void validate(Snapshot value) {
        if (value == null || value.schema() != SCHEMA || value.topics() == null || value.feedback() == null || value.topics().size() > MAX_TOPICS || value.feedback().size() > MAX_FEEDBACK) throw new IllegalArgumentException("Bad schema");
        Set<String> ids = new java.util.HashSet<>();
        for (Topic t : value.topics()) {
            if (t == null || t.replies() == null || t.replies().size() > MAX_REPLIES) throw new IllegalArgumentException("Bad topic");
            validateRecord(t.id(),t.authorId(),t.author(),t.createdAt(),ids); validText(t.title(),120); validText(t.body(),4000);
            for (Reply r : t.replies()) { if (r == null) throw new IllegalArgumentException("Bad reply"); validateRecord(r.id(),r.authorId(),r.author(),r.createdAt(),ids); validText(r.body(),4000); }
        }
        for (Feedback f : value.feedback()) { if (f == null) throw new IllegalArgumentException("Bad feedback"); validateRecord(f.id(),f.authorId(),f.author(),f.createdAt(),ids); validText(f.body(),4000); }
    }
    private static void validateRecord(String id, String authorId, String author, String createdAt, Set<String> ids) {
        requireUuid(id); requireUuid(authorId);
        if (!ids.add(id) || author == null || !NAME.matcher(author).matches()) throw new IllegalArgumentException("Bad identity");
        try { Instant.parse(createdAt); } catch (RuntimeException e) { throw new IllegalArgumentException("Bad timestamp",e); }
    }
    private static void requireUuid(String value) {
        try { if (value == null || !UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("Bad UUID"); }
        catch (RuntimeException e) { throw new IllegalArgumentException("Bad UUID", e); }
    }
    private static void requireIdentity(Identity actor) { if (actor == null) throw new IllegalArgumentException("Identity required"); }
    private static String validText(String text, int max) {
        if (text == null || text.isBlank() || text.length() > max) throw new IllegalArgumentException("Text length invalid");
        for (int i=0; i<text.length(); i++) {
            char c = text.charAt(i);
            if ((Character.isISOControl(c) && c != '\n' && c != '\t') || Character.isSurrogate(c) && !(Character.isHighSurrogate(c) && i+1<text.length() && Character.isLowSurrogate(text.charAt(++i)))) throw new IllegalArgumentException("Invalid text");
        }
        return text;
    }
    private void save(Snapshot next) throws IOException {
        validate(next);
        byte[] data = GSON.toJson(next).getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_BYTES) throw new IOException("Community data capacity reached");
        Path temporary = Files.createTempFile(directory, ".community-", ".tmp");
        try {
            restrict(temporary, false);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { throw new IOException("Atomic storage unavailable; refusing update", e); }
            state = next;
        } finally { Files.deleteIfExists(temporary); }
    }
    private static void restrict(Path path, boolean directory) throws IOException {
        try {
            Set<PosixFilePermission> mode = PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------");
            Files.setPosixFilePermissions(path, mode);
        } catch (UnsupportedOperationException ignored) { /* operator must secure ACLs on non-POSIX systems */ }
    }
    private void ensureOpen() throws IOException { if (closed) throw new IOException("Community storage closed"); }
    @Override public synchronized void close() throws IOException { if (!closed) { closed=true; try { lock.release(); } finally { lockChannel.close(); } } }
}
