package ru.cherdakmd.chrdkregister;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ru.cherdakmd.chrdkregister.storage.PlayerDataFiles;
import ru.cherdakmd.chrdkregister.storage.SafeJsonWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Разделённое хранилище модерации в папке Core.
 *
 * <p>{@code moderation.json} хранит глобальную часть — роли модераторов,
 * журнал, счётчик журнала и маркер схемы — и защищён SHA-256 по каноническому
 * JSON. Варны и зеркало банов лежат в отдельных редактируемых
 * {@code players/warns.yml} и {@code players/bans.yml}: у них нет контрольной
 * суммы, чтобы администратор мог исправить запись вручную при остановленном
 * сервере. При первом запуске этой версии старые поля переносятся в YAML,
 * исходный JSON уходит в backup, а затем перезаписывается без них.</p>
 *
 * <p>Битый JSON или YAML сохраняется в {@code .broken}; панель стартует с пустой
 * затронутой частью вместо тихой загрузки подделанных варнов. Оба YAML пишутся
 * атомарно через {@link SafeJsonWriter}.</p>
 */
public final class ModerationStore {

    private static final String TAG = "[CHRDK_Core]";
    private final Path dataFolder;
    private final Path file;
    private final ModerationPlayerStore playerStore;
    private final Logger logger;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private boolean playerLoadFailed;
    private boolean globalFrozen;
    private boolean globalFileExpected;
    // Experimental web-only health evidence; not a production authorization fence.
    private ModerationLedger experimentalLoadedLedger;
    private boolean experimentalTrusted, experimentalPoisoned;
    private long experimentalGeneration;

    static final class ExperimentalHealth {
        private final ModerationStore owner;
        private final ModerationLedger ledger;
        private final long generation;
        private ExperimentalHealth(ModerationStore owner, ModerationLedger ledger, long generation) {
            this.owner=owner; this.ledger=ledger; this.generation=generation;
        }
        @Override public String toString() { return "ExperimentalModerationHealth[redacted]"; }
    }
    private void invalidateExperimentalHealth() {
        if (experimentalGeneration != Long.MAX_VALUE) experimentalGeneration++;
        else experimentalPoisoned=true;
    }
    private boolean experimentalFilesPresent() {
        return Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(playerStore.warnsFile(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(playerStore.bansFile(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }
    synchronized ExperimentalHealth experimentalHealth(ModerationLedger ledger) {
        if (!experimentalTrusted || experimentalPoisoned || ledger == null || ledger != experimentalLoadedLedger) return null;
        if (!experimentalFilesPresent()) { experimentalPoisoned=true; invalidateExperimentalHealth(); return null; }
        return new ExperimentalHealth(this,ledger,experimentalGeneration);
    }
    synchronized boolean experimentalHealthValid(ExperimentalHealth evidence, ModerationLedger ledger) {
        if (evidence==null || evidence.owner!=this || evidence.ledger!=ledger
                || evidence.generation!=experimentalGeneration) return false;
        return experimentalHealth(ledger)!=null;
    }

    public ModerationStore(Path dataFolder, Logger logger) {
        this.dataFolder = dataFolder;
        this.file = dataFolder.resolve("moderation.json");
        this.playerStore = new ModerationPlayerStore(dataFolder, logger);
        this.logger = logger;
    }

    public Path file() {
        return file;
    }

    public Path warnsFile() {
        return playerStore.warnsFile();
    }

    public Path bansFile() {
        return playerStore.bansFile();
    }

    public boolean playerLoadFailed() {
        return playerLoadFailed;
    }

    /** Читает состояние; любой повреждённый файл не роняет плагин, а стартует с пустой части. */
    public synchronized ModerationLedger load() {
        invalidateExperimentalHealth();
        experimentalTrusted=false; experimentalPoisoned=false; experimentalLoadedLedger=null;
        ModerationLedger ledger = new ModerationLedger();
        playerLoadFailed = false;
        globalFrozen = false;
        globalFileExpected = Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        JsonObject root = null;
        ModerationLedger.State state = new ModerationLedger.State();
        state.playerDataSchema = ModerationLedger.PLAYER_DATA_SCHEMA;
        boolean globalCorrupted = false;

        if (globalFileExpected && !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            globalCorrupted = true;
            globalFrozen = true;
            logger.severe(TAG + " moderation.json отсутствует или не является обычным файлом; сохранение глобальной части заблокировано.");
        } else if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                root = JsonParser.parseString(text).getAsJsonObject();
                String declared = root.has("checksum") && !root.get("checksum").isJsonNull()
                        ? root.get("checksum").getAsString() : "";
                root.remove("checksum");
                if (!declared.isEmpty() && !sha256(gson.toJson(root)).equals(declared)) {
                    throw new IllegalStateException("контрольная сумма не совпадает");
                }
                ModerationLedger.State parsed = gson.fromJson(text, ModerationLedger.State.class);
                if (parsed != null) state = parsed;
                normalizeState(state);
                if (state.version != ModerationLedger.SCHEMA_VERSION) {
                    logger.info(TAG + " moderation.json: схема " + state.version
                            + " → " + ModerationLedger.SCHEMA_VERSION + ", миграция по полям");
                }
            } catch (IOException | RuntimeException exception) {
                preserveBroken();
                globalCorrupted = true;
                globalFrozen = true;
                state = new ModerationLedger.State();
                state.playerDataSchema = ModerationLedger.PLAYER_DATA_SCHEMA;
                logger.log(Level.WARNING,
                        TAG + " Не удалось прочитать moderation.json: " + exception.getMessage()
                                + ". Копия сохранена как moderation.json.broken; панель стартует с пустым состоянием.",
                        exception);
            }
        }

        ModerationPlayerStore.Result players = playerStore.load();
        ModerationPlayerStore.Document document = new ModerationPlayerStore.Document();
        boolean freshInitialization = false;
        // Player files without their global counterpart can be an interrupted
        // initialization or data loss. Never infer that the global state was empty.
        if (!globalFileExpected && (!players.missingWarns() || !players.missingBans())) {
            globalFrozen = true;
            logger.severe(TAG + " moderation.json отсутствует при наличии данных игроков; сохранение заблокировано. "
                    + "Проверьте и восстановите согласованную копию при остановленном сервере.");
        }
        boolean needsMigration = !globalCorrupted && root != null
                && (hasLegacyPlayerFields(root)
                    || state.playerDataSchema < ModerationLedger.PLAYER_DATA_SCHEMA);
        if (players.failed()) {
            playerLoadFailed = true;
        } else {
            document = players.document();
            if (needsMigration) {
                if (players.missing()) {
                    // Existing YAML is authoritative. Import only the missing part from
                    // legacy JSON; never replace an already migrated/edited file.
                    ModerationPlayerStore.Document legacy = ModerationPlayerStore.fromState(state);
                    if (players.missingWarns()) { document.warns = legacy.warns; document.nextWarnId = legacy.nextWarnId; }
                    if (players.missingBans()) document.bans = legacy.bans;
                    if (!playerStore.saveMissing(document, players.missingWarns(), players.missingBans())) {
                        playerLoadFailed = true;
                        logger.warning(TAG + " Не удалось создать отсутствующий файл модерации. "
                                + "Исходный moderation.json и существующие YAML оставлены без изменений.");
                    }
                }
                if (!playerLoadFailed) pruneLegacyGlobal(root);
            } else if (players.missing()) {
                // A fresh installation has no global JSON or player files. Once a
                // split store exists, missing files are ambiguous data loss, not empty lists.
                if (root != null || globalCorrupted || globalFrozen || !players.missingWarns() || !players.missingBans()) {
                    playerLoadFailed = true;
                    logger.severe(TAG + " Отсутствует часть данных модерации; файлы не создаются заново. "
                            + "Остановите сервер и восстановите согласованную копию.");
                } else if (!playerStore.saveMissing(document, true, true)) {
                    playerLoadFailed = true;
                    logger.warning(TAG + " Не удалось создать пустые players/warns.yml и players/bans.yml.");
                } else {
                    freshInitialization = true;
                }
            }
        }

        PlayerDataFiles.writeReadme(dataFolder, ModerationPlayerStore.README, logger, TAG);
        ModerationPlayerStore.applyTo(state, document);
        ledger.restore(state);
        experimentalLoadedLedger=ledger;
        // Make an ordinary clean first startup restartable even if no moderation
        // action happens. An interrupted initialization remains ambiguous and is
        // deliberately blocked on the next startup.
        if (freshInitialization && !writeGlobal(ledger.snapshot())) {
            globalFrozen = true;
            logger.severe(TAG + " Не удалось завершить создание хранилища модерации; сохранение заблокировано.");
        }
        experimentalTrusted=!globalCorrupted && !playerLoadFailed && !globalFrozen && experimentalGeneration!=Long.MAX_VALUE;
        return ledger;
    }

    private static void normalizeState(ModerationLedger.State state) {
        if (state.moderators == null) state.moderators = new java.util.ArrayList<>();
        if (state.journal == null) state.journal = new java.util.ArrayList<>();
        if (state.warns == null) state.warns = new java.util.ArrayList<>();
        if (state.bans == null) state.bans = new java.util.ArrayList<>();
        if (state.nextWarnId < 1L) state.nextWarnId = 1L;
        if (state.nextJournalId < 1L) state.nextJournalId = 1L;
    }

    private static boolean hasLegacyPlayerFields(JsonObject root) {
        return root.has("warns") || root.has("bans") || root.has("nextWarnId");
    }

    /** Backup → удаление варнов/банов из moderation.json → новая контрольная сумма. */
    private void pruneLegacyGlobal(JsonObject root) {
        try {
            PlayerDataFiles.backup(file, "players-split", logger, TAG);
        } catch (IOException | RuntimeException failure) {
            globalFrozen = true;
            logger.severe(TAG + " Backup moderation.json не создан (" + failure.getClass().getSimpleName()
                    + "). Оригинал не перезаписывается; устраните права на папку и перезапустите сервер.");
            return;
        }
        for (String legacy : List.of("warns", "bans", "nextWarnId")) {
            root.remove(legacy);
        }
        root.addProperty("playerDataSchema", ModerationLedger.PLAYER_DATA_SCHEMA);
        root.addProperty("checksum", checksumOf(root));
        if (!SafeJsonWriter.write(file, gson.toJson(root), logger, TAG)) {
            globalFrozen = true;
            logger.severe(TAG + " Не удалось перезаписать moderation.json после выноса данных игроков. "
                    + "Оригинал сохранён в backup; глобальная часть не пишется до следующего старта.");
        }
    }

    /**
     * Сохраняет глобальный JSON и два YAML отдельными заменами файлов, не общей
     * транзакцией. При сбое одного файла возвращает false; остальные файлы уже
     * могли измениться. Для восстановления нужна согласованная резервная копия.
     */
    public synchronized boolean save(ModerationLedger ledger) {
        invalidateExperimentalHealth();
        try { return saveInternal(ledger); }
        catch (RuntimeException | Error failure) { experimentalPoisoned=true; throw failure; }
    }
    private boolean saveInternal(ModerationLedger ledger) {
        if (ledger == null || ledger != experimentalLoadedLedger) experimentalPoisoned=true;
        if (ledger == null) return false;
        // Do not silently recreate removed or replaced files during runtime.
        if (!Files.isRegularFile(playerStore.warnsFile(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(playerStore.bansFile(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            playerLoadFailed=true;
        }
        if (globalFileExpected && !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            globalFrozen=true;
            experimentalPoisoned=true;
            logger.severe(TAG + " moderation.json пропал или заменён: сохранение заблокировано; восстановите копию при остановленном сервере.");
            return false;
        }
        if (globalFrozen) { experimentalPoisoned=true; return false; }
        ModerationLedger.State full = ledger.snapshot();
        boolean playersOk = !playerLoadFailed;
        if (playerLoadFailed) {
            experimentalPoisoned=true;
            logger.warning(TAG + " players/warns.yml или players/bans.yml отсутствуют либо повреждены: "
                    + "сохранение всех данных модерации пропущено, восстановите копию и перезапустите сервер.");
            return false;
        } else {
            playersOk = playerStore.save(ModerationPlayerStore.fromState(full));
        }
        boolean globalOk = writeGlobal(full);
        if (!globalOk || !playersOk) experimentalPoisoned=true;
        return globalOk && playersOk;
    }

    private boolean writeGlobal(ModerationLedger.State full) {
        JsonObject root = gson.toJsonTree(full).getAsJsonObject();
        root.remove("checksum");
        root.remove("warns");
        root.remove("bans");
        root.remove("nextWarnId");
        root.addProperty("checksum", checksumOf(root));
        boolean written = SafeJsonWriter.write(file, gson.toJson(root), logger, TAG);
        if (written) globalFileExpected = true;
        return written;
    }

    /** Не даём следующему save() безвозвратно затереть подозрительный файл. */
    private void preserveBroken() {
        try {
            Files.copy(file, file.resolveSibling(file.getFileName() + ".broken"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignored) {
            // Нет прав или нет места — оригинал всё равно остаётся на диске.
        }
    }

    private String checksumOf(JsonObject root) {
        JsonObject copy = root.deepCopy();
        copy.remove("checksum");
        return sha256(gson.toJson(copy));
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte value : digest) out.append(String.format("%02x", value & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 недоступен", impossible);
        }
    }
}
