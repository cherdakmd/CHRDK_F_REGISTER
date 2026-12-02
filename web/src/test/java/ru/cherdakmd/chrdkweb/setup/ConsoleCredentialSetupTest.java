package ru.cherdakmd.chrdkweb.setup;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ConsoleCredentialSetupTest {
    @TempDir Path root;
    @Test void makesDistinctCompletePairsAndNeverPrintsPrivateMaterial() throws Exception {
        Path parent=Files.createDirectory(root.resolve("Папка Чердак с пробелами"));
        for(int i=0;i<2;i++) {
            var text=new StringWriter();
            assertEquals(0,ConsoleCredentialSetup.run(new StringReader("\n"),text,parent));
            String output=text.toString();
            for(String expected:List.of("[1/4]","[2/4]","[3/4]","[4/4]","ГОТОВО!")) assertTrue(output.contains(expected),output);
            assertFalse(output.contains("BEGIN PRIVATE KEY")); assertFalse(output.contains("BEGIN CERTIFICATE"));
        }
        try(var stream=Files.list(parent)) {
            var results=stream.toList(); assertEquals(2,results.size());
            for(Path dir:results) {
                Path data=dir.resolve("CHRDK-web-credentials");
                assertTrue(Files.isRegularFile(data.resolve("server/web-tls.p12")));
                assertTrue(Files.isRegularFile(data.resolve("server/web-tls-password.txt")));
                assertTrue(Files.isRegularFile(data.resolve("server/web-proxy-client.pem")));
                assertTrue(Files.isRegularFile(data.resolve("server/web-server-ca.pem")));
                assertTrue(Files.isRegularFile(data.resolve("website-private/proxy-client.pem")));
                assertTrue(Files.isRegularFile(data.resolve("website-private/proxy-client.key")));
                assertTrue(Files.isRegularFile(data.resolve("website-private/web-server-ca.pem")));
                assertTrue(Files.isRegularFile(data.resolve("README.txt")));
                assertFalse(Files.exists(data.resolve("temporary")));
            }
            assertFalse(java.util.Arrays.equals(Files.readAllBytes(results.get(0).resolve("CHRDK-web-credentials/server/web-tls.p12")),
                    Files.readAllBytes(results.get(1).resolve("CHRDK-web-credentials/server/web-tls.p12"))));
        }
    }
    @Test void invalidAndMissingInputCannotCreatePartialFiles() throws Exception {
        for(String host:List.of("https://example.com\n","example.com:123\n","127.0.0.1\n","")) {
            var output=new StringWriter(); assertEquals(1,ConsoleCredentialSetup.run(new StringReader(host),output,root));
            assertFalse(output.toString().contains("ГОТОВО!"));
        }
        try(var stream=Files.list(root)) { assertEquals(0,stream.count()); }
    }
}
