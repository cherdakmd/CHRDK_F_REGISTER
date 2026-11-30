package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * TEST/DEVELOPMENT ONLY. This server deliberately impersonates fictional demo players,
 * fabricates the secure-transport property, and does not validate Minecraft accounts.
 * NEVER deploy it or use real user data. The production server does not invoke it.
 */
public final class ForumDevServer implements AutoCloseable {
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService workers;
    private final CommunityStore store;
    private final WebSessions sessions;
    private final Map<String,WebSessions.Issued> demoSessions;
    private final Map<String,CommunityStore.Identity> demoIdentities;
    private final ForumActionApi actions;
    private final Path site;
    private static final String TEST_ORIGIN="https://demo.example";
    private static final Map<String,String> ASSETS=Map.of("/","index.html","/index.html","index.html",
            "/style.css","style.css","/app.js","app.js","/hero.png","hero.png");

    private ForumDevServer(String host,int port,Path data,Path site) throws IOException {
        this.site=site.toAbsolutePath().normalize();
        store=new CommunityStore(data);
        sessions=new WebSessions(10,2);
        var epoch=UUID.randomUUID();
        var alice=new CommunityStore.Identity(UUID.nameUUIDFromBytes("fictional-Alice".getBytes(StandardCharsets.UTF_8)),"Alice");
        var bob=new CommunityStore.Identity(UUID.nameUUIDFromBytes("fictional-Bob".getBytes(StandardCharsets.UTF_8)),"Bob");
        var demo=new CommunityStore.Identity(UUID.nameUUIDFromBytes("fictional-Demo".getBytes(StandardCharsets.UTF_8)),"Demo");
        demoIdentities=Map.of("Alice",alice,"Bob",bob,"Demo",demo);
        var issued=new java.util.HashMap<String,WebSessions.Issued>();
        for (var entry:demoIdentities.entrySet()) {
            var i=entry.getValue();
            issued.put(entry.getKey(),sessions.issue(new WebSessions.Principal(i.accountId(),i.playerName(),0,epoch),Duration.ofHours(12)));
        }
        demoSessions=Map.copyOf(issued);
        // Deliberately fake authentication. This is not a Core/production fence.
        actions=new ForumActionApi(store,new WebOriginPolicy(TEST_ORIGIN),(token,csrf,operation) -> {
            synchronized (sessions) {
                var p=sessions.authenticate(token,ignored -> true);
                if (p==null || !sessions.verifyCsrf(token,csrf)) return null;
                return operation.apply(new CommunityStore.Identity(p.accountId(),p.playerName()));
            }
        });
        server=HttpServer.create(new InetSocketAddress(host,port),16);
        workers=Executors.newFixedThreadPool(4,r -> { var thread=new Thread(r,"forum-preview"); thread.setDaemon(true); return thread; });
        server.setExecutor(workers);
        server.createContext("/",this::handle);
    }
    public static ForumDevServer start(String host,int port,Path data,Path site) throws IOException {
        var result=new ForumDevServer(host,port,data,site); result.server.start(); return result;
    }
    int port() { return server.getAddress().getPort(); }
    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var uri=exchange.getRequestURI(); String path=uri.getRawPath();
            if (exchange.getRequestMethod().equals("GET")) {
                if (path.equals("/api/forum")) {
                    String target="/api/forum"+(uri.getRawQuery()==null?"":"?"+uri.getRawQuery());
                    var result=ForumHttp.route(store,target);
                    if (result.status()!=200) { send(exchange,result.status(),result.type(),result.body()); return; }
                    JsonObject json=JsonParser.parseString(new String(result.body(),StandardCharsets.UTF_8)).getAsJsonObject();
                    json.addProperty("available",true); json.addProperty("demo",true); json.addProperty("interactiveDemo",true); json.addProperty("persistentDemo",true);
                    send(exchange,200,"application/json; charset=utf-8",json.toString().getBytes(StandardCharsets.UTF_8)); return;
                }
                if (path.equals("/api/news")) { send(exchange,200,"application/json; charset=utf-8",bytes("{\"releases\":[],\"status\":\"disabled\"}")); return; }
                if (path.equals("/api/chat")) { send(exchange,503,"application/json; charset=utf-8",bytes("{\"available\":false}")); return; }
                var file=ASSETS.get(path);
                if (file!=null && uri.getRawQuery()==null) {
                    String type=file.endsWith(".html")?"text/html; charset=utf-8":file.endsWith(".css")?"text/css; charset=utf-8":file.endsWith(".js")?"text/javascript; charset=utf-8":"image/png";
                    send(exchange,200,type,Files.readAllBytes(site.resolve(file))); return;
                }
                send(exchange,404,"text/plain; charset=utf-8",bytes("Not found")); return;
            }
            if (!exchange.getRequestMethod().equals("POST") || !path.equals("/api/forum-demo") || uri.getRawQuery()!=null) {
                send(exchange,405,"text/plain; charset=utf-8",bytes("Method not allowed")); return;
            }
            // Additional protection for the shared demo; still not real authentication.
            String origin=exchange.getRequestHeaders().getFirst("Origin"), host=exchange.getRequestHeaders().getFirst("Host");
            try {
                URI parsed=URI.create(origin==null?"":origin);
                if (!("https".equals(parsed.getScheme()) || "http".equals(parsed.getScheme())) || host==null
                        || !host.equalsIgnoreCase(parsed.getRawAuthority()) || !"".equals(parsed.getRawPath())
                        || parsed.getRawQuery()!=null || parsed.getRawFragment()!=null) throw new IllegalArgumentException();
            } catch (IllegalArgumentException badOrigin) { send(exchange,403,"application/json",bytes("{\"ok\":false}")); return; }
            if (!"application/json".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                send(exchange,400,"application/json",bytes("{\"ok\":false}")); return;
            }
            byte[] body=exchange.getRequestBody().readNBytes(24_001);
            if (body.length>24_000) { send(exchange,400,"application/json",bytes("{\"ok\":false}")); return; }
            try {
                JsonObject input=JsonParser.parseString(new String(body,StandardCharsets.UTF_8)).getAsJsonObject();
                String actor=string(input,"actor"), operation=string(input,"action");
                var session=demoSessions.get(actor); var identity=demoIdentities.get(actor);
                if (session==null || identity==null) throw new IllegalArgumentException();
                JsonObject payload=new JsonObject();
                switch(operation) {
                    case "create" -> { exact(input,"action","actor","title","body","category"); payload.addProperty("action","create"); copy(input,payload,"title","body","category"); }
                    case "reply" -> { exact(input,"action","actor","id","body"); payload.addProperty("action","reply"); payload.addProperty("topicId",string(input,"id")); copy(input,payload,"body"); }
                    case "edit" -> { exact(input,"action","actor","id","title","body"); payload.addProperty("action","editTopic"); payload.addProperty("topicId",string(input,"id")); copy(input,payload,"title","body"); }
                    case "delete" -> { exact(input,"action","actor","id"); payload.addProperty("action","deleteTopic"); payload.addProperty("topicId",string(input,"id")); }
                    case "like" -> { exact(input,"action","actor","id"); String id=string(input,"id"); payload.addProperty("action","like"); payload.addProperty("targetId",id); payload.addProperty("value",!store.likedBy(identity,id)); }
                    default -> throw new IllegalArgumentException();
                }
                // The synthetic cookie/CSRF are private to this test process, not browser authentication.
                var request=new ForumActionApi.Request(true,List.of(TEST_ORIGIN),List.of(WebSessionCookie.NAME+"="+session.sessionToken()),
                        List.of(session.csrfToken()),"application/json",bytes(payload.toString()));
                var result=actions.post(request);
                send(exchange,result.status(),"application/json; charset=utf-8",bytes(result.json()));
            } catch (RuntimeException | IOException invalid) { send(exchange,400,"application/json",bytes("{\"ok\":false}")); }
        }
    }
    private static String string(JsonObject input,String key) {
        var value=input.get(key);
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
        return value.getAsString();
    }
    private static void copy(JsonObject from,JsonObject to,String... keys) { for (String key:keys) to.addProperty(key,string(from,key)); }
    private static void exact(JsonObject input,String... keys) {
        if (!input.keySet().equals(java.util.Set.of(keys))) throw new IllegalArgumentException();
    }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static void send(HttpExchange exchange,int status,String type,byte[] body) throws IOException {
        var h=exchange.getResponseHeaders(); h.set("Content-Type",type); h.set("Cache-Control","no-store");
        h.set("X-Content-Type-Options","nosniff");
        h.set("Content-Security-Policy","default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'");
        exchange.sendResponseHeaders(status,body.length); exchange.getResponseBody().write(body);
    }
    @Override public void close() throws IOException { server.stop(0); workers.shutdownNow(); sessions.close(); store.close(); }
    public static void main(String[] args) throws Exception {
        if (args.length!=4) throw new IllegalArgumentException("Usage: host port demo-data-directory site-directory");
        var server=start(args[0],Integer.parseInt(args[1]),Path.of(args[2]),Path.of(args[3]));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { server.close(); } catch (IOException ignored) { } }));
        System.out.println("FICTIONAL PREVIEW ONLY: no real game authentication; shared public demo data. Never use in production.");
        System.out.println("Listening on "+args[0]+":"+server.port());
    }
}
