package ru.cherdakmd.chrdkweb;

import com.google.gson.Gson;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Private appeal/feedback operations, not registered by WebPlugin. A game ban is
 * not an authentication failure and must not deny this endpoint. The caller must
 * supply a real session/CSRF/Core fence that verifies current moderator rights;
 * the actor and its permissions must never be supplied by the browser. The fence
 * must serialize account and permission revocations with each operation.
 */
final class FeedbackActionApi {
    private static final Gson JSON = new Gson();
    private final CommunityStore store;
    private final WebOriginPolicy origin;
    private final AccessFence fence;
    private final ForumWriteLimiter limiter;

    @FunctionalInterface interface AccessFence {
        Result execute(String token, String csrf, Operation operation) throws Exception;
    }
    @FunctionalInterface interface Operation {
        Result apply(CommunityStore.Actor actor) throws IOException;
    }
    record Request(boolean secureTransport, List<String> origins, List<String> cookies,
                   List<String> csrfHeaders, String contentType, byte[] body) { }
    record Result(int status, String json) { }

    FeedbackActionApi(CommunityStore store, WebOriginPolicy origin, AccessFence fence) {
        this(store,origin,fence,new ForumWriteLimiter());
    }
    FeedbackActionApi(CommunityStore store, WebOriginPolicy origin, AccessFence fence, ForumWriteLimiter limiter) {
        this.store=Objects.requireNonNull(store); this.origin=Objects.requireNonNull(origin);
        this.fence=Objects.requireNonNull(fence); this.limiter=Objects.requireNonNull(limiter);
    }
    Result post(Request request) {
        if (request==null || !origin.permits(request.secureTransport(),request.origins())) return error(403);
        String token=WebSessionCookie.extract(request.cookies());
        if (token==null || request.csrfHeaders()==null || request.csrfHeaders().size()!=1) return error(403);
        String csrf=request.csrfHeaders().getFirst();
        if (csrf==null || csrf.length()!=43) return error(403);
        if (!"application/json".equalsIgnoreCase(request.contentType())) return error(400);
        final Map<String,Object> fields;
        try { fields=ForumActionApi.parse(request.body()); }
        catch (IOException | RuntimeException invalid) { return error(400); }
        if (!(fields.get("action") instanceof String action) || !validFields(action,fields)) return error(400);
        try {
            Result result=fence.execute(token,csrf,actor -> perform(actor,action,fields));
            return result==null ? error(403) : result;
        } catch (SecurityException denied) { return error(403); }
          catch (IllegalArgumentException invalid) { return error(400); }
          catch (Exception unavailable) { return error(503); }
    }
    private Result perform(CommunityStore.Actor actor,String action,Map<String,Object> fields) throws IOException {
        if (actor==null) throw new SecurityException("No identity");
        if (!action.equals("list") && !action.equals("audit") && !limiter.allow(actor.identity().accountId(),false)) return error(429);
        return switch (action) {
            case "create" -> new Result(200,JSON.toJson(Map.of("ok",true,"id",store.addFeedback(actor.identity(),(String)fields.get("body")))));
            case "reply" -> {
                store.replyToTicket(actor,(String)fields.get("ticketId"),(String)fields.get("body"));
                yield new Result(200,"{\"ok\":true}");
            }
            case "list" -> new Result(200,"{\"ok\":true,\"moderator\":"+actor.moderator()+",\"tickets\":"+store.ticketsJson(actor)+"}");
            case "audit" -> new Result(200,"{\"ok\":true,\"events\":"+store.feedbackModerationAuditJson(actor)+"}");
            case "status" -> {
                store.setTicketStatus(actor,(String)fields.get("ticketId"),CommunityStore.TicketStatus.valueOf((String)fields.get("status")));
                yield new Result(200,"{\"ok\":true}");
            }
            default -> throw new IllegalArgumentException("Unknown action");
        };
    }
    private static boolean validFields(String action,Map<String,Object> fields) {
        Set<String> keys=switch (action) {
            case "list", "audit" -> Set.of("action");
            case "create" -> Set.of("action","body");
            case "reply" -> Set.of("action","ticketId","body");
            case "status" -> Set.of("action","ticketId","status");
            default -> Set.of();
        };
        if (!fields.keySet().equals(keys)) return false;
        return fields.values().stream().allMatch(String.class::isInstance);
    }
    private static Result error(int status) { return new Result(status,"{\"ok\":false}"); }
}
