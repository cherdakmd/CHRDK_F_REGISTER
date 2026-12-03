package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.LocalCoreFixture;
import static org.junit.jupiter.api.Assertions.*;

/** Actual local Core and Web adapters on disposable data; not a production login test. */
class LocalWebStoreContentionIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test";
    @Test void waitingForumReservationDoesNotLockCoreAndPasswordChangeWins() throws Exception {
        runContention(false);
    }
    @Test void waitingFeedbackReservationDoesNotLockCoreAndPasswordChangeWins() throws Exception {
        runContention(true);
    }
    private void runContention(boolean feedback) throws Exception {
        var staged=new CountDownLatch(1); var locked=new CountDownLatch(1); var release=new CountDownLatch(1);
        var postingThread=new AtomicReference<Thread>();
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> {
                 staged.countDown();
                 try { if (!locked.await(15,TimeUnit.SECONDS)) throw new AssertionError("store lock timeout"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
             });
             var pool=Executors.newFixedThreadPool(3)) {
            core.ban(false);
            var login=runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",
                    "{\"name\":\"Alice\",\"password\":\"secret\",\"totp\":\"\",\"remember\":false}".getBytes(StandardCharsets.UTF_8),
                    InetAddress.getLoopbackAddress()));
            assertEquals(200,login.status());
            String cookie=login.setCookie().split(";",2)[0];
            String csrf=JsonParser.parseString(login.json()).getAsJsonObject().get("csrf").getAsString();
            var holder=pool.submit(() -> {
                if (!staged.await(15,TimeUnit.SECONDS)) throw new AssertionError("stage timeout");
                synchronized (store) {
                    locked.countDown();
                    if (!release.await(15,TimeUnit.SECONDS)) throw new AssertionError("release timeout");
                }
                return true;
            });
            var request=pool.submit(() -> {
                postingThread.set(Thread.currentThread());
                if (feedback) return runtime.feedback.post(new FeedbackActionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),
                        "application/json","{\"action\":\"create\",\"body\":\"Rejected private appeal\"}".getBytes(StandardCharsets.UTF_8))).status();
                return runtime.forum.post(new ForumActionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(csrf),
                        "application/json","{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Rejected topic\",\"body\":\"Text\"}".getBytes(StandardCharsets.UTF_8))).status();
            });
            try {
                assertTrue(locked.await(15,TimeUnit.SECONDS));
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while (postingThread.get().getState()!=Thread.State.BLOCKED && System.nanoTime()<until) Thread.yield();
                assertEquals(Thread.State.BLOCKED,postingThread.get().getState());
                var info=java.lang.management.ManagementFactory.getThreadMXBean().getThreadInfo(postingThread.get().threadId());
                assertNotNull(info); assertNotNull(info.getLockInfo());
                assertEquals(System.identityHashCode(store),info.getLockInfo().getIdentityHashCode());
                // With the old lock order this future would block until release.
                pool.submit(core::changePassword).get(10,TimeUnit.SECONDS);
            } finally { release.countDown(); }
            assertTrue(holder.get(15,TimeUnit.SECONDS));
            assertEquals(403,request.get(15,TimeUnit.SECONDS).intValue());
            String persisted=java.nio.file.Files.readString(root.resolve("community/community.json"));
            assertFalse(persisted.contains("Rejected topic"));
            assertFalse(persisted.contains("Rejected private appeal"));
        }
    }
}
