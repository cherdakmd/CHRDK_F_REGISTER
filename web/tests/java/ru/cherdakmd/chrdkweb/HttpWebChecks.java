package ru.cherdakmd.chrdkweb;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.UUID;

/** HTTP smoke check when run against a narrow Bukkit stub, not a Purpur integration test. */
public final class HttpWebChecks {
 public static void main(String[] args) throws Exception {
  assert WebPlugin.validHost("127.0.0.1",false);
  assert !WebPlugin.validHost("0.0.0.0",false);
  assert WebPlugin.validHost("0.0.0.0",true);
  assert !WebPlugin.validHost("example.com",true);
  Path folder=Files.createTempDirectory("web-http-"); System.setProperty("web.test.directory",folder.toString());
  try(var community=new CommunityStore(folder.resolve("community"))) {
    var id=new CommunityStore.Identity(UUID.randomUUID(),"TestPlayer");
    community.createTopic(id,"A topic", "Public content"); community.addFeedback(id,"PRIVATE_CONTENT");
  }
  try(var socket=new ServerSocket(0)) {System.setProperty("web.test.port",Integer.toString(socket.getLocalPort()));}
  WebPlugin plugin=new WebPlugin(); plugin.onEnable();
  try {
   var client=HttpClient.newHttpClient(); String base="http://127.0.0.1:"+System.getProperty("web.test.port");
   var forum=client.send(HttpRequest.newBuilder(URI.create(base+"/api/forum")).GET().build(),HttpResponse.BodyHandlers.ofString());
   assert forum.statusCode()==200 && forum.body().contains("A topic") && !forum.body().contains("PRIVATE_CONTENT");
   var post=client.send(HttpRequest.newBuilder(URI.create(base+"/api/forum")).POST(HttpRequest.BodyPublishers.ofString("{}" )).build(),HttpResponse.BodyHandlers.ofString());
   assert post.statusCode()==405;
   var secret=client.send(HttpRequest.newBuilder(URI.create(base+"/community.json")).GET().build(),HttpResponse.BodyHandlers.ofString());
   assert secret.statusCode()==404;
   var site=client.send(HttpRequest.newBuilder(URI.create(base+"/")).GET().build(),HttpResponse.BodyHandlers.ofString());
   assert site.statusCode()==200 && site.body().contains("Чердак");
   assert site.headers().firstValue("content-security-policy").orElse("").contains("frame-ancestors 'none'");
   System.out.println("Read-only HTTP routes and private feedback isolation: OK (Bukkit stub)");
  } finally { plugin.onDisable(); }
 }
}
