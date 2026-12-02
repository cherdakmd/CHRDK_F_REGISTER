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
    private static final int SCHEMA = 5, MAX_BYTES = 4_000_000, MAX_TOPICS = 2000, MAX_REPLIES = 100, MAX_FEEDBACK = 2000;
    private static final int MAX_MODERATION_EVENTS = 5_000;
    private static final int MAX_LIKES = 20_000, MAX_SUBSCRIPTIONS = 10_000, MAX_SUBSCRIBERS_PER_TOPIC = 200, MAX_NOTIFICATIONS = 5_000;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final String INITIALIZED_MARKER = "CHRDK community storage 1\n";
    private final Path directory, file, marker;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private Snapshot state;
    private boolean closed;
    private int experimentalDrafts;
    // Only set while an internal, synchronous staging callback owns this monitor.
    private boolean stagingOperation;
    private Snapshot stagedSnapshot;
    // A reserved staged write prevents any other write while its file move runs.
    private StagedOperation<?> pendingWrite;
    private static final int MAX_EXPERIMENTAL_DRAFTS = 16;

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
    record Like(String targetId, String accountId) { }
    record Subscription(String topicId, String accountId) { }
    record Notification(String id, String accountId, String topicId, String replyId, String createdAt, boolean read) { }
    record Social(List<Like> likes, List<Subscription> subscriptions, List<Notification> notifications) { }
    enum ModerationAction { EDIT_TOPIC, DELETE_TOPIC, EDIT_REPLY, DELETE_REPLY, TOPIC_SETTINGS }
    // Private metadata only; no post content or credentials. Targets may have since been deleted.
    record ModerationEvent(String id, String moderatorId, String moderator, ModerationAction action,
                           String topicId, String replyId, String createdAt, Category category, Boolean closed, Boolean pinned) { }
    enum FeedbackModerationAction { REPLY, STATUS }
    // Private metadata only: ticket content is never duplicated into the audit log.
    record FeedbackModerationEvent(String id, String moderatorId, String moderator,
                                   FeedbackModerationAction action, String ticketId, String messageId,
                                   String createdAt, TicketStatus status) { }
    record Snapshot(int schema, List<Topic> topics, List<Feedback> feedback, Social social,
                    List<ModerationEvent> moderation, List<FeedbackModerationEvent> feedbackModeration) { }
    record PublicNotification(String id, String topicId, String replyId, String createdAt, boolean read) { }
    record PersonalTopicState(boolean liked, boolean subscribed) { }
    // Public representation is explicit: no feedback, account UUIDs or hidden fields.
    record PublicReply(String id, String author, String body, String createdAt, int likes) { }
    record PublicTopic(String id, String author, String title, String body, String createdAt, List<PublicReply> replies, Category category, boolean closed, boolean pinned, int likes) { }
    record PublicForum(List<PublicTopic> topics, int totalTopics) { }
    record PublicForumPage(List<PublicTopic> topics, int totalTopics, int totalMatches, int page, int pages, int pageSize) { }

    CommunityStore(Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        Files.createDirectories(this.directory);
        if (!Files.isDirectory(this.directory)) throw new IOException("Not a directory");
        restrict(this.directory, true);
        this.file = this.directory.resolve("community.json");
        this.marker = this.directory.resolve("community.initialized");
        lockChannel = FileChannel.open(this.directory.resolve("community.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        try {
            restrict(this.directory.resolve("community.lock"), false);
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("Community data already in use");
            lock = acquired;
            state = load();
            initializeStorage();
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
        var likeCounts = likeCounts();
        List<Topic> ordered = new ArrayList<>(state.topics());
        java.util.Collections.reverse(ordered);
        ordered.sort(java.util.Comparator.comparing(Topic::pinned).reversed());
        for (Topic t : ordered) {
            if (result.size() >= 50) break;
            List<PublicReply> replies = t.replies().stream().map(r -> new PublicReply(r.id(), r.author(), r.body(), r.createdAt(), likeCounts.getOrDefault(r.id(), 0))).toList();
            result.add(new PublicTopic(t.id(), t.author(), t.title(), t.body(), t.createdAt(), replies, t.category(), t.closed(), t.pinned(), likeCounts.getOrDefault(t.id(), 0)));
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
        var likeCounts = likeCounts();
        for (Topic topic : matches.subList(from,Math.min(from+ForumQuery.PAGE_SIZE,matches.size()))) {
            List<PublicReply> replies=topic.replies().stream().map(r -> new PublicReply(r.id(),r.author(),r.body(),r.createdAt(),likeCounts.getOrDefault(r.id(), 0))).toList();
            result.add(new PublicTopic(topic.id(),topic.author(),topic.title(),topic.body(),topic.createdAt(),replies,topic.category(),topic.closed(),topic.pinned(),likeCounts.getOrDefault(topic.id(), 0)));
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
        topics.add(topic); save(new Snapshot(SCHEMA, List.copyOf(topics), state.feedback(), state.social(), state.moderation(), state.feedbackModeration())); return topic.id();
    }
    /**
     * EXPERIMENT ONLY: stage one create-topic snapshot outside any Core lock.
     * A caller MUST establish its own complete authorization fence around commit;
     * checking a session before calling this method is not sufficient.
     * This is not used by HTTP or WebPlugin and does not implement that fence.
     */
    ExperimentalPublicationDraft prepareExperimentalTopic(Identity actor, Category category, String title, String body) throws IOException {
        final Snapshot expected, next;
        final String id;
        synchronized (this) {
            ensureOpen(); requireIdentity(actor); title=validText(title,120); body=validText(body,4000);
            if (category==null) throw new IllegalArgumentException("Category required");
            if (state.topics().size()>=MAX_TOPICS) throw new IOException("Forum capacity reached");
            if (experimentalDrafts>=MAX_EXPERIMENTAL_DRAFTS) throw new IOException("Draft capacity reached");
            var topics=new ArrayList<>(state.topics());
            var topic=new Topic(UUID.randomUUID().toString(),actor.accountId().toString(),actor.playerName(),title,body,
                    Instant.now().toString(),List.of(),category,false,false);
            topics.add(topic); id=topic.id(); expected=state;
            next=new Snapshot(SCHEMA,List.copyOf(topics),state.feedback(),state.social(),state.moderation(),state.feedbackModeration());
            experimentalDrafts++;
        }
        return stageExperimentalPublication(expected,next,id);
    }
    /** Stage a reply and its notifications together, outside the Core monitor.
     * Like topic drafts, this requires an external authorization fence at commit. */
    ExperimentalPublicationDraft prepareExperimentalReply(Identity actor, String topicId, String body) throws IOException {
        final Snapshot expected, next;
        final String id;
        synchronized (this) {
            ensureOpen();
            if (experimentalDrafts>=MAX_EXPERIMENTAL_DRAFTS) throw new IOException("Draft capacity reached");
            expected=state;
            ReplyUpdate update=buildReply(expected,actor,topicId,body);
            next=update.snapshot(); id=update.id();
            experimentalDrafts++;
        }
        return stageExperimentalPublication(expected,next,id);
    }
    private ExperimentalPublicationDraft stageExperimentalPublication(Snapshot expected, Snapshot next, String id) throws IOException {
        Path temporary=null; boolean success=false;
        try {
            validate(next);
            byte[] data=GSON.toJson(next).getBytes(StandardCharsets.UTF_8);
            if (data.length>MAX_BYTES) throw new IOException("Community data capacity reached");
            temporary=Files.createTempFile(directory,".community-draft-",".tmp");
            restrict(temporary,false);
            try (FileChannel channel=FileChannel.open(temporary,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer=ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            synchronized (this) { ensureOpen(); }
            var draft=new ExperimentalPublicationDraft(expected,next,temporary,id);
            success=true; return draft;
        } finally {
            if (!success) {
                try { if (temporary!=null) Files.deleteIfExists(temporary); }
                finally { synchronized (this) { experimentalDrafts--; } }
            }
        }
    }
    /** Opaque, one-shot, AutoCloseable; no public path or browser-supplied identity. */
    final class ExperimentalPublicationDraft implements AutoCloseable {
        private final Snapshot expected,next;
        private final Path temporary;
        private final String id;
        private boolean attempted, released;
        private ExperimentalPublicationDraft(Snapshot expected,Snapshot next,Path temporary,String id) {
            this.expected=expected; this.next=next; this.temporary=temporary; this.id=id;
        }
        /** Must only be called inside the caller's complete authorization fence. */
        String commit() throws IOException {
            synchronized (CommunityStore.this) {
                if (attempted || released) throw new IOException("Draft already consumed");
                attempted=true; ensureOpen();
                if (pendingWrite!=null) throw new IOException("Community write in progress");
                requireStorageFiles();
                if (state!=expected) throw new IOException("Forum changed; retry required");
                try { Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException e) { throw new IOException("Atomic storage unavailable; refusing update",e); }
                state=next; return id;
            }
        }
        @Override public void close() throws IOException {
            synchronized (CommunityStore.this) {
                if (released) return;
                released=true; experimentalDrafts--;
            }
            Files.deleteIfExists(temporary);
        }
        @Override public String toString() { return "ExperimentalPublicationDraft[redacted]"; }
    }
    /**
     * Build exactly one existing store operation against an immutable snapshot and
     * write its candidate file without holding the Core monitor. This is internal:
     * callers must recheck their session and Core authority atomically at commit.
     * Commit still performs filesystem operations, so this is NOT a nonblocking
     * production fence. A concurrent store change makes the candidate stale.
     */
    <T> StagedOperation<T> stageOperation(java.util.concurrent.Callable<T> operation) throws Exception {
        java.util.Objects.requireNonNull(operation);
        final Snapshot expected, next;
        final T result;
        synchronized (this) {
            ensureOpen();
            if (pendingWrite!=null || stagingOperation || experimentalDrafts>=MAX_EXPERIMENTAL_DRAFTS)
                throw new IOException("Draft capacity reached or nested staging");
            expected=state; stagingOperation=true; stagedSnapshot=null;
            try { result=operation.call(); next=stagedSnapshot; }
            finally { stagingOperation=false; stagedSnapshot=null; }
            experimentalDrafts++;
        }
        Path temporary=null; boolean success=false;
        try {
            if (next!=null) {
                validate(next);
                byte[] data=GSON.toJson(next).getBytes(StandardCharsets.UTF_8);
                if (data.length>MAX_BYTES) throw new IOException("Community data capacity reached");
                temporary=Files.createTempFile(directory,".community-draft-",".tmp");
                restrict(temporary,false);
                try (FileChannel channel=FileChannel.open(temporary,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer bytes=ByteBuffer.wrap(data);
                    while (bytes.hasRemaining()) if (channel.write(bytes)<=0) throw new IOException("Incomplete draft write");
                    channel.force(true);
                }
            }
            synchronized (this) { ensureOpen(); }
            var staged=new StagedOperation<T>(expected,next,temporary,result);
            success=true; return staged;
        } finally {
            if (!success) {
                try { if (temporary!=null) Files.deleteIfExists(temporary); }
                finally { synchronized (this) { experimentalDrafts--; } }
            }
        }
    }
    final class StagedOperation<T> implements AutoCloseable {
        private final Snapshot expected,next;
        private final Path temporary;
        private final T result;
        private boolean attempted,released,reserved,finishing,finished;
        private StagedOperation(Snapshot expected,Snapshot next,Path temporary,T result) {
            this.expected=expected; this.next=next; this.temporary=temporary; this.result=result;
        }
        /** Authorization must be revalidated under the caller's fence immediately before commit. */
        T commit() throws IOException {
            synchronized (CommunityStore.this) {
                if (attempted || released) throw new IOException("Draft already consumed");
                attempted=true; ensureOpen();
                if (pendingWrite!=null) throw new IOException("Community write in progress");
                if (state!=expected) throw new IOException("Community changed; retry required");
                requireStorageFiles();
                if (next!=null) {
                    try { Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException e) { throw new IOException("Atomic storage unavailable; refusing update",e); }
                    state=next;
                }
                return result;
            }
        }
        /**
         * Experimental reservation: the authorization decision linearizes here.
         * Caller MUST hold the complete Core/session/role authorization fence. This
         * method performs no filesystem operations. Changes after this point apply to
         * later operations, not this already-authorized publication.
         */
        void reserve() throws IOException {
            synchronized (CommunityStore.this) {
                if (attempted || released) throw new IOException("Draft already consumed");
                attempted=true; ensureOpen();
                if (pendingWrite!=null || state!=expected) throw new IOException("Community changed; retry required");
                reserved=true;
                pendingWrite=this;
            }
        }
        /** Runs after releasing the Core fence. No store or Core monitor is held during file I/O. */
        T finishReserved() throws IOException { return finishReserved(() -> { }); }
        // Test hook runs outside every store/Core monitor, before touching storage.
        T finishReserved(Runnable beforeStorage) throws IOException {
            java.util.Objects.requireNonNull(beforeStorage);
            synchronized (CommunityStore.this) {
                if (!reserved || released || finishing || finished) throw new IOException("Reservation unavailable");
                if (closed) {
                    if (pendingWrite==this) pendingWrite=null;
                    finished=true;
                    if (pendingWrite==null) releaseStorageLock();
                    throw new IOException("Community storage closed");
                }
                finishing=true;
            }
            boolean moved=false;
            try {
                beforeStorage.run();
                requireStorageFiles();
                if (next!=null) {
                    try { Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException e) { throw new IOException("Atomic storage unavailable; refusing update",e); }
                    moved=true;
                }
                return result;
            } finally {
                synchronized (CommunityStore.this) {
                    if (moved) state=next;
                    if (pendingWrite==this) pendingWrite=null;
                    finishing=false; finished=true;
                    if (closed && pendingWrite==null) releaseStorageLock();
                }
            }
        }
        @Override public void close() throws IOException {
            synchronized (CommunityStore.this) {
                if (released) return;
                if (finishing) throw new IOException("Reservation is being written");
                if (pendingWrite==this) pendingWrite=null;
                released=true; experimentalDrafts--;
                if (closed && pendingWrite==null) releaseStorageLock();
            }
            if (temporary!=null) Files.deleteIfExists(temporary);
        }
        @Override public String toString() { return "StagedOperation[redacted]"; }
    }
    synchronized void addReply(Identity actor, String topicId, String body) throws IOException {
        ensureOpen();
        save(buildReply(state,actor,topicId,body).snapshot());
    }
    private record ReplyUpdate(Snapshot snapshot, String id) { }
    /** Build one immutable reply + notification update from the same input snapshot. */
    private static ReplyUpdate buildReply(Snapshot source, Identity actor, String topicId, String body) throws IOException {
        requireIdentity(actor); body=validText(body,4000); requireUuid(topicId);
        var topics=new ArrayList<>(source.topics());
        for (int i=0; i<topics.size(); i++) {
            Topic t=topics.get(i);
            if (!t.id().equals(topicId)) continue;
            if (t.closed()) throw new IOException("Topic is closed");
            if (t.replies().size()>=MAX_REPLIES) throw new IOException("Topic capacity reached");
            var replies=new ArrayList<>(t.replies());
            Reply reply=new Reply(UUID.randomUUID().toString(),actor.accountId().toString(),actor.playerName(),body,Instant.now().toString());
            replies.add(reply);
            topics.set(i,new Topic(t.id(),t.authorId(),t.author(),t.title(),t.body(),t.createdAt(),List.copyOf(replies),t.category(),t.closed(),t.pinned()));
            var notifications=new ArrayList<>(source.social().notifications());
            for (Subscription sub : source.social().subscriptions()) {
                if (sub.topicId().equals(topicId) && !sub.accountId().equals(reply.authorId()))
                    notifications.add(new Notification(UUID.randomUUID().toString(),sub.accountId(),topicId,reply.id(),reply.createdAt(),false));
            }
            if (notifications.size()>MAX_NOTIFICATIONS) notifications.subList(0,notifications.size()-MAX_NOTIFICATIONS).clear();
            Social social=new Social(source.social().likes(),source.social().subscriptions(),List.copyOf(notifications));
            return new ReplyUpdate(new Snapshot(SCHEMA,List.copyOf(topics),source.feedback(),social,source.moderation(),source.feedbackModeration()),reply.id());
        }
        throw new IOException("Topic not found");
    }
    synchronized String addFeedback(Identity actor, String body) throws IOException {
        ensureOpen(); requireIdentity(actor); body = validText(body, 4000);
        if (state.feedback().size() >= MAX_FEEDBACK) throw new IOException("Feedback capacity reached");
        var items = new ArrayList<>(state.feedback());
        Feedback item = new Feedback(UUID.randomUUID().toString(), actor.accountId().toString(), actor.playerName(), body, Instant.now().toString(), TicketStatus.NEW, List.of());
        items.add(item); save(new Snapshot(SCHEMA, state.topics(), List.copyOf(items), state.social(), state.moderation(), state.feedbackModeration())); return item.id();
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
        saveForumChange(actor, ModerationAction.EDIT_TOPIC, topicId, null, null, null, null, List.copyOf(topics), state.social());
    }
    synchronized void deleteTopic(Actor actor, String topicId) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId);
        var topics = new ArrayList<>(state.topics()); int index = topicIndex(topics, topicId);
        Topic removed = topics.get(index);
        requireOwnerOrModerator(actor, removed.authorId()); topics.remove(index);
        var removedIds = new java.util.HashSet<String>();
        removedIds.add(topicId);
        removed.replies().forEach(reply -> removedIds.add(reply.id()));
        Social social = new Social(state.social().likes().stream().filter(l -> !removedIds.contains(l.targetId())).toList(),
                state.social().subscriptions().stream().filter(s -> !s.topicId().equals(topicId)).toList(),
                state.social().notifications().stream().filter(n -> !n.topicId().equals(topicId)).toList());
        saveForumChange(actor, ModerationAction.DELETE_TOPIC, topicId, null, null, null, null, List.copyOf(topics), social);
    }
    synchronized void editReply(Actor actor, String topicId, String replyId, String body) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId); requireUuid(replyId); body = validText(body, 4000);
        var topics = new ArrayList<>(state.topics()); int ti = topicIndex(topics, topicId); Topic t = topics.get(ti);
        var replies = new ArrayList<>(t.replies()); int ri = replyIndex(replies, replyId); Reply r = replies.get(ri);
        requireOwnerOrModerator(actor, r.authorId());
        replies.set(ri, new Reply(r.id(), r.authorId(), r.author(), body, r.createdAt()));
        topics.set(ti, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies), t.category(), t.closed(), t.pinned()));
        saveForumChange(actor, ModerationAction.EDIT_REPLY, topicId, replyId, null, null, null, List.copyOf(topics), state.social());
    }
    synchronized void deleteReply(Actor actor, String topicId, String replyId) throws IOException {
        ensureOpen(); requireActor(actor); requireUuid(topicId); requireUuid(replyId);
        var topics = new ArrayList<>(state.topics()); int ti = topicIndex(topics, topicId); Topic t = topics.get(ti);
        var replies = new ArrayList<>(t.replies()); int ri = replyIndex(replies, replyId);
        requireOwnerOrModerator(actor, replies.get(ri).authorId()); replies.remove(ri);
        topics.set(ti, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), List.copyOf(replies), t.category(), t.closed(), t.pinned()));
        Social social = new Social(state.social().likes().stream().filter(l -> !l.targetId().equals(replyId)).toList(),
                state.social().subscriptions(), state.social().notifications().stream().filter(n -> !n.replyId().equals(replyId)).toList());
        saveForumChange(actor, ModerationAction.DELETE_REPLY, topicId, replyId, null, null, null, List.copyOf(topics), social);
    }
    synchronized void moderateTopic(Actor actor, String topicId, Category category, boolean closed, boolean pinned) throws IOException {
        ensureOpen(); requireModerator(actor); requireUuid(topicId);
        if (category == null) throw new IllegalArgumentException("Category required");
        var topics = new ArrayList<>(state.topics()); int index = topicIndex(topics, topicId); Topic t = topics.get(index);
        topics.set(index, new Topic(t.id(), t.authorId(), t.author(), t.title(), t.body(), t.createdAt(), t.replies(), category, closed, pinned));
        saveForumChange(actor, ModerationAction.TOPIC_SETTINGS, topicId, null, category, closed, pinned, List.copyOf(topics), state.social());
    }
    /** The caller must supply currently verified moderator permissions; never return publicly. */
    synchronized String moderationAuditJson(Actor actor) throws IOException {
        ensureOpen(); requireModerator(actor);
        return GSON.toJson(state.moderation());
    }
    private void saveForumChange(Actor actor, ModerationAction action, String topicId, String replyId,
                                 Category category, Boolean closed, Boolean pinned, List<Topic> topics, Social social) throws IOException {
        List<ModerationEvent> audit=state.moderation();
        if (actor.moderator()) {
            if (audit.size() >= MAX_MODERATION_EVENTS) throw new IOException("Moderation audit capacity reached");
            var updated=new ArrayList<>(audit);
            updated.add(new ModerationEvent(UUID.randomUUID().toString(), actor.identity().accountId().toString(),
                    actor.identity().playerName(), action, topicId, replyId, Instant.now().toString(), category, closed, pinned));
            audit=List.copyOf(updated);
        }
        // Content and its audit entry share one validated, atomic snapshot replacement.
        save(new Snapshot(SCHEMA, topics, state.feedback(), social, audit, state.feedbackModeration()));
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
        Reply reply=new Reply(UUID.randomUUID().toString(), actor.identity().accountId().toString(), actor.identity().playerName(), body, Instant.now().toString());
        messages.add(reply);
        tickets.set(i, new Feedback(f.id(), f.authorId(), f.author(), f.body(), f.createdAt(), f.status(), List.copyOf(messages)));
        var audit=feedbackAudit(actor,FeedbackModerationAction.REPLY,ticketId,reply.id(),null);
        save(new Snapshot(SCHEMA, state.topics(), List.copyOf(tickets), state.social(), state.moderation(), audit));
    }
    synchronized void setTicketStatus(Actor actor, String ticketId, TicketStatus status) throws IOException {
        ensureOpen(); requireModerator(actor); requireUuid(ticketId);
        if (status == null) throw new IllegalArgumentException("Status required");
        var tickets = new ArrayList<>(state.feedback()); int i = ticketIndex(tickets, ticketId); Feedback f = tickets.get(i);
        tickets.set(i, new Feedback(f.id(), f.authorId(), f.author(), f.body(), f.createdAt(), status, f.messages()));
        var audit=feedbackAudit(actor,FeedbackModerationAction.STATUS,ticketId,null,status);
        save(new Snapshot(SCHEMA, state.topics(), List.copyOf(tickets), state.social(), state.moderation(), audit));
    }
    /** Private: only server-authorized moderators can inspect these metadata. */
    synchronized String feedbackModerationAuditJson(Actor actor) throws IOException {
        ensureOpen(); requireModerator(actor);
        return GSON.toJson(state.feedbackModeration());
    }
    private List<FeedbackModerationEvent> feedbackAudit(Actor actor,FeedbackModerationAction action,
                                                       String ticketId,String messageId,TicketStatus status) throws IOException {
        if (!actor.moderator()) return state.feedbackModeration();
        if (state.feedbackModeration().size() >= MAX_MODERATION_EVENTS) throw new IOException("Feedback moderation audit capacity reached");
        var events=new ArrayList<>(state.feedbackModeration());
        events.add(new FeedbackModerationEvent(UUID.randomUUID().toString(),actor.identity().accountId().toString(),
                actor.identity().playerName(),action,ticketId,messageId,Instant.now().toString(),status));
        return List.copyOf(events);
    }
    /** Social writes require a freshly authenticated and publication-authorized Core identity. */
    synchronized void setLiked(Identity actor, String targetId, boolean liked) throws IOException {
        ensureOpen(); requireIdentity(actor); requireUuid(targetId);
        if (!forumTargetExists(targetId)) throw new IOException("Forum item not found");
        var likes = new ArrayList<>(state.social().likes());
        Like like = new Like(targetId, actor.accountId().toString());
        boolean exists = likes.contains(like);
        if (exists == liked) return;
        if (liked) {
            if (likes.size() >= MAX_LIKES) throw new IOException("Like capacity reached");
            likes.add(like);
        } else likes.remove(like);
        Social social = new Social(List.copyOf(likes), state.social().subscriptions(), state.social().notifications());
        save(new Snapshot(SCHEMA, state.topics(), state.feedback(), social, state.moderation(), state.feedbackModeration()));
    }
    synchronized void setSubscribed(Identity actor, String topicId, boolean subscribed) throws IOException {
        ensureOpen(); requireIdentity(actor); requireUuid(topicId); topicIndex(state.topics(), topicId);
        var subs = new ArrayList<>(state.social().subscriptions());
        Subscription sub = new Subscription(topicId, actor.accountId().toString());
        boolean exists = subs.contains(sub);
        if (exists == subscribed) return;
        if (subscribed) {
            if (subs.size() >= MAX_SUBSCRIPTIONS || subs.stream().filter(s -> s.topicId().equals(topicId)).count() >= MAX_SUBSCRIBERS_PER_TOPIC)
                throw new IOException("Subscription capacity reached");
            subs.add(sub);
        } else subs.remove(sub);
        Social social = new Social(state.social().likes(), List.copyOf(subs), state.social().notifications());
        save(new Snapshot(SCHEMA, state.topics(), state.feedback(), social, state.moderation(), state.feedbackModeration()));
    }
    /** These private results are only for the verified actor, never the public forum response. */
    synchronized boolean likedBy(Identity actor, String targetId) throws IOException {
        ensureOpen(); requireIdentity(actor); requireUuid(targetId);
        if (!forumTargetExists(targetId)) throw new IOException("Forum item not found");
        return state.social().likes().contains(new Like(targetId, actor.accountId().toString()));
    }
    synchronized PersonalTopicState personalTopicState(Identity actor, String topicId) throws IOException {
        ensureOpen(); requireIdentity(actor); requireUuid(topicId); topicIndex(state.topics(), topicId);
        return new PersonalTopicState(state.social().likes().contains(new Like(topicId, actor.accountId().toString())),
                state.social().subscriptions().contains(new Subscription(topicId, actor.accountId().toString())));
    }
    synchronized String notificationsJson(Identity actor) throws IOException {
        ensureOpen(); requireIdentity(actor);
        String accountId = actor.accountId().toString();
        return GSON.toJson(state.social().notifications().stream().filter(n -> n.accountId().equals(accountId))
                .map(n -> new PublicNotification(n.id(), n.topicId(), n.replyId(), n.createdAt(), n.read())).toList());
    }
    synchronized void markNotificationRead(Identity actor, String notificationId) throws IOException {
        ensureOpen(); requireIdentity(actor); requireUuid(notificationId);
        var notifications = new ArrayList<>(state.social().notifications());
        for (int i = 0; i < notifications.size(); i++) {
            Notification n = notifications.get(i);
            if (!n.id().equals(notificationId) || !n.accountId().equals(actor.accountId().toString())) continue;
            if (n.read()) return;
            notifications.set(i, new Notification(n.id(), n.accountId(), n.topicId(), n.replyId(), n.createdAt(), true));
            Social social = new Social(state.social().likes(), state.social().subscriptions(), List.copyOf(notifications));
            save(new Snapshot(SCHEMA, state.topics(), state.feedback(), social, state.moderation(), state.feedbackModeration())); return;
        }
        throw new IOException("Notification not found");
    }
    private boolean forumTargetExists(String id) {
        for (Topic t : state.topics()) {
            if (t.id().equals(id) || t.replies().stream().anyMatch(r -> r.id().equals(id))) return true;
        }
        return false;
    }
    private java.util.Map<String, Integer> likeCounts() {
        var counts = new java.util.HashMap<String, Integer>();
        for (Like like : state.social().likes()) counts.merge(like.targetId(), 1, Integer::sum);
        return counts;
    }
    private static Social emptySocial() { return new Social(List.of(), List.of(), List.of()); }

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
        boolean hasMarker=Files.exists(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (hasMarker) requireMarker();
        if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (hasMarker) throw new IOException("Community data missing; restore a consistent backup");
            return new Snapshot(SCHEMA, List.of(), List.of(), emptySocial(), List.of(), List.of());
        }
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) throw new IOException("Invalid community file");
        try {
            Snapshot value = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Snapshot.class);
            // A current audit must never be silently discarded by changing the version number.
            if (value != null && value.schema() >= 1 && value.schema() <= 4 && value.feedbackModeration() != null)
                throw new IllegalArgumentException("Unexpected feedback audit in legacy schema");
            if (value != null && value.schema() == 1) value = migrateLegacy(value);
            else if (value != null && value.schema() == 2) value = new Snapshot(SCHEMA, value.topics(), value.feedback(), emptySocial(), List.of(), List.of());
            else if (value != null && value.schema() == 3) value = new Snapshot(SCHEMA, value.topics(), value.feedback(), value.social(), List.of(), List.of());
            else if (value != null && value.schema() == 4) value = new Snapshot(SCHEMA, value.topics(), value.feedback(), value.social(), value.moderation(), List.of());
            validate(value);
            return value;
        } catch (JsonParseException | IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid community data; refusing to start", e); }
    }
    // Schema 1 did not contain categories, flags, ticket status or messages.
    // Only migration defaults these fields; later schemas must be complete.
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
        return new Snapshot(SCHEMA, topics, feedback, emptySocial(), List.of(), List.of());
    }
    private static void validate(Snapshot value) {
        if (value == null || value.schema() != SCHEMA || value.topics() == null || value.feedback() == null || value.social() == null || value.moderation() == null || value.moderation().size() > MAX_MODERATION_EVENTS || value.feedbackModeration() == null || value.feedbackModeration().size() > MAX_MODERATION_EVENTS || value.topics().size() > MAX_TOPICS || value.feedback().size() > MAX_FEEDBACK) throw new IllegalArgumentException("Bad schema");
        Set<String> ids = new java.util.HashSet<>();
        Set<String> forumIds = new java.util.HashSet<>();
        java.util.Map<String, Set<String>> repliesByTopic = new java.util.HashMap<>();
        for (Topic t : value.topics()) {
            if (t == null || t.category() == null || t.replies() == null || t.replies().size() > MAX_REPLIES) throw new IllegalArgumentException("Bad topic");
            validateRecord(t.id(),t.authorId(),t.author(),t.createdAt(),ids); validText(t.title(),120); validText(t.body(),4000);
            forumIds.add(t.id());
            Set<String> replyIds = new java.util.HashSet<>();
            for (Reply r : t.replies()) {
                if (r == null) throw new IllegalArgumentException("Bad reply");
                validateRecord(r.id(),r.authorId(),r.author(),r.createdAt(),ids); validText(r.body(),4000);
                forumIds.add(r.id()); replyIds.add(r.id());
            }
            repliesByTopic.put(t.id(), replyIds);
        }
        for (Feedback f : value.feedback()) {
            if (f == null || f.status() == null || f.messages() == null || f.messages().size() > MAX_REPLIES) throw new IllegalArgumentException("Bad feedback");
            validateRecord(f.id(),f.authorId(),f.author(),f.createdAt(),ids); validText(f.body(),4000);
            for (Reply r : f.messages()) { if (r == null) throw new IllegalArgumentException("Bad message"); validateRecord(r.id(),r.authorId(),r.author(),r.createdAt(),ids); validText(r.body(),4000); }
        }
        Set<String> eventIds = new java.util.HashSet<>();
        for (ModerationEvent event : value.moderation()) {
            if (event == null || event.action() == null) throw new IllegalArgumentException("Bad moderation event");
            requireUuid(event.id()); requireUuid(event.moderatorId()); requireUuid(event.topicId());
            if (!eventIds.add(event.id()) || event.moderator() == null || !NAME.matcher(event.moderator()).matches())
                throw new IllegalArgumentException("Bad moderation identity");
            try { Instant.parse(event.createdAt()); } catch (RuntimeException e) { throw new IllegalArgumentException("Bad moderation time",e); }
            boolean replyAction=event.action() == ModerationAction.EDIT_REPLY || event.action() == ModerationAction.DELETE_REPLY;
            if (replyAction) requireUuid(event.replyId());
            else if (event.replyId() != null) throw new IllegalArgumentException("Bad moderation target");
            if (event.action() == ModerationAction.TOPIC_SETTINGS) {
                if (event.category() == null || event.closed() == null || event.pinned() == null) throw new IllegalArgumentException("Bad moderation settings");
            } else if (event.category() != null || event.closed() != null || event.pinned() != null) throw new IllegalArgumentException("Unexpected moderation settings");
        }
        Set<String> feedbackEventIds = new java.util.HashSet<>();
        for (FeedbackModerationEvent event : value.feedbackModeration()) {
            if (event == null || event.action() == null) throw new IllegalArgumentException("Bad feedback moderation event");
            requireUuid(event.id()); requireUuid(event.moderatorId()); requireUuid(event.ticketId());
            if (!feedbackEventIds.add(event.id()) || event.moderator() == null || !NAME.matcher(event.moderator()).matches())
                throw new IllegalArgumentException("Bad feedback moderation identity");
            try { Instant.parse(event.createdAt()); } catch (RuntimeException e) { throw new IllegalArgumentException("Bad feedback moderation time",e); }
            if (event.action() == FeedbackModerationAction.REPLY) {
                requireUuid(event.messageId());
                if (event.status() != null) throw new IllegalArgumentException("Unexpected feedback status");
            } else if (event.messageId() != null || event.status() == null) throw new IllegalArgumentException("Bad feedback status event");
        }
        Social social = value.social();
        if (social.likes() == null || social.subscriptions() == null || social.notifications() == null
                || social.likes().size() > MAX_LIKES || social.subscriptions().size() > MAX_SUBSCRIPTIONS || social.notifications().size() > MAX_NOTIFICATIONS)
            throw new IllegalArgumentException("Bad forum social data");
        Set<Like> likes = new java.util.HashSet<>();
        for (Like like : social.likes()) {
            if (like == null) throw new IllegalArgumentException("Bad like");
            requireUuid(like.targetId()); requireUuid(like.accountId());
            if (!forumIds.contains(like.targetId()) || !likes.add(like)) throw new IllegalArgumentException("Bad like target");
        }
        Set<Subscription> subscriptions = new java.util.HashSet<>();
        java.util.Map<String, Integer> subscriberCounts = new java.util.HashMap<>();
        for (Subscription subscription : social.subscriptions()) {
            if (subscription == null) throw new IllegalArgumentException("Bad subscription");
            requireUuid(subscription.topicId()); requireUuid(subscription.accountId());
            if (!repliesByTopic.containsKey(subscription.topicId()) || !subscriptions.add(subscription)
                    || subscriberCounts.merge(subscription.topicId(), 1, Integer::sum) > MAX_SUBSCRIBERS_PER_TOPIC)
                throw new IllegalArgumentException("Bad subscription target");
        }
        for (Notification notification : social.notifications()) {
            if (notification == null) throw new IllegalArgumentException("Bad notification");
            requireUuid(notification.id()); requireUuid(notification.accountId()); requireUuid(notification.topicId()); requireUuid(notification.replyId());
            if (!ids.add(notification.id()) || !repliesByTopic.getOrDefault(notification.topicId(), Set.of()).contains(notification.replyId()))
                throw new IllegalArgumentException("Bad notification target");
            try { Instant.parse(notification.createdAt()); } catch (RuntimeException e) { throw new IllegalArgumentException("Bad notification time", e); }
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
    /** Initialise the marker only after validating existing data, or writing a fresh empty snapshot.
     * Existing pre-marker installations remain readable without rewriting their schema.
     * This does not detect a rollback of both files, nor disappearance of an entire directory.
     */
    private void initializeStorage() throws IOException {
        if (Files.exists(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            requireStorageFiles();
            return;
        }
        if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) persist(state);
        try (FileChannel channel=FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            restrict(marker, false);
            ByteBuffer buffer=StandardCharsets.UTF_8.encode(INITIALIZED_MARKER);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        requireStorageFiles();
    }
    private void requireMarker() throws IOException {
        if (!Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.size(marker)!=INITIALIZED_MARKER.getBytes(StandardCharsets.UTF_8).length
                || !INITIALIZED_MARKER.equals(Files.readString(marker, StandardCharsets.UTF_8)))
            throw new IOException("Invalid community marker; restore a consistent backup");
    }
    private void requireStorageFiles() throws IOException {
        requireMarker();
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Community data missing or invalid; refusing update");
    }
    private void save(Snapshot next) throws IOException {
        if (pendingWrite!=null) throw new IOException("Community write in progress");
        if (stagingOperation) {
            if (stagedSnapshot!=null) throw new IOException("Multiple updates in one staged operation");
            stagedSnapshot=next;
            return;
        }
        requireStorageFiles();
        persist(next);
    }
    private void persist(Snapshot next) throws IOException {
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
    private void releaseStorageLock() throws IOException {
        if (lockChannel.isOpen()) { try { if (lock.isValid()) lock.release(); } finally { lockChannel.close(); } }
    }
    @Override public synchronized void close() throws IOException {
        if (!closed) { closed=true; if (pendingWrite==null) releaseStorageLock(); }
    }
}
