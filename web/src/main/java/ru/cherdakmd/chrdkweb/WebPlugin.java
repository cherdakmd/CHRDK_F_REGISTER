package ru.cherdakmd.chrdkweb;

import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Read-only by default; the separate Core integration mode is strictly for isolated loopback tests. */
public final class WebPlugin extends JavaPlugin {
    private static final Map<String, String> FILES = Map.of(
        "/", "index.html", "/index.html", "index.html", "/style.css", "style.css",
        "/app.js", "app.js", "/hero.png", "hero.png");
    private static final Map<String,String> LOCAL_FILES=Map.of(
        "/local-test-forum", "forum.html", "/local-test-forum.css", "forum.css",
        "/local-test-forum.js", "forum.js", "/local-test-start.js", "start.js");
    private final ReleaseFeed releases = new ReleaseFeed();
    private ReadOnlyHttpServer server;
    private CommunityStore community;
    private LocalWebRuntime localRuntime;
    private ScheduledExecutorService news;
    private Map<String,ReadOnlyHttpServer.Response> assets;
    private Map<String,ReadOnlyHttpServer.Response> localAssets=Map.of();

    static boolean validHost(String host, boolean publicOptIn) {
        if ("127.0.0.1".equals(host) || "::1".equals(host)) return true;
        return publicOptIn && ("0.0.0.0".equals(host) || "::".equals(host));
    }
    @Override public void onEnable() {
        // Web must remain closed even when Core is absent or has failed to load.
        try { MigrationStartGuard.requireClear(getDataFolder().toPath()); }
        catch (IOException | SecurityException failure) {
            getLogger().severe("Core/Web migration guard blocked Web startup; verified recovery required.");
            return;
        }
        saveDefaultConfig();
        var directory=getDataFolder().toPath();
        // A separate marker explicitly requests local permission repair and password creation.
        if (java.nio.file.Files.exists(directory.resolve(TlsStorageSetup.REQUEST), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try { TlsStorageSetup.prepare(directory); getLogger().info("TLS storage setup: prepared (password never logged)."); }
            catch (IOException | SecurityException error) { getLogger().warning("TLS storage setup: not prepared; check ownership, POSIX permissions and existing files."); }
        }
        // The non-secret probe marker explicitly opts into a metadata-only storage check.
        if (java.nio.file.Files.exists(directory.resolve(TlsStorageDiagnostics.PROBE), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            var result=TlsStorageDiagnostics.inspect(directory);
            getLogger().info("TLS storage check (POSIX only): directory="+result.directory()+", probe="+result.probe()+", keystore="+result.keystore()+", password="+result.password());
        }
        if (!getConfig().getBoolean("enabled", false)) { getLogger().info("CHRDK_Web OBT disabled by default."); return; }
        try {
            String host = getConfig().getString("host", "127.0.0.1");
            if (!validHost(host, getConfig().getBoolean("public-read-only",false))) throw new IllegalArgumentException("Invalid host or public-read-only is not enabled");
            int port = getConfig().getInt("port", 8099);
            if (port < 1024 || port > 65535) throw new IllegalArgumentException("Port must be in 1024..65535");
            Map<String,ReadOnlyHttpServer.Response> loaded=new HashMap<>();
            for(var entry:FILES.entrySet()) {
                String file=entry.getValue();
                String mime=file.endsWith(".html")?"text/html; charset=utf-8":file.endsWith(".css")?"text/css; charset=utf-8":file.endsWith(".js")?"text/javascript; charset=utf-8":"image/png";
                byte[] bytes;
                try(var resource=getResource("site/"+file)) {
                    if(resource==null) throw new IOException("Missing website asset");
                    bytes=resource.readNBytes(3_000_001);
                }
                if(bytes.length>3_000_000) throw new IOException("Website asset too large");
                loaded.put(entry.getKey(),new ReadOnlyHttpServer.Response(200,mime,bytes));
            }
            assets=Map.copyOf(loaded);
            community = new CommunityStore(getDataFolder().toPath().resolve("community"));
            if (getConfig().contains("tls.enabled") && !getConfig().isBoolean("tls.enabled"))
                throw new IllegalArgumentException("TLS enabled must be a boolean");
            boolean useTls=getConfig().getBoolean("tls.enabled", false);
            if (getConfig().contains("local-core-test.enabled") && !getConfig().isBoolean("local-core-test.enabled"))
                throw new IllegalArgumentException("Local Core test enabled must be a boolean");
            boolean localTest=getConfig().getBoolean("local-core-test.enabled",false);
            if (getConfig().contains("local-core-test.proxy-enabled") && !getConfig().isBoolean("local-core-test.proxy-enabled"))
                throw new IllegalArgumentException("Local proxy test enabled must be a boolean");
            boolean proxyTest=getConfig().getBoolean("local-core-test.proxy-enabled",false);
            if (proxyTest && !localTest) throw new IllegalArgumentException("Local proxy test requires local Core test");
            if (getConfig().contains("proxy-read-only.enabled") && !getConfig().isBoolean("proxy-read-only.enabled"))
                throw new IllegalArgumentException("Read-only proxy enabled must be a boolean");
            boolean readOnlyProxy=getConfig().getBoolean("proxy-read-only.enabled",false);
            if (readOnlyProxy && !PublicProxyPolicy.allows(host,useTls,getConfig().getBoolean("public-read-only",false),localTest,proxyTest))
                throw new IllegalArgumentException("Read-only proxy requires public bind, TLS, and no local test mode");
            String hostname=getConfig().getString("tls.hostname", "");
            if (localTest) {
                String origin=getConfig().getString("local-core-test.origin", "");
                if (proxyTest ? !LocalWebPolicy.allowsProxy(host,useTls,port,origin)
                              : !LocalWebPolicy.allows(host,useTls,hostname,port,origin))
                    throw new IllegalArgumentException("Core test requires loopback, TLS and a valid origin");
                Map<String,ReadOnlyHttpServer.Response> local=new HashMap<>();
                for (var entry:LOCAL_FILES.entrySet()) {
                    String file=entry.getValue();
                    String mime=file.endsWith(".html") ? "text/html; charset=utf-8"
                            : file.endsWith(".css") ? "text/css; charset=utf-8" : "text/javascript; charset=utf-8";
                    byte[] bytes;
                    try (var resource=getResource("local-core-test-site/"+file)) {
                        if (resource==null) throw new IOException("Missing local test website asset");
                        bytes=resource.readNBytes(1_000_001);
                    }
                    if (bytes.length>1_000_000) throw new IOException("Local test website asset too large");
                    local.put(entry.getKey(),new ReadOnlyHttpServer.Response(200,mime,bytes));
                }
                // The direct test page is intentionally not exposed over the proxy route.
                if (!proxyTest) localAssets=Map.copyOf(local);
                localRuntime=LocalWebBootstrap.open(this,community,origin);
            }
            if (useTls) {
                String passwordSource=getConfig().getString("tls.password-source", "environment");
                char[] password;
                if ("environment".equals(passwordSource)) {
                    String pass=System.getenv("CHRDK_WEB_TLS_PASSWORD");
                    if (pass == null || pass.isEmpty()) throw new IllegalArgumentException("TLS key password is not configured");
                    password=pass.toCharArray();
                } else if ("file".equals(passwordSource)) {
                    password=TlsPasswordFile.read(getDataFolder().toPath());
                } else throw new IllegalArgumentException("Invalid TLS password source");
                try {
                    if (readOnlyProxy) {
                        var proxyCertificate=ProxyCertificateFile.read(directory);
                        var trust=ProxyCertificateFile.readServerTrust(directory);
                        var listener=SecureTransport.bindReadOnlyProxy(InetAddress.getByName(host),port,
                                directory.resolve("web-tls.p12"),password,hostname,trust,proxyCertificate);
                        try {
                            server=new ReadOnlyHttpServer(listener,this::proxyReadOnlyRoute,proxyCertificate,
                                    ReadOnlyHttpServer.LIFETIME_MILLIS,3000);
                        } catch (Exception | Error error) {
                            try { listener.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
                            throw error;
                        }
                    } else if (proxyTest) {
                        var proxyCertificate=ProxyCertificateFile.read(directory);
                        String trustSource=getConfig().getString("local-core-test.server-trust-source", "system");
                        java.security.KeyStore serverTrust;
                        if ("system".equals(trustSource)) serverTrust=null;
                        else if ("pinned".equals(trustSource)) serverTrust=ProxyCertificateFile.readServerTrust(directory);
                        else throw new IllegalArgumentException("Invalid test server trust source");
                        var listener=SecureTransport.bindProxyTest(InetAddress.getByName(host),port,
                                directory.resolve("web-tls.p12"),password,hostname,serverTrust,proxyCertificate);
                        try {
                            server=new ReadOnlyHttpServer(listener,this::route,localRuntime.forum,localRuntime.login,
                                    localRuntime.session,localRuntime.feedback,proxyCertificate,ReadOnlyHttpServer.LIFETIME_MILLIS,3000);
                        } catch (Exception | Error error) {
                            try { listener.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
                            throw error;
                        }
                    } else {
                        var listener=SecureTransport.bind(InetAddress.getByName(host),port,
                                directory.resolve("web-tls.p12"),password,hostname);
                        server=localRuntime==null ? new ReadOnlyHttpServer(listener,this::route)
                                : new ReadOnlyHttpServer(listener,this::route,localRuntime.forum,localRuntime.login,
                                        localRuntime.session,localRuntime.feedback,ReadOnlyHttpServer.LIFETIME_MILLIS,3000);
                    }
                } finally { java.util.Arrays.fill(password, '\0'); }
            } else server=new ReadOnlyHttpServer(InetAddress.getByName(host),port,this::route);
            server.start();
            if (getConfig().getBoolean("news.github-enabled", true)) {
                releases.enable();
                news = Executors.newSingleThreadScheduledExecutor(r -> ReadOnlyHttpServer.daemon(r,"chrdk-web-news"));
                news.scheduleWithFixedDelay(releases::refresh, 0, 10, TimeUnit.MINUTES);
            } else releases.disable();
            if (readOnlyProxy) getLogger().info("CHRDK_Web pinned mTLS read-only proxy started on "+host+":"+port+". Login and writes are disabled.");
            else if (localRuntime==null) getLogger().warning("CHRDK_Web read-only started on "+host+":"+port+" ("+(useTls?"HTTPS":"HTTP")+"). No login or posting. Monitor server resources.");
            else if (proxyTest) getLogger().warning("Local Core/Web proxy test running on loopback mTLS. Never expose it or use real accounts.");
            else getLogger().warning("Local Core/Web test running on loopback HTTPS. Never expose it or use real accounts.");
        } catch (Exception error) {
            closeResources();
            getLogger().severe("CHRDK_Web did not start: " + error.getMessage());
        }
    }
    /** No site files, account handlers or test endpoints on the public proxy. */
    private ReadOnlyHttpServer.Response proxyReadOnlyRoute(String target) {
        if (target.equals("/api/news")) return json(releases.json());
        var forum=ForumHttp.route(community,target);
        if (forum!=null) return forum;
        return ChatHttp.route(null,target); // fail unavailable until real chat delivery is connected
    }
    private ReadOnlyHttpServer.Response route(String target) {
        // No verified public-global-chat source is connected yet: fail unavailable, not an invented empty feed.
        var chat=ChatHttp.route(null,target);
        if (chat != null) return chat;
        var forum=ForumHttp.route(community,target);
        if (forum != null) return forum;
        String path=target.split("\\?",2)[0];
        // Never expose test UI in read-only mode, even if the assets are in the JAR.
        if (localRuntime!=null && localAssets.containsKey(path)) return localAssets.get(path);
        if ("/api/news".equals(path)) return json(releases.json());
        return assets.get(path);
    }
    private static ReadOnlyHttpServer.Response json(String value) { return new ReadOnlyHttpServer.Response(200,"application/json; charset=utf-8",value.getBytes(StandardCharsets.UTF_8)); }
    @Override public void onDisable() { closeResources(); }
    private void closeResources() {
        releases.disable();
        if (server != null) { server.close(); server = null; }
        if (news != null) { news.shutdownNow(); news = null; }
        if (localRuntime != null) { localRuntime.close(); localRuntime = null; }
        localAssets=Map.of();
        if (community != null) { try { community.close(); } catch (IOException e) { getLogger().warning("Could not close community storage"); } community = null; }
    }
}
