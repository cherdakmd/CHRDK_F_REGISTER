package ru.cherdakmd.chrdkweb;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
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
        try (var core=new WebCoreTestBridge(root,UUID.randomUUID()); var sessions=new WebSessions(10,3)) {
            assertNull(core.login("wrong"));
            var identity=core.login("secret"); assertNotNull(identity);
            var issued=sessions.issue(principal(identity),Duration.ofHours(1));
            assertNotNull(sessions.authenticate(issued.sessionToken(),p -> check(core,p)));
            core.changePassword();
            assertNull(sessions.authenticate(issued.sessionToken(),p -> check(core,p)));
            assertNotNull(core.login("changed"));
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
