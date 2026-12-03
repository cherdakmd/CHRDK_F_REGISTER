package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.AsyncWebsiteSessionTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** In-process adapters, synthetic Core and mocked game, never a live listener or plugin. */
class AsyncWebsiteSessionIntegrationTest {
    @TempDir Path root;
    private static final String ORIGIN="https://site.example.test";
    private static WebLoginApi.Result login(LoginOnlyWebRuntime runtime,String password,String totp) {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\""+totp+"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static WebSessionApi.Request session(String cookie) {
        return new WebSessionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(),"application/json",new byte[]{'{','}'});
    }
    private static SeparateWebsiteBindingApi.Result bind(SeparateWebsiteBindingApi api,String code,String password) {
        String body="{\"name\":\"Alice\",\"code\":\""+code+"\",\"password\":\""+password+"\"}";
        return api.post(new SeparateWebsiteBindingApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    @Test void actualJournalBindingAndWebSessionReplacementSurviveRestart() throws Exception {
        UUID gameId=UUID.randomUUID(); String oldCookie;
        try (var core=new AsyncWebsiteSessionTestGateway(root,gameId,false); var runtime=new LoginOnlyWebRuntime(core,ORIGIN);
             var admission=new LoginAdmission(2,100,5,20,500,Duration.ofMinutes(10))) {
            var api=new SeparateWebsiteBindingApi(new WebOriginPolicy(ORIGIN),admission,(name,code,password,peer) -> core.bind(name,code,password));
            String code=core.simulateGameCode(); assertNotNull(code);
            assertEquals(200,bind(api,code,"synthetic-site-password").status());
            assertEquals(403,bind(api,code,"replacement-site-password").status());
            assertEquals(403,login(runtime,"synthetic-game-password","").status());
            assertEquals(403,login(runtime,"synthetic-site-password","123456").status());
            var old=login(runtime,"synthetic-site-password",""); assertEquals(200,old.status());
            oldCookie=old.setCookie().split(";",2)[0]; assertEquals(200,runtime.session.post(false,session(oldCookie)).status());
            assertEquals(200,bind(api,core.simulateGameCode(),"replacement-site-password").status());
            assertEquals(403,runtime.session.post(false,session(oldCookie)).status());
            assertEquals(403,login(runtime,"synthetic-site-password","").status());
            assertEquals(200,login(runtime,"replacement-site-password","").status());
        }
        try (var core=new AsyncWebsiteSessionTestGateway(root,gameId,true); var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertEquals(403,runtime.session.post(false,session(oldCookie)).status());
            assertEquals(403,login(runtime,"synthetic-site-password","").status());
            var login=login(runtime,"replacement-site-password",""); assertEquals(200,login.status());
            String cookie=login.setCookie().split(";",2)[0]; assertEquals(200,runtime.session.post(false,session(cookie)).status());
            core.resetGameAccount(); assertEquals(403,runtime.session.post(false,session(cookie)).status());
        }
    }
    @Test void tamperedCredentialFileDeniesSessionAndLoginWithoutFallback() throws Exception {
        UUID gameId=UUID.randomUUID();
        try (var core=new AsyncWebsiteSessionTestGateway(root,gameId,false); var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            assertTrue(core.bind("Alice",core.simulateGameCode(),"synthetic-site-password"));
            var logged=login(runtime,"synthetic-site-password",""); assertEquals(200,logged.status());
            String cookie=logged.setCookie().split(";",2)[0]; Path file=root.resolve("website/website-credentials.log");
            byte[] original=java.nio.file.Files.readAllBytes(file), changed=original.clone(); changed[changed.length-2]^=1;
            java.nio.file.Files.write(file,changed); assertEquals(403,runtime.session.post(false,session(cookie)).status());
            java.nio.file.Files.write(file,original); assertEquals(403,login(runtime,"synthetic-site-password","").status());
        }
    }
}
