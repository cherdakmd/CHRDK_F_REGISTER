package ru.cherdakmd.chrdkregister;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Разделённое хранилище модерации: YAML игроков, JSON с SHA-256 и миграция. */
class ModerationStoreTest {

    private static final Logger LOGGER = Logger.getAnonymousLogger();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    @TempDir
    Path folder;

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(64);
        for (byte value : digest) out.append(String.format("%02x", value));
        return out.toString();
    }

    private static void writeLegacy(Path file, String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        root.addProperty("checksum", sha256(GSON.toJson(root)));
        Files.writeString(file, GSON.toJson(root), StandardCharsets.UTF_8);
    }

    @Test
    void stateSurvivesRestartAndExistingYamlIsNotOverwrittenByLegacyJson() throws Exception {
        ModerationStore store = new ModerationStore(folder, LOGGER);
        assertEquals(folder.resolve("moderation.json"), store.file());

        ModerationLedger first = store.load();
        assertEquals(0, first.warnTotal(), "отсутствующий файл — пустое состояние");
        first.issueWarn("Steve", "Mod", "грифинг", 1000L);
        first.addModerator("Mod", "Owner", 1001L);
        first.ban("Alex", "пять варнов", "Owner", 1002L);
        assertTrue(store.save(first));
        assertFalse(Files.exists(folder.resolve("moderation.json.tmp")),
                "временный файл должен быть перенесён");
        assertTrue(Files.isRegularFile(store.warnsFile()));
        assertTrue(Files.isRegularFile(store.bansFile()));
        assertTrue(Files.isRegularFile(folder.resolve("players/README.md")));
        String saved = Files.readString(store.file(), StandardCharsets.UTF_8);
        assertTrue(saved.contains("\"checksum\""), "глобальный JSON обязан хранить контрольную сумму");
        assertFalse(saved.contains("\"checksum\":\"\""), "контрольная сумма не должна быть пустой");
        assertFalse(saved.contains("\"warns\""), "варны вынесены в YAML");
        assertFalse(saved.contains("\"bans\""), "баны вынесены в YAML");
        assertFalse(saved.contains("\"nextWarnId\""), "счётчик варнов вынесен в YAML");

        ModerationLedger second = store.load();
        assertEquals(1, second.activeCount("Steve"));
        assertEquals("грифинг", second.activeWarns("Steve").get(0).reason);
        assertTrue(second.isModerator("mod"));
        assertTrue(second.isBanned("Alex"));
        assertEquals(3, second.journal("", 500).size());

        // Старый global JSON без checksum и без части полей не должен затереть
        // уже существующий players/warns.yml: YAML авторитетнее legacy-копии.
        Files.writeString(store.file(), "{\"version\":1,\"warns\":[]}", StandardCharsets.UTF_8);
        ModerationLedger legacy = store.load();
        assertEquals(1, legacy.activeCount("Steve"));
        assertEquals(2L, legacy.issueWarn("Steve", "Mod", "после миграции", 1L).id);
        assertFalse(Files.readString(store.file(), StandardCharsets.UTF_8).contains("\"warns\""));
    }

    @Test
    void corruptedGlobalFileStartsEmptyInsteadOfCrashing() throws Exception {
        Files.writeString(folder.resolve("moderation.json"), "{ это не json", StandardCharsets.UTF_8);
        ModerationStore store = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = store.load();
        assertEquals(0, ledger.warnTotal());
        assertNotNull(ledger.snapshot());
        assertTrue(Files.exists(folder.resolve("moderation.json.broken")),
                "подозрительный файл сохраняем для восстановления");
        assertFalse(Files.exists(store.warnsFile()));
        assertFalse(Files.exists(store.bansFile()));
        assertFalse(store.save(ledger), "повреждённое состояние нельзя перезаписывать");
        assertEquals("{ это не json", Files.readString(store.file()));
    }

    @Test
    void cleanFirstStartupCanRestartBeforeAnyModerationAction() throws Exception {
        ModerationStore first = new ModerationStore(folder, LOGGER);
        first.load();
        assertTrue(Files.isRegularFile(first.file()));
        ModerationStore second = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = second.load();
        assertFalse(second.playerLoadFailed());
        assertTrue(second.save(ledger));
    }

    @Test
    void missingGlobalOnRestartDoesNotOverwritePlayerFiles() throws Exception {
        ModerationStore first = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = first.load();
        ledger.ban("Alex", "reason", "Owner", 2);
        assertTrue(first.save(ledger));
        byte[] global = Files.readAllBytes(first.file());
        String warns = Files.readString(first.warnsFile()), bans = Files.readString(first.bansFile());
        Files.delete(first.file());
        ModerationStore reopened = new ModerationStore(folder, LOGGER);
        ModerationLedger partial = reopened.load();
        assertTrue(partial.isBanned("Alex"));
        assertFalse(reopened.save(partial));
        assertFalse(Files.exists(reopened.file()));
        assertEquals(warns, Files.readString(reopened.warnsFile()));
        assertEquals(bans, Files.readString(reopened.bansFile()));
        Files.write(reopened.file(), global);
        assertFalse(reopened.save(partial));
        ModerationStore restored = new ModerationStore(folder, LOGGER);
        assertTrue(restored.save(restored.load()));
    }

    @Test
    void corruptedGlobalKeepsExistingPlayerFilesUnchanged() throws Exception {
        ModerationStore first = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = first.load();
        ledger.ban("Alex", "reason", "Owner", 2);
        assertTrue(first.save(ledger));
        String warns = Files.readString(first.warnsFile()), bans = Files.readString(first.bansFile());
        Files.writeString(first.file(), "{broken");
        ModerationStore reopened = new ModerationStore(folder, LOGGER);
        ModerationLedger partial = reopened.load();
        assertTrue(partial.isBanned("Alex"));
        assertFalse(reopened.save(partial));
        assertEquals("{broken", Files.readString(reopened.file()));
        assertEquals(warns, Files.readString(reopened.warnsFile()));
        assertEquals(bans, Files.readString(reopened.bansFile()));
    }

    @Test
    void manuallyEditedWarnsAndBansAreAccepted() throws Exception {
        Files.createDirectories(folder.resolve("players"));
        Files.writeString(folder.resolve("players/warns.yml"), """
                # Ручная правка администратора
                schema: 1
                next-warn-id: 8
                warns:
                  - id: 7
                    player: steve
                    issuer: owner
                    reason: "исправлено вручную"
                    at: 1000
                    removed-by: ""
                    removed-at: 0
                """, StandardCharsets.UTF_8);
        Files.writeString(folder.resolve("players/bans.yml"), """
                schema: 1
                bans:
                  alex:
                    reason: "ручной бан"
                    by: owner
                    at: 1002
                """, StandardCharsets.UTF_8);

        ModerationStore store = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = store.load();
        assertFalse(store.playerLoadFailed());
        assertEquals(1, ledger.activeCount("Steve"));
        assertEquals("исправлено вручную", ledger.activeWarns("Steve").get(0).reason);
        assertTrue(ledger.isBanned("Alex"));
        assertEquals("ручной бан", ledger.banOf("Alex").reason);
        assertEquals(8L, ledger.issueWarn("Alex", "Owner", "новый", 2000L).id);
    }

    @Test
    void tamperedGlobalModeratorIsRejectedByChecksum() throws Exception {
        ModerationStore store = new ModerationStore(folder, LOGGER);
        ModerationLedger ledger = store.load();
        ledger.addModerator("Mod", "Owner", 1001L);
        assertTrue(store.save(ledger));

        JsonObject root = JsonParser.parseString(
                Files.readString(store.file(), StandardCharsets.UTF_8)).getAsJsonObject();
        root.getAsJsonArray("moderators").get(0).getAsJsonObject()
                .addProperty("name", "hacker");
        Files.writeString(store.file(), root.toString(), StandardCharsets.UTF_8);

        ModerationLedger rejected = store.load();
        assertFalse(rejected.isModerator("mod"), "подделанная роль не загружается");
        assertTrue(Files.exists(folder.resolve("moderation.json.broken")));
    }

    @Test
    void legacyJsonIsMigratedWithBackupAndGlobalChecksum() throws Exception {
        writeLegacy(folder.resolve("moderation.json"), """
                {
                  "version": 1,
                  "nextWarnId": 8,
                  "nextJournalId": 2,
                  "warns": [
                    {"id": 7, "target": "steve", "issuer": "mod",
                     "reason": "старый", "at": 1000, "removedBy": "", "removedAt": 0}
                  ],
                  "moderators": [],
                  "bans": [
                    {"target": "alex", "reason": "пять варнов", "by": "owner", "at": 1002}
                  ],
                  "journal": []
                }
                """);

        ModerationStore store = new ModerationStore(folder, LOGGER);
        ModerationLedger migrated = store.load();
        assertFalse(store.playerLoadFailed());
        assertTrue(Files.isRegularFile(store.warnsFile()));
        assertTrue(Files.isRegularFile(store.bansFile()));
        assertTrue(Files.isRegularFile(folder.resolve("players/README.md")));
        try (var files = Files.list(folder)) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString()
                    .startsWith("moderation.json.before-players-split-")),
                    "перед перезаписью исходного JSON создаётся backup");
        }
        String global = Files.readString(store.file(), StandardCharsets.UTF_8);
        assertFalse(global.contains("\"warns\""));
        assertFalse(global.contains("\"bans\""));
        assertFalse(global.contains("\"nextWarnId\""));
        assertTrue(global.contains("\"playerDataSchema\""));
        assertTrue(global.contains("\"checksum\""));
        assertEquals(1, migrated.activeCount("Steve"));
        assertEquals("старый", migrated.activeWarns("Steve").get(0).reason);
        assertTrue(migrated.isBanned("Alex"));
        assertEquals(8L, migrated.issueWarn("Steve", "Mod", "новый", 2000L).id);

        ModerationLedger reloaded = new ModerationStore(folder, LOGGER).load();
        assertEquals(1, reloaded.activeCount("Steve"));
        assertTrue(reloaded.isBanned("Alex"));
    }

    @Test
    void interruptedLegacyMigrationPreservesExistingWarnsAndImportsOnlyMissingBans() throws Exception {
        writeLegacy(folder.resolve("moderation.json"), """
                {"version":1,"nextWarnId":2,
                 "warns":[{"id":1,"target":"old","issuer":"mod","reason":"old","at":1}],
                 "bans":[{"target":"alex","reason":"legacy","by":"owner","at":2}],
                 "moderators":[],"journal":[]}
                """);
        Files.createDirectories(folder.resolve("players"));
        String warns="schema: 1\nnext-warn-id: 9\nwarns:\n  - id: 8\n    player: steve\n    issuer: mod\n    reason: manually-edited\n    at: 3\n";
        Path existing=folder.resolve("players/warns.yml"); Files.writeString(existing,warns);
        ModerationStore store=new ModerationStore(folder,LOGGER);
        ModerationLedger ledger=store.load();
        assertFalse(store.playerLoadFailed());
        assertEquals(warns,Files.readString(existing),"существующий YAML не переписывается миграцией");
        assertEquals(1,ledger.activeCount("Steve"));
        assertEquals(0,ledger.activeCount("Old"));
        assertTrue(ledger.isBanned("Alex"));
        assertEquals(9,ledger.issueWarn("Steve","Mod","next",4).id);
        ModerationLedger reopened=new ModerationStore(folder,LOGGER).load();
        assertEquals(1,reopened.activeCount("Steve")); assertTrue(reopened.isBanned("Alex"));
    }

    @Test
    void interruptedLegacyMigrationPreservesExistingBansAndImportsOnlyMissingWarns() throws Exception {
        writeLegacy(folder.resolve("moderation.json"), """
                {"version":1,"nextWarnId":2,
                 "warns":[{"id":1,"target":"steve","issuer":"mod","reason":"legacy","at":1}],
                 "bans":[{"target":"old","reason":"old","by":"owner","at":2}],
                 "moderators":[],"journal":[]}
                """);
        Files.createDirectories(folder.resolve("players"));
        String bans="schema: 1\nbans:\n  alex:\n    reason: manual\n    by: owner\n    at: 3\n";
        Path existing=folder.resolve("players/bans.yml"); Files.writeString(existing,bans);
        ModerationStore store=new ModerationStore(folder,LOGGER);
        ModerationLedger ledger=store.load();
        assertFalse(store.playerLoadFailed()); assertEquals(bans,Files.readString(existing));
        assertEquals(1,ledger.activeCount("Steve")); assertTrue(ledger.isBanned("Alex")); assertFalse(ledger.isBanned("Old"));
        ModerationLedger reopened=new ModerationStore(folder,LOGGER).load();
        assertEquals(1,reopened.activeCount("Steve")); assertTrue(reopened.isBanned("Alex"));
    }

    @Test
    void missingModernPlayerFileIsNotSilentlyCreatedOrSaved() throws Exception {
        ModerationStore store=new ModerationStore(folder,LOGGER);
        ModerationLedger original=store.load(); original.ban("Alex","reason","Owner",2);
        assertTrue(store.save(original));
        String global=Files.readString(store.file()), warns=Files.readString(store.warnsFile());
        Files.delete(store.bansFile());
        ModerationStore reopened=new ModerationStore(folder,LOGGER);
        ModerationLedger unavailable=reopened.load();
        assertTrue(reopened.playerLoadFailed());
        assertFalse(Files.exists(reopened.bansFile()));
        assertFalse(reopened.save(unavailable));
        assertFalse(Files.exists(reopened.bansFile()));
        assertEquals(warns,Files.readString(reopened.warnsFile()));
        assertEquals(global,Files.readString(reopened.file()),"нельзя перезаписывать и глобальное состояние");
    }

    @Test
    void invalidYamlIsRejectedAndPreserved() throws Exception {
        ModerationStore store=new ModerationStore(folder,LOGGER);
        var ledger=store.load(); assertTrue(store.save(ledger));
        String malformed="schema: 1\nbans:\n  alex: [unterminated\n";
        Files.writeString(store.bansFile(),malformed);
        var reloaded=new ModerationStore(folder,LOGGER); reloaded.load();
        assertTrue(reloaded.playerLoadFailed());
        assertEquals(malformed,Files.readString(store.bansFile()));
        assertEquals(malformed,Files.readString(folder.resolve("players/bans.yml.broken")));
    }

    @Test
    void runtimeLossBlocksAllSavesWithoutRecreatingFiles() throws Exception {
        var store=new ModerationStore(folder,LOGGER); var ledger=store.load();
        ledger.ban("Alex","reason","Owner",2); assertTrue(store.save(ledger));
        String global=Files.readString(store.file()), warns=Files.readString(store.warnsFile());
        byte[] bans=Files.readAllBytes(store.bansFile());
        Files.delete(store.bansFile());
        assertFalse(store.save(ledger));
        assertTrue(store.playerLoadFailed()); assertFalse(Files.exists(store.bansFile()));
        assertEquals(global,Files.readString(store.file())); assertEquals(warns,Files.readString(store.warnsFile()));
        Files.write(store.bansFile(),bans);
        assertFalse(store.save(ledger),"после обнаружения потери требуется рестарт и проверка копии");
        var restarted=new ModerationStore(folder,LOGGER); var restored=restarted.load();
        assertFalse(restarted.playerLoadFailed()); assertTrue(restored.isBanned("Alex"));
    }

    @Test
    void runtimeGlobalFileLossDoesNotRecreateOrModifyPlayerFiles() throws Exception {
        var store=new ModerationStore(folder,LOGGER); var ledger=store.load();
        ledger.ban("Alex","reason","Owner",2); assertTrue(store.save(ledger));
        byte[] global=Files.readAllBytes(store.file());
        String warns=Files.readString(store.warnsFile()), bans=Files.readString(store.bansFile());
        Files.delete(store.file());
        assertFalse(store.save(ledger)); assertFalse(Files.exists(store.file()));
        assertEquals(warns,Files.readString(store.warnsFile())); assertEquals(bans,Files.readString(store.bansFile()));
        Files.write(store.file(),global);
        assertFalse(store.save(ledger));
        var restarted=new ModerationStore(folder,LOGGER); assertTrue(restarted.load().isBanned("Alex"));
    }

    @Test
    void wrongYamlShapesDoNotSilentlyEraseBansOrWarns() throws Exception {
        ModerationStore store=new ModerationStore(folder,LOGGER);
        var ledger=store.load(); assertTrue(store.save(ledger));
        String originalWarns=Files.readString(store.warnsFile()), originalBans=Files.readString(store.bansFile());
        for (String malformed : new String[]{"schema: 1\nbans: [alex]\n", "schema: 1\nbans:\n  alex: broken\n"}) {
            Files.writeString(store.bansFile(),malformed);
            var reopened=new ModerationStore(folder,LOGGER); reopened.load();
            assertTrue(reopened.playerLoadFailed());
            assertEquals(malformed,Files.readString(reopened.bansFile()));
        }
        Files.writeString(store.bansFile(),originalBans);
        for (String malformed : new String[]{"schema: 1\nwarns: invalid\n", "schema: 1\nwarns: [invalid]\n"}) {
            Files.writeString(store.warnsFile(),malformed);
            var reopened=new ModerationStore(folder,LOGGER); reopened.load();
            assertTrue(reopened.playerLoadFailed());
            assertEquals(malformed,Files.readString(reopened.warnsFile()));
        }
        Files.writeString(store.warnsFile(),originalWarns);
        var reopened=new ModerationStore(folder,LOGGER); reopened.load();
        assertFalse(reopened.playerLoadFailed(),"пустые штатные списки допустимы");
    }

    @Test
    void brokenPlayerYamlIsQuarantinedAndNotOverwritten() throws Exception {
        ModerationStore store = new ModerationStore(folder, LOGGER);
        ModerationLedger first = store.load();
        first.issueWarn("Steve", "Mod", "грифинг", 1000L);
        assertTrue(store.save(first));
        Files.writeString(store.warnsFile(), "schema: oops\nwarns: [не карта]\n", StandardCharsets.UTF_8);

        ModerationLedger loaded = store.load();
        assertTrue(store.playerLoadFailed());
        assertTrue(Files.isRegularFile(folder.resolve("players/warns.yml.broken")));
        assertEquals(0, loaded.warnTotal());
        assertFalse(store.save(loaded),
                "пока players/warns.yml повреждён, сохранение не считается полным");
        assertTrue(Files.readString(store.warnsFile(), StandardCharsets.UTF_8).contains("schema: oops"),
                "подозрительный YAML не затирается следующим сохранением");
    }
}
