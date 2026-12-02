package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebsitePasswordCoreTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic Core -> Web adapters only. No HTTP, plugin lifecycle or production use. */
class WebsitePasswordSessionIntegrationTest {
    @TempDir Path root;
    private static final long NOW=1_800_000_000_000L;
    private static final String ORIGIN="https://site.example.test";
    private static WebLoginApi.Result login(LoginOnlyWebRuntime runtime,String password,String totp) throws Exception {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\""+totp+"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static WebSessionApi.Request session(String cookie,String csrf) {
        return new WebSessionApi.Request(true,List.of(ORIGIN),List.of(cookie),csrf==null ? List.of() : List.of(csrf),"application/json",new byte[]{'{','}'});
    }
    private static String cookie(WebLoginApi.Result result) { return result.setCookie().split(";",2)[0]; }
    private static String csrf(WebLoginApi.Result result) { return JsonParser.parseString(result.json()).getAsJsonObject().get("csrf").getAsString(); }

    @Test void passwordSessionDoesNotRequireOrConsumeGameTotp() throws Exception {
        try (var core=new WebsitePasswordCoreTestGateway(root,UUID.randomUUID(),false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertEquals(403,login(runtime,"wrong","").status());
            assertEquals(403,login(runtime,"secret","123456").status(),"Game codes are not accepted by this website fixture");
            var logged=login(runtime,"secret",""); assertEquals(200,logged.status());
            assertNotNull(logged.setCookie()); String cookie=cookie(logged),csrf=csrf(logged);
            assertEquals(200,runtime.session.post(false,session(cookie,null)).status());
            assertTrue(core.gameTotpEnabled()); assertEquals(0,core.gameSessionCount());
            assertTrue(core.consumeSyntheticGameCode(NOW),"Website login did not consume the game code");
            assertFalse(core.consumeSyntheticGameCode(NOW),"Game replay protection is unchanged");
            assertEquals(403,runtime.session.post(true,session(cookie,null)).status());
            assertEquals(200,runtime.session.post(true,session(cookie,csrf)).status());
            assertEquals(403,runtime.session.post(false,session(cookie,null)).status());
        }
    }
    @Test void passwordChangeRevokesSessionAndNewPasswordWorksAfterRecheck() throws Exception {
        try (var core=new WebsitePasswordCoreTestGateway(root,UUID.randomUUID(),false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            var logged=login(runtime,"secret",""); assertEquals(200,logged.status()); String cookie=cookie(logged);
            core.changePassword();
            assertEquals(403,runtime.session.post(false,session(cookie,null)).status());
            assertEquals(403,login(runtime,"secret","").status());
            var fresh=login(runtime,"changed",""); assertEquals(200,fresh.status());
            assertEquals(200,runtime.session.post(false,session(cookie(fresh),null)).status());
        }
    }
    @Test void testBudgetSurvivesRestartAndEventuallyExpires() throws Exception {
        UUID gameId=UUID.randomUUID();
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            for (int i=0;i<5;i++) assertEquals(403,login(runtime,"wrong","").status());
            assertEquals(403,login(runtime,"secret","").status());
        }
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,true,NOW+1);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertEquals(403,login(runtime,"secret","").status());
            core.advanceClock(600_000);
            assertEquals(200,login(runtime,"secret","").status());
        }
    }
    @Test void passwordChangeDuringPreparedLoginPreventsStaleSession() throws Exception {
        try (var core=new WebsitePasswordCoreTestGateway(root,UUID.randomUUID(),false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN);
             var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var staged=new java.util.concurrent.CountDownLatch(1);
            var resume=new java.util.concurrent.CountDownLatch(1);
            core.onStagedForTest(() -> {
                staged.countDown();
                try { if (!resume.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            });
            var future=executor.submit(() -> login(runtime,"secret",""));
            try {
                assertTrue(staged.await(5,java.util.concurrent.TimeUnit.SECONDS));
                core.changePassword();
            } finally { resume.countDown(); }
            var result=future.get(5,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(403,result.status()); assertNull(result.setCookie());
            core.onStagedForTest(() -> { });
            assertEquals(200,login(runtime,"changed","").status());
        }
    }
    @Test void differentUsernamesCannotBypassSourceBudgetAcrossRestart() throws Exception {
        UUID gameId=UUID.randomUUID();
        InetAddress source=InetAddress.getByName("192.0.2.1"), other=InetAddress.getByName("192.0.2.2");
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,false,NOW)) {
            for (int i=0;i<20;i++)
                assertNull(core.login("Unknown"+i,"wrong",null,source,e -> Boolean.TRUE));
            assertNull(core.login("Alice","secret",null,source,e -> Boolean.TRUE));
            assertEquals(Boolean.TRUE,core.login("Alice","secret",null,other,e -> Boolean.TRUE));
            assertTrue(core.gameAttemptsAbsent("192.0.2.1")); assertTrue(core.gamePasswordValid("secret"));
            assertTrue(core.gameTotpEnabled()); assertEquals(0,core.gameSessionCount());
        }
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,true,NOW+1)) {
            assertNull(core.login("Alice","secret",null,source,e -> Boolean.TRUE));
            core.advanceClock(600_000);
            assertEquals(Boolean.TRUE,core.login("Alice","secret",null,source,e -> Boolean.TRUE));
        }
    }
    @Test void accountBudgetCannotBeBypassedWithNewAddressesOrNameCase() throws Exception {
        UUID gameId=UUID.randomUUID(); InetAddress fresh=InetAddress.getByName("198.51.100.200");
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,false,NOW)) {
            for (int i=1;i<=5;i++) {
                InetAddress address=InetAddress.getByName("198.51.100."+i);
                assertNull(core.login(i%2==0 ? "ALICE" : "alice","wrong",null,address,e -> Boolean.TRUE));
            }
            assertNull(core.login("Alice","secret",null,fresh,e -> Boolean.TRUE));
            assertTrue(core.gameAttemptsAbsent("198.51.100.1")); assertTrue(core.gamePasswordValid("secret"));
            assertTrue(core.consumeSyntheticGameCode(NOW)); assertFalse(core.consumeSyntheticGameCode(NOW));
        }
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,true,NOW+1)) {
            assertNull(core.login("Alice","secret",null,fresh,e -> Boolean.TRUE));
            core.advanceClock(600_000);
            assertEquals(Boolean.TRUE,core.login("Alice","secret",null,fresh,e -> Boolean.TRUE));
        }
    }
    @Test void websiteFailsClosedIfAttemptJournalBecomesUnavailable() throws Exception {
        try (var core=new WebsitePasswordCoreTestGateway(root,UUID.randomUUID(),false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            var logged=login(runtime,"secret",""); assertEquals(200,logged.status()); String cookie=cookie(logged);
            core.disableAttemptJournalForTest();
            assertEquals(403,runtime.session.post(false,session(cookie,null)).status());
            var denied=login(runtime,"secret",""); assertEquals(403,denied.status()); assertNull(denied.setCookie());
            assertTrue(core.gamePasswordValid("secret")); assertTrue(core.gameTotpEnabled());
        }
    }
    @Test void missingAttemptJournalDoesNotReinitializeOnRestart() throws Exception {
        UUID gameId=UUID.randomUUID();
        try (var core=new WebsitePasswordCoreTestGateway(root,gameId,false,NOW);
             var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertEquals(200,login(runtime,"secret","").status());
        }
        Files.delete(root.resolve("attempts/web-attempts.log"));
        assertThrows(java.io.IOException.class,() -> new WebsitePasswordCoreTestGateway(root,gameId,true,NOW+1));
    }
}
