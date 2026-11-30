package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Forum action handler for authenticated HTTP transport. The HTTPS ingress supports it,
 * but WebPlugin does not register it. The production security fence is not implemented.
 * Do not expose this handler before a trusted transport, identity, rate limiting,
 * moderation/audit and a tested atomic authorization fence are available.
 */
final class ForumActionApi {
    private static final Gson JSON = new Gson();
    static final int MAX_BODY = 24_000;
    private final CommunityStore store;
    private final WebOriginPolicy origin;
    private final PublicationFence fence;
    private final ForumWriteLimiter writeLimiter;

    /**
     * Must validate the session, session-bound CSRF and current Core identity,
     * registration, prior visit, bans, forum restrictions and all required factors.
     * It must serialize revocation/security changes with the entire operation, including
     * its storage commit. It must never derive the identity or permissions from the body.
     * No production implementation currently exists; a normal check followed by a
     * callback is NOT sufficient because authorization can be revoked between them.
     */
    @FunctionalInterface interface PublicationFence {
        Result execute(String sessionToken, String csrfToken, Operation operation) throws Exception;
    }
    @FunctionalInterface interface Operation {
        Result apply(CommunityStore.Identity identity) throws IOException;
    }
    record Request(boolean secureTransport, List<String> origins, List<String> cookies,
                   List<String> csrfHeaders, String contentType, byte[] body) { }
    record Result(int status, String json) { }

    ForumActionApi(CommunityStore store, WebOriginPolicy origin, PublicationFence fence) {
        this(store,origin,fence,new ForumWriteLimiter());
    }
    ForumActionApi(CommunityStore store, WebOriginPolicy origin, PublicationFence fence, ForumWriteLimiter writeLimiter) {
        this.store=Objects.requireNonNull(store); this.origin=Objects.requireNonNull(origin);
        this.fence=Objects.requireNonNull(fence); this.writeLimiter=Objects.requireNonNull(writeLimiter);
    }

    Result post(Request request) {
        if (request == null || !origin.permits(request.secureTransport(),request.origins())) return error(403);
        String token=WebSessionCookie.extract(request.cookies());
        if (token == null || request.csrfHeaders() == null || request.csrfHeaders().size()!=1) return error(403);
        String csrf=request.csrfHeaders().getFirst();
        if (csrf == null || csrf.length()!=43) return error(403);
        if (!"application/json".equalsIgnoreCase(request.contentType())) return error(400);
        final Map<String,Object> fields;
        try { fields=parse(request.body()); }
        catch (IOException | RuntimeException e) { return error(400); }
        if (!(fields.get("action") instanceof String action) || !validFields(action,fields)) return error(400);
        try {
            Result result=fence.execute(token,csrf,identity -> perform(identity,action,fields));
            return result == null ? error(403) : result;
        } catch (SecurityException e) { return error(403); }
          catch (IllegalArgumentException e) { return error(400); }
          catch (Exception e) { return error(503); }
    }
    private Result perform(CommunityStore.Identity identity, String action, Map<String,Object> f) throws IOException {
        if (identity == null) throw new SecurityException("No identity");
        // Throttle only after the fence supplies the verified identity. Admitted
        // writes consume budget even if storage later rejects them; reads do not.
        if (!action.equals("topicState") && !action.equals("notifications")
                && !writeLimiter.allow(identity.accountId(),action.equals("create"))) return error(429);
        var actor=new CommunityStore.Actor(identity,false); // Moderation is deliberately not exposed here.
        switch (action) {
            case "create" -> {
                CommunityStore.Category category=CommunityStore.Category.valueOf((String)f.get("category"));
                return new Result(200,JSON.toJson(Map.of("ok",true,"id",store.createTopic(identity,category,(String)f.get("title"),(String)f.get("body")))));
            }
            case "reply" -> store.addReply(identity,(String)f.get("topicId"),(String)f.get("body"));
            case "editTopic" -> store.editTopic(actor,(String)f.get("topicId"),(String)f.get("title"),(String)f.get("body"));
            case "deleteTopic" -> store.deleteTopic(actor,(String)f.get("topicId"));
            case "editReply" -> store.editReply(actor,(String)f.get("topicId"),(String)f.get("replyId"),(String)f.get("body"));
            case "deleteReply" -> store.deleteReply(actor,(String)f.get("topicId"),(String)f.get("replyId"));
            case "like" -> store.setLiked(identity,(String)f.get("targetId"),(Boolean)f.get("value"));
            case "subscribe" -> store.setSubscribed(identity,(String)f.get("topicId"),(Boolean)f.get("value"));
            case "markRead" -> store.markNotificationRead(identity,(String)f.get("notificationId"));
            case "topicState" -> {
                var state=store.personalTopicState(identity,(String)f.get("topicId"));
                return new Result(200,JSON.toJson(Map.of("ok",true,"liked",state.liked(),"subscribed",state.subscribed())));
            }
            case "notifications" -> { return new Result(200,"{\"ok\":true,\"notifications\":"+store.notificationsJson(identity)+"}"); }
            default -> throw new IllegalArgumentException("Unknown action");
        }
        return new Result(200,"{\"ok\":true}");
    }
    private static boolean validFields(String action, Map<String,Object> f) {
        Set<String> keys=switch (action) {
            case "create" -> Set.of("action","category","title","body");
            case "reply" -> Set.of("action","topicId","body");
            case "editTopic" -> Set.of("action","topicId","title","body");
            case "deleteTopic", "topicState" -> Set.of("action","topicId");
            case "editReply" -> Set.of("action","topicId","replyId","body");
            case "deleteReply" -> Set.of("action","topicId","replyId");
            case "like" -> Set.of("action","targetId","value");
            case "subscribe" -> Set.of("action","topicId","value");
            case "markRead" -> Set.of("action","notificationId");
            case "notifications" -> Set.of("action");
            default -> Set.of();
        };
        if (!f.keySet().equals(keys)) return false;
        for (var entry : f.entrySet()) {
            if (entry.getKey().equals("value")) { if (!(entry.getValue() instanceof Boolean)) return false; }
            else if (!(entry.getValue() instanceof String)) return false;
        }
        return true;
    }
    static Map<String,Object> parse(byte[] body) throws IOException {
        if (body == null || body.length == 0 || body.length > MAX_BODY) throw new IllegalArgumentException();
        String text;
        try { text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString(); }
        catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException(e); }
        var result=new HashMap<String,Object>();
        try (JsonReader reader=new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            reader.beginObject();
            while (reader.hasNext()) {
                String key=reader.nextName();
                if (key.length()>32 || result.containsKey(key) || result.size()>=8) throw new IllegalArgumentException();
                JsonToken token=reader.peek();
                Object value;
                if (token==JsonToken.STRING) { value=reader.nextString(); if (((String)value).length()>4000) throw new IllegalArgumentException(); }
                else if (token==JsonToken.BOOLEAN) value=reader.nextBoolean();
                else throw new IllegalArgumentException();
                result.put(key,value);
            }
            reader.endObject();
            if (reader.peek()!=JsonToken.END_DOCUMENT) throw new IllegalArgumentException();
        }
        return result;
    }
    private static Result error(int status) { return new Result(status,"{\"ok\":false}"); }
}
