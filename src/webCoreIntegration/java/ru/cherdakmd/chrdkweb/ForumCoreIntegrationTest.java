package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.WebCoreTestBridge;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test-only composition of real game handlers, Core proof, web session and disk forum.
 * The fence below intentionally holds the Core and session monitors over disk I/O.
 * That is a blocking test probe, NOT a production adapter or a safe server design.
 * The composite fixture has an isolated moderation ledger; it is not wired to live
 * server bans. Session
 * issuance and publication remain unfenced and unsafe for a real gateway.
 */
class ForumCoreIntegrationTest {
    @TempDir Path root;
    private static WebSessions.Principal principal(WebCoreTestBridge.Identity identity) {
        return new WebSessions.Principal(identity.id(),identity.name(),identity.revision(),identity.epoch());
    }
    private static boolean valid(WebCoreTestBridge core, WebSessions.Principal principal) {
        return core.valid(new WebCoreTestBridge.Identity(principal.accountId(),principal.playerName(),principal.securityRevision(),principal.coreEpoch()));
    }
    private static WebSessions.Issued bound(WebSessions sessions,WebCoreTestBridge.CompositeSecurity composite,
            WebCoreTestBridge.CompositeSecurity.Evidence evidence,Duration ttl) {
        return sessions.issueBound(principal(evidence.identity()),ttl,p -> composite.valid(evidence,
                new WebCoreTestBridge.Identity(p.accountId(),p.playerName(),p.securityRevision(),p.coreEpoch())));
    }
    private static ForumActionApi.Request request(WebSessions.Issued session,String csrf,String body) {
        return new ForumActionApi.Request(true,List.of("https://example.org"),
                List.of(WebSessionCookie.NAME+"="+session.sessionToken()),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    private static ForumActionApi api(CommunityStore store,WebCoreTestBridge core,WebSessions sessions,Runnable probe) {
        return api(store,core,sessions,probe,p -> valid(core,p));
    }
    private static ForumActionApi api(CommunityStore store,WebCoreTestBridge core,WebSessions sessions,Runnable probe,WebSessions.AccountVerifier verifier) {
        return api(store,core,sessions,probe,verifier,p -> true);
    }
    private static ForumActionApi api(CommunityStore store,WebCoreTestBridge core,WebSessions sessions,Runnable probe,WebSessions.AccountVerifier verifier,
                                      java.util.function.Predicate<WebSessions.Principal> forumAllowed) {
        return new ForumActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) ->
            core.probeWithCoreMonitor(() -> {
                synchronized (sessions) {
                    var player=sessions.authenticate(token,verifier);
                    if (player==null || !sessions.verifyCsrf(token,csrf) || !forumAllowed.test(player)) return null;
                    if (probe!=null) probe.run();
                    // Deliberately performs disk I/O under Core monitor in a TEST ONLY harness.
                    return operation.apply(new CommunityStore.Identity(player.accountId(),player.playerName()));
                }
            }));
    }
    private static WebSessions.Issued login(WebCoreTestBridge core,WebSessions sessions) {
        var proof=core.prepare("secret"); assertNotNull(proof);
        var issued=core.complete(proof, identity -> sessions.issue(principal(identity),Duration.ofHours(1)));
        assertNotNull(issued); return issued;
    }
    @Test void realGameLoginToSessionToPersistentForumAndRevocation() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            core.invalidateBinding();
            assertNull(core.prepare("secret"));
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var api=api(store,core,sessions,null);
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Идея\",\"body\":\"Текст\"}";
            assertEquals(403,api.post(request(session,"x".repeat(43),create)).status());
            var result=api.post(request(session,session.csrfToken(),create));
            assertEquals(200,result.status());
            String topic=JsonParser.parseString(result.json()).getAsJsonObject().get("id").getAsString();
            String publicJson=store.publicJson();
            assertTrue(publicJson.contains("Идея")); assertTrue(publicJson.contains("Alice"));
            assertFalse(publicJson.contains(id.toString()));
            assertEquals(200,api.post(request(session,session.csrfToken(),"{\"action\":\"reply\",\"topicId\":\""+topic+"\",\"body\":\"Ответ\"}")).status());
            core.changePassword();
            assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
            assertNull(core.prepare("changed"));
        }
        try (var restored=new CommunityStore(root.resolve("forum"))) {
            assertTrue(restored.publicJson().contains("Ответ"));
            assertEquals(1,JsonParser.parseString(restored.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void stagedTopicIsDiscardedWhenGamePasswordChangesBeforeCommit() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,2);
             var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var identity=new CommunityStore.Identity(id,"Alice");
            // Expensive serialization, temporary file writing and force happen before Core monitor.
            try (var draft=store.prepareExperimentalTopic(identity,CommunityStore.Category.IDEAS,"Staged secret","Text")) {
                assertFalse(store.publicJson().contains("Staged secret"));
                try (var pool=Executors.newSingleThreadExecutor()) {
                    // Preparing and retaining a draft does not hold the Core monitor.
                    pool.submit(core::changePassword).get(5,TimeUnit.SECONDS);
                }
                var result=core.probeWithCoreMonitor(() -> {
                    synchronized (sessions) {
                        var principal=sessions.authenticate(session.sessionToken(),p -> valid(core,p));
                        if (principal==null || !sessions.verifyCsrf(session.sessionToken(),session.csrfToken())) return null;
                        // Test-only: the filesystem move still holds these monitors; not a production fence.
                        return draft.commit();
                    }
                });
                assertNull(result);
            }
            assertFalse(store.publicJson().contains("Staged secret"));
        }
        try (var reopened=new CommunityStore(root.resolve("forum"))) {
            assertFalse(reopened.publicJson().contains("Staged secret"));
        }
    }
    @Test void stagedReplyIsDiscardedWhenGamePasswordChangesBeforeCommit() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,2);
             var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var identity=new CommunityStore.Identity(id,"Alice");
            String topic=store.createTopic(identity,"Topic","Body");
            try (var draft=store.prepareExperimentalReply(identity,topic,"Revoked reply")) {
                try (var pool=Executors.newSingleThreadExecutor()) {
                    pool.submit(core::changePassword).get(5,TimeUnit.SECONDS);
                }
                var result=core.probeWithCoreMonitor(() -> {
                    synchronized (sessions) {
                        var player=sessions.authenticate(session.sessionToken(),p -> valid(core,p));
                        if (player==null || !sessions.verifyCsrf(session.sessionToken(),session.csrfToken())) return null;
                        // Test-only fence: filesystem I/O still holds Core; not production safe.
                        return draft.commit();
                    }
                });
                assertNull(result);
            }
            assertFalse(store.publicJson().contains("Revoked reply"));
        }
        try (var reopened=new CommunityStore(root.resolve("forum"))) {
            assertFalse(reopened.publicJson().contains("Revoked reply"));
        }
    }
    @Test void gameAndWebTotpStepsLeadToForumWithoutReusingCode() throws Exception {
        UUID id=UUID.randomUUID(); String secret="JBSWY3DPEHPK3PXP";
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            core.enableTestTotp(secret);
            assertTrue(core.actualGameLogin(id,"secret",secret));
            long usedTime=core.lastTestTotpStep()*30_000L+1_000;
            assertNull(core.prepareTestTotp("secret",secret,usedTime));
            var proof=core.prepareTestTotp("secret",secret,usedTime+30_000L);
            assertNotNull(proof);
            var session=core.complete(proof,identity -> sessions.issue(principal(identity),Duration.ofHours(1)));
            assertNotNull(session);
            var api=api(store,core,sessions,null);
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"TOTP\",\"body\":\"Запись\"}";
            assertEquals(200,api.post(request(session,session.csrfToken(),create)).status());
            assertTrue(store.publicJson().contains("TOTP"));
        }
    }
    @Test void compositeLoginAdapterRequiresFreshGameTotpBeforeForumWrite() throws Exception {
        UUID id=UUID.randomUUID(); String secret="JBSWY3DPEHPK3PXP";
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,1);
             var store=new CommunityStore(root.resolve("forum"));
             var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1));
             var composite=core.composite(root.resolve("web-attempts"))) {
            core.enableTestTotp(secret);
            assertTrue(core.actualGameLogin(id,"secret",secret));
            long usedTime=core.lastTestTotpStep()*30_000L+1_000;
            composite.testClock(usedTime);
            WebSessions.AccountVerifier verifier=p -> true; // Composite evidence is per-entry, checked by WebSessions.
            var login=new WebLoginApi(new WebOriginPolicy("https://example.org"),admission,(name,pass,totp,peer,ttl) -> {
                var verified=composite.login(name,pass,totp,peer);
                if (verified==null) return null;
                return bound(sessions,composite,verified,ttl);
            },Duration.ofHours(1),Duration.ofDays(1));
            var peer=java.net.InetAddress.getLoopbackAddress();
            java.util.function.Function<String,WebLoginApi.Request> request=code -> {
                String body="{\"name\":\"Alice\",\"password\":\"secret\",\"totp\":\""+code+"\",\"remember\":false}";
                return new WebLoginApi.Request(true,List.of("https://example.org"),"application/json",body.getBytes(StandardCharsets.UTF_8),peer);
            };
            // Direct adapter calls use a synthetic secure-transport flag, not TLS.
            assertEquals(403,login.post(request.apply("")).status());
            assertEquals(403,login.post(request.apply(composite.testCode(secret,usedTime))).status());
            composite.testClock(usedTime+30_000L);
            var result=login.post(request.apply(composite.testCode(secret,usedTime+30_000L)));
            assertEquals(200,result.status());
            String csrf=JsonParser.parseString(result.json()).getAsJsonObject().get("csrf").getAsString();
            String cookie=result.setCookie().split(";",2)[0];
            String body="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"TOTP composite\",\"body\":\"Saved\"}";
            var action=new ForumActionApi.Request(true,List.of("https://example.org"),List.of(cookie),List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
            assertEquals(200,api(store,core,sessions,null,verifier).post(action).status());
            var replay=login.post(request.apply(composite.testCode(secret,usedTime+30_000L)));
            assertEquals(403,replay.status()); assertNull(replay.setCookie());
            assertTrue(store.publicJson().contains("TOTP composite"));
        }
    }
    @Test void bannedPlayerCanLogInAndAppealWhilePublicPostingIsRestricted() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,2);
             var store=new CommunityStore(root.resolve("forum"));
             var composite=core.composite(root.resolve("web-attempts"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            composite.banned(true);
            var evidence=composite.login("Alice","secret",null,java.net.InetAddress.getLoopbackAddress());
            assertNotNull(evidence,"игровой бан не запрещает вход на сайт");
            var session=bound(sessions,composite,evidence,Duration.ofHours(1));
            var feedback=new FeedbackActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) ->
                core.probeWithCoreMonitor(() -> {
                    synchronized (sessions) {
                        var player=sessions.authenticate(token,p -> true);
                        if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                        // Test-only: this fixture holds monitors over disk I/O.
                        return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),false));
                    }
                }));
            String body="{\"action\":\"create\",\"body\":\"Please review my ban\"}";
            var request=new FeedbackActionApi.Request(true,List.of("https://example.org"),
                    List.of(WebSessionCookie.NAME+"="+session.sessionToken()),List.of(session.csrfToken()),
                    "application/json",body.getBytes(StandardCharsets.UTF_8));
            assertEquals(200,feedback.post(request).status());
            assertFalse(store.publicJson().contains("Please review my ban"));
            var forum=api(store,core,sessions,null,p -> true,p -> composite.publicForumAllowed(evidence));
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Idea\",\"body\":\"Text\"}";
            assertEquals(403,forum.post(request(session,session.csrfToken(),create)).status());
            assertNotNull(sessions.refreshCsrf(session.sessionToken(),p -> true));
            composite.banned(false);
            assertEquals(200,forum.post(request(session,session.csrfToken(),create)).status());
            core.changePassword();
            assertEquals(403,feedback.post(request).status());
        }
    }
    private static FeedbackActionApi appealApi(CommunityStore store,WebCoreTestBridge core,WebSessions sessions) {
        return new FeedbackActionApi(store,new WebOriginPolicy("https://example.org"),(token,csrf,operation) ->
            core.probeWithCoreMonitor(() -> {
                synchronized (sessions) {
                    var player=sessions.authenticate(token,p -> core.validAppeal(new WebCoreTestBridge.Identity(
                            p.accountId(),p.playerName(),p.securityRevision(),p.coreEpoch())));
                    if (player==null || !sessions.verifyCsrf(token,csrf)) return null;
                    // Test-only monitor held during I/O; no real role, throttle or ban integration.
                    return operation.apply(new CommunityStore.Actor(new CommunityStore.Identity(player.accountId(),player.playerName()),false));
                }
            }));
    }
    private static FeedbackActionApi.Request appealRequest(WebSessions.Issued session,String body) {
        return new FeedbackActionApi.Request(true,List.of("https://example.org"),
                List.of(WebSessionCookie.NAME+"="+session.sessionToken()),List.of(session.csrfToken()),
                "application/json",body.getBytes(StandardCharsets.UTF_8));
    }
    @Test void accountAppealRemainsPrivateAcrossRestartWithoutAnotherGameLogin() throws Exception {
        UUID gameId=UUID.randomUUID(); UUID accountId; WebCoreTestBridge.Identity old;
        try (var core=new WebCoreTestBridge(root,gameId); var sessions=new WebSessions(10,2);
             var store=new CommunityStore(root.resolve("forum")); var moderation=core.composite(root.resolve("attempts"))) {
            // Ban is in a synthetic ledger, not a live Purpur ban.
            moderation.banned(true);
            core.invalidateBinding(); // User cannot perform a new game login.
            core.enableAppealPrototype();
            old=core.appealLogin("secret"); assertNotNull(old); accountId=old.id();
            assertNotEquals(gameId,accountId); assertNull(core.appealLogin("wrong"));
            var session=sessions.issue(principal(old),Duration.ofHours(1));
            var api=appealApi(store,core,sessions);
            assertEquals(200,api.post(appealRequest(session,"{\"action\":\"create\",\"body\":\"Private ban appeal\"}")).status());
            assertFalse(store.publicJson().contains("Private ban appeal"));
        }
        try (var core=new WebCoreTestBridge(root,gameId); var sessions=new WebSessions(10,2);
             var store=new CommunityStore(root.resolve("forum")); var moderation=core.reopenComposite(root.resolve("attempts"))) {
            moderation.banned(true); core.invalidateBinding(); core.enableAppealPrototype();
            assertFalse(core.validAppeal(old));
            var again=core.appealLogin("secret"); assertNotNull(again); assertEquals(accountId,again.id());
            var session=sessions.issue(principal(again),Duration.ofHours(1));
            var api=appealApi(store,core,sessions);
            var response=api.post(appealRequest(session,"{\"action\":\"list\"}"));
            assertEquals(200,response.status()); assertTrue(response.json().contains("Private ban appeal"));
            assertFalse(store.publicJson().contains("Private ban appeal"));
            core.changePassword();
            assertEquals(403,api.post(appealRequest(session,"{\"action\":\"list\"}")).status());
        }
    }
    @Test void separateSessionsKeepTheirOwnCompositeEvidence() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"));
             var composite=core.composite(root.resolve("web-attempts"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var peer=java.net.InetAddress.getLoopbackAddress();
            var evidence1=composite.login("Alice","secret",null,peer); assertNotNull(evidence1);
            var first=bound(sessions,composite,evidence1,Duration.ofHours(1));
            composite.banned(true); composite.banned(false); // No request occurred while banned.
            var evidence2=composite.login("Alice","secret",null,peer); assertNotNull(evidence2);
            var second=bound(sessions,composite,evidence2,Duration.ofHours(1));
            var api=api(store,core,sessions,null,p -> true);
            String body="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Second session\",\"body\":\"Saved\"}";
            // Ban changes do not revoke either login; posting restrictions need a separate fence.
            assertEquals(200,api.post(request(first,first.csrfToken(),body)).status());
            assertEquals(200,api.post(request(second,second.csrfToken(),body)).status());
            assertNotNull(sessions.refreshCsrf(first.sessionToken(),p -> true));
            assertNotNull(sessions.refreshCsrf(second.sessionToken(),p -> true));
            assertEquals(2,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void compositeAdapterKeepsAttemptBudgetAcrossJournalReopen() throws Exception {
        UUID id=UUID.randomUUID(); long now=1_800_000_000_000L;
        Path attempts=root.resolve("web-attempts");
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,1);
             var store=new CommunityStore(root.resolve("forum"));
             var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var fixture=new java.util.concurrent.atomic.AtomicReference<>(core.composite(attempts));
            fixture.get().testClock(now);
            WebSessions.AccountVerifier verifier=p -> true; // Individual entries carry their own evidence.
            var login=new WebLoginApi(new WebOriginPolicy("https://example.org"),admission,(name,pass,totp,peer,ttl) -> {
                var current=fixture.get();
                var verified=current.login(name,pass,totp,peer);
                if (verified==null) return null;
                return bound(sessions,current,verified,ttl);
            },Duration.ofHours(1),Duration.ofDays(1));
            var peer=java.net.InetAddress.getLoopbackAddress();
            java.util.function.Function<String,WebLoginApi.Request> request=password -> {
                String body="{\"name\":\"Alice\",\"password\":\""+password+"\",\"totp\":\"\",\"remember\":false}";
                return new WebLoginApi.Request(true,List.of("https://example.org"),"application/json",body.getBytes(StandardCharsets.UTF_8),peer);
            };
            try {
                for(int i=0;i<5;i++) {
                    var result=login.post(request.apply("wrong")); assertEquals(403,result.status()); assertNull(result.setCookie());
                    fixture.get().simulateGameThrottleSuccess(peer);
                }
                fixture.get().close(); fixture.set(core.reopenComposite(attempts)); fixture.get().testClock(now+1);
                assertEquals(403,login.post(request.apply("secret")).status());
                fixture.get().testClock(now+600_000L);
                var result=login.post(request.apply("secret")); assertEquals(200,result.status());
                String csrf=JsonParser.parseString(result.json()).getAsJsonObject().get("csrf").getAsString();
                String body="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"After budget\",\"body\":\"Saved\"}";
                var action=new ForumActionApi.Request(true,List.of("https://example.org"),List.of(result.setCookie().split(";",2)[0]),
                        List.of(csrf),"application/json",body.getBytes(StandardCharsets.UTF_8));
                assertEquals(200,api(store,core,sessions,null,verifier).post(action).status());
            } finally { fixture.get().close(); }
        }
    }
    @Test void isolatedHttpRoundTripPublishesWithRealCoreAndSession() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions); var actions=api(store,core,sessions,null);
            // Plain loopback transport with synthetic HTTPS flag, for tests only.
            // It is NOT a real HTTP parser, TLS termination or production adapter.
            var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"),0),8);
            server.createContext("/api/forum/actions",exchange -> {
                try (exchange) {
                    if (!"POST".equals(exchange.getRequestMethod()) || !"/api/forum/actions".equals(exchange.getRequestURI().toString())) {
                        exchange.sendResponseHeaders(405,-1); return;
                    }
                    var headers=exchange.getRequestHeaders();
                    var request=new ForumActionApi.Request(true,headers.getOrDefault("Origin",List.of()),headers.getOrDefault("Cookie",List.of()),
                            headers.getOrDefault("X-CSRF-Token",List.of()),headers.getFirst("Content-Type"),exchange.getRequestBody().readNBytes(24_001));
                    var result=actions.post(request); byte[] body=result.json().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
                    exchange.getResponseHeaders().set("Cache-Control","no-store");
                    exchange.sendResponseHeaders(result.status(),body.length); exchange.getResponseBody().write(body);
                }
            });
            server.start();
            try {
                var client=java.net.http.HttpClient.newHttpClient();
                var address=java.net.URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/api/forum/actions");
                String create="{\"action\":\"create\",\"category\":\"BUILDS\",\"title\":\"Из сети\",\"body\":\"Сохранено\"}";
                var request=java.net.http.HttpRequest.newBuilder(address).header("Origin","https://example.org")
                        .header("Cookie",WebSessionCookie.NAME+"="+session.sessionToken()).header("X-CSRF-Token",session.csrfToken())
                        .header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(create)).build();
                var response=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode()); assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());
                assertTrue(store.publicJson().contains("Из сети"));
                sessions.revoke(session.sessionToken());
                assertEquals(403,client.send(request,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
                assertEquals(1,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            } finally { server.stop(0); }
        }
    }
    @Test void actualGameLoginThroughHttpsParserAndFileStoreRevokesOnPasswordChange() throws Exception {
        // Isolated certificate, with an explicit test trust store; never a deployment credential.
        Path key=root.resolve("test.p12"); char[] password="unit-test-pass".toCharArray();
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        Process process=new ProcessBuilder(keytool,"-genkeypair","-alias","test","-keyalg","RSA","-keysize","2048",
                "-validity","3","-dname","CN=example.org","-ext","SAN=dns:example.org",
                "-storetype","PKCS12","-keystore",key.toString(),"-storepass",new String(password),"-noprompt")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
        try { java.nio.file.Files.setPosixFilePermissions(key,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (UnsupportedOperationException ignored) { }
        var keys=java.security.KeyStore.getInstance("PKCS12");
        try(var in=java.nio.file.Files.newInputStream(key)) { keys.load(in,password); }
        var trust=java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()); trust.load(null,null);
        trust.setCertificateEntry("test",keys.getCertificate("test"));
        var listener=SecureTransport.bind(java.net.InetAddress.getLoopbackAddress(),0,key,password,"example.org",trust);
        java.util.Arrays.fill(password,'\0');
        var tm=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var client=javax.net.ssl.SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,1);
             var store=new CommunityStore(root.resolve("forum"));
             var admission=new LoginAdmission(2,30,10,20,30,Duration.ofMinutes(1));
             var composite=core.composite(root.resolve("web-attempts"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            // The binding is per session, but issuance still has no production fence.
            WebSessions.AccountVerifier verifier=p -> true; // Composite evidence is per-entry, checked by WebSessions.
            var loginApi=new WebLoginApi(new WebOriginPolicy("https://example.org"),admission,(name,pass,totp,peer,ttl) -> {
                var verified=composite.login(name,pass,totp,peer);
                if (verified==null) return null;
                return bound(sessions,composite,verified,ttl);
            },Duration.ofHours(1),Duration.ofDays(1));
            var sessionApi=new WebSessionApi(new WebOriginPolicy("https://example.org"),sessions,verifier);
            try (var server=new ReadOnlyHttpServer(listener,target -> null,api(store,core,sessions,null,verifier),loginApi,sessionApi,5000,3000)) {
                server.start();
                String loginBody="{\"name\":\"Alice\",\"password\":\"secret\",\"totp\":\"\",\"remember\":false}";
                String loginRaw="POST /api/auth/login HTTP/1.1\r\nHost: example.org\r\nOrigin: https://example.org\r\nContent-Type: application/json\r\nContent-Length: "+loginBody.length()+"\r\n\r\n"+loginBody;
                String wrong=loginRaw.replace("secret","xxxxxx");
                String failed=httpsRequest(client,server.port(),wrong);
                assertTrue(failed.startsWith("HTTP/1.1 403")); assertFalse(failed.contains("Set-Cookie:"));
                String result=httpsRequest(client,server.port(),loginRaw);
                assertTrue(result.startsWith("HTTP/1.1 200"));
                String cookie=result.lines().filter(line -> line.startsWith("Set-Cookie: ")).findFirst().orElseThrow().substring("Set-Cookie: ".length());
                assertTrue(cookie.contains("; Secure; HttpOnly; SameSite=Strict"));
                String csrf=JsonParser.parseString(result.substring(result.indexOf("\r\n\r\n")+4)).getAsJsonObject().get("csrf").getAsString();
                assertFalse(result.substring(result.indexOf("\r\n\r\n")+4).contains(cookie.split(";",2)[0]));
                String sessionRaw="POST /api/auth/session HTTP/1.1\r\nHost: example.org\r\nOrigin: https://example.org\r\nCookie: "+cookie.split(";",2)[0]+"\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}";
                String restored=httpsRequest(client,server.port(),sessionRaw);
                assertTrue(restored.startsWith("HTTP/1.1 200"));
                var restoredJson=JsonParser.parseString(restored.substring(restored.indexOf("\r\n\r\n")+4)).getAsJsonObject();
                assertEquals("Alice",restoredJson.get("name").getAsString());
                String restoredCsrf=restoredJson.get("csrf").getAsString();
                String body="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"TLS forum\",\"body\":\"Saved\"}";
                String raw="POST /api/forum/actions HTTP/1.1\r\nHost: example.org\r\nOrigin: https://example.org\r\nCookie: "+cookie.split(";",2)[0]+
                        "\r\nX-CSRF-Token: "+csrf+"\r\nContent-Type: application/json\r\nContent-Length: "+body.length()+"\r\n\r\n"+body;
                assertTrue(httpsRequest(client,server.port(),raw).startsWith("HTTP/1.1 200"));
                assertTrue(store.publicJson().contains("TLS forum"));
                String logoutRaw=sessionRaw.replace("/api/auth/session", "/api/auth/logout")
                        .replace("Content-Type:", "X-CSRF-Token: "+restoredCsrf+"\r\nContent-Type:");
                String loggedOut=httpsRequest(client,server.port(),logoutRaw);
                assertTrue(loggedOut.startsWith("HTTP/1.1 200"));
                assertTrue(loggedOut.contains("Set-Cookie: "+WebSessionCookie.clear()));
                assertTrue(httpsRequest(client,server.port(),raw).startsWith("HTTP/1.1 403"));
                // A game ban does not revoke the site session; public posting is a separate policy.
                String third=httpsRequest(client,server.port(),loginRaw);
                assertTrue(third.startsWith("HTTP/1.1 200"));
                String cookie3=cookieFrom(third), csrf3=csrfFrom(third);
                String thirdSession=sessionRaw.replace(cookie.split(";",2)[0],cookie3);
                composite.banned(true);
                assertTrue(httpsRequest(client,server.port(),thirdSession).startsWith("HTTP/1.1 200"));
                composite.banned(false);
                assertTrue(httpsRequest(client,server.port(),thirdSession).startsWith("HTTP/1.1 200"));
                String thirdLogout=thirdSession.replace("/api/auth/session", "/api/auth/logout")
                        .replace("Content-Type:", "X-CSRF-Token: "+csrf3+"\r\nContent-Type:");
                assertTrue(httpsRequest(client,server.port(),thirdLogout).startsWith("HTTP/1.1 200"));
                // Advance the fixture clock to a new rate window, not a production policy.
                composite.testClock(System.currentTimeMillis()+600_000L);
                String fourth=httpsRequest(client,server.port(),loginRaw);
                assertTrue(fourth.startsWith("HTTP/1.1 200"));
                String cookie4=cookieFrom(fourth), csrf4=csrfFrom(fourth);
                String fourthRaw=raw.replace(cookie.split(";",2)[0],cookie4).replace(csrf,csrf4);
                core.changePassword();
                assertTrue(httpsRequest(client,server.port(),fourthRaw).startsWith("HTTP/1.1 403"));
                assertEquals(1,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            }
        }
        try (var restored=new CommunityStore(root.resolve("forum"))) {
            assertTrue(restored.publicJson().contains("TLS forum"));
        }
    }
    private static String cookieFrom(String response) {
        return response.lines().filter(line -> line.startsWith("Set-Cookie: ")).findFirst().orElseThrow()
                .substring("Set-Cookie: ".length()).split(";",2)[0];
    }
    private static String csrfFrom(String response) {
        return JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject().get("csrf").getAsString();
    }
    private static String httpsRequest(javax.net.ssl.SSLContext client, int port, String request) throws Exception {
        var raw=new java.net.Socket(java.net.InetAddress.getLoopbackAddress(),port);
        try (var socket=(javax.net.ssl.SSLSocket)client.getSocketFactory().createSocket(raw,"example.org",port,true)) {
            socket.setSoTimeout(5000); var params=socket.getSSLParameters(); params.setEndpointIdentificationAlgorithm("HTTPS"); socket.setSSLParameters(params);
            socket.startHandshake(); socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test void logoutAndForgedIdentityCannotPublish() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum"))) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions); var api=api(store,core,sessions,null);
            String forged="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Hello\",\"body\":\"Body\",\"author\":\"Bob\"}";
            assertEquals(400,api.post(request(session,session.csrfToken(),forged)).status());
            sessions.revoke(session.sessionToken());
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Hello\",\"body\":\"Body\"}";
            assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
            assertEquals(0,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
        }
    }
    @Test void monitorProbeOrdersPasswordChangeAgainstCommitButBlocksCore() throws Exception {
        UUID id=UUID.randomUUID();
        try (var core=new WebCoreTestBridge(root,id); var sessions=new WebSessions(10,3);
             var store=new CommunityStore(root.resolve("forum")); var executor=Executors.newFixedThreadPool(2)) {
            assertTrue(core.actualGameLogin(id,"secret"));
            var session=login(core,sessions);
            var entered=new CountDownLatch(1); var release=new CountDownLatch(1); var changeStarted=new CountDownLatch(1);
            var api=api(store,core,sessions,() -> {
                entered.countDown();
                try { if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            });
            String create="{\"action\":\"create\",\"category\":\"IDEAS\",\"title\":\"Ordered\",\"body\":\"Body\"}";
            try {
                var writing=executor.submit(() -> api.post(request(session,session.csrfToken(),create)));
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                var changing=executor.submit(() -> { changeStarted.countDown(); core.changePassword(); });
                assertTrue(changeStarted.await(5,TimeUnit.SECONDS));
                assertThrows(TimeoutException.class,() -> changing.get(250,TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals(200,writing.get(5,TimeUnit.SECONDS).status());
                changing.get(5,TimeUnit.SECONDS);
                assertEquals(403,api.post(request(session,session.csrfToken(),create)).status());
                assertEquals(1,JsonParser.parseString(store.publicJson()).getAsJsonObject().get("totalTopics").getAsInt());
            } finally { release.countDown(); }
        }
    }
}
