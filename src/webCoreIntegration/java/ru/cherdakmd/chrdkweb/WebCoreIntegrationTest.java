package ru.cherdakmd.chrdkweb;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebCoreTestBridge;
import static org.junit.jupiter.api.Assertions.*;

/** Real Core + actual web session class, connected only by a test fixture. */
class WebCoreIntegrationTest {
    @TempDir Path root;
    private static WebSessions.Principal principal(WebCoreTestBridge.Identity id) {
        return new WebSessions.Principal(id.id(),id.name(),id.revision(),id.epoch());
    }
    private static boolean check(WebCoreTestBridge core, WebSessions.Principal principal) {
        return core.valid(new WebCoreTestBridge.Identity(principal.accountId(),principal.playerName(),principal.securityRevision(),principal.coreEpoch()));
    }
    @Test void sessionStopsWorkingAfterPasswordChange() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3)) {
            assertNull(core.login("wrong"));
            var identity=core.login("secret"); assertNotNull(identity);
            var issued=sessions.issue(principal(identity),Duration.ofHours(1));
            assertNotNull(sessions.authenticate(issued.sessionToken(),p -> check(core,p)));
            core.changePassword();
            assertNull(sessions.authenticate(issued.sessionToken(),p -> check(core,p)));
            assertNull(core.login("changed"));
            core.confirmBinding(id); // Synthetic fresh game confirmation.
            assertNotNull(core.login("changed"));
        }
    }
    @Test void bindingRevocationAndUnauthenticatedUuidCannotAuthorizeSession() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3)) {
            var initial=sessions.issue(principal(core.login("secret")),Duration.ofHours(1));
            assertNotNull(sessions.authenticate(initial.sessionToken(),p -> check(core,p)));
            var proof=core.prepare("secret"); assertNotNull(proof);
            core.invalidateBinding();
            assertNull(sessions.authenticate(initial.sessionToken(),p -> check(core,p)));
            assertNull(core.complete(proof, identity -> sessions.issue(principal(identity),Duration.ofHours(1))));
            assertNull(core.login("secret"));
            core.confirmBinding(id); // Explicit synthetic confirmation, not an actual game login.
            assertNull(sessions.authenticate(initial.sessionToken(),p -> check(core,p)));
            var replacement=sessions.issue(principal(core.login("secret")),Duration.ofHours(1));
            core.observeUnauthenticated(UUID.randomUUID());
            assertNull(core.login("secret"));
            assertNull(sessions.authenticate(replacement.sessionToken(),p -> check(core,p)));
        }
    }
    @Test void staleProofAndFailedIssuanceCannotBeReused() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(1,1)) {
            var stale=core.prepare("secret"); assertNotNull(stale);
            core.freeze(true); core.freeze(false);
            var called=new AtomicBoolean();
            assertNull(core.complete(stale, identity -> { called.set(true); return sessions.issue(principal(identity),Duration.ofHours(1)); }));
            assertFalse(called.get());
            assertNull(core.prepare("secret"));
            core.confirmBinding(id);
            var first=core.prepare("secret");
            assertNotNull(core.complete(first, identity -> sessions.issue(principal(identity),Duration.ofHours(1))));
            assertNull(core.complete(first, identity -> sessions.issue(principal(identity),Duration.ofHours(1))));
            var full=core.prepare("secret"); assertNotNull(full);
            assertThrows(IllegalStateException.class, () -> core.complete(full, identity -> sessions.issue(principal(identity),Duration.ofHours(1))));
            assertNull(core.complete(full, identity -> sessions.issue(principal(identity),Duration.ofHours(1))));
        }
    }
    @Test void securityChangeCannotInterleaveBetweenConsumptionAndIssuance() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(2,2);
             var executor=Executors.newFixedThreadPool(2)) {
            var proof=core.prepare("secret"); assertNotNull(proof);
            var inside=new CountDownLatch(1); var release=new CountDownLatch(1); var changeStarted=new CountDownLatch(1);
            try {
                // The blocking callback is a deliberate test probe, forbidden in real integration.
                var issuance=executor.submit(() -> core.complete(proof, identity -> {
                    inside.countDown();
                    try { if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                    return sessions.issue(principal(identity),Duration.ofHours(1));
                }));
                assertTrue(inside.await(5,TimeUnit.SECONDS));
                var change=executor.submit(() -> { changeStarted.countDown(); core.changePassword(); });
                assertTrue(changeStarted.await(5,TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> change.get(250,TimeUnit.MILLISECONDS));
                release.countDown();
                var issued=issuance.get(5,TimeUnit.SECONDS); assertNotNull(issued);
                change.get(5,TimeUnit.SECONDS);
                assertNull(sessions.authenticate(issued.sessionToken(),p -> check(core,p)));
                assertNull(core.login("changed"));
                core.confirmBinding(id);
                assertNotNull(core.login("changed"));
            } finally { release.countDown(); }
        }
    }
    @Test void freezeEvenIfRevertedAndCoreRestartInvalidateOldSession() throws Exception {
        UUID id=UUID.randomUUID(); var sessions=new WebSessions(10,3);
        try (sessions) {
            WebSessions.Issued beforeRestart;
            try (var first=new WebCoreTestBridge(root,id)) {
                var beforeFreeze=sessions.issue(principal(first.login("secret")),Duration.ofHours(1));
                first.freeze(true); first.freeze(false);
                assertNull(sessions.authenticate(beforeFreeze.sessionToken(),p -> check(first,p)));
                assertNull(first.login("secret"));
                first.confirmBinding(id);
                beforeRestart=sessions.issue(principal(first.login("secret")),Duration.ofHours(1));
                assertNotNull(sessions.authenticate(beforeRestart.sessionToken(),p -> check(first,p)));
            }
            try (var second=new WebCoreTestBridge(root,id)) {
                var reloaded=second.login("secret");
                assertNotNull(reloaded);
                assertEquals(id,reloaded.id());
                assertNull(sessions.authenticate(beforeRestart.sessionToken(),p -> check(second,p)));
                var newSession=sessions.issue(principal(reloaded),Duration.ofHours(1));
                assertNotNull(sessions.authenticate(newSession.sessionToken(),p -> check(second,p)));
                assertTrue(sessions.verifyCsrf(newSession.sessionToken(),newSession.csrfToken()));
            }
        }
    }
}
