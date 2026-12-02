package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.SeparateWebsitePasswordTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic in-process Web API + in-memory site credentials; no HTTP or real game identity. */
class SeparateWebsitePasswordSessionIntegrationTest {
    private static final String ORIGIN="https://site.example.test";
    private static WebLoginApi.Result login(LoginOnlyWebRuntime runtime,String password,String totp) {
        String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\""+totp+"\",\"remember\":false}";
        return runtime.login.post(new WebLoginApi.Request(true,List.of(ORIGIN),"application/json",body.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress()));
    }
    private static WebSessionApi.Request session(String cookie) {
        return new WebSessionApi.Request(true,List.of(ORIGIN),List.of(cookie),List.of(),"application/json",new byte[]{'{','}'});
    }
    @Test void bindLoginResetAndRevokeThroughRealWebSessionAdapters() {
        try (var core=new SeparateWebsitePasswordTestGateway(); var runtime=new LoginOnlyWebRuntime(core,ORIGIN)) {
            var code=core.simulateAuthenticatedGamePlayer();
            assertTrue(core.bind(code,"separate-website-password"));
            assertFalse(core.bind(code,"replacement-website-password"));
            assertEquals(403,login(runtime,"synthetic-game-password","").status());
            assertEquals(403,login(runtime,"separate-website-password","123456").status());
            var first=login(runtime,"separate-website-password",""); assertEquals(200,first.status());
            String cookie=first.setCookie().split(";",2)[0];
            assertEquals(200,runtime.session.post(false,session(cookie)).status());
            assertTrue(core.bind(core.simulateAuthenticatedGamePlayer(),"replacement-website-password"));
            assertEquals(403,runtime.session.post(false,session(cookie)).status());
            var second=login(runtime,"replacement-website-password",""); assertEquals(200,second.status());
            String secondCookie=second.setCookie().split(";",2)[0];
            core.revokeIdentity();
            assertEquals(403,runtime.session.post(false,session(secondCookie)).status());
        }
    }
}
