package ru.cherdakmd.chrdkweb;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ForumHttpTest {
    @TempDir Path root;
    private static String get(int port,String target,String method) throws Exception {
        try (var socket=new Socket(InetAddress.getLoopbackAddress(),port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write((method+" "+target+" HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    private static com.google.gson.JsonObject payload(String response) {
        assertTrue(response.startsWith("HTTP/1.1 200"),response);
        return JsonParser.parseString(response.substring(response.indexOf("\r\n\r\n")+4)).getAsJsonObject();
    }
    @Test void pagesAndSearchCoverAllTopicsWithoutLeakingPrivateData() throws Exception {
        var alice=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
        try (var store=new CommunityStore(root)) {
            String oldest=store.createTopic(alice,CommunityStore.Category.IDEAS,"Старый маяк","Текст");
            store.addReply(alice,oldest,"Очень редкий ответ");
            for (int i=0;i<54;i++) store.createTopic(alice,CommunityStore.Category.BUILDS,"Постройка "+i,"Пример");
            store.addFeedback(alice,"PRIVATE_TICKET");
            try (var server=new ReadOnlyHttpServer(InetAddress.getLoopbackAddress(),0,target -> ForumHttp.route(store,target))) {
                server.start(); int port=server.port();
                var first=payload(get(port,"/api/forum?page=1&sort=recent","GET"));
                assertEquals(55,first.get("totalMatches").getAsInt());
                assertEquals(6,first.get("pages").getAsInt());
                assertEquals(10,first.getAsJsonArray("topics").size());
                var last=payload(get(port,"/api/forum?page=6&sort=recent","GET"));
                assertEquals(5,last.getAsJsonArray("topics").size());
                assertEquals(oldest,last.getAsJsonArray("topics").get(4).getAsJsonObject().get("id").getAsString());
                var found=payload(get(port,"/api/forum?q=%D1%80%D0%B5%D0%B4%D0%BA%D0%B8%D0%B9&category=IDEAS&page=1","GET"));
                assertEquals(1,found.get("totalMatches").getAsInt());
                assertEquals(oldest,found.getAsJsonArray("topics").get(0).getAsJsonObject().get("id").getAsString());
                assertFalse(found.toString().contains("PRIVATE_TICKET"));
                assertFalse(found.toString().contains(alice.accountId().toString()));
                var empty=payload(get(port,"/api/forum?q=PRIVATE_TICKET&page=100","GET"));
                assertEquals(0,empty.get("totalMatches").getAsInt()); assertEquals(1,empty.get("page").getAsInt());
                store.moderateTopic(new CommunityStore.Actor(alice,true),oldest,CommunityStore.Category.IDEAS,false,true);
                var pinned=payload(get(port,"/api/forum?page=1&sort=recent","GET"));
                assertEquals(oldest,pinned.getAsJsonArray("topics").get(0).getAsJsonObject().get("id").getAsString());
                assertTrue(get(port,"/api/forum?page=1","POST").startsWith("HTTP/1.1 405"));
            }
        }
    }
    @Test void rejectsMalformedDuplicateAndUnboundedQueriesOverHttp() throws Exception {
        try (var store=new CommunityStore(root); var server=new ReadOnlyHttpServer(InetAddress.getLoopbackAddress(),0,target -> ForumHttp.route(store,target))) {
            server.start();
            for (String query : new String[]{"page=0","page=201","page=1&page=2","foo=1","q=%zz","q=%C0%80","q=%00","sort=what","category=BOGUS","q="+"a".repeat(121)})
                assertTrue(get(server.port(),"/api/forum?"+query,"GET").startsWith("HTTP/1.1 400"),query);
            assertTrue(get(server.port(),"/api/forum?page=1#fragment","GET").startsWith("HTTP/1.1 400"));
            assertTrue(get(server.port(),"/api/forum","GET").startsWith("HTTP/1.1 200")); // Legacy read-only endpoint.
        }
    }
}
