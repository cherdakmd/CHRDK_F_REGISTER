package ru.cherdakmd.chrdkregister.api;

import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * Core-owned web identity contract for the explicitly enabled loopback-only
 * integration. No browser can create an Evidence. A game ban is not an
 * authentication failure. Moderator evidence is server-side and revocable.
 * Not a stable addon API; do not use to expose an internet-facing login.
 */
public interface CoreWebGateway {
    record Principal(UUID accountId,String playerName,long revision,UUID epoch) { }
    interface Evidence { Principal principal(); }
    /** Runs off the game thread; issuer must be an immediate in-memory operation. */
    <T> T login(String name,String password,String totp,InetAddress peer,Function<Evidence,T> issuer);
    /** Called with evidence from the server's own session, never from the client. */
    boolean valid(Evidence evidence,Principal principal);
    /** Opaque snapshot of current role and storage health, never supplied by a browser. */
    interface RoleEvidence { boolean moderator(); }
    /** Call only inside underRoleFence after authenticating the session. Null means unavailable. */
    RoleEvidence role(Principal principal);
    /** Revalidate the exact snapshot inside underRoleFence immediately before commit. */
    boolean roleValid(RoleEvidence evidence, Principal principal);
    /**
     * Loopback integration only. Serializes the callback with Core mutations.
     * Callback can block on disk; it can stall the game. A production fence is
     * needed before exposing this beyond an isolated test environment.
     */
    <T> T underCoreFence(Callable<T> operation) throws Exception;
    /** Opaque local ban snapshot; this is not a complete production ban decision. */
    interface ForumEvidence { }
    /** Called only inside underRoleFence for an authenticated principal. */
    ForumEvidence forumPermission(Principal principal);
    /** Revalidates the exact snapshot inside underRoleFence, before a local test commit. */
    boolean forumPermissionValid(ForumEvidence evidence, Principal principal);
    /** Like underCoreFence, also serializing with moderator role changes. */
    <T> T underRoleFence(Callable<T> operation) throws Exception;
}
