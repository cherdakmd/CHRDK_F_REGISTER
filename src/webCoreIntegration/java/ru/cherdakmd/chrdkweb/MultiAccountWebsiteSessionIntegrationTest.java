package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.MultiAccountWebsiteTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** In-process Web sessions with synthetic identities and real credential journal; not deployed. */
class MultiAccountWebsiteSessionIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test", PASSWORD="synthetic-site-password", NEW="replacement-site-password";
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10,TimeUnit.SECONDS)) throw new AssertionError("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static WebLoginApi.Result login(LoginOnlyWebRuntime runtime,String name,String password) {
        String body="{\"name\":\""+name+"\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static WebSessionApi.Request session(String cookie) {
        return new WebSessionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(),"application/json",new byte[]{'{','}'});
    }
    @Test void replacingAliceDoesNotRevokeBobEvenDuringJournalWrite() throws Exception {
        var consumed=new CountDownLatch(1); var allowHash=new CountDownLatch(1);
        var appended=new CountDownLatch(1); var allowCommit=new CountDownLatch(1);
        try (var core=new MultiAccountWebsiteTestGateway(root); var runtime=new LoginOnlyWebRuntime(core,ORIGIN);
             var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertTrue(core.bind("Alice",core.code("Alice"),PASSWORD).toCompletableFuture().get(10,TimeUnit.SECONDS));
            assertTrue(core.bind("Bob",core.code("Bob"),PASSWORD).toCompletableFuture().get(10,TimeUnit.SECONDS));
            var alice=login(runtime,"Alice",PASSWORD); var bob=login(runtime,"Bob",PASSWORD);
            assertEquals(200,alice.status()); assertEquals(200,bob.status());
            String aliceCookie=alice.setCookie().split(";",2)[0], bobCookie=bob.setCookie().split(";",2)[0];
            core.afterConsume(() -> { consumed.countDown(); await(allowHash); });
            core.afterAppend(() -> { appended.countDown(); await(allowCommit); });
            try {
                var result=pool.submit(() -> core.bind("Alice",core.code("Alice"),NEW).toCompletableFuture().get(10,TimeUnit.SECONDS));
                await(consumed);
                assertEquals(403,runtime.session.post(false,session(aliceCookie)).status());
                assertEquals(200,runtime.session.post(false,session(bobCookie)).status());
                allowHash.countDown(); await(appended);
                // Shared file is unavailable while an append is pending; Bob is denied temporarily, not revoked.
                assertEquals(503,runtime.session.post(false,session(bobCookie)).status());
                assertEquals(503,login(runtime,"Bob",PASSWORD).status());
                allowCommit.countDown(); assertTrue(result.get(10,TimeUnit.SECONDS));
                assertEquals(200,runtime.session.post(false,session(bobCookie)).status());
                assertEquals(403,runtime.session.post(false,session(aliceCookie)).status());
                assertEquals(200,login(runtime,"Alice",NEW).status());
            } finally { allowHash.countDown(); allowCommit.countDown(); }
        }
    }
    @Test void failedWriteNeverLetsOtherAccountsBypassUnfinishedMarker() throws Exception {
        try (var core=new MultiAccountWebsiteTestGateway(root); var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertTrue(core.bind("Alice",core.code("Alice"),PASSWORD).toCompletableFuture().get(10,TimeUnit.SECONDS));
            assertTrue(core.bind("Bob",core.code("Bob"),PASSWORD).toCompletableFuture().get(10,TimeUnit.SECONDS));
            var bob=login(runtime,"Bob",PASSWORD); assertEquals(200,bob.status());
            String cookie=bob.setCookie().split(";",2)[0];
            core.afterAppend(() -> { throw new IllegalStateException("synthetic write failure"); });
            assertFalse(core.bind("Alice",core.code("Alice"),NEW).toCompletableFuture().get(10,TimeUnit.SECONDS));
            assertEquals(503,runtime.session.post(false,session(cookie)).status());
            assertEquals(503,runtime.session.post(false,session(cookie)).status());
        }
        assertThrows(java.io.IOException.class,() -> MultiAccountWebsiteTestGateway.requireReopen(root));
    }

}
