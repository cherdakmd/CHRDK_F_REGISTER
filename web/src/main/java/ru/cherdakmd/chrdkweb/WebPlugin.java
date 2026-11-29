package ru.cherdakmd.chrdkweb;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Early read-only prototype; never exposes game authentication or player data. */
public final class WebPlugin extends JavaPlugin {
    private static final Map<String, String> FILES = Map.of(
        "/", "index.html", "/index.html", "index.html", "/style.css", "style.css",
        "/app.js", "app.js", "/hero.png", "hero.png");
    private final ReleaseFeed releases = new ReleaseFeed();
    private HttpServer server;
    private CommunityStore community;
    private ThreadPoolExecutor workers;
    private ScheduledExecutorService news;

    @Override public void onEnable() {
        saveDefaultConfig();
        if (!getConfig().getBoolean("enabled", false)) {
            getLogger().info("CHRDK_Web prototype disabled by default.");
            return;
        }
        try {
            String host = getConfig().getString("host", "127.0.0.1");
            // This version is deliberately confined to local development only. Do not trust DNS aliases.
            if (!"127.0.0.1".equals(host) && !"::1".equals(host)) throw new IllegalArgumentException("Only loopback is allowed in this prototype");
            int port = getConfig().getInt("port", 8099);
            if (port < 1024 || port > 65535) throw new IllegalArgumentException("Port must be in 1024..65535");
            community = new CommunityStore(getDataFolder().toPath().resolve("community"));
            InetAddress address = InetAddress.getByName(host);
            server = HttpServer.create(new InetSocketAddress(address, port), 32);
            workers = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), r -> {
                Thread thread = new Thread(r, "chrdk-web-http"); thread.setDaemon(true); return thread;
            });
            server.setExecutor(workers);
            server.createContext("/", this::handle);
            server.start();
            if (getConfig().getBoolean("news.github-enabled", true)) {
                news = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread thread = new Thread(r, "chrdk-web-news"); thread.setDaemon(true); return thread;
                });
                news.scheduleWithFixedDelay(releases::refresh, 0, 10, TimeUnit.MINUTES);
            }
            getLogger().warning("Local-only CHRDK_Web prototype started; not for production or public proxying.");
        } catch (Exception error) {
            closeResources();
            getLogger().severe("CHRDK_Web did not start: " + error.getMessage());
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET"); send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed".getBytes(StandardCharsets.UTF_8)); return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if ("/api/news".equals(path)) { send(exchange, 200, "application/json; charset=utf-8", releases.json().getBytes(StandardCharsets.UTF_8)); return; }
            if ("/api/forum".equals(path)) {
                try { send(exchange, 200, "application/json; charset=utf-8", community.publicJson().getBytes(StandardCharsets.UTF_8)); }
                catch (IOException error) { send(exchange, 503, "text/plain; charset=utf-8", "Forum unavailable".getBytes(StandardCharsets.UTF_8)); }
                return;
            }
            String file = FILES.get(path);
            if (file == null) { send(exchange, 404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8)); return; }
            String mime = file.endsWith(".html") ? "text/html; charset=utf-8" : file.endsWith(".css") ? "text/css; charset=utf-8" : file.endsWith(".js") ? "text/javascript; charset=utf-8" : "image/png";
            byte[] bytes;
            try (var resource = getResource("site/" + file)) {
                if (resource == null) { send(exchange, 404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8)); return; }
                bytes = resource.readAllBytes();
            }
            send(exchange, 200, mime, bytes);
        }
    }
    private static void send(HttpExchange exchange, int status, String mime, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mime);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
    @Override public void onDisable() { closeResources(); }
    private void closeResources() {
        if (server != null) { server.stop(0); server = null; }
        if (news != null) { news.shutdownNow(); news = null; }
        if (workers != null) { workers.shutdownNow(); workers = null; }
        if (community != null) { try { community.close(); } catch (IOException e) { getLogger().warning("Could not close community storage"); } community = null; }
    }
}
