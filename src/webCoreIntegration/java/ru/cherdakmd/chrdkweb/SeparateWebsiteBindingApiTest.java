package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.SeparateWebsitePasswordTestGateway;
import static org.junit.jupiter.api.Assertions.*;

/** In-process JSON adapter; no actual HTTPS, PHP or production rate limiter. */
class SeparateWebsiteBindingApiTest {
    private static final String ORIGIN="https://site.example.test";
    private static SeparateWebsiteBindingApi.Request req(String origin,String name,String code,String password) {
        String json="{\"name\":\""+name+"\",\"code\":\""+code+"\",\"password\":\""+password+"\"}";
        return new SeparateWebsiteBindingApi.Request(true,List.of(origin),"application/json",json.getBytes(StandardCharsets.UTF_8),InetAddress.getLoopbackAddress());
    }
    @Test void bindChecksOriginNameAndOneUseCodeWithoutIssuingSession() {
        try (var core=new SeparateWebsitePasswordTestGateway(); var limits=new LoginAdmission(2,100,10,20,100,Duration.ofMinutes(10))) {
            var api=new SeparateWebsiteBindingApi(new WebOriginPolicy(ORIGIN),limits,(name,code,password,peer) -> core.bindForName(name,code,password));
            String first=core.simulateAuthenticatedGamePlayer();
            var foreign=req("https://evil.example.test","Alice",first,"separate-website-password");
            assertFalse(foreign.toString().contains(first)); assertEquals(403,api.post(foreign).status());
            var wrongName=api.post(req(ORIGIN,"Bob",first,"separate-website-password")); assertEquals(403,wrongName.status());
            assertEquals(403,api.post(req(ORIGIN,"Alice",first,"separate-website-password")).status());
            var code=core.simulateAuthenticatedGamePlayer();
            var accepted=api.post(req(ORIGIN,"ALICE",code,"separate-website-password"));
            assertEquals(200,accepted.status()); assertEquals("{\"ok\":true}",accepted.json());
            assertFalse(accepted.toString().contains(code));
            assertEquals(403,api.post(req(ORIGIN,"Alice",code,"separate-website-password")).status());
            assertEquals(Boolean.TRUE,core.login("Alice","separate-website-password",null,InetAddress.getLoopbackAddress(),e -> Boolean.TRUE));
        }
    }
    @Test void malformedOrInsecureRequestsAreRejectedWithoutCallingGate() {
        try (var limits=new LoginAdmission(2,100,10,20,100,Duration.ofMinutes(10))) {
            var api=new SeparateWebsiteBindingApi(new WebOriginPolicy(ORIGIN),limits,(n,c,p,peer) -> { throw new AssertionError("must not call"); });
            var valid=req(ORIGIN,"Alice","A".repeat(32),"separate-website-password");
            assertEquals(403,api.post(new SeparateWebsiteBindingApi.Request(false,valid.origins(),valid.contentType(),valid.body(),valid.peer())).status());
            assertEquals(400,api.post(req(ORIGIN,"Alice","invalid","separate-website-password")).status());
            assertEquals(400,api.post(new SeparateWebsiteBindingApi.Request(true,List.of(ORIGIN),"text/plain",valid.body(),valid.peer())).status());
            assertEquals(400,api.post(new SeparateWebsiteBindingApi.Request(true,List.of(ORIGIN),"application/json",new byte[4097],valid.peer())).status());
        }
    }
}
