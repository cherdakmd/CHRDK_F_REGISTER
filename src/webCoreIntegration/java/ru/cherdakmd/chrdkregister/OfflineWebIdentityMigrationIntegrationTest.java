package ru.cherdakmd.chrdkregister;

import com.google.gson.JsonParser;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic stopped-server migration; never reads or modifies production data. */
class OfflineWebIdentityMigrationIntegrationTest {
    @TempDir Path root;
    @Test void candidateFromLegacySnapshotOpensWithRealCorePasswordAndTotpAndSurvivesRestart() throws Exception {
        Path source=root.resolve("offline-source"); UUID game=UUID.randomUUID();
        var original=new RegistrationStore(source,Logger.getAnonymousLogger());
        assertTrue(original.registerPassword("Alice",game,"synthetic-password","",System.currentTimeMillis()));
        long now=System.currentTimeMillis();
        assertTrue(original.enableTotp("Alice","JBSWY3DPEHPK3PXP",TotpService.getTimeStep(now)-1,now));
        original.flushBlocking();
        Path data=source.resolve("data.json");
        var json=JsonParser.parseString(Files.readString(data)).getAsJsonObject();
        json.getAsJsonObject("accounts").getAsJsonObject("alice").remove("webAccountId");
        byte[] legacy=json.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(data,legacy);
        Files.writeString(source.resolve("data.json.sha256"),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(legacy)));
        Path output=root.resolve("candidate");
        var process=new ProcessBuilder("python3","tools/web_identity/prepare_appeal_ids.py",data.toString(),output.toString()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
        assertArrayEquals(legacy,Files.readAllBytes(data),"The source must remain unchanged");
        var manifest=JsonParser.parseString(Files.readString(output.resolve("candidate-manifest.json"))).getAsJsonObject();
        assertEquals(1,manifest.get("new_ids").getAsInt());
        Path core=root.resolve("copy/core"); Files.createDirectories(core);
        Files.copy(output.resolve("data.json"),core.resolve("data.json"));
        Files.copy(output.resolve("data.json.sha256"),core.resolve("data.json.sha256"));
        Path webState=root.resolve("copy/local-web-state");
        UUID id=null;
        String usedTotp=null;
        for (boolean reopen:new boolean[]{false,true}) {
            var store=new RegistrationStore(core,Logger.getAnonymousLogger());
            var modStore=new ModerationStore(root.resolve("copy/moderation"),Logger.getAnonymousLogger());
            var moderation=modStore.load();
            var yaml=new YamlConfiguration(); yaml.set("auth.brute-force.backoff-seconds",java.util.List.of(0)); yaml.set("auth.captcha-after-attempts",0);
            var config=PluginConfig.fromBukkitConfig(yaml);
            try (var gateway=LocalCoreWebGateway.open(store,modStore,moderation,webState,() -> config,!reopen)) {
                assertTrue(store.isTotpEnabled("Alice"));
                assertNull(gateway.login("Alice","wrong",null,InetAddress.getLoopbackAddress(),e -> e.principal()));
                if (!reopen) usedTotp=TotpService.generateCode("JBSWY3DPEHPK3PXP",System.currentTimeMillis());
                var principal=gateway.login("Alice","synthetic-password",usedTotp,InetAddress.getLoopbackAddress(),e -> e.principal());
                if (!reopen) { assertNotNull(principal); id=principal.accountId(); }
                else assertNull(principal,"A TOTP code cannot be replayed after restart");
                store.flushBlocking();
            }
        }
        assertNotNull(id); assertNotEquals(game,id);
    }
}
