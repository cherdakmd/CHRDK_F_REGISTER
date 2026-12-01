package ru.cherdakmd.chrdkweb;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalWebPolicyTest {
    @Test void onlyDirectTlsLoopbackWithMatchingOriginIsAllowed() {
        assertTrue(LocalWebPolicy.allows("127.0.0.1",true,"test.local",8443,"https://test.local:8443"));
        assertTrue(LocalWebPolicy.allows("::1",true,"test.local",8443,"https://test.local:8443"));
        assertFalse(LocalWebPolicy.allows("0.0.0.0",true,"test.local",8443,"https://test.local:8443"));
        assertFalse(LocalWebPolicy.allows("localhost",true,"test.local",8443,"https://test.local:8443"));
        assertFalse(LocalWebPolicy.allows("127.0.0.1",false,"test.local",8443,"https://test.local:8443"));
        assertFalse(LocalWebPolicy.allows("127.0.0.1",true,"test.local",8443,"https://evil.local:8443"));
        assertFalse(LocalWebPolicy.allows("127.0.0.1",true,"test.local",8443,"https://test.local"));
        assertFalse(LocalWebPolicy.allows("127.0.0.1",true,"user@test.local",8443,"https://user@test.local:8443"));
        assertFalse(LocalWebPolicy.allows("127.0.0.1",true,"test.local",0,"https://test.local:0"));
    }
    @Test void proxyTestStillRequiresLoopbackAndTlsButCanUseSiteOrigin() {
        assertTrue(LocalWebPolicy.allowsProxy("127.0.0.1",true,8443,"https://site.example.test"));
        assertTrue(LocalWebPolicy.allowsProxy("::1",true,8443,"https://site.example.test"));
        assertFalse(LocalWebPolicy.allowsProxy("0.0.0.0",true,8443,"https://site.example.test"));
        assertFalse(LocalWebPolicy.allowsProxy("127.0.0.1",false,8443,"https://site.example.test"));
        assertFalse(LocalWebPolicy.allowsProxy("127.0.0.1",true,8443,"http://site.example.test"));
        assertFalse(LocalWebPolicy.allowsProxy("127.0.0.1",true,8443,"https://site.example.test/path"));
        assertFalse(LocalWebPolicy.allowsProxy("127.0.0.1",true,0,"https://site.example.test"));
    }

}
