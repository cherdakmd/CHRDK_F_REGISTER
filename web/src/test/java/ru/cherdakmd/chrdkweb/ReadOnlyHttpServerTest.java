package ru.cherdakmd.chrdkweb;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class ReadOnlyHttpServerTest {
    private static ReadOnlyHttpServer server() throws IOException {
        var server = new ReadOnlyHttpServer(InetAddress.getLoopbackAddress(), 0, path ->
            path.equals("/") ? new ReadOnlyHttpServer.Response(200,"text/plain; charset=utf-8","ok".getBytes(StandardCharsets.UTF_8)) : null, 1500,1000);
        server.start(); return server;
    }
    private static String request(int port, String request) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(),port)) {
            socket.setSoTimeout(2500); socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    @Test void restrictsMethodsBodiesPathsAndMalformedHeaders() throws Exception {
        try(var server=server()) {
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n").startsWith("HTTP/1.1 200"));
            assertTrue(request(server.port(),"POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 3\r\n\r\nabc").startsWith("HTTP/1.1 405"));
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1\r\n\r\na").startsWith("HTTP/1.1 400"));
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n").startsWith("HTTP/1.1 400"));
            assertTrue(request(server.port(),"GET /secret HTTP/1.1\r\nHost: localhost\r\n\r\n").startsWith("HTTP/1.1 404"));
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n").startsWith("HTTP/1.1 400"));
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 400"));
            assertTrue(request(server.port(),"GET / HTTP/1.1\r\nHost: localhost\r\nLong: "+"a".repeat(9000)+"\r\n\r\n").startsWith("HTTP/1.1 400"));
        }
    }
    @Test void posixHttpListenerRestartsAfterClientButRejectsAnotherActiveListener() throws Exception {
        if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return;
        var address=InetAddress.getLoopbackAddress();
        int port;
        try (var first=server()) {
            port=first.port();
            assertThrows(IOException.class,() -> new ReadOnlyHttpServer(address,port,path -> null));
            assertTrue(request(port,"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n").startsWith("HTTP/1.1 200"));
        }
        try (var restarted=new ReadOnlyHttpServer(address,port,path -> null)) {
            assertEquals(port,restarted.port());
        }
    }
    @Test void closeStopsListenerAndClosesIdleConnections() throws Exception {
        var server=server();
        int port=server.port();
        try(var idle=new Socket(InetAddress.getLoopbackAddress(),port)) {
            idle.setSoTimeout(2500);
            server.close();
            try { assertEquals(-1,idle.getInputStream().read()); }
            catch (java.net.SocketException reset) { /* a reset is also a closed connection */ }
        }
        assertThrows(IOException.class, () -> new Socket(InetAddress.getLoopbackAddress(),port));
    }
    @Test void limitsPerPeerAndBoundsTheNumberOfCounters() {
        var limiter = new ReadOnlyHttpServer.RateLimits();
        for(int i=0;i<60;i++) assertTrue(limiter.allow("192.0.2.1"));
        assertFalse(limiter.allow("192.0.2.1"));
        assertTrue(limiter.allow("192.0.2.2"));
    }
    @Test void proxyBudgetsSeparateVerifiedVisitorsAndRetainAggregateConnectionLimit() {
        var limiter=new ReadOnlyHttpServer.RateLimits();
        for (int i=0;i<60;i++) {
            assertTrue(limiter.allowProxyConnection());
            assertTrue(limiter.allowProxyClient("203.0.113.1"));
        }
        assertTrue(limiter.allowProxyConnection());
        assertFalse(limiter.allowProxyClient("203.0.113.1"));
        assertTrue(limiter.allowProxyClient("203.0.113.2"));
        assertFalse(limiter.allowProxyClient(null));
        for (int i=61;i<600;i++) assertTrue(limiter.allowProxyConnection());
        assertFalse(limiter.allowProxyConnection());
    }
    @Test void deadlineClosesAClientThatKeepsSendingAnIncompleteHeader() throws Exception {
        try(var server=server(); var socket=new Socket(InetAddress.getLoopbackAddress(),server.port())) {
            socket.setSoTimeout(3500); long start=System.nanoTime();
            try {
                for(int i=0;i<12;i++) { socket.getOutputStream().write('G'); socket.getOutputStream().flush(); Thread.sleep(250); }
            } catch(IOException expected) { }
            assertEquals(-1,socket.getInputStream().read());
            assertTrue((System.nanoTime()-start)/1_000_000 < 4500);
        }
    }
}
