package ru.cherdakmd.chrdkweb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The deployed constructor remains read-only. A separate HTTPS-only constructor can
 * route forum actions when a real authorization fence exists; it is not enabled by
 * WebPlugin and must never be given a synthetic or check-then-act fence in production.
 */
final class ReadOnlyHttpServer implements AutoCloseable {
    static final int MAX_HEADER = 8192;
    static final long LIFETIME_MILLIS = 8000;
    record Response(int status, String type, byte[] body, String setCookie) {
        Response(int status, String type, byte[] body) { this(status,type,body,null); }
        Response {
            if (setCookie != null && (setCookie.length()>512 || !setCookie.startsWith(WebSessionCookie.NAME+"=")
                    || setCookie.chars().anyMatch(c -> c<32 || c>126))) throw new IllegalArgumentException("Invalid cookie");
        }
        @Override public String toString() { return "Response[status="+status+", redacted]"; }
    }
    private final ServerSocket listener;
    private final Function<String, Response> router;
    private final ForumActionApi forumActions;
    private final WebLoginApi loginApi;
    private final SeparateWebsiteBindingApi bindingApi;
    private final WebSessionApi sessionApi;
    private final FeedbackActionApi feedbackApi;
    private final byte[] proxyPin;
    private final long lifetimeMillis;
    private final int idleTimeoutMillis;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService deadlines;
    private final Thread acceptor;
    private final RateLimits limits = new RateLimits();
    private volatile boolean closed;
    private final java.util.Set<Socket> sockets = java.util.concurrent.ConcurrentHashMap.newKeySet();

    ReadOnlyHttpServer(InetAddress address, int port, Function<String, Response> router) throws IOException {
        this(address, port, router, LIFETIME_MILLIS, 3000);
    }
    ReadOnlyHttpServer(InetAddress address, int port, Function<String, Response> router, long lifetimeMillis, int idleTimeoutMillis) throws IOException {
        this(bind(address, port), router, lifetimeMillis, idleTimeoutMillis);
    }
    ReadOnlyHttpServer(ServerSocket boundListener, Function<String, Response> router) {
        this(boundListener, router, null, null, null, null, LIFETIME_MILLIS, 3000);
    }
    ReadOnlyHttpServer(ServerSocket boundListener, Function<String, Response> router, long lifetimeMillis, int idleTimeoutMillis) {
        this(boundListener, router, null, null, null, null, lifetimeMillis, idleTimeoutMillis);
    }
    /** Internal HTTPS ingress, not installed in WebPlugin until the real security fence exists. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket boundListener, Function<String, Response> router,
                       ForumActionApi forumActions, long lifetimeMillis, int idleTimeoutMillis) {
        this((ServerSocket) boundListener, router, java.util.Objects.requireNonNull(forumActions), null, null, null, lifetimeMillis, idleTimeoutMillis);
    }
    /** Separate TLS ingress; not used by WebPlugin. Both gates need production implementations. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket boundListener, Function<String, Response> router,
                       ForumActionApi forumActions, WebLoginApi loginApi, long lifetimeMillis, int idleTimeoutMillis) {
        this((ServerSocket) boundListener, router, java.util.Objects.requireNonNull(forumActions),
                java.util.Objects.requireNonNull(loginApi), null, null, lifetimeMillis, idleTimeoutMillis);
    }
    /** All gates remain disabled in WebPlugin until production integration is safe. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket boundListener, Function<String, Response> router,
                       ForumActionApi forumActions, WebLoginApi loginApi, WebSessionApi sessionApi, long lifetimeMillis, int idleTimeoutMillis) {
        this((ServerSocket) boundListener, router, java.util.Objects.requireNonNull(forumActions),
                java.util.Objects.requireNonNull(loginApi), java.util.Objects.requireNonNull(sessionApi), null, lifetimeMillis, idleTimeoutMillis);
    }
    /** TLS-only integration point; never installed in WebPlugin without real security fences. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket boundListener, Function<String, Response> router,
                       ForumActionApi forumActions, WebLoginApi loginApi, WebSessionApi sessionApi,
                       FeedbackActionApi feedbackApi, long lifetimeMillis, int idleTimeoutMillis) {
        this((ServerSocket) boundListener, router, java.util.Objects.requireNonNull(forumActions),
                java.util.Objects.requireNonNull(loginApi), java.util.Objects.requireNonNull(sessionApi),
                java.util.Objects.requireNonNull(feedbackApi), lifetimeMillis, idleTimeoutMillis);
    }
    /** Read-only pinned-mTLS ingress: explicitly no login, forum action or feedback handlers. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket listener, Function<String, Response> router,
                       java.security.cert.X509Certificate proxyCertificate,long lifetimeMillis,int idleTimeoutMillis)
            throws java.security.cert.CertificateEncodingException {
        this(listener,router,null,null,null,null,lifetimeMillis,idleTimeoutMillis,
                java.util.Objects.requireNonNull(proxyCertificate).getEncoded());
    }
    /** Isolated login/session-only ingress: no forum or feedback write handlers. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket listener, Function<String, Response> router,
                       WebLoginApi loginApi,WebSessionApi sessionApi,java.security.cert.X509Certificate proxyCertificate,
                       long lifetimeMillis,int idleTimeoutMillis) throws java.security.cert.CertificateEncodingException {
        this(listener,router,null,java.util.Objects.requireNonNull(loginApi),java.util.Objects.requireNonNull(sessionApi),null,
                lifetimeMillis,idleTimeoutMillis,java.util.Objects.requireNonNull(proxyCertificate).getEncoded());
    }
    /** Experimental bind/login ingress; never installed by WebPlugin. Requires pinned mTLS. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket listener, Function<String, Response> router,
                       WebLoginApi loginApi,WebSessionApi sessionApi,SeparateWebsiteBindingApi bindingApi,
                       java.security.cert.X509Certificate proxyCertificate,long lifetimeMillis,int idleTimeoutMillis)
            throws java.security.cert.CertificateEncodingException {
        this(listener,router,null,java.util.Objects.requireNonNull(loginApi),java.util.Objects.requireNonNull(sessionApi),null,
                lifetimeMillis,idleTimeoutMillis,java.util.Objects.requireNonNull(proxyCertificate).getEncoded(),
                java.util.Objects.requireNonNull(bindingApi));
    }
    /** Experimental bind and forum ingress; never installed by WebPlugin. Requires pinned mTLS. */
    static ReadOnlyHttpServer withForumAndBinding(javax.net.ssl.SSLServerSocket listener, Function<String, Response> router,
                       ForumActionApi forumActions,WebLoginApi loginApi,WebSessionApi sessionApi,SeparateWebsiteBindingApi bindingApi,
                       java.security.cert.X509Certificate proxyCertificate,long lifetimeMillis,int idleTimeoutMillis)
            throws java.security.cert.CertificateEncodingException {
        return new ReadOnlyHttpServer(listener,router,java.util.Objects.requireNonNull(forumActions),java.util.Objects.requireNonNull(loginApi),
                java.util.Objects.requireNonNull(sessionApi),null,lifetimeMillis,idleTimeoutMillis,
                java.util.Objects.requireNonNull(proxyCertificate).getEncoded(),java.util.Objects.requireNonNull(bindingApi));
    }
    /** Isolated mTLS proxy experiment. The socket must require a pinned client certificate. */
    ReadOnlyHttpServer(javax.net.ssl.SSLServerSocket listener, Function<String, Response> router,
                       ForumActionApi forumActions,WebLoginApi loginApi,WebSessionApi sessionApi,FeedbackActionApi feedbackApi,
                       java.security.cert.X509Certificate proxyCertificate,long lifetimeMillis,int idleTimeoutMillis)
            throws java.security.cert.CertificateEncodingException {
        this(listener,router,forumActions,loginApi,sessionApi,feedbackApi,lifetimeMillis,idleTimeoutMillis,
                java.util.Objects.requireNonNull(proxyCertificate).getEncoded());
    }
    private ReadOnlyHttpServer(ServerSocket boundListener, Function<String, Response> router, ForumActionApi forumActions, WebLoginApi loginApi, WebSessionApi sessionApi, FeedbackActionApi feedbackApi, long lifetimeMillis, int idleTimeoutMillis) {
        this(boundListener,router,forumActions,loginApi,sessionApi,feedbackApi,lifetimeMillis,idleTimeoutMillis,null);
    }
    private ReadOnlyHttpServer(ServerSocket boundListener, Function<String, Response> router, ForumActionApi forumActions, WebLoginApi loginApi, WebSessionApi sessionApi, FeedbackActionApi feedbackApi, long lifetimeMillis, int idleTimeoutMillis,byte[] proxyPin) {
        this(boundListener,router,forumActions,loginApi,sessionApi,feedbackApi,lifetimeMillis,idleTimeoutMillis,proxyPin,null);
    }
    private ReadOnlyHttpServer(ServerSocket boundListener, Function<String, Response> router, ForumActionApi forumActions, WebLoginApi loginApi, WebSessionApi sessionApi, FeedbackActionApi feedbackApi, long lifetimeMillis, int idleTimeoutMillis,byte[] proxyPin, SeparateWebsiteBindingApi bindingApi) {
        if (bindingApi!=null && proxyPin==null) {
            if (boundListener!=null) try { boundListener.close(); } catch (IOException ignored) { }
            throw new IllegalArgumentException("Binding requires pinned mutual TLS");
        }
        if (proxyPin!=null && (!(boundListener instanceof javax.net.ssl.SSLServerSocket tls) || !tls.getNeedClientAuth())) {
            if (boundListener!=null) try { boundListener.close(); } catch (IOException ignored) { }
            throw new IllegalArgumentException("Proxy requires mutual TLS");
        }
        if ((forumActions != null || loginApi != null || sessionApi != null || feedbackApi != null) && !(boundListener instanceof javax.net.ssl.SSLServerSocket)) {
            if (boundListener != null) try { boundListener.close(); } catch (IOException ignored) { }
            throw new IllegalArgumentException("Forum actions require direct TLS");
        }
        if (boundListener == null || !boundListener.isBound() || boundListener.isClosed() || router == null || lifetimeMillis <= 0 || idleTimeoutMillis <= 0) {
            if (boundListener != null) try { boundListener.close(); } catch (IOException ignored) { }
            throw new IllegalArgumentException("Invalid server settings");
        }
        this.lifetimeMillis=lifetimeMillis;
        this.idleTimeoutMillis=idleTimeoutMillis;
        this.router=router;
        this.forumActions=forumActions;
        this.loginApi=loginApi;
        this.bindingApi=bindingApi;
        this.sessionApi=sessionApi;
        this.feedbackApi=feedbackApi;
        this.proxyPin=proxyPin==null ? null : proxyPin.clone();
        this.listener=boundListener;
        workers = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(16),r -> daemon(r,"chrdk-web-client"));
        deadlines = Executors.newSingleThreadScheduledExecutor(r -> daemon(r,"chrdk-web-deadline"));
        acceptor=daemon(this::acceptLoop,"chrdk-web-accept");
    }
    private static ServerSocket bind(InetAddress address, int port) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            // On POSIX, allow a clean restart while old accepted connections are in
            // TIME_WAIT, without allowing a second live listener on the same address.
            // Windows has different SO_REUSEADDR semantics, so keep it disabled there.
            socket.setReuseAddress(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
            socket.bind(new InetSocketAddress(address, port), 32);
            return socket;
        }
        catch (IOException | RuntimeException e) { socket.close(); throw e; }
    }
    static Thread daemon(Runnable runnable, String name) { Thread t=new Thread(runnable,name); t.setDaemon(true); return t; }
    void start() { acceptor.start(); }
    int port() { return listener.getLocalPort(); }
    private void acceptLoop() {
        while (!closed) {
            Socket socket=null;
            try {
                socket=listener.accept();
                if (closed || !(proxyPin==null ? limits.allow(socket.getInetAddress().getHostAddress()) : limits.allowProxyConnection())) { socket.close(); continue; }
                socket.setSoTimeout(idleTimeoutMillis);
                sockets.add(socket);
                if (closed) { sockets.remove(socket); closeQuietly(socket); continue; }
                Socket client=socket;
                ScheduledFuture<?> timeout=deadlines.schedule(() -> closeQuietly(client), lifetimeMillis, TimeUnit.MILLISECONDS);
                try {
                    workers.execute(() -> { try { serve(client); } finally { timeout.cancel(false); sockets.remove(client); closeQuietly(client); } });
                } catch (RuntimeException overloaded) { timeout.cancel(false); sockets.remove(client); closeQuietly(client); }
            } catch (IOException | RuntimeException error) { if (socket != null) { sockets.remove(socket); closeQuietly(socket); } }
        }
    }
    private void serve(Socket socket) {
        try {
            String header=readHeader(socket.getInputStream());
            if (header == null) { write(socket, error(400,"Bad request")); return; }
            String[] lines=header.split("\r\n",-1);
            String[] request=lines[0].split(" ",-1);
            if (request.length!=3 || !request[2].equals("HTTP/1.1") && !request[2].equals("HTTP/1.0") || !request[1].startsWith("/") || request[1].startsWith("//") || request[1].indexOf('#')>=0 || request[1].length()>2048) { write(socket,error(400,"Bad request")); return; }
            boolean forumPost=request[0].equals("POST") && forumActions!=null && request[1].equals("/api/forum/actions");
            boolean loginPost=request[0].equals("POST") && loginApi!=null && request[1].equals("/api/auth/login");
            boolean bindingPost=request[0].equals("POST") && bindingApi!=null && request[1].equals("/api/auth/bind");
            boolean sessionPost=request[0].equals("POST") && sessionApi!=null
                    && (request[1].equals("/api/auth/session") || request[1].equals("/api/auth/logout"));
            boolean feedbackPost=request[0].equals("POST") && feedbackApi!=null && request[1].equals("/api/feedback/actions");
            boolean post=forumPost || loginPost || bindingPost || sessionPost || feedbackPost;
            if (!request[0].equals("GET") && !post) { write(socket,error(405,"Method not allowed")); return; }
            if (post && (!(socket instanceof javax.net.ssl.SSLSocket) || !request[2].equals("HTTP/1.1"))) { write(socket,error(403,"Forbidden")); return; }
            Map<String,String> headers=new java.util.HashMap<>();
            for (int i=1;i<lines.length;i++) {
                String line=lines[i]; if (line.isEmpty()) continue;
                int colon=line.indexOf(':');
                if (colon<1 || line.charAt(0)==' ' || line.charAt(0)=='\t' || line.indexOf('\r')>=0 || line.indexOf('\n')>=0) { write(socket,error(400,"Bad request")); return; }
                String key=line.substring(0,colon).toLowerCase(Locale.ROOT);
                String value=line.substring(colon+1).trim();
                if (!key.matches("[a-z0-9-]+") || value.indexOf('\r')>=0 || value.indexOf('\n')>=0) { write(socket,error(400,"Bad request")); return; }
                if (headers.putIfAbsent(key,value)!=null) { write(socket,error(400,"Bad request")); return; }
            }
            if (request[2].equals("HTTP/1.1") && (!headers.containsKey("host") || headers.get("host").isBlank())) { write(socket,error(400,"Host required")); return; }
            if (headers.containsKey("transfer-encoding") || headers.containsKey("content-encoding") || headers.containsKey("expect")) { write(socket,error(400,"Bad request")); return; }
            String length=headers.get("content-length");
            if (!post) {
                if (length != null && !length.equals("0")) { write(socket,error(400,"Request body not allowed")); return; }
                if (proxyPin!=null) {
                    InetAddress peer=trustedProxyPeer(socket,headers,proxyPin);
                    if (peer==null) { write(socket,error(403,"Forbidden")); return; }
                    if (!limits.allowProxyClient(peer.getHostAddress())) {
                        write(socket,new Response(429,"application/json; charset=utf-8","{\"ok\":false}".getBytes(StandardCharsets.UTF_8))); return;
                    }
                }
                Response response=router.apply(request[1]);
                write(socket,response == null ? error(404,"Not found") : response); return;
            }
            // One canonical length, no chunking/compression; read only within the configured deadline.
            if (length == null || !length.matches("[1-9][0-9]{0,4}")) { write(socket,error(400,"Bad request")); return; }
            int size=Integer.parseInt(length);
            if (size>(loginPost ? WebLoginApi.MAX_BODY : bindingPost ? SeparateWebsiteBindingApi.MAX_BODY : sessionPost ? WebSessionApi.MAX_BODY : ForumActionApi.MAX_BODY)) { write(socket,error(400,"Bad request")); return; }
            byte[] body=socket.getInputStream().readNBytes(size);
            if (body.length!=size) { write(socket,error(400,"Bad request")); return; }
            try {
                InetAddress peer=proxyPin==null ? socket.getInetAddress() : trustedProxyPeer(socket,headers,proxyPin);
                if (peer==null) { write(socket,error(403,"Forbidden")); return; }
                if (proxyPin!=null && !limits.allowProxyClient(peer.getHostAddress())) {
                    write(socket,new Response(429,"application/json; charset=utf-8","{\"ok\":false}".getBytes(StandardCharsets.UTF_8))); return;
                }
                if (bindingPost) {
                    var result=bindingApi.post(new SeparateWebsiteBindingApi.Request(true,headerValues(headers,"origin"),headers.get("content-type"),body,peer));
                    write(socket,new Response(result.status(),"application/json; charset=utf-8",result.json().getBytes(StandardCharsets.UTF_8)));
                } else if (loginPost) {
                    var result=loginApi.post(new WebLoginApi.Request(true,headerValues(headers,"origin"),headers.get("content-type"),body,peer));
                    write(socket,new Response(result.status(),"application/json; charset=utf-8",result.json().getBytes(StandardCharsets.UTF_8),result.setCookie()));
                } else if (sessionPost) {
                    var result=sessionApi.post(request[1].equals("/api/auth/logout"),new WebSessionApi.Request(true,
                            headerValues(headers,"origin"),headerValues(headers,"cookie"),headerValues(headers,"x-csrf-token"),headers.get("content-type"),body));
                    write(socket,new Response(result.status(),"application/json; charset=utf-8",result.json().getBytes(StandardCharsets.UTF_8),result.setCookie()));
                } else if (feedbackPost) {
                    var result=feedbackApi.post(new FeedbackActionApi.Request(true, headerValues(headers,"origin"), headerValues(headers,"cookie"),
                            headerValues(headers,"x-csrf-token"),headers.get("content-type"),body));
                    write(socket,new Response(result.status(),"application/json; charset=utf-8",result.json().getBytes(StandardCharsets.UTF_8)));
                } else {
                    var result=forumActions.post(new ForumActionApi.Request(true, headerValues(headers,"origin"), headerValues(headers,"cookie"),
                            headerValues(headers,"x-csrf-token"),headers.get("content-type"),body));
                    write(socket,new Response(result.status(),"application/json; charset=utf-8",result.json().getBytes(StandardCharsets.UTF_8)));
                }
            } finally { java.util.Arrays.fill(body,(byte)0); }
        } catch (IOException | RuntimeException ignored) { /* client failure; no sensitive request logging */ }
    }
    // Trust a numeric address only after the client proves possession of the pinned mTLS key.
    // Never use X-Forwarded-For or any other client-supplied forwarding header.
    private static InetAddress trustedProxyPeer(Socket socket,Map<String,String> headers,byte[] pin) {
        try {
            if (!(socket instanceof javax.net.ssl.SSLSocket tls)) return null;
            var certificates=tls.getSession().getPeerCertificates();
            if (certificates.length!=1 || !java.security.MessageDigest.isEqual(pin,certificates[0].getEncoded())) return null;
            String ip=headers.get("x-chrdk-client-ip");
            if (ip==null || ip.length()>45 || !ip.matches("[0-9A-Fa-f:.]+")) return null;
            if (!ip.contains(":")) {
                String[] parts=ip.split("\\.",-1);
                if (parts.length!=4) return null;
                for (String part:parts) if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part)>255) return null;
            }
            return InetAddress.getByName(ip);
        } catch (IOException | java.security.GeneralSecurityException | RuntimeException invalid) { return null; }
    }
    private static java.util.List<String> headerValues(Map<String,String> headers, String name) {
        return headers.containsKey(name) ? java.util.List.of(headers.get(name)) : java.util.List.of();
    }
    private static String readHeader(InputStream input) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        int state=0;
        while (out.size()<MAX_HEADER) {
            int b=input.read(); if (b<0) return null;
            if (b>126 || b<32 && b!=13 && b!=10 && b!=9) return null;
            out.write(b);
            state = switch (state) { case 0 -> b==13?1:0; case 1 -> b==10?2:b==13?1:0; case 2 -> b==13?3:0; default -> b==10?4:0; };
            if (state==4) return out.toString(StandardCharsets.US_ASCII);
        }
        return null;
    }
    private static Response error(int status,String message) { return new Response(status,"text/plain; charset=utf-8",message.getBytes(StandardCharsets.UTF_8)); }
    private void write(Socket socket,Response response) throws IOException {
        String reason=switch(response.status()) { case 200 -> "OK"; case 400 -> "Bad Request"; case 403 -> "Forbidden"; case 404 -> "Not Found"; case 405 -> "Method Not Allowed"; case 429 -> "Too Many Requests"; case 503 -> "Service Unavailable"; default -> "Error"; };
        String header="HTTP/1.1 "+response.status()+" "+reason+"\r\nContent-Type: "+response.type()+"\r\nContent-Length: "+response.body().length+"\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'\r\n"+(response.status()==405?(forumActions == null ? "Allow: GET\r\n" : "Allow: GET, POST\r\n"):"")+(response.setCookie()==null ? "" : "Set-Cookie: "+response.setCookie()+"\r\n")+"\r\n";
        var output=socket.getOutputStream(); output.write(header.getBytes(StandardCharsets.US_ASCII)); output.write(response.body()); output.flush();
    }
    private static void closeQuietly(Socket socket) { try {socket.close();} catch(IOException ignored){} }
    @Override public void close() {
        closed=true; try {listener.close();} catch(IOException ignored){}
        for (Socket socket:sockets) closeQuietly(socket);
        workers.shutdownNow(); deadlines.shutdownNow();
        if (Thread.currentThread()!=acceptor) try {acceptor.join(1000);} catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    static final class RateLimits {
        private static final long WINDOW=TimeUnit.MINUTES.toNanos(1);
        private final Map<String,Window> ips=new LinkedHashMap<>(128,0.75f,true);
        private Window global=new Window(System.nanoTime(),0);
        private record Window(long start, int count) { }
        synchronized boolean allow(String ip) {
            long now=System.nanoTime();
            if (!globalAvailable(now)) return false;
            if (!clientAvailable(ip,now)) return false;
            global=new Window(global.start(),global.count()+1);
            return true;
        }
        // Before TLS: a bounded aggregate budget even for unauthenticated sockets.
        synchronized boolean allowProxyConnection() {
            long now=System.nanoTime();
            if (!globalAvailable(now)) return false;
            global=new Window(global.start(),global.count()+1);
            return true;
        }
        // After the exact client certificate and forwarded IP are verified.
        synchronized boolean allowProxyClient(String ip) { return ip!=null && clientAvailable(ip,System.nanoTime()); }
        private boolean globalAvailable(long now) {
            if (now-global.start()>WINDOW) global=new Window(now,0);
            return global.count()<600;
        }
        private boolean clientAvailable(String ip,long now) {
            Window entry=ips.get(ip);
            if(entry==null || now-entry.start()>WINDOW) entry=new Window(now,0);
            if(entry.count()>=60) return false;
            ips.put(ip,new Window(entry.start(),entry.count()+1));
            if(ips.size()>4096) ips.remove(ips.keySet().iterator().next());
            return true;
        }
    }
}
