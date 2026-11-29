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
    private static final int SCHEMA = 2, MAX_BYTES = 4_000_000, MAX_TOPICS = 2000, MAX_REPLIES = 100, MAX_FEEDBACK = 2000;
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
    enum Category { DISCUSSION, QUESTIONS, IDEAS, BUILDS, COMPLAINTS }
    enum TicketStatus { NEW, IN_PROGRESS, CLOSED }
    // The moderator flag is trusted internal context, never accept it from a request.
    record Actor(Identity identity, boolean moderator) {
        Actor { requireIdentity(identity); }
    }
    record Topic(String id, String authorId, String author, String title, String body, String createdAt, List<Reply> replies, Category category, boolean closed, boolean pinned) { }
    record Feedback(String id, String authorId, String author, String body, String createdAt, TicketStatus status, List<Reply> messages) { }
    record Snapshot(int schema, List<Topic> topics, List<Feedback> feedback) { }
    // Public representation is explicit: no feedback, account UUIDs or hidden fields.
    record PublicReply(String id, String author, String body, String createdAt) { }
    record PublicTopic(String id, String author, String title, String body, String createdAt, List<PublicReply> replies, Category category, boolean closed, boolean pinned) { }
    record PublicForum(List<PublicTopic> topics, int totalTopics) { }
    record PublicForumPage(List<PublicTopic> topics, int totalTopics, int totalMatches, int page, int pages, int pageSize) { }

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
        List<Topic> ordered = new ArrayList<>(state.topics());
        java.util.Collections.reverse(ordered);
        ordered.sort(java.util.Comparator.comparing(Topic::pinned).reversed());
        for (Topic t : ordered) {
            if (result.size() >= 50) break;
            List<PublicReply> replies = t.replies().stream().map(r -> new PublicReply(r.id(), r.author(), r.body(), r.createdAt())).toList();
            result.add(new PublicTopic(t.id(), t.author(), t.title(), t.body(), t.createdAt(), replies, t.category(), t.closed(), t.pinned()));
        }
        return GSON.toJson(new PublicForum(result, state.topics().size()));
    }
    /** Public-only, bounded page. Querying cannot read private feedback or account IDs. */
    synchronized String publicJson(ForumQuery query) throws IOException {
        ensureOpen(); java.util.Objects.requireNonNull(query);
        String needle=query.search().toLowerCase(java.util.Locale.ROOT);
        var matches=new ArrayList<Topic>();
        for (Topic topic : state.topics()) {
            if (query.category() != null && query.category() != topic.category()) continue;
            if (!matchesSearch(topic,needle)) continue;
            matches.add(topic);
        }
        // Stable tie-breaker: newest insertion first, independent of duplicate timestamps.
        java.util.Collections.reverse(matches);
        java.util.Comparator<Topic> byDate=java.util.Comparator.comparing(t -> Instant.parse(t.createdAt()));
        java.util.Comparator<Topic> order=switch (query.sort()) {
            case RECENT -> byDate.reversed();
            case OLDEST -> byDate;
            case REPLIES -> java.util.Comparator.<Topic>comparingInt(t -> t.replies().size()).reversed().thenComparing(byDate.reversed());
        };
        matches.sort(java.util.Comparator.comparing(Topic::pinned).reversed().thenComparing(order));
        int pages=Math.max(1,(matches.size()+ForumQuery.PAGE_SIZE-1)/ForumQuery.PAGE_SIZE);
        int page=Math.min(query.page(),pages), from=(page-1)*ForumQuery.PAGE_SIZE;
        var result=new ArrayList<PublicTopic>();
        for (Topic topic : matches.subList(from,Math.min(from+ForumQuery.PAGE_SIZE,matches.size()))) {
            List<PublicReply> replies=topic.replies().stream().map(r -> new PublicReply(r.id(),r.author(),r.body(),r.createdAt())).toList();
            result.add(new PublicTopic(topic.id(),topic.author(),topic.title(),topic.body(),topic.createdAt(),replies,topic.category(),topic.closed(),topic.pinned()));
        }
        return GSON.toJson(new PublicForumPage(result,state.topics().size(),matches.size(),page,pages,ForumQuery.PAGE_SIZE));
    }
    private static boolean matchesSearch(Topic topic, String needle) {
        if (needle.isEmpty() || containsIgnoreCase(topic.title(),needle) || containsIgnoreCase(topic.body(),needle)
                || containsIgnoreCase(topic.author(),needle)) return true;
        return topic.replies().stream().anyMatch(r -> containsIgnoreCase(r.author(),needle) || containsIgnoreCase(r.body(),needle));
    }
    private static boolean containsIgnoreCase(String text, String lowerNeedle) {
        return text.toLowerCase(java.util.Locale.ROOT).contains(lowerNeedle);
    }
    synchronized String createTopic(Identity actor, String title, String body) throws IOException {
        return createTopic(actor, Category.DISCUSSION, title, body);
    }
    synchronized String createTopic(Identity actor, Category category, String title, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); title = validText(title, 120); body = validText(body, 4000);
        if (category == null) throw new IllegalArgumentException("Category required");
        if (state.topics().size() >= MAX_TOPICS) throw new IOException("Forum capacity reached");
        var topics = new ArrayList<>(state.topics());
        Topic topic = new Topic(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), title, body, Instant.now().toString(), List.of(), category, false, false);
        topics.add(topic); save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback())); return topic.id();
    }
    synchronized void addReply(Identity actor, String topicId, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); body = validText(body, 4000); requireUuid(topicId);
        var topics = new ArrayList<>(state.topics());
        for (int i=0; i<topics.size(); i++) {
            Topic t = topics.get(i);
            if (!t.id().equals(topicId)) continue;
            if (t.closed()) throw new IOException("Topic is closed");
            if (t.replies().size() >= MAX_REPLIES) throw new IOException("Topic capacity reached");
            var replies = new ArrayList<>(t.replies());
            replies.add(new Reply(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), body, Instant.now().toString()));
            topics.set(i, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies), t.category(), t.closed(), t.pinned()));
            save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback())); return;
        }
        throw new IOException("Topic not found");
    }
    synchronized String addFeedback(Identity actor, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); body = validText(body, 4000);
        if (state.feedback().size() >= MAX_FEEDBACK) throw new IOException("Feedback capacity reached");
        var items = new ArrayList<>(state.feedback());
        Feedback item = new Feedback(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), body, Instant.now().toString(), TicketStatus.NEW, List.of());
        items.add(item); save(new Snapshot(SCHEMA, state.topics(), List.copyOf(items))); return item.id();
    }
    /** These methods require an authenticated, currently authorized server-side actor.
     * They are deliberately not exposed by the read-only HTTP server. */
    synchronized void editTopic(Actor actor, String topicId, String title, String body) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId);
        title = validText(title, 120); body = validText(body, 4000);
        var topics = new ArrayList<>(state.topics());
        int index = topicIndex(topics, topicId); Topic t = topics.get(index);
        requireOwnerOrModerator(actor, t.authorId());
        topics.set(index, new Topic(t.id(), t.authorId(), t.author(), title, body, t.createdAt(), t.replies(), t.category(), t.closed(), t.pinned()));
        save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback()));
    }
    synchronized void deleteTopic(Actor actor, String topicId) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId);
        var topics = new ArrayList<>(state.topics()); int index = topicIndex(topics, topicId);
        requireOwnerOrModerator(actor, topics.get(index).authorId()); topics.remove(index);
        save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback()));
    }
    synchronized void editReply(Actor actor, String topicId, String replyId, String body) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId); requireUuid(replyId); body = validText(body, 4000);
        var topics = new ArrayList<>(state.topics()); int ti = topicIndex(topics, topicId); Topic t = topics.get(ti);
        var replies = new ArrayList<>(t.replies()); int ri = replyIndex(replies, replyId); Reply r = replies.get(ri);
        requireOwnerOrModerator(actor, r.authorId());
        replies.set(ri, new Reply(r.id(), r.authorId(), r.author(), body, r.createdAt()));
        topics.set(ti, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies), t.category(), t.closed(), t.pinned()));
        save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback()));
    }
    synchronized void deleteReply(Actor actor, String topicId, String replyId) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId); requireUuid(replyId);
        var topics = new ArrayList<>(state.topics()); int ti = topicIndex(topics, topicId); Topic t = topics.get(ti);
        var replies = new ArrayList<>(t.replies()); int ri = replyIndex(replies, replyId);
        requireOwnerOrModerator(actor, replies.get(ri).authorId()); replies.remove(ri);
        topics.set(ti, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies), t.category(), t.closed(), t.pinned()));
        save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback()));
    }
    synchronized void moderateTopic(Actor actor, String topicId, Category category, boolean closed, boolean pinned) throws IOException {
        ensureOpen(); requireModerator(actor); requireUuid(topicId);
        if (category == null) throw new IllegalArgumentException("Category required");
        var topics = new ArrayList<>(state.topics()); int index = topicIndex(topics, topicId); Topic t = topics.get(index);
        topics.set(index, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), t.replies(), category, closed, pinned));
        save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback()));
    }
    // Returned ticket JSON is private; caller must authenticate and prevent caching.
    synchronized String ticketsJson(Actor actor) throws IOException {
        ensureOpen(); requireActor(actor);
        return GSON.toJson(state.feedback().stream().filter(f -> actor.moderator() || f.authorId().equals(actor.identity().accountId().toString())).toList());
    }
    synchronized void replyToTicket(Actor actor, String ticketId, String body) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(ticketId); body = validText(body, 4000);
        var tickets = new ArrayList<>(state.feedback()); int i = ticketIndex(tickets, ticketId); Feedback f = tickets.get(i);
        requireOwnerOrModerator(actor, f.authorId());
        if (f.status() == TicketStatus.CLOSED) throw new IOException("Ticket is closed");
        if (f.messages().size() >= MAX_REPLIES) throw new IOException("Ticket capacity reached");
        var messages = new ArrayList<>(f.messages());
        messages.add(new Reply(UUID.randomUUID().toString(), actor.identity().accountId().toString(), actor.identity().playerName(), body, Instant.now().toString()));
        tickets.set(i, new Feedback(f.id(), f.authorId(), f.author(), f.body(), f.createdAt(), f.status(), List.copyOf(messages)));
        save(new Snapshot(SCHEMA, state.topics(), List.copyOf(tickets)));
    }
    synchronized void setTicketStatus(Actor actor, String ticketId, TicketStatus status) throws IOException {
        ensureOpen(); requireModerator(actor); requireUuid(ticketId);
        if (status == null) throw new IllegalArgumentException("Status required");
        var tickets = new ArrayList<>(state.feedback()); int i = ticketIndex(tickets, ticketId); Feedback f = tickets.get(i);
        tickets.set(i, new Feedback(f.id(), f.authorId(), f.author(), f.body(), f.createdAt(), status, f.messages()));
        save(new Snapshot(SCHEMA, state.topics(), List.copyOf(tickets)));
    }
    private static int topicIndex(List<Topic> items, String id) throws IOException {
        for (int i=0; i<items.size(); i++) if (items.get(i).id().equals(id)) return i;
        throw new IOException("Topic not found");
    }
    private static int replyIndex(List<Reply> items, String id) throws IOException {
        for (int i=0; i<items.size(); i++) if (items.get(i).id().equals(id)) return i;
        throw new IOException("Reply not found");
    }
    private static int ticketIndex(List<Feedback> items, String id) throws IOException {
        for (int i=0; i<items.size(); i++) if (items.get(i).id().equals(id)) return i;
        throw new IOException("Ticket not found");
    }
    private static void requireActor(Actor actor) { if (actor == null) throw new IllegalArgumentException("Actor required"); }
    private static void requireModerator(Actor actor) {
        requireActor(actor); if (!actor.moderator()) throw new SecurityException("Moderator required");
    }
    private static void requireOwnerOrModerator(Actor actor, String ownerId) {
        requireActor(actor);
        if (!actor.moderator() && !actor.identity().accountId().toString().equals(ownerId)) throw new SecurityException("Access denied");
    }

    private Snapshot load() throws IOException {
        if (!Files.exists(file)) return new Snapshot(SCHEMA, List.of(), List.of());
        if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) throw new IOException("Invalid community file");
        try {
            Snapshot value = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Snapshot.class);
            if (value != null && value.schema() == 1) value = migrateLegacy(value);
            validate(value);
            return value;
        } catch (JsonParseException | IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid community data; refusing to start", e); }
    }
    // Schema 1 did not contain categories, flags, ticket status or messages.
    // Only migration defaults these fields; schema 2 must be complete.
    private static Snapshot migrateLegacy(Snapshot old) {
        if (old.topics() == null || old.feedback() == null) throw new IllegalArgumentException("Bad legacy schema");
        List<Topic> topics = old.topics().stream().map(t -> {
            if (t == null) throw new IllegalArgumentException("Bad topic");
            return new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), t.replies(), Category.DISCUSSION, false, false);
        }).toList();
        List<Feedback> feedback = old.feedback().stream().map(f -> {
            if (f == null) throw new IllegalArgumentException("Bad feedback");
            return new Feedback(f.id(), f.authorId(), f.author(), f.body(), f.createdAt(), TicketStatus.NEW, List.of());
        }).toList();
        return new Snapshot(SCHEMA, topics, feedback);
    }
    private static void validate(Snapshot value) {
        if (value == null || value.schema() != SCHEMA || value.topics() == null || value.feedback() == null || value.topics().size() > MAX_TOPICS || value.feedback().size() > MAX_FEEDBACK) throw new IllegalArgumentException("Bad schema");
        Set<String> ids = new java.util.HashSet<>();
        for (Topic t : value.topics()) {
            if (t == null || t.category() == null || t.replies() == null || t.replies().size() > MAX_REPLIES) throw new IllegalArgumentException("Bad topic");
            validateRecord(t.id(),t.authorId(),t.author(),t.createdAt(),ids); validText(t.title(),120); validText(t.body(),4000);
            for (Reply r : t.replies()) { if (r == null) throw new IllegalArgumentException("Bad reply"); validateRecord(r.id(),r.authorId(),r.author(),r.createdAt(),ids); validText(r.body(),4000); }
        }
        for (Feedback f : value.feedback()) {
            if (f == null || f.status() == null || f.messages() == null || f.messages().size() > MAX_REPLIES) throw new IllegalArgumentException("Bad feedback");
            validateRecord(f.id(),f.authorId(),f.author(),f.createdAt(),ids); validText(f.body(),4000);
            for (Reply r : f.messages()) { if (r == null) throw new IllegalArgumentException("Bad message"); validateRecord(r.id(),r.authorId(),r.author(),r.createdAt(),ids); validText(r.body(),4000); }
        }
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
