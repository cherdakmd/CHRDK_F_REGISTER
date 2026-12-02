package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.LocalCoreFixture;
import static org.junit.jupiter.api.Assertions.*;
import static ru.cherdakmd.chrdkweb.AppealHttpsCoreIntegrationTest.*;

/** Exercises the same Core and Web adapter classes used by the loopback plugin lifecycle. */
class LocalCoreWebRuntimeIntegrationTest {
    @TempDir Path root;
    private static String signIn(SSLContext client,int port,String password) throws Exception {
        return send(client,port,raw("/api/auth/login",login(password,""),null));
    }
    @Test void coreGatewayAndWebRuntimeSupportRealTlsSessionsPostsAppealsAndRestart() throws Exception {
        Path key=root.resolve("local.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        UUID gameId=UUID.randomUUID(); Cookie old;
        try (var core=new LocalCoreFixture(root,gameId,false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN)) {
            assertTrue(core.banned(),"The fixture retains its synthetic game ban");
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                assertTrue(signIn(client,port,"wrong").startsWith("HTTP/1.1 403"));
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); old=cookie(response);
                String topic="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Working post\",\"body\":\"Hello\"}";
                assertTrue(send(client,port,raw("/api/forum/actions",topic,old)).startsWith("HTTP/1.1 403"));
                assertFalse(store.publicJson().contains("Working post"));
                core.ban(false);
                assertTrue(send(client,port,raw("/api/forum/actions",topic,old)).startsWith("HTTP/1.1 200"));
                core.ban(true);
                assertTrue(store.publicJson().contains("Working post"));
                String appeal="{\"action\":\"create\",\"body\":\"Private appeal\"}";
                assertTrue(send(client,port,raw("/api/feedback/actions",appeal,old)).startsWith("HTTP/1.1 200"));
                assertFalse(store.publicJson().contains("Private appeal"));
                assertTrue(send(client,port,raw("/api/feedback/actions","{\"action\":\"audit\"}",old)).startsWith("HTTP/1.1 403"));
                core.changePassword();
                assertTrue(send(client,port,raw("/api/forum/actions",topic,old)).startsWith("HTTP/1.1 403"));
                response=signIn(client,port,"changed"); assertTrue(response.startsWith("HTTP/1.1 200"));
                assertTrue(send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",cookie(response))).contains("Private appeal"));
            }
        }
        try (var core=new LocalCoreFixture(root,gameId,true);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN)) {
            assertTrue(core.banned(),"The fixture retains its synthetic game ban");
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                assertTrue(send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",old)).startsWith("HTTP/1.1 403"));
                String response=signIn(client,port,"changed"); assertTrue(response.startsWith("HTTP/1.1 200"));
                assertTrue(send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",cookie(response))).contains("Private appeal"));
                assertTrue(store.publicJson().contains("Working post"));
            }
        }
    }
    @Test void localForumRefusesMissingModerationStorageWithoutBlockingLogin() throws Exception {
        Path key=root.resolve("missing-moderation.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN)) {
            core.ban(false);
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                var response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200"));
                Cookie session=cookie(response);
                java.nio.file.Files.delete(root.resolve("moderation/moderation.json"));
                String topic="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Missing state\",\"body\":\"Hello\"}";
                assertTrue(send(client,port,raw("/api/forum/actions",topic,session)).startsWith("HTTP/1.1 403"));
                assertFalse(store.publicJson().contains("Missing state"));
            }
        }
    }

    @Test void totpReplayIsRejectedAfterRestartByTheInstalledAdapter() throws Exception {
        Path key=root.resolve("totp.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        UUID gameId=UUID.randomUUID(); String code=null;
        for (boolean reopen:new boolean[]{false,true}) {
            try (var core=new LocalCoreFixture(root,gameId,reopen,true);
                 var store=new CommunityStore(root.resolve("community"));
                 var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN)) {
                assertTrue(core.banned());
                var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
                try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                    server.start();
                    if (!reopen) code=LocalCoreFixture.code(System.currentTimeMillis());
                    String response=send(client,server.port(),raw("/api/auth/login",login("secret",code),null));
                    assertTrue(response.startsWith(reopen ? "HTTP/1.1 403" : "HTTP/1.1 200"));
                    if (!reopen) assertTrue(send(client,server.port(),raw("/api/feedback/actions", "{\"action\":\"create\",\"body\":\"Appeal while banned\"}",cookie(response))).startsWith("HTTP/1.1 200"));
                }
            }
        }
    }
    @Test void passwordChangeDuringStagingRevokesPublicationWithoutWaitingForDraft() throws Exception {
        Path key=root.resolve("race.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        var staged=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> {
                 staged.countDown();
                 try { if (!resume.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
             });
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            core.ban(false);
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); Cookie cookie=cookie(response);
                var request=pool.submit(() -> send(client,port,raw("/api/forum/actions",
                        "{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Revoked draft\",\"body\":\"Secret\"}",cookie)));
                try {
                    assertTrue(staged.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertFalse(store.publicJson().contains("Revoked draft"));
                    // This finishes while the web worker is paused, proving it does not hold Core's monitor during staging.
                    pool.submit(core::changePassword).get(5,java.util.concurrent.TimeUnit.SECONDS);
                } finally { resume.countDown(); }
                assertTrue(request.get(5,java.util.concurrent.TimeUnit.SECONDS).startsWith("HTTP/1.1 403"));
                assertFalse(store.publicJson().contains("Revoked draft"));
            } finally { resume.countDown(); }
        }
        try (var store=new CommunityStore(root.resolve("community"))) { assertFalse(store.publicJson().contains("Revoked draft")); }
    }

    @Test void banAndUnbanDuringStagingRevokeTheOldForumPermit() throws Exception {
        Path key=root.resolve("ban-race.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        var staged=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> {
                 staged.countDown();
                 try { if (!resume.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
             });
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            core.ban(false);
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); Cookie cookie=cookie(response);
                var request=pool.submit(() -> send(client,port,raw("/api/forum/actions",
                        "{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Ban revoked draft\",\"body\":\"Secret\"}",cookie)));
                try {
                    assertTrue(staged.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertFalse(store.publicJson().contains("Ban revoked draft"));
                    // A ban followed by an unban must not resurrect an in-flight authorization.
                    pool.submit(() -> { core.ban(true); core.ban(false); }).get(5,java.util.concurrent.TimeUnit.SECONDS);
                } finally { resume.countDown(); }
                assertTrue(request.get(5,java.util.concurrent.TimeUnit.SECONDS).startsWith("HTTP/1.1 403"));
                assertFalse(store.publicJson().contains("Ban revoked draft"));
            } finally { resume.countDown(); }
        }
        try (var store=new CommunityStore(root.resolve("community"))) { assertFalse(store.publicJson().contains("Ban revoked draft")); }
    }

    @Test void logoutWhilePrivateAppealIsStagedPreventsItsPublication() throws Exception {
        Path key=root.resolve("logout-race.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        var staged=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> {
                 staged.countDown();
                 try { if (!resume.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
             });
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); Cookie cookie=cookie(response);
                var request=pool.submit(() -> send(client,port,raw("/api/feedback/actions", "{\"action\":\"create\",\"body\":\"Revoked private ticket\"}",cookie)));
                try {
                    assertTrue(staged.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertTrue(send(client,port,raw("/api/auth/logout","{}",cookie)).startsWith("HTTP/1.1 200"));
                } finally { resume.countDown(); }
                assertTrue(request.get(5,java.util.concurrent.TimeUnit.SECONDS).startsWith("HTTP/1.1 403"));
                assertFalse(java.nio.file.Files.readString(root.resolve("community/community.json")).contains("Revoked private ticket"));
            } finally { resume.countDown(); }
        }
        assertFalse(java.nio.file.Files.readString(root.resolve("community/community.json")).contains("Revoked private ticket"));
    }

    @Test void coreModeratorCanHandleAppealAndRevocationDuringStagingTakesEffect() throws Exception {
        Path key=root.resolve("moderator-race.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        var entered=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        var arm=new java.util.concurrent.atomic.AtomicBoolean();
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> {
                 if (!arm.get()) return;
                 entered.countDown();
                 try { if (!resume.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
             });
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            String ticket=store.addFeedback(new CommunityStore.Identity(UUID.randomUUID(),"Bob"),"Bob private ticket");
            core.moderator(true);
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); Cookie cookie=cookie(response);
                response=send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",cookie));
                assertTrue(response.contains("Bob private ticket")); assertTrue(response.contains("\"moderator\":true"));
                arm.set(true);
                var request=pool.submit(() -> send(client,port,raw("/api/feedback/actions",
                        "{\"action\":\"reply\",\"ticketId\":\""+ticket+"\",\"body\":\"Revoked moderator reply\"}",cookie)));
                try {
                    assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    pool.submit(() -> { core.moderator(false); core.moderator(true); }).get(5,java.util.concurrent.TimeUnit.SECONDS);
                } finally { arm.set(false); resume.countDown(); }
                assertTrue(request.get(5,java.util.concurrent.TimeUnit.SECONDS).startsWith("HTTP/1.1 403"));
                assertFalse(java.nio.file.Files.readString(root.resolve("community/community.json")).contains("Revoked moderator reply"));
                core.moderator(false);
                response=send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",cookie));
                assertTrue(response.contains("\"moderator\":false")); assertFalse(response.contains("Bob private ticket"));
                assertTrue(send(client,port,raw("/api/feedback/actions","{\"action\":\"audit\"}",cookie)).startsWith("HTTP/1.1 403"));
                // Failed role persistence must never grant web moderator access.
                java.nio.file.Files.delete(root.resolve("moderation/moderation.json"));
                assertThrows(AssertionError.class,() -> core.moderator(true));
                response=send(client,port,raw("/api/feedback/actions","{\"action\":\"list\"}",cookie));
                assertTrue(response.startsWith("HTTP/1.1 403"));
                assertFalse(response.contains("Bob private ticket"));
            } finally { resume.countDown(); }
        }
    }

    @Test void passwordChangeDoesNotWaitForAuthorizedPublicationStorage() throws Exception {
        Path key=root.resolve("reserved-race.p12"); var keys=keys(key); var trust=KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null,null); trust.setCertificateEntry("test",(X509Certificate)keys.getCertificate("test"));
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        var reserved=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        try (var core=new LocalCoreFixture(root,UUID.randomUUID(),false);
             var store=new CommunityStore(root.resolve("community"));
             var runtime=new LocalWebRuntime(core.gateway(),store,ORIGIN,() -> { },() -> {
                 reserved.countDown();
                 try { if (!resume.await(10,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Test timed out"); }
                 catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
             });
             var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            core.ban(false);
            var listener=SecureTransport.bind(InetAddress.getLoopbackAddress(),0,key,PASS,HOST,trust);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,runtime.forum,runtime.login,runtime.session,runtime.feedback,8000,5000)) {
                server.start(); int port=server.port();
                String response=signIn(client,port,"secret"); assertTrue(response.startsWith("HTTP/1.1 200")); Cookie cookie=cookie(response);
                String topic="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Before password change\",\"body\":\"Hello\"}";
                var request=pool.submit(() -> send(client,port,raw("/api/forum/actions",topic,cookie)));
                try {
                    assertTrue(reserved.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertFalse(store.publicJson().contains("Before password change"));
                    pool.submit(core::changePassword).get(5,java.util.concurrent.TimeUnit.SECONDS);
                } finally { resume.countDown(); }
                // The first action linearized before revocation; subsequent requests are denied.
                assertTrue(request.get(5,java.util.concurrent.TimeUnit.SECONDS).startsWith("HTTP/1.1 200"));
                assertTrue(store.publicJson().contains("Before password change"));
                assertTrue(send(client,port,raw("/api/forum/actions",topic,cookie)).startsWith("HTTP/1.1 403"));
            } finally { resume.countDown(); }
        }
    }
}
