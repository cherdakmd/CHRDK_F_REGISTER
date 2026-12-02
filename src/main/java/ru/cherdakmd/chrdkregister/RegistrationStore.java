package ru.cherdakmd.chrdkregister;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Persistent storage for player passes, password hashes, TOTP 2FA secrets, IP sessions, auth attempt
 * counters, the DonatePay transaction journal, chat mutes, and the DonatePay cursor.
 *
 * <p>The file {@code data.json} carries a schema version; older files are migrated on load. Writes are
 * debounced and can be offloaded to an async executor; when {@code asyncExecutor} is {@code null} every
 * mutation is written synchronously (used by unit tests).</p>
 */
public final class RegistrationStore {
    /** Current on-disk schema version. */
    public static final int SCHEMA_VERSION = 4;
    private static final int MAX_PROCESSED_DONATIONS = 5_000;
    private static final int MAX_JOURNAL_ENTRIES = 20_000;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final DateTimeFormatter BACKUP_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.of("Europe/Moscow"));

    /** Counter map selector for auth throttling. */
    public enum AttemptKind {
        ACCOUNT,
        IP
    }

    /** Lifecycle states of a DonatePay transaction inside the journal. */
    public enum DonationStatus {
        /** Pass granted automatically or after a manual decision. */
        GRANTED,
        /** Donor name does not look like a known/valid Minecraft nickname — needs a human decision. */
        PENDING_NAME,
        /** Donation amount is below the configured minimum. */
        PENDING_AMOUNT,
        /** Everything else that needs review (strict case mismatch, stale transaction, fuzzy match). */
        PENDING_REVIEW,
        /** Explicitly rejected by an administrator. */
        REJECTED;

        public static DonationStatus parse(String raw) {
            if (raw == null || raw.isBlank()) return PENDING_REVIEW;
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return PENDING_REVIEW;
            }
        }

        public boolean isPending() {
            return this == PENDING_NAME || this == PENDING_AMOUNT || this == PENDING_REVIEW;
        }
    }

    private final Path file;
    private final Path backupDirectory;
    private final Logger logger;
    private final Executor asyncExecutor;

    // Web password-stage work is experimental and never called by the game login path.
    // It has a separate bounded admission gate; no queued expensive hash operations.
    private final java.util.concurrent.Semaphore webPasswordSlots = new java.util.concurrent.Semaphore(2);
    // Changes on each store instance; prevents reuse of old web sessions after Core restart.
    private final UUID experimentalWebEpoch = UUID.randomUUID();
    // Experimental appeal-only identities. Revalidated against a persisted snapshot;
    // not an authorization service and not installed in plugin startup.
    private Map<String, UUID> experimentalAppealIds = Map.of();
    private boolean experimentalAppealIdsReady;
    private boolean experimentalAppealRecoveryObserved;
    private UUID experimentalAppealEpoch;
    // Optional durable checkpoint; not installed by the plugin lifecycle yet.
    private WebSecurityStateJournal webSecurityStateJournal;
    private boolean webSecurityStateRequired, webSecurityStateAttaching;
    // Test-only; production never installs a profile binding source.
    private ExperimentalProfileBindings experimentalProfileBindings;
    // Tracks membership changes only for UUIDs ever used by experimental evidence.
    // Bounded and never evicted: eviction would permit an ABA revival. Exhaustion denies new evidence.
    private static final int MAX_EXPERIMENTAL_UUID_GENERATIONS = 4096;
    private final Map<UUID, Long> experimentalUuidGenerations = new java.util.HashMap<>();
    private static final String WEB_DUMMY_HASH = "pbkdf2_sha256$65536$d2ViLWR1bW15LXNhbHQhIQ$HESkEFocMVvuL_5RaP4Myqcs4eN7MX0i6E58zlJZPOY";
    // Only a package-private integration test may currently install this guard.
    // Production startup never invokes it; it is not an addon API.
    private TotpReplayJournal experimentalReplayJournal;
    private Map<String, UUID> experimentalReplayIdentities = Map.of();
    private boolean experimentalReplayFaulted;
    private final Object writeLock = new Object();
    private StoreData data;
    private boolean dirty;
    private final AtomicLong snapshotSequence = new AtomicLong();
    private final AtomicLong writtenSequence = new AtomicLong();

    public RegistrationStore(Path dataFolder, Logger logger) {
        this(dataFolder, logger, null);
    }

    public RegistrationStore(Path dataFolder, Logger logger, Executor asyncExecutor) {
        this.file = dataFolder.resolve("data.json");
        this.backupDirectory = dataFolder.resolve("backups");
        this.logger = logger;
        this.asyncExecutor = asyncExecutor;
        load();
    }

    /* ------------------------------------------------------------------ *
     *  Persistence: debounced snapshots, integrity sidecar, backups
     * ------------------------------------------------------------------ */

    /** Returns {@code true} when there are changes that are not on disk yet. */
    public synchronized boolean hasPendingChanges() {
        return dirty;
    }

    /** Writes pending changes; with an async executor the write happens off-thread. */
    public void flush() {
        String json;
        long sequence;
        synchronized (this) {
            if (!dirty) return;
            dirty = false;
            json = GSON.toJson(data);
            sequence = snapshotSequence.incrementAndGet();
        }
        if (asyncExecutor == null) {
            writeSnapshot(json, sequence);
        } else {
            asyncExecutor.execute(() -> writeSnapshot(json, sequence));
        }
    }

    /** Writes pending changes in the calling thread — used on plugin disable. */
    public void flushBlocking() {
        String json;
        long sequence;
        synchronized (this) {
            dirty = false;
            json = GSON.toJson(data);
            sequence = snapshotSequence.incrementAndGet();
        }
        writeSnapshot(json, sequence);
    }

    /** API 25: текущие игровые награды durable до ACK аддона; старые async snapshots отсечены. */
    public synchronized boolean checkpointGameplayRewards() {
        long sequence=snapshotSequence.incrementAndGet(); String json=GSON.toJson(data);
        synchronized(writeLock) {
            writtenSequence.set(sequence); // Даже неопределённый replace не разрешает старой async-записи откатить награду.
            try {
                Files.createDirectories(file.getParent());var temp=file.resolveSibling("data.json.reward.tmp");Files.writeString(temp,json,StandardCharsets.UTF_8);
                try(var c=java.nio.channels.FileChannel.open(temp,java.nio.file.StandardOpenOption.WRITE)){c.force(true);}
                Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                var hash=file.resolveSibling("data.json.sha256"); var ht=file.resolveSibling("data.json.sha256.reward.tmp");
                Files.writeString(ht,java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8))),StandardCharsets.UTF_8);
                try(var c=java.nio.channels.FileChannel.open(ht,java.nio.file.StandardOpenOption.WRITE)){c.force(true);}
                Files.move(ht,hash,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                try(var c=java.nio.channels.FileChannel.open(file.getParent(),java.nio.file.StandardOpenOption.READ)){c.force(true);}
                dirty=false;return true;
            } catch(Exception e){dirty=true;logger.log(Level.SEVERE,"Игровая награда ожидает сверки: checkpoint data.json не подтверждён",e);return false;}
        }
    }

    /**
     * Creates a gzipped backup of the current data file.
     *
     * @param reason short tag included in the file name (start, reload, manual, ...)
     * @param keepCount how many newest backups to keep; {@code <= 0} keeps everything
     * @return the created backup file, or empty when the data file does not exist yet
     */
    public Optional<Path> createBackup(String reason, int keepCount) {
        flushBlocking();
        synchronized (writeLock) {
            if (Files.notExists(file)) return Optional.empty();
            try {
                Files.createDirectories(backupDirectory);
                String safeReason = (reason == null || reason.isBlank())
                        ? "manual"
                        : reason.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
                Path target = backupDirectory.resolve(
                        "data-" + BACKUP_STAMP.format(Instant.now()) + "-" + safeReason + ".json.gz");
                try (InputStream in = Files.newInputStream(file);
                     GZIPOutputStream out = new GZIPOutputStream(Files.newOutputStream(target))) {
                    in.transferTo(out);
                }
                pruneBackups(keepCount);
                logger.info("Backup created: " + target.toAbsolutePath());
                return Optional.of(target);
            } catch (Exception exception) {
                logger.log(Level.SEVERE, "Could not create a backup of " + file.toAbsolutePath(), exception);
                return Optional.empty();
            }
        }
    }

    /** Returns the known backups, newest first. */
    public List<Path> listBackups() {
        if (Files.notExists(backupDirectory)) return List.of();
        try (var stream = Files.list(backupDirectory)) {
            return stream
                    .filter(path -> path.getFileName().toString().endsWith(".json.gz"))
                    .sorted(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed())
                    .toList();
        } catch (Exception exception) {
            logger.log(Level.WARNING, "Could not list backups in " + backupDirectory.toAbsolutePath(), exception);
            return List.of();
        }
    }

    /** Restores the store from a backup file (gzip or plain JSON). Returns {@code false} on failure. */
    public synchronized boolean restoreBackup(Path backup) {
        if (backup == null || Files.notExists(backup)) return false;
        try {
            Files.createDirectories(file.getParent());
            try (InputStream raw = Files.newInputStream(backup);
                 Reader reader = backup.getFileName().toString().endsWith(".gz")
                         ? new InputStreamReader(new GZIPInputStream(raw), StandardCharsets.UTF_8)
                         : new InputStreamReader(raw, StandardCharsets.UTF_8)) {
                StoreData restored = GSON.fromJson(reader, StoreData.class);
                if (restored == null) {
                    logger.severe("Backup " + backup + " is empty or unreadable.");
                    return false;
                }
                if (webSecurityStateJournal != null) webSecurityStateJournal.poison();
                experimentalAppealIdsReady = false;
                experimentalAppealIds = Map.of();
                experimentalAppealEpoch = null;
                this.data = normalize(restored);
            }
            dirty = true;
            flushBlocking();
            logger.warning("Registration data restored from " + backup.toAbsolutePath());
            return true;
        } catch (Exception exception) {
            logger.log(Level.SEVERE, "Could not restore data from " + backup.toAbsolutePath(), exception);
            return false;
        }
    }

    private void pruneBackups(int keepCount) {
        if (keepCount <= 0) return;
        List<Path> backups = listBackups();
        for (int index = keepCount; index < backups.size(); index++) {
            try {
                Files.deleteIfExists(backups.get(index));
            } catch (Exception exception) {
                logger.log(Level.WARNING, "Could not delete old backup " + backups.get(index), exception);
            }
        }
    }

    private void writeSnapshot(String json, long sequence) {
        synchronized (writeLock) {
            if (sequence < writtenSequence.get()) {
                // A newer snapshot has already been written; skip the stale one.
                return;
            }
            try {
                Files.createDirectories(file.getParent());
                Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
                try (var channel = java.nio.channels.FileChannel.open(temporary,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                        java.nio.file.StandardOpenOption.WRITE);
                     Writer writer = java.nio.channels.Channels.newWriter(channel, StandardCharsets.UTF_8)) {
                    writer.write(json);
                    writer.flush();
                    channel.force(true);
                }
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupportedAtomicMove) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
                ru.cherdakmd.chrdkregister.storage.BackupArchive.forceDirectory(file.toAbsolutePath().getParent());
                try {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    // Non-POSIX filesystem
                }
                writeIntegritySidecar(json);
                writtenSequence.set(sequence);
            } catch (Exception exception) {
                logger.log(Level.SEVERE, "Could not save registration data to " + file.toAbsolutePath(), exception);
            }
        }
    }

    private void writeIntegritySidecar(String json) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >> 4) & 0xF, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"), hex.toString(),
                    StandardCharsets.UTF_8);
        } catch (Exception exception) {
            logger.log(Level.WARNING, "Could not write the data integrity file for " + file.toAbsolutePath(), exception);
        }
    }

    private boolean verifyIntegrity(String rawJson) {
        Path sidecar = file.resolveSibling(file.getFileName() + ".sha256");
        if (Files.notExists(sidecar)) return true;
        try {
            String expected = Files.readString(sidecar, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            if (expected.isEmpty()) return true;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawJson.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >> 4) & 0xF, 16));
                hex.append(Character.forDigit(value & 0xF, 16));
            }
            return expected.equals(hex.toString());
        } catch (Exception exception) {
            logger.log(Level.WARNING, "Could not verify the integrity hash of " + file.toAbsolutePath(), exception);
            return true;
        }
    }

    private void load() {
        try {
            Files.createDirectories(file.getParent());
            if (Files.notExists(file)) {
                data = new StoreData();
                data.version = SCHEMA_VERSION;
                dirty = true;
                flushBlocking();
                return;
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (!verifyIntegrity(raw)) {
                logger.severe("Data file " + file.toAbsolutePath()
                        + " does not match its integrity hash (manual edit or disk corruption).");
                recoverFromCorruption("integrity");
                return;
            }
            StoreData loaded;
            try (Reader reader = new java.io.StringReader(raw)) {
                loaded = GSON.fromJson(reader, StoreData.class);
            }
            if (loaded == null) {
                logger.severe("Data file " + file.toAbsolutePath() + " is empty.");
                recoverFromCorruption("empty");
                return;
            }
            data = normalize(loaded);
        } catch (Exception exception) {
            logger.log(Level.SEVERE, "Could not load registration data from " + file.toAbsolutePath(), exception);
            recoverFromCorruption("unreadable");
        }
    }

    private void recoverFromCorruption(String reason) {
        experimentalAppealRecoveryObserved=true;
        try {
            if (Files.exists(file)) {
                Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + Instant.now().toEpochMilli());
                Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
                logger.severe("Unreadable data file backed up to " + backup.toAbsolutePath()
                        + " (reason: " + reason + ").");
            }
        } catch (Exception backupException) {
            logger.log(Level.SEVERE, "Could not back up the unreadable registration data", backupException);
        }
        List<Path> backups = listBackups();
        if (!backups.isEmpty() && restoreBackup(backups.get(0))) {
            logger.warning("Registration data recovered from the newest backup.");
            return;
        }
        logger.severe("No usable backup found — starting with empty registration data. "
                + "Check the backups directory before continuing.");
        data = new StoreData();
        data.version = SCHEMA_VERSION;
        dirty = true;
    }

    private StoreData normalize(StoreData loaded) {
        if (loaded.accounts == null) loaded.accounts = new LinkedHashMap<>();
        if (loaded.processedDonationIds == null) loaded.processedDonationIds = new LinkedHashSet<>();
        if (loaded.donationCursorsBySource == null) loaded.donationCursorsBySource = new LinkedHashMap<>();
        if (loaded.donations == null) loaded.donations = new ArrayList<>();
        if (loaded.accountAttempts == null) loaded.accountAttempts = new LinkedHashMap<>();
        if (loaded.ipAttempts == null) loaded.ipAttempts = new LinkedHashMap<>();
        if (loaded.paymentCodes == null) loaded.paymentCodes = new LinkedHashMap<>();
        if (loaded.trialUsedUuids == null) loaded.trialUsedUuids = new LinkedHashSet<>();
        for (PlayerAccount account : loaded.accounts.values()) {
            account.rewardBoostMillis = Math.max(0L, account.rewardBoostMillis);
            Map<String, Double> fractions = new LinkedHashMap<>();
            if (account.rewardBoostFractions != null) account.rewardBoostFractions.forEach((key, value) -> {
                if (Set.of("vanilla", "professions", "skills").contains(key) && value != null && Double.isFinite(value))
                    fractions.put(key, Math.clamp(value, 0.0, .999999999));
            });
            account.rewardBoostFractions = fractions;
            if (account.trialConsumed || account.isRegistered() || account.lastGrantAt > 0 || account.passUntil > 0) {
                account.trialConsumed = true;
                if (account.uuid != null && !account.uuid.isBlank()) loaded.trialUsedUuids.add(account.uuid);
            }
            if (account.ignoredPlayers == null) account.ignoredPlayers = new LinkedHashSet<>();
            if (account.sessions == null) account.sessions = new ArrayList<>();
            if (account.expiryWarningsSent == null) account.expiryWarningsSent = new LinkedHashSet<>();
        }
        int fromVersion = loaded.version <= 0 ? 1 : loaded.version;
        if (fromVersion < SCHEMA_VERSION) {
            migrate(loaded, fromVersion);
        }
        loaded.version = SCHEMA_VERSION;
        return loaded;
    }

    /** Applies structural migrations step by step, logging every applied step. */
    private void migrate(StoreData loaded, int fromVersion) {
        int version = fromVersion;
        if (version < 2) {
            // v2: IP auth sessions became a list of session entries; auth attempt counters were introduced.
            int migrated = 0;
            for (PlayerAccount account : loaded.accounts.values()) {
                if (account.lastAuthAt > 0 && account.lastAuthIp != null && !account.lastAuthIp.isBlank()
                        && account.sessions.isEmpty()) {
                    SessionEntry entry = new SessionEntry();
                    entry.ip = account.lastAuthIp;
                    entry.uuid = account.uuid == null ? "" : account.uuid;
                    entry.createdAt = account.lastAuthAt;
                    entry.lastSeenAt = account.lastAuthAt;
                    entry.source = "legacy";
                    account.sessions.add(entry);
                    migrated++;
                }
            }
            version = 2;
            logger.info("Storage migration v1 -> v2 applied (legacy IP sessions converted: " + migrated + ").");
        }
        if (version < 3) {
            // v3: DonatePay journal, payment codes, expiry-warning marks and chat mutes were introduced.
            version = 3;
            logger.info("Storage migration v2 -> v3 applied (DonatePay journal and expiry warnings added).");
        }
        if (version < 4) {
            logger.info("Storage migration v3 -> v4 applied (one-time registration trials; existing registered/paid accounts excluded).");
        }
    }

    /* ------------------------------------------------------------------ *
     *  Accounts, passes, passwords and TOTP 2FA
     * ------------------------------------------------------------------ */

    /** Records a player's UUID and exact casing when they join the server. */
    public synchronized PlayerAccount recordPlayerSeen(UUID uuid, String playerName) {
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        account.playerName = playerName;
        if (uuid != null) {
            if (!uuid.toString().equals(account.uuid)) {
                if (account.isRegistered()) {
                    bumpExperimentalUuidGeneration(account.uuid);
                    bumpExperimentalUuidGeneration(uuid.toString());
                }
                bumpWebRevision(account);
            }
            account.uuid = uuid.toString();
        }
        if (account.trialConsumed || account.lastGrantAt > 0 || account.passUntil > 0 || account.isRegistered()) consumeTrial(account);
        markDirty();
        return copy(account);
    }

    private void consumeTrial(PlayerAccount account) {
        account.trialConsumed = true;
        if (account.uuid != null && !account.uuid.isBlank()) data.trialUsedUuids.add(account.uuid);
    }

    public synchronized Optional<PlayerAccount> getAccount(String playerName) {
        if (playerName == null || playerName.isBlank()) return Optional.empty();
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account == null ? Optional.empty() : Optional.of(copy(account));
    }

    /**
     * Имена всех известных аккаунтов для админ-панели (без копий данных).
     * Возвращает отображаемый ник, отсортированный без учёта регистра.
     */
    public synchronized List<String> accountNames() {
        List<String> names = new ArrayList<>();
        for (PlayerAccount account : data.accounts.values()) {
            if (account == null) continue;
            String name = account.playerName == null || account.playerName.isBlank()
                    ? account.canonicalName : account.playerName;
            if (name != null && !name.isBlank()) names.add(name);
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return List.copyOf(names);
    }

    public synchronized boolean hasActivePass(String playerName, long nowMillis) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account != null && account.hasActivePass(nowMillis);
    }

    public synchronized boolean isRegistered(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account != null && account.isRegistered();
    }

    public synchronized boolean isTotpEnabled(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account != null && account.isTotpEnabled();
    }

    /**
     * Агрегированные счётчики по всем аккаунтам — для метрик bStats и диагностики.
     * Только числа, без имён и персональных данных.
     */
    public record StatsSnapshot(int accounts, int registered, int activePass, int totpEnabled) {
    }

    /** Снимок счётчиков за один синхронизированный проход по аккаунтам. */
    public synchronized StatsSnapshot statsSnapshot(long nowMillis) {
        int registered = 0;
        int activePass = 0;
        int totpEnabled = 0;
        for (PlayerAccount account : data.accounts.values()) {
            if (account.isRegistered()) registered++;
            if (account.hasActivePass(nowMillis)) activePass++;
            if (account.isTotpEnabled()) totpEnabled++;
        }
        return new StatsSnapshot(data.accounts.size(), registered, activePass, totpEnabled);
    }

    /* ------------------------------------------------------------------ *
     *  Донатные ранги (1.4.167)
     * ------------------------------------------------------------------ */

    /** Ступень действующего ранга: 0 — нет, 1..5. Работает и для оффлайн-ников. */
    public synchronized int rankLevel(String playerName, long nowMillis) {
        if (playerName == null || playerName.isBlank()) {
            return 0;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account == null ? 0 : account.effectiveRank(nowMillis);
    }

    /** Момент окончания ранга; {@code 0} — ранга нет или он выдан навсегда. */
    public synchronized long rankUntil(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return 0L;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) {
            return 0L;
        }
        return Math.max(0L, account.passUntil);
    }

    /**
     * Выдаёт ранг до момента {@code untilMillis}.
     *
     * <p>Вызывающий сам считает срок: продление того же ранга складывает дни,
     * повышение — пересчитывает остаток по цене ({@link RankLadder#carryDays}).</p>
     */
    public synchronized PlayerAccount grantRankUntil(String playerName, long nowMillis, int level,
                                                     long untilMillis, String source) {
        PlayerAccount account = accountFor(playerName);
        int safeLevel = RankLadder.clampLevel(level);
        if (account.rankPermanent) {
            // Постоянный ранг не понижаем: подписка живёт поверх него отдельной ступенью.
            account.tempRankLevel = safeLevel;
        } else {
            account.rankLevel = safeLevel;
            account.tempRankLevel = 0;
        }
        account.passUntil = Math.max(nowMillis, untilMillis);
        account.rankGrantedAt = nowMillis;
        consumeTrial(account);
        account.lastGrantSource = (source == null || source.isBlank()) ? "rank" : source;
        account.lastGrantAt = nowMillis;
        account.lastGrantDays = (int) Math.max(0, (account.passUntil - nowMillis) / 86_400_000L);
        clearExpiryWarnings(account);
        markDirtyNow();
        return copy(account);
    }

    /** Выдаёт ранг навсегда (миграция, ручная выдача, акции). */
    public synchronized PlayerAccount grantRankPermanent(String playerName, long nowMillis, int level,
                                                         String source) {
        PlayerAccount account = accountFor(playerName);
        account.rankLevel = RankLadder.clampLevel(level);
        account.rankPermanent = true;
        account.tempRankLevel = 0;
        account.passUntil = 0L;
        account.rankGrantedAt = nowMillis;
        consumeTrial(account);
        account.lastGrantSource = (source == null || source.isBlank()) ? "rank-permanent" : source;
        account.lastGrantAt = nowMillis;
        account.lastGrantDays = 0;
        clearExpiryWarnings(account);
        markDirtyNow();
        return copy(account);
    }

    /**
     * Добавляет дни к действующему рангу — наградные дни квестов, батлпасса, коллекций.
     * Без ранга открывает первую ступень. Постоянный ранг продлевать не нужно.
     *
     * @return срок после начисления; {@code 0} — дни не начислены (ранг навсегда)
     */
    public synchronized long extendRankDays(String playerName, long nowMillis, int days, String source) {
        if (days <= 0 || playerName == null || playerName.isBlank()) {
            return 0L;
        }
        PlayerAccount account = accountFor(playerName);
        if (account.rankPermanent && account.tempRankLevel <= 0) {
            return 0L; // постоянный ранг без подписки продлевать нечем
        }
        if (account.rankLevel <= 0) {
            account.rankLevel = 1;
        }
        long base = Math.max(nowMillis, account.passUntil);
        account.passUntil = base + Math.max(1, days) * 86_400_000L;
        account.lastGrantSource = (source == null || source.isBlank()) ? "rank-days" : source;
        account.lastGrantAt = nowMillis;
        account.lastGrantDays = Math.max(1, days);
        clearExpiryWarnings(account);
        markDirtyNow();
        return account.passUntil;
    }

    /** Снимает ранг полностью (ручной отзыв, возврат). */
    public synchronized boolean revokeRank(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) {
            return false;
        }
        boolean had = account.rankLevel > 0 || account.rankPermanent || account.passUntil > 0;
        account.rankLevel = 0;
        account.rankPermanent = false;
        account.tempRankLevel = 0;
        account.passUntil = 0L;
        account.rankGrantedAt = 0L;
        clearExpiryWarnings(account);
        if (had) {
            markDirtyNow();
        }
        return had;
    }

    /**
     * Одноразовая миграция с проходки (1.4.167).
     *
     * <p>Кто платил — получает постоянный ранг по сумме платежей (I–III), кто играл
     * только на триале — первую ступень до конца оплаченного срока. Остальным ничего
     * не нужно: вход на сервер уже свободный.</p>
     *
     * @return сколько аккаунтов получило ранг
     */
    public synchronized int migrateRanks(long nowMillis) {
        // Сумма всех покупок не доказывает оплату конкретного ранга. Старые права не отзываем.
        if (data.rankSchemaVersion < 1) { data.rankSchemaVersion = 1; markDirty(); }
        return 0;
    }

    /** Общая подготовка аккаунта: канонический ключ и ник, если его ещё нет. */
    private PlayerAccount accountFor(String playerName) {
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = playerName;
        }
        return account;
    }

    /** Grants or extends a pass manually with the default source tag. */
    public synchronized PlayerAccount grantPassManual(String playerName, long nowMillis, long durationMillis) {
        return grantPassManual(playerName, nowMillis, durationMillis, "manual");
    }

    /**
     * Продлевает ранг на часы — путь наград аддонов (1.4.184).
     *
     * <p>Сутки как единица награды убраны: час эфира даёт час ранга, награда
     * батлпасса или достижения — тоже часы. Дни остались только у покупок,
     * ручной выдачи администратора и приветственного ранга.</p>
     *
     * @param hours длительность в часах; значения {@code <= 0} игнорируются
     */
    @Deprecated
    public synchronized PlayerAccount grantPassHours(String playerName, long nowMillis, int hours, String source) {
        grantRewardBoost(playerName, hours, 24);
        return getAccount(playerName).orElse(null);
    }

    /**
     * Grants or extends a pass manually, recording who/why it happened.
     *
     * @param source free-form tag shown in {@code /pass check} (manual, gift, admin:Nick, ...)
     */
    public synchronized PlayerAccount grantPassManual(
            String playerName,
            long nowMillis,
            long durationMillis,
            String source
    ) {
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = playerName;
        }
        if (account.rankPermanent) {
            return copy(account); // ранг навсегда продлевать не нужно
        }
        long baseTime = Math.max(nowMillis, account.passUntil);
        account.passUntil = baseTime + durationMillis;
        consumeTrial(account);
        account.lastGrantSource = (source == null || source.isBlank()) ? "manual" : source;
        account.lastGrantAt = nowMillis;
        account.lastGrantDays = (int) Math.max(0, durationMillis / 86_400_000L);
        // 1.4.184: дни и часы не смешиваются — иначе /pass check покажет старые часы.
        account.lastGrantHours = 0;
        clearExpiryWarnings(account);
        markDirtyNow();
        return copy(account);
    }

    /**
     * Доводит проходку до горизонта {@code untilMillis} БЕЗ сложения: если текущий
     * срок уже дальше — ничего не меняем (анти-компаунд для подписочных перепроверок
     * Boosty: каждый день «поднимаем горизонт» до now+days, а не плюсуем).
     */
    public synchronized PlayerAccount renewPassUntil(
            String playerName,
            long nowMillis,
            long untilMillis,
            String source
    ) {
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = playerName;
        }
        if (untilMillis <= account.passUntil) {
            return copy(account); // уже дальше — подписка просто подтверждена
        }
        account.passUntil = untilMillis;
        consumeTrial(account);
        account.lastGrantSource = (source == null || source.isBlank()) ? "subscription" : source;
        account.lastGrantAt = nowMillis;
        clearExpiryWarnings(account);
        markDirtyNow();
        return copy(account);
    }

    /**
     * Grants or extends a pass from a DonatePay transaction.
     * If {@code strictCaseMatch} is enabled and the player has already been seen on the server,
     * the donor name must match the player's exact nickname case.
     */
    public synchronized Optional<PlayerAccount> grantPassFromDonation(
            String donorName,
            long transactionCreatedAtMillis,
            long nowMillis,
            long durationMillis,
            boolean strictCaseMatch
    ) {
        return grantPassFromDonation(donorName, transactionCreatedAtMillis, nowMillis,
                durationMillis, strictCaseMatch, false);
    }

    /**
     * То же, но с пометкой тестовой оплаты ({@code /pass testpay}): проходка продлевается,
     * однако покупка не засчитывается — счётчик платежей и источник выдачи не меняются,
     * поэтому {@link PlayerAccount#isTrialOnly()} остаётся честным, а LuckPerms-группа
     * проходки не выдаётся.
     */
    public synchronized Optional<PlayerAccount> grantPassFromDonation(
            String donorName,
            long transactionCreatedAtMillis,
            long nowMillis,
            long durationMillis,
            boolean strictCaseMatch,
            boolean testPayment
    ) {
        if (testPayment) return Optional.empty();
        if (donorName == null || donorName.isBlank()) return Optional.empty();
        String key = canonicalName(donorName);
        PlayerAccount existing = data.accounts.get(key);
        if (strictCaseMatch && existing != null
                && existing.playerName != null && !existing.playerName.isBlank()
                && !existing.playerName.equals(donorName)) {
            return Optional.empty();
        }

        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = donorName;
        }
        if (account.rankPermanent) {
            return Optional.of(copy(account)); // ранг навсегда уже есть
        }
        long start = Math.max(Math.max(nowMillis, transactionCreatedAtMillis), account.passUntil);
        account.passUntil = start + durationMillis;
        consumeTrial(account);
        if (!testPayment) {
            account.lastGrantSource = "donatepay";
            account.lastGrantAt = nowMillis;
            account.lastGrantDays = (int) Math.max(0, durationMillis / 86_400_000L);
            account.paymentsCount++;
        }
        clearExpiryWarnings(account);
        markDirtyNow();
        return Optional.of(copy(account));
    }

    /** Records the amount paid by a player (kopecks) for {@code /pass info} and statistics. */
    public synchronized void addPayment(String playerName, long amountKopecks, long nowMillis) {
        if (playerName == null || playerName.isBlank()) return;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return;
        account.totalPaidKopecks += Math.max(0L, amountKopecks);
        account.lastPaymentAt = nowMillis;
        markDirty();
    }

    /* ------------------------------------------------------------------ *
     *  Каталог товаров (1.4.110)
     * ------------------------------------------------------------------ */

    /**
     * Выдаёт или продлевает товар каталога.
     *
     * <p>Срок складывается с текущим (повторная покупка не сгорает), но не выходит за
     * {@code now + maxTotalDays}. Возвращает момент окончания.</p>
     */
    public synchronized long grantEntitlement(
            String playerName,
            String productId,
            long nowMillis,
            int days,
            int maxTotalDays
    ) {
        if (playerName == null || playerName.isBlank() || productId == null || productId.isBlank()) {
            return 0L;
        }
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = playerName;
        }
        if (account.entitlements == null) {
            account.entitlements = new LinkedHashMap<>();
        }
        long current = account.entitlements.getOrDefault(productId, 0L);
        long until = ShopEntitlements.extend(nowMillis, current, days, maxTotalDays);
        account.entitlements.put(productId, until);
        markDirtyNow();
        return until;
    }

    /**
     * Отдельный оплаченный пакет с собственным сроком. Старое активное право
     * переносится ровно один раз целиком: историю отдельных покупок не выдумываем.
     * Сводный срок остаётся для витрины и LP, количество вычисляется по пакетам.
     */
    public synchronized long grantStackedEntitlement(String playerName, String productId,
                                                     long nowMillis, int days, int maxTotalDays) {
        if (playerName == null || playerName.isBlank() || productId == null
                || productId.isBlank() || days <= 0) return 0L;
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) account.playerName = playerName;
        if (account.entitlements == null) account.entitlements = new LinkedHashMap<>();
        if (account.entitlementPackages == null) account.entitlementPackages = new LinkedHashMap<>();
        boolean migrated = account.entitlementPackages.containsKey(productId);
        java.util.List<Long> packages = account.entitlementPackages.get(productId);
        if (packages == null) {
            packages = new ArrayList<>();
            Long legacy = migrated ? null : account.entitlements.get(productId);
            if (legacy != null && legacy > nowMillis) packages.add(legacy);
            account.entitlementPackages.put(productId, packages);
        }
        packages.removeIf(expiry -> expiry == null || expiry <= nowMillis);
        long until = ShopEntitlements.extend(nowMillis, 0, days, maxTotalDays);
        packages.add(until);
        long latest = packages.stream().mapToLong(Long::longValue).max().orElse(until);
        account.entitlements.put(productId, latest);
        markDirtyNow();
        return until; // срок именно новой покупки, не максимальный срок старого пакета
    }

    /** Количество активных пакетов; не LP-право и не число созданных точек дома. */
    public synchronized int entitlementCount(String playerName, String productId, long nowMillis) {
        if (playerName == null || playerName.isBlank() || productId == null || productId.isBlank()) return 0;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return 0;
        if (account.entitlementPackages != null && account.entitlementPackages.containsKey(productId)) {
            java.util.List<Long> packages = account.entitlementPackages.get(productId);
            return packages == null ? 0 : (int) packages.stream()
                    .filter(expiry -> expiry != null && expiry > nowMillis).count();
        }
        Long legacy = account.entitlements == null ? null : account.entitlements.get(productId);
        return legacy != null && legacy > nowMillis ? 1 : 0;
    }

    /** Момент окончания товара; {@code 0}, если товар никогда не покупался. */
    public synchronized long entitlementUntil(String playerName, String productId) {
        if (playerName == null || playerName.isBlank() || productId == null || productId.isBlank()) {
            return 0L;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || account.entitlements == null) {
            return 0L;
        }
        return account.entitlements.getOrDefault(productId, 0L);
    }

    /** Копия карты «товар → срок» — для витрины и тестов. */
    public synchronized Map<String, Long> entitlementsOf(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return Map.of();
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || account.entitlements == null) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : account.entitlements.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return Map.copyOf(result);
    }

    /** Снимает товар полностью (ручной отзыв, возврат). */
    public synchronized boolean revokeEntitlement(String playerName, String productId) {
        if (playerName == null || playerName.isBlank() || productId == null || productId.isBlank()) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return false;
        if (account.entitlements == null) account.entitlements = new LinkedHashMap<>();
        boolean removed = account.entitlements.remove(productId) != null;
        if (account.entitlementPackages != null) {
            removed |= account.entitlementPackages.remove(productId) != null;
        }
        if (removed) {
            markDirtyNow();
        }
        return removed;
    }

    /**
     * Убирает из аккаунтов истёкшие товары: файл не должен расти вечно.
     *
     * @return сколько записей удалено
     */
    public synchronized int cleanupEntitlements(long nowMillis) {
        int removed = 0;
        for (PlayerAccount account : data.accounts.values()) {
            if (account == null) continue;
            if (account.entitlements == null) account.entitlements = new LinkedHashMap<>();
            if (account.entitlementPackages != null) {
                for (var entry : account.entitlementPackages.entrySet()) {
                    var packages = entry.getValue();
                    if (packages == null) {
                        if (account.entitlements.remove(entry.getKey()) != null) removed++;
                        continue;
                    }
                    int count = packages.size();
                    packages.removeIf(expiry -> expiry == null || expiry <= nowMillis);
                    removed += count - packages.size();
                    if (packages.isEmpty()) account.entitlements.remove(entry.getKey());
                    else account.entitlements.put(entry.getKey(), packages.stream()
                            .mapToLong(Long::longValue).max().orElse(0));
                }
                account.entitlementPackages.entrySet().removeIf(entry -> entry.getValue() == null
                        || entry.getValue().isEmpty());
            }
            int before = account.entitlements.size();
            account.entitlements.entrySet().removeIf(entry -> entry.getValue() == null
                    || entry.getValue() <= nowMillis);
            removed += before - account.entitlements.size();
        }
        if (removed > 0) {
            markDirtyNow();
        }
        return removed;
    }

    /**
     * Пишет продажу каталога в общий журнал донатов.
     *
     * <p>Id отрицательный и берётся из отдельного счётчика: положительные id принадлежат
     * DonatePay/EasyDonate, и путать их нельзя. Срок в записи — {@code 0}: журнал донатов
     * считает дни проходки, а товар продлевает не проходку.</p>
     */
    public synchronized DonationRecord recordShopSale(
            String playerName,
            String productId,
            int priceRubles,
            long nowMillis
    ) {
        return recordShopSale(playerName, productId, priceRubles, nowMillis, "");
    }

    /**
     * Следующий отрицательный id продажи каталога (1.4.167).
     *
     * <p>Нужен, когда платёж нельзя провести обычной продажей: например, игрок
     * купил ступень ниже своей, и ранг не понижается. Запись всё равно должна
     * попасть в журнал, иначе деньги исчезнут без следа.</p>
     */
    public synchronized long nextShopSaleId() {
        long id = --data.shopSaleSequence;
        markDirtyNow();
        return id;
    }

    /**
     * Продажа каталога с пометкой источника.
     *
     * @param extra хвост примечания: {@code gift:Ник} для подарка, пусто — обычная покупка.
     *              Хвост попадает в {@code note} после товара и не мешает фильтрам журнала
     */
    public synchronized DonationRecord recordShopSale(
            String playerName,
            String productId,
            int priceRubles,
            long nowMillis,
            String extra
    ) {
        DonationRecord record = new DonationRecord();
        record.id = --data.shopSaleSequence;
        record.source = DONATION_SOURCE_TRADEMC;
        record.donorName = playerName == null ? "" : playerName;
        record.amountKopecks = Math.max(0, priceRubles) * 100L;
        record.amountRaw = Integer.toString(Math.max(0, priceRubles));
        record.createdAt = nowMillis;
        record.detectedAt = nowMillis;
        record.status = DonationStatus.GRANTED.name();
        record.note = "shop:" + (productId == null ? "" : productId)
                + (extra == null || extra.isBlank() ? "" : ":" + extra.trim());
        record.grantedTo = record.donorName;
        record.decidedBy = "shop";
        record.decidedAt = nowMillis;
        record.days = 0;
        return recordDonation(record);
    }

    /** Revokes a player's active pass while keeping their registered password intact. */
    public synchronized boolean revokePass(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || (account.passUntil <= 0 && account.rankLevel <= 0 && !account.rankPermanent)) {
            return false;
        }
        boolean hadRank = account.rankLevel > 0 || account.rankPermanent;
        account.passUntil = 0;
        if (hadRank) {
            account.rankLevel = 0;
            account.rankPermanent = false;
            account.rankGrantedAt = 0;
        }
        account.lastAuthIp = "";
        account.lastAuthAt = 0;
        if (account.sessions != null) account.sessions.clear();
        clearExpiryWarnings(account);
        markDirtyNow();
        return true;
    }

    /**
     * Registers a new password for a player and starts an authenticated IP session.
     */
    public synchronized boolean registerPassword(
            String playerName,
            UUID uuid,
            String rawPassword,
            String ipAddress,
            long nowMillis
    ) {
        return registerPassword(playerName, uuid, rawPassword, ipAddress, nowMillis, 0);
    }

    /** Register and consume eligibility atomically. Trial pass is created only for a fresh eligible account. */
    public synchronized boolean registerPassword(String playerName, UUID uuid, String rawPassword,
            String ipAddress, long nowMillis, int trialDays) {
        if (playerName == null || playerName.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            return false;
        }
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        if (account.isRegistered()) {
            return false;
        }
        String newHash=PasswordHasher.hash(rawPassword);
        String newWebId=UUID.randomUUID().toString();
        if (!writeWebSecurityState(playerName,newWebId,newHash,account.totpSecret,account.loginFrozen)) return false;
        account.canonicalName = key;
        account.playerName = playerName;
        if (uuid != null) {
            if (!uuid.toString().equals(account.uuid)) bumpWebRevision(account);
            account.uuid = uuid.toString();
        }
        invalidateExperimentalAppealAccount(playerName);
        account.passwordHash = newHash;
        // A fresh registration never inherits the private web identity of a reset account.
        account.webAccountId = newWebId;
        bumpWebRevision(account);
        bumpExperimentalUuidGeneration(account.uuid);
        account.registeredAt = nowMillis;
        account.trialConsumed = true;
        if (uuid != null) data.trialUsedUuids.add(uuid.toString());
        // Прежний параметр trialDays сохранён для бинарной совместимости; платных прав не выдаёт.
        addSessionEntry(account, uuid, ipAddress, nowMillis, "register");
        markDirtyNow();
        return true;
    }

    /** Admission to registration, NOT admission to gameplay. Case-insensitive account plus UUID history. */
    public synchronized boolean isTrialEligible(String playerName, UUID uuid) {
        if (playerName == null || playerName.isBlank() || uuid == null || data.trialUsedUuids.contains(uuid.toString())) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account == null || (!account.trialConsumed && !account.isRegistered() && account.registeredAt == 0
                && account.passUntil == 0 && account.lastGrantAt == 0 && account.paymentsCount == 0);
    }

    public synchronized boolean verifyPassword(String playerName, String rawPassword) {
        if (playerName == null || playerName.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isRegistered()) {
            return false;
        }
        return PasswordHasher.verify(rawPassword, account.passwordHash);
    }

    /**
     * Experimental password stage, package-private and not an addon API or a login.
     * A true result is NOT authorization: Core throttle/CAPTCHA, TOTP, bans,
     * HTTPS and an atomic final account recheck are not implemented here. Never expose
     * this method to HTTP on its own. Password hashing runs outside this monitor.
     */
    boolean checkWebPasswordStage(String playerName, String rawPassword) {
        return checkWebPasswordStage(playerName, rawPassword, PasswordHasher::verify);
    }

    // Injected verifier is package-private solely for deterministic concurrency tests.
    boolean checkWebPasswordStage(String playerName, String rawPassword,
                                  java.util.function.BiPredicate<String, String> verify) {
        return checkWebFactors(playerName, rawPassword, null, 0, 0, false, false, verify) != null;
    }

    /**
     * Experimental password+TOTP stage, NOT a completed login or an addon API.
     * The time and window must come from the server, never from an HTTP client.
     * Consumes the shared Core TOTP step; Core's current asynchronous persistence
     * means replay protection after a crash is not yet guaranteed without the guard.
     */
    boolean checkWebPasswordAndTotp(String playerName, String rawPassword, String code, long nowMillis, int windowSteps) {
        return checkWebPasswordAndTotp(playerName, rawPassword, code, nowMillis, windowSteps, PasswordHasher::verify);
    }
    // Test-only injectable verifier; production callers use the overload above.
    boolean checkWebPasswordAndTotp(String playerName, String rawPassword, String code, long nowMillis, int windowSteps,
                                    java.util.function.BiPredicate<String, String> verify) {
        return checkWebFactors(playerName, rawPassword, code, nowMillis, windowSteps, true, false, verify) != null;
    }

    /** Provision only after a verified, stopped-server migration; never silently recreate missing data. */
    synchronized WebSecurityStateJournal provisionWebSecurityState(Path directory) throws java.io.IOException {
        if (webSecurityStateRequired) throw new java.io.IOException("Security checkpoint already required");
        webSecurityStateRequired=true; webSecurityStateAttaching=true;
        try {
            enableExperimentalAppealIds(); // Requires a matching Core snapshot and checksum.
            var journal=WebSecurityStateJournal.provision(directory,webSecurityStates());
            webSecurityStateJournal=journal; return journal;
        } catch (java.io.IOException | RuntimeException e) {
            experimentalAppealIdsReady=false; throw e;
        } finally { webSecurityStateAttaching=false; }
    }
    synchronized WebSecurityStateJournal openWebSecurityState(Path directory) throws java.io.IOException {
        if (webSecurityStateRequired) throw new java.io.IOException("Security checkpoint already required");
        webSecurityStateRequired=true; webSecurityStateAttaching=true;
        WebSecurityStateJournal journal=null;
        try {
            enableExperimentalAppealIds();
            journal=WebSecurityStateJournal.openRequired(directory);
            if (!journal.matches(webSecurityStates())) throw new java.io.IOException("Core security state differs from durable checkpoint");
            webSecurityStateJournal=journal; return journal;
        } catch (java.io.IOException | RuntimeException e) {
            if (journal!=null) try { journal.close(); } catch (java.io.IOException suppressed) { e.addSuppressed(suppressed); }
            experimentalAppealIdsReady=false; throw e;
        } finally { webSecurityStateAttaching=false; }
    }
    private Map<String,String> webSecurityStates() throws java.io.IOException {
        var states=new LinkedHashMap<String,String>();
        try {
            for (var entry:data.accounts.entrySet()) {
                var account=entry.getValue();
                if (account==null) throw new IllegalArgumentException("Missing account");
                if (!account.isRegistered()) continue;
                String key=WebSecurityStateJournal.accountKey(entry.getKey());
                String fingerprint=WebSecurityStateJournal.fingerprint(account.webAccountId,account.passwordHash,
                        account.totpSecret==null ? "" : account.totpSecret,account.loginFrozen);
                if (states.put(key,fingerprint)!=null) throw new IllegalArgumentException("Duplicate account");
            }
            return Map.copyOf(states);
        } catch (RuntimeException invalid) { throw new java.io.IOException("Invalid account security state",invalid); }
    }
    // Called before changing any durable account credential/security flag. On failure,
    // deny the change: an uncertain checkpoint is never treated as an ACK.
    private boolean writeWebSecurityState(String playerName,String id,String password,String totp,boolean frozen) {
        if (webSecurityStateJournal==null) return !webSecurityStateRequired;
        try {
            String key=WebSecurityStateJournal.accountKey(canonicalName(playerName));
            String fingerprint=password==null || password.isBlank() ? null : WebSecurityStateJournal.fingerprint(id,password,totp==null ? "" : totp,frozen);
            webSecurityStateJournal.record(key,fingerprint);
            return true;
        } catch (java.io.IOException | RuntimeException unavailable) {
            webSecurityStateJournal.poison(); experimentalAppealIdsReady=false;
            logger.severe("Web security checkpoint unavailable; account security change refused.");
            return false;
        }
    }
    private boolean webSecurityStateCurrent(String key,PlayerAccount account) {
        if (webSecurityStateJournal==null) return !webSecurityStateRequired;
        try {
            return webSecurityStateJournal.matchesAccount(WebSecurityStateJournal.accountKey(key),
                    WebSecurityStateJournal.fingerprint(account.webAccountId,account.passwordHash,
                            account.totpSecret==null ? "" : account.totpSecret,account.loginFrozen));
        } catch (java.io.IOException | RuntimeException unavailable) {
            webSecurityStateJournal.poison(); experimentalAppealIdsReady=false; return false;
        }
    }

    /**
     * Explicit test-only activation of account-scoped appeal IDs. It reads the
     * already persisted Core snapshot and its required checksum; it never invents
     * identities for legacy accounts. Invoke off the game thread. NOT a production
     * bootstrap: rollback, loss and transactional recovery need separate handling.
     */
    synchronized void enableExperimentalAppealIds() throws java.io.IOException {
        experimentalAppealIdsReady=false; experimentalAppealIds=Map.of(); experimentalAppealEpoch=null;
        if (webSecurityStateRequired && webSecurityStateJournal==null && !webSecurityStateAttaching)
            throw new java.io.IOException("Required security checkpoint unavailable");
        if (experimentalAppealRecoveryObserved) throw new java.io.IOException("Recovered Core snapshot requires operator review");
        Path sidecar=file.resolveSibling(file.getFileName()+".sha256");
        if (!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(sidecar,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.size(file)>64L*1024*1024 || Files.size(sidecar)>128)
            throw new java.io.IOException("Account snapshot unavailable");
        String raw=Files.readString(file,StandardCharsets.UTF_8);
        String declared=Files.readString(sidecar,StandardCharsets.US_ASCII).trim();
        try {
            String actual=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
            if (!declared.matches("[0-9a-f]{64}") || !MessageDigest.isEqual(
                    declared.getBytes(StandardCharsets.US_ASCII),actual.getBytes(StandardCharsets.US_ASCII)))
                throw new java.io.IOException("Account checksum unavailable");
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new java.io.IOException("Account checksum unavailable",unavailable);
        }
        StoreData persisted;
        try { persisted=GSON.fromJson(raw,StoreData.class); }
        catch (RuntimeException invalid) { throw new java.io.IOException("Invalid account snapshot",invalid); }
        if (persisted==null || persisted.accounts==null || persisted.accounts.size()!=data.accounts.size())
            throw new java.io.IOException("Account snapshot differs from memory");
        Map<String,UUID> ids=new LinkedHashMap<>(); Set<UUID> unique=new java.util.HashSet<>();
        for (var item:data.accounts.entrySet()) {
            PlayerAccount current=item.getValue(), saved=persisted.accounts.get(item.getKey());
            if (current==null || saved==null || current.isRegistered()!=saved.isRegistered()) throw new java.io.IOException("Account snapshot differs from memory");
            if (!current.isRegistered()) continue;
            if (item.getKey()==null || !item.getKey().matches("[a-z0-9_]{1,16}")
                    || current.playerName==null || !current.playerName.matches("[A-Za-z0-9_]{1,16}")
                    || !item.getKey().equals(canonicalName(current.playerName))
                    || !validWebUuid(current.webAccountId) || UUID.fromString(current.webAccountId).version()!=4
                    || !java.util.Objects.equals(current.webAccountId,saved.webAccountId)
                    || !java.util.Objects.equals(current.playerName,saved.playerName)
                    || !java.util.Objects.equals(current.uuid,saved.uuid)
                    || !java.util.Objects.equals(current.passwordHash,saved.passwordHash)
                    || !java.util.Objects.equals(current.totpSecret,saved.totpSecret)
                    || current.lastTotpStep!=saved.lastTotpStep || current.loginFrozen!=saved.loginFrozen
                    || current.registeredAt!=saved.registeredAt)
                throw new java.io.IOException("Account identity migration or checkpoint required");
            UUID id=UUID.fromString(current.webAccountId);
            if (!unique.add(id)) throw new java.io.IOException("Duplicate account identity");
            ids.put(item.getKey(),id);
        }
        if (webSecurityStateJournal!=null && !webSecurityStateJournal.matches(webSecurityStates()))
            throw new java.io.IOException("Core security state differs from durable checkpoint");
        experimentalAppealIds=Map.copyOf(ids);
        experimentalAppealEpoch=UUID.randomUUID();
        experimentalAppealIdsReady=true;
    }
    synchronized boolean experimentalAppealRefreshNeeded(String name) {
        if (!experimentalAppealIdsReady || name==null || !name.matches("[A-Za-z0-9_]{1,16}")) return false;
        String key=canonicalName(name); var account=data.accounts.get(key);
        return account!=null && account.isRegistered() && !experimentalAppealIds.containsKey(key);
    }
    private void invalidateExperimentalAppealAccount(String name) {
        if (!experimentalAppealIdsReady) return;
        var remaining=new LinkedHashMap<>(experimentalAppealIds);
        remaining.remove(canonicalName(name));
        experimentalAppealIds=Map.copyOf(remaining);
    }
    /** Independent from an observed game UUID; grants no public posting or moderator rights. */
    static final class ExperimentalAppealProof {
        private final RegistrationStore owner;
        private final String key, name;
        private final UUID id, epoch;
        private final long revision, created;
        private boolean consumed;
        private ExperimentalAppealProof(RegistrationStore owner,String key,String name,UUID id,UUID epoch,long revision) {
            this.owner=owner; this.key=key; this.name=name; this.id=id; this.epoch=epoch;
            this.revision=revision; this.created=System.nanoTime();
        }
        @Override public String toString() { return "ExperimentalAppealProof[redacted]"; }
    }
    record ExperimentalAppealIdentity(UUID accountId,String playerName,long securityRevision,UUID epoch) {
        @Override public String toString() { return "ExperimentalAppealIdentity[redacted]"; }
    }
    ExperimentalAppealProof createExperimentalAppealProof(String name,String password,String totp,long now,int window) {
        return createExperimentalAppealProofInternal(name,password,totp,now,window,true);
    }
    /**
     * Different type from the existing password+game-factor proof. This is an
     * isolated password-stage experiment only, not a login or an addon API.
     * It must never be substituted into the existing game-factor path. There is
     * no public HTTP route or website factor implementation for this type.
     */
    static final class ExperimentalWebsitePasswordProof {
        private final ExperimentalAppealProof delegate;
        private ExperimentalWebsitePasswordProof(ExperimentalAppealProof delegate) { this.delegate=delegate; }
        @Override public String toString() { return "ExperimentalWebsitePasswordProof[redacted]"; }
    }
    ExperimentalWebsitePasswordProof createExperimentalWebsitePasswordProof(String name,String password) {
        var proof=createExperimentalAppealProofInternal(name,password,null,0,0,false);
        return proof==null ? null : new ExperimentalWebsitePasswordProof(proof);
    }
    private ExperimentalAppealProof createExperimentalAppealProofInternal(String name,String password,String totp,long now,int window,
                                                                              boolean requireGameTotp) {
        if (name==null || !name.matches("[A-Za-z0-9_]{1,16}") || password==null || password.isEmpty() || password.length()>1024
                || now<0 || window<0 || window>10 || (totp!=null && totp.length()>32)) return null;
        if (!webPasswordSlots.tryAcquire()) return null;
        try {
            PlayerAccount candidate; String hash, key=canonicalName(name); long revision; UUID id,epoch;
            synchronized (this) {
                candidate=data.accounts.get(key);
                id=experimentalAppealIdsReady ? experimentalAppealIds.get(key) : null;
                epoch=experimentalAppealEpoch;
                if (candidate==null || !candidate.isRegistered() || candidate.loginFrozen || id==null
                        || !id.toString().equals(candidate.webAccountId) || candidate.webSecurityRevision==Long.MAX_VALUE) {
                    candidate=null; hash=WEB_DUMMY_HASH; revision=-1;
                } else { hash=candidate.passwordHash; revision=candidate.webSecurityRevision; }
            }
            boolean correct;
            try { correct=PasswordHasher.verify(password,hash); } catch (RuntimeException unavailable) { return null; }
            synchronized (this) {
                var current=data.accounts.get(key);
                if (!correct || candidate==null || current!=candidate || !appealAccountValid(key,current,id,revision,epoch)
                        || !healthyReplayGuard(id)) return null;
                if (requireGameTotp && current.isTotpEnabled() && !verifyTotp(name,totp,now,window)) return null;
                if (requireGameTotp && !current.isTotpEnabled() && totp!=null && !totp.isBlank()) return null;
                return new ExperimentalAppealProof(this,key,current.playerName,id,epoch,revision);
            }
        } finally { webPasswordSlots.release(); }
    }
    // Isolated tests only; a password-only proof does not itself authorize a
    // website session, forum write, account recovery or in-game access.
    synchronized ExperimentalAppealIdentity consumeExperimentalWebsitePasswordProof(ExperimentalWebsitePasswordProof proof) {
        return proof==null ? null : consumeExperimentalAppealProof(proof.delegate);
    }
    synchronized ExperimentalAppealIdentity consumeExperimentalAppealProof(ExperimentalAppealProof proof) {
        if (proof==null || proof.owner!=this || proof.consumed) return null;
        long elapsed=System.nanoTime()-proof.created;
        if (elapsed<0 || elapsed>=java.util.concurrent.TimeUnit.MINUTES.toNanos(1)) return null;
        var account=data.accounts.get(proof.key);
        if (!appealAccountValid(proof.key,account,proof.id,proof.revision,proof.epoch)
                || !proof.name.equals(account.playerName) || !healthyReplayGuard(proof.id)) return null;
        proof.consumed=true;
        return new ExperimentalAppealIdentity(proof.id,proof.name,proof.revision,proof.epoch);
    }
    /**
     * Test-only bridge from freshly completed game evidence to the stable website ID.
     * This does not establish a player connection, perform game authentication, or
     * issue a code/session. Caller must also verify the exact live Player connection.
     */
    synchronized ExperimentalAppealIdentity experimentalAppealIdentityFromGame(ExperimentalProfileBindings.Identity game) {
        if (game==null || game.name()==null || game.id()==null
                || !experimentalGameCredentialValid(game.credential(),game.name(),game.id())) return null;
        String key=canonicalName(game.name()); var account=data.accounts.get(key);
        UUID id=experimentalAppealIdsReady ? experimentalAppealIds.get(key) : null;
        UUID epoch=experimentalAppealEpoch;
        if (account==null || !game.name().equals(account.playerName)
                || !appealAccountValid(key,account,id,account.webSecurityRevision,epoch)
                || !healthyReplayGuard(id)) return null;
        return new ExperimentalAppealIdentity(id,account.playerName,account.webSecurityRevision,epoch);
    }
    /**
     * Test-only lookup for an already-bound stable account ID after a Core restart.
     * Knowledge of an ID is NOT authentication and never issues a session.
     */
    synchronized ExperimentalAppealIdentity experimentalAppealIdentityForBoundId(UUID id) {
        if (!experimentalAppealIdsReady || id==null) return null;
        String key=null;
        for (var item:experimentalAppealIds.entrySet()) {
            if (id.equals(item.getValue())) {
                if (key!=null) return null;
                key=item.getKey();
            }
        }
        if (key==null) return null;
        var account=data.accounts.get(key); UUID epoch=experimentalAppealEpoch;
        if (account==null || !appealAccountValid(key,account,id,account.webSecurityRevision,epoch)
                || !healthyReplayGuard(id)) return null;
        return new ExperimentalAppealIdentity(id,account.playerName,account.webSecurityRevision,epoch);
    }
    synchronized boolean experimentalAppealIdentityValid(ExperimentalAppealIdentity identity) {
        if (identity==null || identity.playerName()==null) return false;
        String key=canonicalName(identity.playerName()); var account=data.accounts.get(key);
        return appealAccountValid(key,account,identity.accountId(),identity.securityRevision(),identity.epoch())
                && identity.playerName().equals(account.playerName) && healthyReplayGuard(identity.accountId());
    }
    /**
     * Disposable split-check experiment only: NOT an authentication proof or
     * production authorization fence. In particular, external file deletion or
     * concurrent journal close after the disk check is not detected atomically.
     * Never issue a session, publish, or commit real credentials with this object.
     */
    static final class ExperimentalFastIdentityCheck {
        private final RegistrationStore owner;
        private final ExperimentalAppealIdentity identity;
        private final PlayerAccount account;
        private final WebSecurityStateJournal checkpoint;
        private final TotpReplayJournal replay;
        private final long created=System.nanoTime();
        private boolean consumed;
        private ExperimentalFastIdentityCheck(RegistrationStore owner,ExperimentalAppealIdentity identity,PlayerAccount account,
                                              WebSecurityStateJournal checkpoint,TotpReplayJournal replay) {
            this.owner=owner; this.identity=identity; this.account=account; this.checkpoint=checkpoint; this.replay=replay;
        }
        @Override public String toString() { return "ExperimentalFastIdentityCheck[redacted]"; }
    }
    /**
     * Snapshot under Core lock, perform file/journal checks WITHOUT it, then
     * recheck state. The hook is solely for deterministic isolated tests and must
     * run off the game thread. No caller may hold the Core monitor on entry.
     */
    ExperimentalFastIdentityCheck prepareExperimentalFastIdentity(ExperimentalAppealIdentity identity,Runnable beforeDisk) {
        java.util.Objects.requireNonNull(beforeDisk);
        if (Thread.holdsLock(this)) throw new IllegalStateException("Core monitor must not be held");
        ExperimentalFastIdentityCheck proof; String password,totp,id;
        synchronized (this) {
            if (identity==null || identity.playerName()==null) return null;
            var account=data.accounts.get(canonicalName(identity.playerName()));
            if (account==null || webSecurityStateJournal==null || experimentalReplayJournal==null) return null;
            proof=new ExperimentalFastIdentityCheck(this,identity,account,webSecurityStateJournal,experimentalReplayJournal);
            if (!experimentalFastIdentityMemoryValid(proof)) return null;
            password=account.passwordHash; totp=account.totpSecret==null ? "" : account.totpSecret; id=account.webAccountId;
        }
        beforeDisk.run();
        try {
            if (!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(file.resolveSibling(file.getFileName()+".sha256"),java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || !proof.checkpoint.matchesAccount(WebSecurityStateJournal.accountKey(canonicalName(identity.playerName())),
                            WebSecurityStateJournal.fingerprint(id,password,totp,false))) return null;
            proof.replay.lastUsed(identity.accountId());
        } catch (java.io.IOException | RuntimeException unavailable) { return null; }
        synchronized (this) { return experimentalFastIdentityMemoryValid(proof) ? proof : null; }
    }
    /** Caller must hold Core monitor; consumes even a stale proof. Never performs disk I/O. */
    boolean consumeExperimentalFastIdentity(ExperimentalFastIdentityCheck proof) {
        if (!Thread.holdsLock(this)) throw new IllegalStateException("Core monitor required");
        if (proof==null || proof.owner!=this || proof.consumed) return false;
        proof.consumed=true;
        long elapsed=System.nanoTime()-proof.created;
        return elapsed>=0 && elapsed<java.util.concurrent.TimeUnit.MINUTES.toNanos(1)
                && experimentalFastIdentityMemoryValid(proof);
    }
    private boolean experimentalFastIdentityMemoryValid(ExperimentalFastIdentityCheck proof) {
        if (!Thread.holdsLock(this) || proof==null || proof.owner!=this || !webSecurityStateRequired
                || webSecurityStateJournal!=proof.checkpoint || experimentalReplayJournal!=proof.replay
                || !proof.checkpoint.experimentalLocallyOpen() || !proof.replay.experimentalLocallyOpen()
                || experimentalReplayFaulted || !experimentalAppealIdsReady) return false;
        var identity=proof.identity; String key=canonicalName(identity.playerName());
        var account=data.accounts.get(key); UUID id=identity.accountId(); UUID epoch=identity.epoch();
        if (account!=proof.account || account==null || !account.isRegistered() || account.loginFrozen
                || id==null || epoch==null || !epoch.equals(experimentalAppealEpoch)
                || identity.securityRevision()<0 || identity.securityRevision()==Long.MAX_VALUE
                || account.webSecurityRevision!=identity.securityRevision() || !id.equals(experimentalAppealIds.get(key))
                || !id.toString().equals(account.webAccountId) || !identity.playerName().equals(account.playerName)) return false;
        int matches=0;
        for (var item:data.accounts.values())
            if (item!=null && item.isRegistered() && id.toString().equals(item.webAccountId) && ++matches>1) return false;
        return matches==1;
    }

    private boolean appealAccountValid(String key,PlayerAccount account,UUID id,long revision,UUID epoch) {
        if (!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file.resolveSibling(file.getFileName()+".sha256"),java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            experimentalAppealIdsReady=false;
        }
        if (!experimentalAppealIdsReady || epoch==null || !epoch.equals(experimentalAppealEpoch) || id==null
                || account==null || !account.isRegistered() || account.loginFrozen || revision<0 || revision==Long.MAX_VALUE
                || account.webSecurityRevision!=revision || !id.equals(experimentalAppealIds.get(key))
                || !id.toString().equals(account.webAccountId) || account.playerName==null
                || !account.playerName.matches("[A-Za-z0-9_]{1,16}")) return false;
        int matches=0;
        for (PlayerAccount item:data.accounts.values())
            if (item!=null && item.isRegistered() && id.toString().equals(item.webAccountId) && ++matches>1) return false;
        return matches==1 && webSecurityStateCurrent(key,account);
    }

    /**
     * One-time, short-lived in-process proof of password and applicable TOTP only.
     * This is NOT a web session, complete login, addon API or permission grant.
     * Do not transmit, serialize or log it. CAPTCHA, throttle and bans still
     * need checks before a session may ever be issued.
     */
    static final class WebCredentialProof {
        private final RegistrationStore owner;
        private final String accountKey, playerName;
        private final UUID accountId, bindingEpoch;
        private final long revision, issuedNanos;
        private boolean consumed;
        private WebCredentialProof(RegistrationStore owner, String key, String name, UUID id, long revision, UUID bindingEpoch, long now) {
            this.owner=owner; this.accountKey=key; this.playerName=name; this.accountId=id; this.revision=revision; this.bindingEpoch=bindingEpoch; this.issuedNanos=now;
        }
        @Override public String toString() { return "WebCredentialProof[redacted]"; }
    }
    record WebVerifiedIdentity(UUID accountId, String playerName, long securityRevision, UUID coreEpoch) { }

    // Only an isolated internal bridge may call this; it is not wired to HTTP.
    WebCredentialProof createExperimentalWebProof(String playerName, String password, String code, long nowMillis, int windowSteps) {
        return checkWebFactors(playerName, password, code, nowMillis, windowSteps, true, true, PasswordHasher::verify);
    }
    private WebCredentialProof checkWebFactors(String playerName, String rawPassword, String code, long nowMillis, int windowSteps,
                                    boolean checkTotp, boolean requireGuard, java.util.function.BiPredicate<String, String> verify) {
        if (playerName == null || !playerName.matches("[A-Za-z0-9_]{1,16}") || rawPassword == null
                || rawPassword.isEmpty() || rawPassword.length() > 1024 || verify == null
                || (checkTotp && (nowMillis < 0 || windowSteps < 0 || windowSteps > 10 || (code != null && code.length() > 32)))) return null;
        if (!webPasswordSlots.tryAcquire()) return null;
        try {
            PlayerAccount candidate;
            String hash;
            long revision;
            synchronized (this) {
                candidate = data.accounts.get(canonicalName(playerName));
                if (candidate == null || !candidate.isRegistered() || candidate.loginFrozen
                        || candidate.webSecurityRevision == Long.MAX_VALUE || !validWebUuid(candidate.uuid)) {
                    candidate = null;
                    hash = WEB_DUMMY_HASH;
                    revision = -1;
                } else {
                    hash = candidate.passwordHash;
                    revision = candidate.webSecurityRevision;
                }
            }
            boolean correct;
            try { correct = verify.test(rawPassword, hash); }
            catch (RuntimeException error) { return null; }
            synchronized (this) {
                String key=canonicalName(playerName);
                PlayerAccount current = data.accounts.get(key);
                if (!correct || candidate == null || current != candidate || !current.isRegistered()
                        || current.loginFrozen || current.webSecurityRevision != revision
                        || current.webSecurityRevision == Long.MAX_VALUE || !validWebUuid(current.uuid)) return null;
                UUID accountId=UUID.fromString(current.uuid);
                if (current.webSecurityRevision == Long.MAX_VALUE || current.playerName == null || !current.playerName.matches("[A-Za-z0-9_]{1,16}")) return null;
                UUID bindingEpoch = requireGuard ? experimentalBindingEpoch(current.playerName, accountId) : null;
                if (requireGuard && (bindingEpoch == null || !uniqueRegisteredUuid(accountId) || !healthyReplayGuard(accountId))) return null;
                if (checkTotp && current.isTotpEnabled() && !verifyTotp(playerName, code, nowMillis, windowSteps)) return null;
                if (checkTotp && !current.isTotpEnabled() && code != null && !code.isBlank()) return null;
                return new WebCredentialProof(this, key, current.playerName, accountId, current.webSecurityRevision, bindingEpoch, System.nanoTime());
            }
        } finally { webPasswordSlots.release(); }
    }
    synchronized WebVerifiedIdentity consumeExperimentalWebProof(WebCredentialProof proof) {
        return consumeExperimentalWebProof(proof, System.nanoTime());
    }
    // Explicit time overload is for deterministic expiry tests only.
    synchronized WebVerifiedIdentity consumeExperimentalWebProof(WebCredentialProof proof, long nowNanos) {
        if (proof == null || proof.owner != this || proof.consumed) return null;
        long elapsed=nowNanos-proof.issuedNanos;
        if (elapsed < 0 || elapsed >= java.util.concurrent.TimeUnit.MINUTES.toNanos(1)) return null;
        PlayerAccount account=data.accounts.get(proof.accountKey);
        if (account == null || !account.isRegistered() || account.loginFrozen || account.webSecurityRevision != proof.revision
                || account.webSecurityRevision == Long.MAX_VALUE || !proof.accountId.toString().equals(account.uuid)
                || !proof.playerName.equals(account.playerName) || !uniqueRegisteredUuid(proof.accountId)
                || proof.bindingEpoch == null || !proof.bindingEpoch.equals(experimentalBindingEpoch(proof.playerName, proof.accountId))
                || !healthyReplayGuard(proof.accountId)) return null;
        proof.consumed=true;
        return new WebVerifiedIdentity(proof.accountId,proof.playerName,proof.revision,proof.bindingEpoch);
    }
    /**
     * Checks only Core identity revision, not CAPTCHA/bans or web permissions.
     * Inputs must come from the server-side session, never from a browser.
     */
    synchronized boolean experimentalWebIdentityValid(UUID id, String name, long revision, UUID epoch) {
        if (id == null || name == null || !name.matches("[A-Za-z0-9_]{1,16}") || revision < 0
                || epoch == null || !epoch.equals(experimentalBindingEpoch(name, id))) return false;
        PlayerAccount account=data.accounts.get(canonicalName(name));
        return account != null && account.isRegistered() && !account.loginFrozen && account.webSecurityRevision == revision
                && revision != Long.MAX_VALUE && id.toString().equals(account.uuid) && name.equals(account.playerName)
                && uniqueRegisteredUuid(id) && healthyReplayGuard(id);
    }
    /** Internal, in-memory evidence of the exact account state at a freshly verified game password. */
    static final class ExperimentalGameCredential {
        private final RegistrationStore owner;
        private final PlayerAccount account;
        private final String name;
        private final UUID id;
        private final long revision, uuidGeneration;
        private ExperimentalGameCredential(RegistrationStore owner, PlayerAccount account, String name, UUID id, long revision, long uuidGeneration) {
            this.owner=owner; this.account=account; this.name=name; this.id=id; this.revision=revision; this.uuidGeneration=uuidGeneration;
        }
        @Override public String toString() { return "ExperimentalGameCredential[redacted]"; }
    }
    // The caller must hold this store monitor across the ACTUAL password verification/registration
    // and this call. This method by itself does not prove a password was verified.
    synchronized ExperimentalGameCredential experimentalGameCredential(String name, UUID id) {
        if (id == null || name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return null;
        PlayerAccount account=data.accounts.get(canonicalName(name));
        if (account == null || !account.isRegistered() || account.loginFrozen || account.webSecurityRevision == Long.MAX_VALUE
                || !id.toString().equals(account.uuid) || !name.equals(account.playerName) || !uniqueRegisteredUuid(id)) return null;
        Long generation=experimentalUuidGenerations.get(id);
        if (generation == null) {
            if (experimentalUuidGenerations.size() >= MAX_EXPERIMENTAL_UUID_GENERATIONS) return null;
            generation=0L;
            experimentalUuidGenerations.put(id,generation);
        }
        if (generation == Long.MAX_VALUE) return null;
        return new ExperimentalGameCredential(this, account, name, id, account.webSecurityRevision, generation);
    }
    synchronized boolean experimentalGameCredentialValid(ExperimentalGameCredential evidence, String name, UUID id) {
        if (evidence == null || evidence.owner != this || name == null || id == null
                || !name.equals(evidence.name) || !id.equals(evidence.id)) return false;
        PlayerAccount current=data.accounts.get(canonicalName(name));
        Long generation=experimentalUuidGenerations.get(id);
        return current == evidence.account && current.isRegistered() && !current.loginFrozen
                && current.webSecurityRevision != Long.MAX_VALUE && current.webSecurityRevision == evidence.revision
                && generation != null && generation != Long.MAX_VALUE && generation == evidence.uuidGeneration
                && name.equals(current.playerName) && id.toString().equals(current.uuid) && uniqueRegisteredUuid(id);
    }

    // Must be called under the store monitor when a registered account joins or leaves a UUID.
    private void bumpExperimentalUuidGeneration(String rawUuid) {
        if (!validWebUuid(rawUuid)) return;
        UUID id=UUID.fromString(rawUuid);
        experimentalUuidGenerations.computeIfPresent(id, (key, value) -> value == Long.MAX_VALUE ? value : value + 1);
    }

    /** Test-only injection; no live login handler or addon can install a binding source. */
    synchronized void installExperimentalProfileBindings(ExperimentalProfileBindings bindings) {
        if (bindings == null || experimentalProfileBindings != null) throw new IllegalStateException("Invalid binding source");
        experimentalProfileBindings = bindings;
    }
    // Caller holds the Core monitor; the model is in-memory only and takes no disk/network locks.
    private UUID experimentalBindingEpoch(String name, UUID id) {
        if (experimentalProfileBindings == null) return null;
        var binding = experimentalProfileBindings.resolve(name).orElse(null);
        if (binding == null || !binding.id().equals(id) || !binding.name().equals(name)
                || !experimentalGameCredentialValid(binding.credential(), name, id)) return null;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((experimentalWebEpoch + ":" + binding.epoch()).getBytes(StandardCharsets.US_ASCII));
            var bytes = java.nio.ByteBuffer.wrap(digest);
            return new UUID(bytes.getLong(), bytes.getLong());
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            return null; // Fail closed if the digest implementation is unavailable.
        }
    }
    private boolean uniqueRegisteredUuid(UUID id) {
        int count=0;
        for (PlayerAccount account : data.accounts.values())
            if (account != null && account.isRegistered() && id.toString().equals(account.uuid) && ++count > 1) return false;
        return count == 1;
    }
    private boolean healthyReplayGuard(UUID id) {
        if (experimentalReplayJournal == null || experimentalReplayFaulted) return false;
        try { experimentalReplayJournal.lastUsed(id); return true; }
        catch (java.io.IOException e) { replayGuardFailure(); return false; }
    }
    private static boolean validWebUuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException error) { return false; }
    }
    private static void bumpWebRevision(PlayerAccount account) {
        // Saturating is fail-closed instead of permitting ABA through overflow.
        if (account.webSecurityRevision != Long.MAX_VALUE) account.webSecurityRevision++;
    }

    public synchronized boolean changePassword(String playerName, String oldPassword, String newPassword) {
        if (!verifyPassword(playerName, oldPassword)) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return false;
        String newHash=PasswordHasher.hash(newPassword);
        if (!writeWebSecurityState(playerName,account.webAccountId,newHash,account.totpSecret,account.loginFrozen)) return false;
        invalidateExperimentalAppealAccount(playerName);
        account.passwordHash = newHash;
        bumpWebRevision(account);
        markDirtyNow();
        return true;
    }

    public synchronized boolean resetPassword(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isRegistered()) return false;
        if (!writeWebSecurityState(playerName,null,null,null,account.loginFrozen)) return false;
        account.trialConsumed = true;
        if (account.uuid != null && !account.uuid.isBlank()) data.trialUsedUuids.add(account.uuid);
        bumpExperimentalUuidGeneration(account.uuid);
        invalidateExperimentalAppealAccount(playerName);
        account.passwordHash = "";
        account.webAccountId = "";
        bumpWebRevision(account);
        account.registeredAt = 0;
        account.totpSecret = "";
        account.totpEnabledAt = 0;
        account.lastTotpStep = -1;
        account.lastAuthIp = "";
        account.lastAuthAt = 0;
        if (account.sessions != null) account.sessions.clear();
        markDirtyNow();
        return true;
    }

    /** Test-only initial import; caller holds this monitor for the entire bootstrap. */
    synchronized void seedExperimentalTotpReplayJournal(TotpReplayJournal journal) throws java.io.IOException {
        if (journal == null || experimentalReplayJournal != null) throw new java.io.IOException("Replay guard unavailable");
        Map<UUID, Long> seeds = new LinkedHashMap<>();
        for (PlayerAccount account : data.accounts.values()) {
            if (account == null || !account.isTotpEnabled()) continue;
            if (!account.isRegistered() || !validWebUuid(account.uuid) || account.lastTotpStep < -1)
                throw new java.io.IOException("Replay identity unavailable");
            UUID id = UUID.fromString(account.uuid);
            if (seeds.putIfAbsent(id, account.lastTotpStep) != null) throw new java.io.IOException("Duplicate replay identity");
        }
        for (var seed : seeds.entrySet()) {
            if (journal.lastUsed(seed.getKey()) != -1) throw new java.io.IOException("Replay journal must be new");
            if (seed.getValue() >= 0 && !journal.advance(seed.getKey(), seed.getValue()))
                throw new java.io.IOException("Replay migration failed");
        }
    }

    /**
     * Experimental/test-only guarded integration. The caller must already have
     * imported every active account high-water step into the locked journal.
     * There is no public activation or automatic recovery, and this is not yet
     * safe for production deployment; see web/AUTH-DESIGN.md.
     */
    synchronized void installExperimentalTotpReplayGuard(TotpReplayJournal journal) throws java.io.IOException {
        if (journal == null || experimentalReplayJournal != null) throw new java.io.IOException("Replay guard unavailable");
        Map<String, UUID> identities = new LinkedHashMap<>();
        Set<UUID> seen = new java.util.HashSet<>();
        for (var item : data.accounts.entrySet()) {
            PlayerAccount account = item.getValue();
            if (account == null || !account.isTotpEnabled()) continue;
            if (!account.isRegistered() || !validWebUuid(account.uuid)) throw new java.io.IOException("Replay identity unavailable");
            UUID id = UUID.fromString(account.uuid);
            if (!seen.add(id) || journal.lastUsed(id) < account.lastTotpStep) throw new java.io.IOException("Replay migration incomplete");
            identities.put(item.getKey(), id);
        }
        experimentalReplayIdentities = identities;
        experimentalReplayJournal = journal;
    }
    private UUID replayIdentity(String playerName, PlayerAccount account, boolean enrolling) throws java.io.IOException {
        if (experimentalReplayFaulted || !validWebUuid(account.uuid)) throw new java.io.IOException("Replay guard unavailable");
        UUID id = UUID.fromString(account.uuid);
        String key = canonicalName(playerName);
        UUID expected = experimentalReplayIdentities.get(key);
        if (expected != null) {
            if (!expected.equals(id)) throw new java.io.IOException("Replay identity changed");
        } else if (!enrolling || experimentalReplayIdentities.containsValue(id)) {
            throw new java.io.IOException("Replay identity unavailable");
        }
        return id;
    }
    private void replayGuardFailure() {
        if (!experimentalReplayFaulted) logger.severe("Experimental TOTP replay guard failed; TOTP checks disabled until recovery.");
        experimentalReplayFaulted = true;
    }

    /**
     * Enables TOTP 2FA for a registered player after they confirm their first 6-digit code.
     */
    public synchronized boolean enableTotp(
            String playerName,
            String base32Secret,
            long verifiedStep,
            long nowMillis
    ) {
        if (playerName == null || playerName.isBlank() || base32Secret == null || base32Secret.isBlank()) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isRegistered()) {
            return false;
        }
        if (experimentalReplayJournal != null) {
            try {
                UUID identity = replayIdentity(playerName, account, true);
                if (verifiedStep < 0 || !experimentalReplayJournal.advance(identity, verifiedStep)) return false;
                experimentalReplayIdentities.put(canonicalName(playerName), identity);
            } catch (java.io.IOException error) { replayGuardFailure(); return false; }
        }
        if (!writeWebSecurityState(playerName,account.webAccountId,account.passwordHash,base32Secret.trim(),account.loginFrozen)) return false;
        invalidateExperimentalAppealAccount(playerName);
        account.totpSecret = base32Secret.trim();
        bumpWebRevision(account);
        account.totpEnabledAt = nowMillis;
        account.lastTotpStep = verifiedStep;
        markDirtyNow();
        return true;
    }

    /**
     * Disables TOTP 2FA for a player.
     */
    public synchronized boolean disableTotp(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isTotpEnabled()) return false;
        if (!writeWebSecurityState(playerName,account.webAccountId,account.passwordHash,"",account.loginFrozen)) return false;
        invalidateExperimentalAppealAccount(playerName);
        account.totpSecret = "";
        bumpWebRevision(account);
        account.totpEnabledAt = 0;
        account.lastTotpStep = -1;
        markDirtyNow();
        return true;
    }

    /**
     * Verifies a 6-digit TOTP code against the player's active 2FA secret and records the used time step.
     */
    public synchronized boolean verifyTotp(
            String playerName,
            String code,
            long nowMillis,
            int windowSteps
    ) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isTotpEnabled()) return false;
        long lastUsed = account.lastTotpStep;
        UUID replayId = null;
        if (experimentalReplayJournal != null) {
            try {
                replayId = replayIdentity(playerName, account, false);
                lastUsed = Math.max(lastUsed, experimentalReplayJournal.lastUsed(replayId));
            } catch (java.io.IOException error) { replayGuardFailure(); return false; }
        }
        OptionalLong matchedStep = TotpService.verifyAndGetStep(
                account.totpSecret, code, nowMillis, windowSteps, lastUsed);
        if (matchedStep.isEmpty()) {
            return false;
        }
        if (experimentalReplayJournal != null) {
            try { if (!experimentalReplayJournal.advance(replayId, matchedStep.getAsLong())) return false; }
            catch (java.io.IOException error) { replayGuardFailure(); return false; }
        }
        account.lastTotpStep = matchedStep.getAsLong();
        markDirtyNow();
        return true;
    }

    /* ------------------------------------------------------------------ *
     *  Auth sessions
     * ------------------------------------------------------------------ */

    /**
     * Legacy session check without UUID binding — kept for backwards compatibility, prefer
     * {@link #hasValidIpSession(String, UUID, String, long, long, boolean)}.
     */
    public synchronized boolean hasValidIpSession(
            String playerName,
            String ipAddress,
            long nowMillis,
            long sessionDurationMillis
    ) {
        return hasValidIpSession(playerName, null, ipAddress, nowMillis, sessionDurationMillis, false);
    }

    /**
     * Returns {@code true} when an active session exists for the given IP.
     *
     * @param uuid when {@code requireSameUuid} is {@code true}, the session must belong to this player UUID
     */
    public synchronized boolean hasValidIpSession(
            String playerName,
            UUID uuid,
            String ipAddress,
            long nowMillis,
            long sessionDurationMillis,
            boolean requireSameUuid
    ) {
        if (sessionDurationMillis <= 0 || playerName == null || playerName.isBlank()
                || ipAddress == null || ipAddress.isBlank()) {
            return false;
        }
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isRegistered() || !account.hasActivePass(nowMillis)) {
            return false;
        }
        Optional<SessionEntry> session = findFreshSession(account, ipAddress, nowMillis, sessionDurationMillis);
        if (session.isEmpty()) return false;
        if (requireSameUuid && uuid != null) {
            String stored = session.get().uuid;
            if (stored != null && !stored.isBlank() && !stored.equals(uuid.toString())) {
                return false;
            }
        }
        return true;
    }

    /** Creates or refreshes the session for the given IP, player UUID and start moment. */
    public synchronized void touchSession(String playerName, UUID uuid, String ipAddress, long nowMillis) {
        if (playerName == null || playerName.isBlank()) return;
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.get(key);
        if (account == null) return;
        account.playerName = playerName;
        if (uuid != null) {
            if (!uuid.toString().equals(account.uuid)) {
                if (account.isRegistered()) {
                    bumpExperimentalUuidGeneration(account.uuid);
                    bumpExperimentalUuidGeneration(uuid.toString());
                }
                bumpWebRevision(account);
            }
            account.uuid = uuid.toString();
        }
        if (ipAddress != null && !ipAddress.isBlank()) {
            account.lastAuthIp = ipAddress;
        }
        account.lastAuthAt = nowMillis;
        if (ipAddress != null && !ipAddress.isBlank()) {
            Optional<SessionEntry> existing = account.sessions.stream()
                    .filter(entry -> ipAddress.equals(entry.ip))
                    .findFirst();
            if (existing.isPresent()) {
                SessionEntry entry = existing.get();
                entry.lastSeenAt = nowMillis;
                if (uuid != null) entry.uuid = uuid.toString();
            } else {
                addSessionEntry(account, uuid, ipAddress, nowMillis, "login");
            }
        }
        markDirty();
    }

    /** Creates a session entry immediately (used on registration and login). */
    public synchronized void startSession(
            String playerName,
            UUID uuid,
            String ipAddress,
            long nowMillis,
            String source
    ) {
        if (playerName == null || playerName.isBlank()) return;
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.get(key);
        if (account == null) return;
        addSessionEntry(account, uuid, ipAddress, nowMillis, source);
        account.lastAuthIp = ipAddress == null ? account.lastAuthIp : ipAddress;
        account.lastAuthAt = nowMillis;
        markDirty();
    }

    /** Clears every session of the player (legacy {@code /pass unregister} behaviour). */
    public synchronized void clearSession(String playerName) {
        clearSessions(playerName);
    }

    /** Clears every session of the player. */
    public synchronized boolean clearSessions(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return false;
        boolean had = !account.sessions.isEmpty() || !account.lastAuthIp.isEmpty();
        bumpWebRevision(account);
        account.sessions.clear();
        account.lastAuthIp = "";
        account.lastAuthAt = 0;
        markDirtyNow();
        return had;
    }

    /** Returns {@code true} when account login is frozen by owner self-service lock. */
    public synchronized boolean isLoginFrozen(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account != null && account.loginFrozen;
    }

    /** Sets or clears the login freeze flag on an existing registered account. */
    public synchronized boolean setLoginFrozen(String playerName, boolean frozen, long nowMillis) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || !account.isRegistered()) return false;
        if (!writeWebSecurityState(playerName,account.webAccountId,account.passwordHash,account.totpSecret,frozen)) return false;
        invalidateExperimentalAppealAccount(playerName);
        bumpWebRevision(account);
        account.loginFrozen = frozen;
        account.loginFrozenAt = frozen ? nowMillis : 0L;
        markDirtyNow();
        return true;
    }

    /** Count of stored IP sessions on the account. */
    public synchronized int sessionCount(String playerName) {
        if (playerName == null || playerName.isBlank()) return 0;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account == null || account.sessions == null ? 0 : account.sessions.size();
    }

    /** Clears only the session bound to the given IP. */
    public synchronized boolean clearSession(String playerName, String ipAddress) {
        if (playerName == null || playerName.isBlank() || ipAddress == null || ipAddress.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return false;
        boolean removed = account.sessions.removeIf(entry -> ipAddress.equals(entry.ip));
        if (removed) {
            bumpWebRevision(account);
            if (ipAddress.equals(account.lastAuthIp)) {
                account.lastAuthIp = "";
                account.lastAuthAt = 0;
            }
            markDirtyNow();
        }
        return removed;
    }

    /** Returns the known sessions of the player, newest first. */
    public synchronized List<SessionEntry> listSessions(String playerName) {
        if (playerName == null || playerName.isBlank()) return List.of();
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return List.of();
        List<SessionEntry> sessions = new ArrayList<>(account.sessions.size());
        for (SessionEntry entry : account.sessions) {
            sessions.add(copySession(entry));
        }
        sessions.sort(Comparator.comparingLong((SessionEntry entry) -> entry.lastSeenAt).reversed());
        return sessions;
    }

    private void addSessionEntry(PlayerAccount account, UUID uuid, String ipAddress, long nowMillis, String source) {
        if (ipAddress == null || ipAddress.isBlank()) return;
        SessionEntry entry = account.sessions.stream()
                .filter(existing -> ipAddress.equals(existing.ip))
                .findFirst()
                .orElseGet(() -> {
                    SessionEntry created = new SessionEntry();
                    created.ip = ipAddress;
                    created.createdAt = nowMillis;
                    account.sessions.add(created);
                    return created;
                });
        if (uuid != null) entry.uuid = uuid.toString();
        entry.lastSeenAt = nowMillis;
        entry.source = source == null ? "" : source;
        if (account.sessions.size() > 10) {
            account.sessions.sort(Comparator.comparingLong(existing -> existing.lastSeenAt));
            while (account.sessions.size() > 10) {
                account.sessions.remove(0);
            }
        }
    }

    private Optional<SessionEntry> findFreshSession(
            PlayerAccount account,
            String ipAddress,
            long nowMillis,
            long sessionDurationMillis
    ) {
        for (SessionEntry entry : account.sessions) {
            if (!ipAddress.equals(entry.ip)) continue;
            long elapsed = nowMillis - entry.lastSeenAt;
            if (elapsed >= 0 && elapsed <= sessionDurationMillis) {
                return Optional.of(entry);
            }
        }
        // Fall back to the legacy single-session fields for data written by older versions.
        if (account.lastAuthIp != null && account.lastAuthIp.equals(ipAddress) && account.lastAuthAt > 0) {
            long elapsed = nowMillis - account.lastAuthAt;
            if (elapsed >= 0 && elapsed <= sessionDurationMillis) {
                SessionEntry legacy = new SessionEntry();
                legacy.ip = account.lastAuthIp;
                legacy.uuid = account.uuid == null ? "" : account.uuid;
                legacy.createdAt = account.lastAuthAt;
                legacy.lastSeenAt = account.lastAuthAt;
                legacy.source = "legacy";
                return Optional.of(legacy);
            }
        }
        return Optional.empty();
    }

    /* ------------------------------------------------------------------ *
     *  Auth attempt counters (brute-force protection)
     * ------------------------------------------------------------------ */

    public synchronized Optional<AttemptRecord> getAttempt(String key, AttemptKind kind) {
        if (key == null || key.isBlank()) return Optional.empty();
        Map<String, AttemptRecord> map = attempts(kind);
        AttemptRecord record = map.get(kind == AttemptKind.IP ? key : canonicalName(key));
        return record == null ? Optional.empty() : Optional.of(record.copy());
    }

    public synchronized void saveAttempt(String key, AttemptKind kind, AttemptRecord record) {
        if (key == null || key.isBlank() || record == null) return;
        Map<String, AttemptRecord> map = attempts(kind);
        map.put(kind == AttemptKind.IP ? key : canonicalName(key), record.copy());
        markDirty();
    }

    public synchronized void removeAttempt(String key, AttemptKind kind) {
        if (key == null || key.isBlank()) return;
        Map<String, AttemptRecord> map = attempts(kind);
        if (map.remove(kind == AttemptKind.IP ? key : canonicalName(key)) != null) {
            markDirty();
        }
    }

    /** Drops counters older than the given moment (housekeeping on startup). */
    public synchronized int pruneAttempts(long olderThanMillis) {
        int removed = 0;
        for (Map<String, AttemptRecord> map : List.of(data.accountAttempts, data.ipAttempts)) {
            List<String> keys = new ArrayList<>();
            for (Map.Entry<String, AttemptRecord> entry : map.entrySet()) {
                AttemptRecord record = entry.getValue();
                if (record != null
                        && record.blockedUntil < olderThanMillis
                        && record.windowStart < olderThanMillis
                        && record.count == 0) {
                    keys.add(entry.getKey());
                }
            }
            for (String key : keys) {
                map.remove(key);
                removed++;
            }
        }
        if (removed > 0) markDirty();
        return removed;
    }

    private Map<String, AttemptRecord> attempts(AttemptKind kind) {
        return kind == AttemptKind.IP ? data.ipAttempts : data.accountAttempts;
    }

    /* ------------------------------------------------------------------ *
     *  Ignore lists
     * ------------------------------------------------------------------ */

    /**
     * Adds a player to the ignore list of another player. Names are stored by canonical (lower-case) form.
     *
     * @return {@code true} when the entry was newly added
     */
    public synchronized boolean addIgnoredPlayer(String ownerName, String ignoredName) {
        if (ownerName == null || ownerName.isBlank() || ignoredName == null || ignoredName.isBlank()) return false;
        String key = canonicalName(ownerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = ownerName;
        }
        if (account.ignoredPlayers == null) {
            account.ignoredPlayers = new LinkedHashSet<>();
        }
        if (!account.ignoredPlayers.add(canonicalName(ignoredName))) {
            return false;
        }
        markDirty();
        return true;
    }

    /**
     * Removes a player from the ignore list of another player.
     *
     * @return {@code true} when the entry was present and got removed
     */
    public synchronized boolean removeIgnoredPlayer(String ownerName, String ignoredName) {
        if (ownerName == null || ownerName.isBlank() || ignoredName == null || ignoredName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(ownerName));
        if (account == null || account.ignoredPlayers == null) return false;
        if (!account.ignoredPlayers.remove(canonicalName(ignoredName))) {
            return false;
        }
        markDirty();
        return true;
    }

    public synchronized boolean isIgnoring(String ownerName, String ignoredName) {
        if (ownerName == null || ownerName.isBlank() || ignoredName == null || ignoredName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(ownerName));
        return account != null
                && account.ignoredPlayers != null
                && account.ignoredPlayers.contains(canonicalName(ignoredName));
    }

    /** Returns the canonical names ignored by the given player. */
    public synchronized Set<String> getIgnoredPlayers(String ownerName) {
        if (ownerName == null || ownerName.isBlank()) return Set.of();
        PlayerAccount account = data.accounts.get(canonicalName(ownerName));
        if (account == null || account.ignoredPlayers == null || account.ignoredPlayers.isEmpty()) {
            return Set.of();
        }
        return new LinkedHashSet<>(account.ignoredPlayers);
    }

    /** Returns the ignore list with the exact nickname casing of known players when available. */
    public synchronized Set<String> getIgnoredDisplayNames(String ownerName) {
        Set<String> canonicalNames = getIgnoredPlayers(ownerName);
        if (canonicalNames.isEmpty()) return Set.of();
        Set<String> display = new LinkedHashSet<>();
        for (String canonical : canonicalNames) {
            PlayerAccount account = data.accounts.get(canonical);
            display.add(account != null && account.playerName != null && !account.playerName.isBlank()
                    ? account.playerName
                    : canonical);
        }
        return display;
    }

    /* ------------------------------------------------------------------ *
     *  Chat mutes
     * ------------------------------------------------------------------ */

    /** Applies or extends a chat mute. */
    public synchronized MuteEntry setMute(String playerName, long untilMillis, String reason, String author) {
        if (playerName == null || playerName.isBlank()) return null;
        String key = canonicalName(playerName);
        PlayerAccount account = data.accounts.computeIfAbsent(key, ignored -> new PlayerAccount());
        account.canonicalName = key;
        if (account.playerName == null || account.playerName.isBlank()) {
            account.playerName = playerName;
        }
        MuteEntry mute = new MuteEntry();
        mute.until = Math.max(untilMillis, System.currentTimeMillis());
        mute.reason = reason == null ? "" : reason;
        mute.author = author == null ? "" : author;
        mute.createdAt = System.currentTimeMillis();
        account.mute = mute;
        markDirty();
        return copyMute(mute);
    }

    public synchronized boolean clearMute(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || account.mute == null) return false;
        account.mute = null;
        markDirty();
        return true;
    }

    /** Returns the active mute of the player, if any. */
    public synchronized Optional<MuteEntry> getMute(String playerName, long nowMillis) {
        if (playerName == null || playerName.isBlank()) return Optional.empty();
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || account.mute == null) return Optional.empty();
        if (account.mute.until <= nowMillis) {
            account.mute = null;
            markDirty();
            return Optional.empty();
        }
        return Optional.of(copyMute(account.mute));
    }

    /** Returns all currently active mutes (name + entry), including expired entries for admin review. */
    public synchronized List<MuteEntry> listMutes(long nowMillis, boolean onlyActive) {
        List<MuteEntry> result = new ArrayList<>();
        for (PlayerAccount account : data.accounts.values()) {
            if (account.mute == null) continue;
            if (onlyActive && account.mute.until <= nowMillis) continue;
            MuteEntry entry = copyMute(account.mute);
            entry.playerName = account.playerName;
            result.add(entry);
        }
        result.sort(Comparator.comparingLong(entry -> entry.until));
        return result;
    }

    /** Идентификатор первоисточника донатов (исторический, без префиксов). */
    public static final String DONATION_SOURCE_DONATEPAY = "donatepay";
    /** Источник журнала: покупки магазина TradeMC, приходящие RCON-командой {@code /pass shoppay}. */
    public static final String DONATION_SOURCE_TRADEMC = "trademc";

    /* ------------------------------------------------------------------ *
     *  DonatePay journal, payment codes and counters
     * ------------------------------------------------------------------ */

    public synchronized boolean isDonationCursorInitialized() {
        return data.donationCursorInitialized;
    }

    /** Инициализирован ли курсор для источника (donatepay — по старому полю). */
    public synchronized boolean isDonationCursorInitialized(String source) {
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) {
            return isDonationCursorInitialized();
        }
        return data.donationCursorsBySource.containsKey(source);
    }

    /** Курсор опроса по источнику. */
    public synchronized long getDonationCursor(String source) {
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) {
            return getDonationCursor();
        }
        return data.donationCursorsBySource.getOrDefault(source, 0L);
    }

    /** Одноразовая инициализация курсора источника. */
    public synchronized void initializeDonationCursor(String source, long cursor) {
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) {
            initializeDonationCursor(cursor);
            return;
        }
        if (data.donationCursorsBySource.containsKey(source)) return;
        data.donationCursorsBySource.put(source, Math.max(0, cursor));
        markDirtyNow();
    }

    /** Обработан ли платёж данного источника (старые записи без префикса = donatepay). */
    public synchronized boolean isDonationProcessed(String source, long id) {
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) {
            return isDonationProcessed(id);
        }
        return data.processedDonationIds.contains(source + ":" + id);
    }

    /** Пометить платёж обработанным; курсор источника поднимается не ниже id. */
    public synchronized void markDonationProcessed(String source, long id) {
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) {
            markDonationProcessed(id);
            return;
        }
        String key = source + ":" + id;
        data.processedDonationIds.remove(key);
        data.processedDonationIds.add(key);
        data.donationCursorsBySource.put(source,
                Math.max(data.donationCursorsBySource.getOrDefault(source, 0L), id));
        while (data.processedDonationIds.size() > MAX_PROCESSED_DONATIONS) {
            String first = data.processedDonationIds.iterator().next();
            data.processedDonationIds.remove(first);
        }
        markDirty();
    }

    public synchronized long getDonationCursor() {
        return data.donationCursor;
    }

    public synchronized void initializeDonationCursor(long cursor) {
        if (data.donationCursorInitialized) return;
        data.donationCursor = Math.max(0, cursor);
        data.donationCursorInitialized = true;
        markDirtyNow();
    }

    public synchronized boolean isDonationProcessed(long id) {
        return data.processedDonationIds.contains(Long.toString(id));
    }

    public synchronized void markDonationProcessed(long id) {
        String key = Long.toString(id);
        data.processedDonationIds.remove(key);
        data.processedDonationIds.add(key);
        data.donationCursor = Math.max(data.donationCursor, id);
        while (data.processedDonationIds.size() > MAX_PROCESSED_DONATIONS) {
            String first = data.processedDonationIds.iterator().next();
            data.processedDonationIds.remove(first);
        }
        markDirty();
    }

    /**
     * Stores a DonatePay transaction in the journal. Existing entries are never overwritten, so a repeated
     * poll cannot resurface a decision an administrator already made.
     *
     * @return the stored record (either the freshly inserted one or the pre-existing entry)
     */
    public synchronized DonationRecord recordDonation(DonationRecord record) {
        if (record == null) return null;
        Optional<DonationRecord> existing = getDonationInternal(record.id);
        if (existing.isPresent()) return copyDonation(existing.get());
        data.donations.add(record.copy());
        if (data.donations.size() > MAX_JOURNAL_ENTRIES) {
            // Режем по времени, а не по id: у продаж каталога id отрицательные,
            // и сортировка по id выбрасывала бы их первыми, хотя они самые свежие.
            data.donations.sort(Comparator.comparingLong(entry -> entry.createdAt));
            while (data.donations.size() > MAX_JOURNAL_ENTRIES) {
                data.donations.remove(0);
            }
        }
        markDirtyNow();
        return copyDonation(record);
    }

    public synchronized Optional<DonationRecord> getDonation(long id) {
        return getDonationInternal(id).map(RegistrationStore::copyDonation);
    }

    private Optional<DonationRecord> getDonationInternal(long id) {
        for (DonationRecord record : data.donations) {
            if (record != null && record.id == id) return Optional.of(record);
        }
        return Optional.empty();
    }

    /** Updates the decision fields of a journal entry. */
    public synchronized boolean updateDonation(
            long id,
            String status,
            String note,
            String decidedBy,
            long decidedAt,
            String grantedTo,
            int days
    ) {
        Optional<DonationRecord> existing = getDonationInternal(id);
        if (existing.isEmpty()) return false;
        DonationRecord record = existing.get();
        if (status != null && !status.isBlank()) record.status = status;
        if (note != null) record.note = note;
        if (decidedBy != null) record.decidedBy = decidedBy;
        if (decidedAt > 0) record.decidedAt = decidedAt;
        if (grantedTo != null) record.grantedTo = grantedTo;
        if (days > 0) record.days = days;
        markDirtyNow();
        return true;
    }

    /** Lists journal entries, optionally filtered by status. Newest first. */
    public synchronized List<DonationRecord> listDonations(String statusFilter, int limit) {
        List<DonationRecord> result = new ArrayList<>();
        DonationStatus filter = statusFilter == null || statusFilter.isBlank()
                ? null
                : DonationStatus.parse(statusFilter);
        for (DonationRecord record : data.donations) {
            if (record == null) continue;
            if (filter != null && DonationStatus.parse(record.status) != filter) continue;
            result.add(copyDonation(record));
        }
        result.sort(Comparator.comparingLong((DonationRecord record) -> record.createdAt).reversed());
        if (limit > 0 && result.size() > limit) {
            return new ArrayList<>(result.subList(0, limit));
        }
        return result;
    }

    /**
     * Донаты конкретного игрока (для GUI {@code /pass donate}): запись относится к игроку,
     * если совпал {@code grantedTo} ИЛИ имя донатора по форме (без учёта регистра).
     * Сортировка — от новых к старым, {@code limit} обрезает сверху.
     */
    public synchronized List<DonationRecord> listDonationsOf(String playerName, int limit) {
        if (playerName == null || playerName.isBlank()) {
            return List.of();
        }
        List<DonationRecord> result = new ArrayList<>();
        for (DonationRecord record : data.donations) {
            if (record == null) continue;
            boolean mine = (record.grantedTo != null && record.grantedTo.equalsIgnoreCase(playerName))
                    || (record.donorName != null && record.donorName.trim().equalsIgnoreCase(playerName));
            if (mine) {
                result.add(copyDonation(record));
            }
        }
        result.sort(Comparator.comparingLong((DonationRecord record) -> record.createdAt).reversed());
        if (limit > 0 && result.size() > limit) {
            return new ArrayList<>(result.subList(0, limit));
        }
        return result;
    }

    /** Counts journal entries with the given status ({@code null} counts everything except rejections). */
    public synchronized int countDonations(DonationStatus status) {
        int count = 0;
        for (DonationRecord record : data.donations) {
            if (record == null) continue;
            DonationStatus recordStatus = DonationStatus.parse(record.status);
            if (status == null) {
                if (recordStatus != DonationStatus.REJECTED) count++;
            } else if (recordStatus == status) {
                count++;
            }
        }
        return count;
    }

    /** Sums granted donations (kopecks) in the given time window. */
    public synchronized long revenueKopecks(long sinceMillis, long untilMillis) {
        long total = 0;
        for (DonationRecord record : data.donations) {
            if (record == null) continue;
            if (DonationStatus.parse(record.status) != DonationStatus.GRANTED) continue;
            long stamp = record.decidedAt > 0 ? record.decidedAt : record.createdAt;
            if (stamp < sinceMillis || stamp > untilMillis) continue;
            total += Math.max(0L, record.amountKopecks);
        }
        return total;
    }

    /** Returns the payment code of the player, creating one when absent. */
    public synchronized String getOrCreatePaymentCode(String playerName, java.util.function.Supplier<String> generator) {
        if (playerName == null || playerName.isBlank()) return "";
        String key = canonicalName(playerName);
        String existing = data.paymentCodes.get(key);
        if (existing != null && !existing.isBlank()) return existing;
        String created = generator == null ? "" : generator.get();
        if (created == null || created.isBlank()) return "";
        data.paymentCodes.put(key, created);
        markDirty();
        return created;
    }

    public synchronized Optional<String> getPaymentCode(String playerName) {
        if (playerName == null || playerName.isBlank()) return Optional.empty();
        String code = data.paymentCodes.get(canonicalName(playerName));
        return code == null || code.isBlank() ? Optional.empty() : Optional.of(code);
    }

    /** Finds the player whose payment code matches the given donor name, if any. */
    public synchronized Optional<String> findPlayerByPaymentCode(String donorName) {
        if (donorName == null || donorName.isBlank()) return Optional.empty();
        String normalized = DonorNameMatcher.normalize(donorName);
        for (Map.Entry<String, String> entry : data.paymentCodes.entrySet()) {
            String code = entry.getValue();
            if (code == null || code.isBlank()) continue;
            if (normalized.contains(code.toLowerCase(Locale.ROOT))) {
                PlayerAccount account = data.accounts.get(entry.getKey());
                return Optional.of(account != null && account.playerName != null && !account.playerName.isBlank()
                        ? account.playerName
                        : entry.getKey());
            }
        }
        return Optional.empty();
    }

    /**
     * Suggests known players that plausibly correspond to the donor name (case, separators, RU/EN layout,
     * one-character typos). Never grants anything — only helps an administrator to decide.
     */
    public synchronized List<String> suggestPlayersForDonor(String donorName, int limit) {
        List<String> suggestions = new ArrayList<>();
        if (donorName == null || donorName.isBlank()) return suggestions;
        String normalized = DonorNameMatcher.normalize(donorName);
        for (PlayerAccount account : data.accounts.values()) {
            if (account.playerName == null || account.playerName.isBlank()) continue;
            if (!account.isRegistered() && !account.hasActivePass(System.currentTimeMillis())) {
                // Only suggest players we actually know something about.
                if (account.uuid == null || account.uuid.isBlank()) continue;
            }
            String candidate = DonorNameMatcher.normalize(account.playerName);
            int distance = DonorNameMatcher.levenshtein(normalized, candidate);
            if (distance <= 1 || DonorNameMatcher.layoutEquivalent(normalized, candidate)) {
                suggestions.add(account.playerName);
                if (suggestions.size() >= Math.max(1, limit)) break;
            }
        }
        return suggestions;
    }

    /* ------------------------------------------------------------------ *
     *  Expiry warnings
     * ------------------------------------------------------------------ */

    public synchronized boolean wasExpiryWarningSent(String playerName, long warnMinutes) {
        if (playerName == null || playerName.isBlank()) return false;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account != null && account.expiryWarningsSent.contains(warnMinutes);
    }

    public synchronized void markExpiryWarningSent(String playerName, long warnMinutes) {
        if (playerName == null || playerName.isBlank()) return;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null) return;
        if (account.expiryWarningsSent.add(warnMinutes)) {
            markDirty();
        }
    }

    private void clearExpiryWarnings(PlayerAccount account) {
        if (account.expiryWarningsSent != null && !account.expiryWarningsSent.isEmpty()) {
            account.expiryWarningsSent.clear();
        }
    }

    /* ------------------------------------------------------------------ *
     *  Aggregates used by /pass status, /pass stats and /pass doctor
     * ------------------------------------------------------------------ */

    public synchronized int getActivePassCount(long nowMillis) {
        int count = 0;
        for (PlayerAccount account : data.accounts.values()) {
            if (account.hasActivePass(nowMillis)) count++;
        }
        return count;
    }

    public synchronized int getRegisteredCount() {
        int count = 0;
        for (PlayerAccount account : data.accounts.values()) {
            if (account.isRegistered()) count++;
        }
        return count;
    }

    public synchronized int getTotpEnabledCount() {
        int count = 0;
        for (PlayerAccount account : data.accounts.values()) {
            if (account.isTotpEnabled()) count++;
        }
        return count;
    }

    public synchronized int getTotalAccountCount() {
        return data.accounts.size();
    }

    public synchronized List<String> getAllAccountNames() {
        List<String> names = new ArrayList<>(data.accounts.size());
        for (PlayerAccount account : data.accounts.values()) {
            if (account.playerName != null && !account.playerName.isBlank()) {
                names.add(account.playerName);
            }
        }
        return names;
    }

    /** Returns a snapshot of every known account (used by statistics and diagnostics). */
    public synchronized List<PlayerAccount> getAllAccounts() {
        List<PlayerAccount> accounts = new ArrayList<>(data.accounts.size());
        for (PlayerAccount account : data.accounts.values()) {
            accounts.add(copy(account));
        }
        return accounts;
    }

    /** Returns players that recently authenticated from the given IP (multi-account detection). */
    public synchronized List<String> accountsSharingIp(String ipAddress, long nowMillis, long windowMillis) {
        if (ipAddress == null || ipAddress.isBlank()) return List.of();
        List<String> names = new ArrayList<>();
        for (PlayerAccount account : data.accounts.values()) {
            if (account.playerName == null || account.playerName.isBlank()) continue;
            for (SessionEntry entry : account.sessions) {
                if (!ipAddress.equals(entry.ip)) continue;
                long elapsed = nowMillis - entry.lastSeenAt;
                if (elapsed >= 0 && elapsed <= windowMillis) {
                    names.add(account.playerName);
                    break;
                }
            }
        }
        return names;
    }

    /** Returns the number of accounts that have a registered password. */
    public synchronized int getRegisteredAccountsWithFreshSessions(long nowMillis, long windowMillis) {
        int count = 0;
        for (PlayerAccount account : data.accounts.values()) {
            for (SessionEntry entry : account.sessions) {
                long elapsed = nowMillis - entry.lastSeenAt;
                if (elapsed >= 0 && elapsed <= windowMillis) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    /* ------------------------------------------------------------------ *
     *  Internal helpers
     * ------------------------------------------------------------------ */

    private void markDirty() {
        if (asyncExecutor == null) {
            markDirtyNow();
        } else {
            dirty = true;
        }
    }

    private void markDirtyNow() {
        if (asyncExecutor == null) {
            flushBlocking();
        } else {
            synchronized (this) {
                dirty = false;
                long sequence = snapshotSequence.incrementAndGet();
                String json = GSON.toJson(data);
                asyncExecutor.execute(() -> writeSnapshot(json, sequence));
            }
        }
    }

    public static String canonicalName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** Замороженное обязательство находится в том же checkpoint, что и остаток времени. */
    record BoostIntent(UUID owner, UUID transaction, long millis, long minor) { }
    enum BoostSettlement { NONE, WAIT, CONFLICT, COMPLETE }

    /**
     * Одна попытка миграции аккаунта. Старые незавершённые выдачи могут
     * добавить часы после снимка и будут обработаны следующим проходом.
     * Долговечный intent предшествует банку, банковская квитанция — уменьшению
     * остатка. Повтор после рестарта использует тот же UUID и ту же сумму.
     */
    synchronized BoostSettlement settleBoostCompensation(String name, BankStore bank) {
        if (!AccessManager.isValidMinecraftName(name) || bank == null) return BoostSettlement.CONFLICT;
        PlayerAccount account = data.accounts.get(canonicalName(name));
        if (account == null) return BoostSettlement.NONE;
        UUID owner;
        try { owner = UUID.fromString(account.uuid); }
        catch (IllegalArgumentException | NullPointerException invalid) { return BoostSettlement.CONFLICT; }
        if (!owner.toString().equals(account.uuid)) return BoostSettlement.CONFLICT;
        long owners = data.accounts.values().stream().filter(a -> a != null && owner.toString().equals(a.uuid)).count();
        if (owners != 1) return BoostSettlement.CONFLICT;
        BoostIntent intent = account.boostCompensationIntent;
        if (intent == null) {
            if (account.rewardBoostMillis == 0) return BoostSettlement.NONE;
            var amount = BoostCompensation.minor(account.rewardBoostMillis);
            if (amount.isEmpty() || amount.getAsLong() <= 0) return BoostSettlement.CONFLICT;
            intent = new BoostIntent(owner, UUID.randomUUID(), account.rewardBoostMillis, amount.getAsLong());
            account.boostCompensationIntent = intent;
            dirty = true;
        }
        if (!owner.equals(intent.owner()) || intent.transaction() == null || intent.millis() <= 0
                || account.rewardBoostMillis < intent.millis()
                || BoostCompensation.minor(intent.millis()).orElse(-1) != intent.minor()) return BoostSettlement.CONFLICT;
        // Обязательство должно быть durable даже после прошлого неуспешного checkpoint.
        if (!checkpointGameplayRewards()) return BoostSettlement.WAIT;
        var result = bank.creditBoostCompensationOnce(owner, intent.transaction(), intent.minor());
        if (result != ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ADDED
                && result != ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.MoneyGrant.ALREADY) return BoostSettlement.WAIT;
        account.rewardBoostMillis -= intent.millis();
        account.boostCompensationIntent = null;
        if (account.rewardBoostMillis == 0) account.rewardBoostFractions.clear();
        dirty = true;
        return checkpointGameplayRewards() ? BoostSettlement.COMPLETE : BoostSettlement.WAIT;
    }

    /** Не обрезает приз, не удаляет старые receipt: повтор после сбоя подтверждает ту же выдачу. */
    public synchronized ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.BoostGrant grantRewardBoostOnce(
            UUID uuid, String name, int hours, int bankHours, String receipt) {
        var failed=ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.BoostGrant.FAILED;
        if(uuid==null || !AccessManager.isValidMinecraftName(name) || hours<1 || hours>24
                || receipt==null || !receipt.matches("bp:[a-f0-9]{64}")) return failed;
        PlayerAccount account=data.accounts.get(canonicalName(name));
        if(account==null || !uuid.toString().equals(account.uuid)) return failed;
        if(account.rewardBoostReceipts==null)account.rewardBoostReceipts=new LinkedHashMap<>();
        if(account.rewardBoostReceipts.containsKey(receipt))
            return checkpointGameplayRewards()?ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.BoostGrant.ALREADY:failed;
        if(account.rewardBoostReceipts.size()>=100_000)return failed;
        long amount=hours*RewardBoostMath.HOUR;
        if(account.rewardBoostMillis>Long.MAX_VALUE-amount)return ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.BoostGrant.FULL;
        account.rewardBoostMillis+=amount;account.rewardBoostReceipts.put(receipt,hours);dirty=true;
        return checkpointGameplayRewards()?ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi.BoostGrant.ADDED:failed;
    }

    /** Отдельный запас онлайн-времени: не изменяет ни одного платного поля. */
    public synchronized long grantRewardBoost(String playerName, int hours, int bankHours) {
        if (!AccessManager.isValidMinecraftName(playerName) || hours <= 0) return rewardBoostRemaining(playerName);
        PlayerAccount account = accountFor(playerName);
        account.rewardBoostMillis = RewardBoostMath.grant(account.rewardBoostMillis, hours, bankHours);
        markDirtyNow();
        return account.rewardBoostMillis;
    }

    public synchronized long rewardBoostRemaining(String playerName) {
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        return account == null ? 0 : Math.max(0, account.rewardBoostMillis);
    }

    public synchronized void consumeRewardBoost(String playerName, long millis) {
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || millis <= 0 || account.rewardBoostMillis <= 0 || account.boostCompensationIntent != null) return;
        account.rewardBoostMillis = Math.max(0, account.rewardBoostMillis - millis);
        markDirty();
    }

    public synchronized long boostExperience(String playerName, String channel, long base, long current) {
        if (channel == null || !Set.of("vanilla", "professions", "skills").contains(channel)) return current;
        PlayerAccount account = data.accounts.get(canonicalName(playerName));
        if (account == null || account.rewardBoostMillis <= 0 || account.boostCompensationIntent != null) return current;
        if (account.rewardBoostFractions == null) account.rewardBoostFractions = new LinkedHashMap<>();
        var result = RewardBoostMath.experience(base, current, account.rewardBoostFractions.getOrDefault(channel, 0.0));
        account.rewardBoostFractions.put(channel, result.fraction());
        markDirty();
        return result.amount();
    }

    /** Сначала долговечно резервируем платёж. Повтор и неопределённый исход требуют сверки, не повторной выдачи. */
    public synchronized boolean reservePayment(String reference, String actor, String command, long now) {
        if (reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{2,127}")) return false;
        if (data.paymentReceipts == null) data.paymentReceipts = new LinkedHashMap<>();
        if (data.paymentReceipts.containsKey(reference)) return false;
        data.paymentReceipts.put(reference, new PaymentReceipt(actor, command, now, "RESERVED_RECONCILE_IF_INTERRUPTED"));
        markDirty();
        long requiredSequence = snapshotSequence.get() + 1;
        flushBlocking();
        return writtenSequence.get() >= requiredSequence;
    }

    /** Локальный журнал ДОСТАВОК, не реестр квитанций провайдера и не дедупликация заказов. */
    public synchronized String reserveStoreDelivery(String actor, String command, long now) {
        if (data.storeDeliveries == null) data.storeDeliveries = new LinkedHashMap<>();
        String id = UUID.randomUUID().toString();
        data.storeDeliveries.put(id, new PaymentReceipt(actor, command, now, "RECEIVED_RECONCILE_IF_INTERRUPTED"));
        markDirty();
        long requiredSequence = snapshotSequence.get() + 1;
        flushBlocking();
        return writtenSequence.get() >= requiredSequence ? id : "";
    }

    public synchronized void finishStoreDelivery(String id, String outcome) {
        if (data.storeDeliveries == null) return;
        PaymentReceipt delivery = data.storeDeliveries.get(id);
        if (delivery == null) return;
        data.storeDeliveries.put(id, new PaymentReceipt(delivery.actor(), delivery.command(), delivery.confirmedAt(), outcome));
        markDirtyNow();
    }

    public synchronized Map<String, String> storeDeliveries() {
        Map<String, String> result = new LinkedHashMap<>();
        if (data.storeDeliveries != null) data.storeDeliveries.forEach((id, delivery) ->
                result.put(id, delivery.actor() + " | " + delivery.command() + " | " + delivery.outcome()));
        return Map.copyOf(result);
    }

    public synchronized void finishPayment(String reference, String outcome) {
        if (data.paymentReceipts == null) return;
        PaymentReceipt receipt = data.paymentReceipts.get(reference);
        if (receipt == null) return;
        data.paymentReceipts.put(reference, new PaymentReceipt(receipt.actor(), receipt.command(), receipt.confirmedAt(), outcome));
        markDirtyNow();
    }

    public synchronized Map<String, String> paymentReceipts() {
        Map<String, String> result = new LinkedHashMap<>();
        if (data.paymentReceipts != null) data.paymentReceipts.forEach((reference, receipt) ->
                result.put(reference, receipt.actor() + " | " + receipt.command() + " | " + receipt.outcome()));
        return Map.copyOf(result);
    }

    private record PaymentReceipt(String actor, String command, long confirmedAt, String outcome) { }

    private static PlayerAccount copy(PlayerAccount source) {
        PlayerAccount result = new PlayerAccount();
        result.uuid = source.uuid;
        result.playerName = source.playerName;
        result.canonicalName = source.canonicalName;
        result.passUntil = source.passUntil;
        result.rankLevel = source.rankLevel;
        result.rankPermanent = source.rankPermanent;
        result.tempRankLevel = source.tempRankLevel;
        result.rankGrantedAt = source.rankGrantedAt;
        result.lastGrantHours = source.lastGrantHours;
        result.rewardBoostMillis = source.rewardBoostMillis;
        result.boostCompensationIntent = source.boostCompensationIntent;
        result.rewardBoostReceipts = source.rewardBoostReceipts==null?new LinkedHashMap<>():new LinkedHashMap<>(source.rewardBoostReceipts);
        result.rewardBoostFractions = source.rewardBoostFractions == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source.rewardBoostFractions);
        result.trialConsumed = source.trialConsumed;
        result.trialGrantedAt = source.trialGrantedAt;
        result.trialUntil = source.trialUntil;
        result.lastGrantSource = source.lastGrantSource;
        result.lastGrantAt = source.lastGrantAt;
        result.lastGrantDays = source.lastGrantDays;
        result.passwordHash = source.passwordHash;
        result.registeredAt = source.registeredAt;
        result.totpSecret = source.totpSecret == null ? "" : source.totpSecret;
        result.totpEnabledAt = source.totpEnabledAt;
        result.lastTotpStep = source.lastTotpStep;
        result.lastAuthIp = source.lastAuthIp;
        result.lastAuthAt = source.lastAuthAt;
        result.totalPaidKopecks = source.totalPaidKopecks;
        result.paymentsCount = source.paymentsCount;
        result.lastPaymentAt = source.lastPaymentAt;
        result.ignoredPlayers = source.ignoredPlayers == null
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(source.ignoredPlayers);
        result.sessions = new ArrayList<>();
        if (source.sessions != null) {
            for (SessionEntry entry : source.sessions) {
                result.sessions.add(copySession(entry));
            }
        }
        result.expiryWarningsSent = source.expiryWarningsSent == null
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(source.expiryWarningsSent);
        result.entitlements = source.entitlements == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source.entitlements);
        result.entitlementPackages = new LinkedHashMap<>();
        if (source.entitlementPackages != null) {
            source.entitlementPackages.forEach((id, packages) -> {
                if (id != null && packages != null) {
                    result.entitlementPackages.put(id, new ArrayList<>(packages));
                }
            });
        }
        result.mute = source.mute == null ? null : copyMute(source.mute);
        return result;
    }

    private static SessionEntry copySession(SessionEntry source) {
        SessionEntry copy = new SessionEntry();
        copy.ip = source.ip;
        copy.uuid = source.uuid;
        copy.createdAt = source.createdAt;
        copy.lastSeenAt = source.lastSeenAt;
        copy.source = source.source;
        return copy;
    }

    private static MuteEntry copyMute(MuteEntry source) {
        MuteEntry copy = new MuteEntry();
        copy.until = source.until;
        copy.reason = source.reason;
        copy.author = source.author;
        copy.createdAt = source.createdAt;
        copy.playerName = source.playerName;
        return copy;
    }

    private static DonationRecord copyDonation(DonationRecord source) {
        DonationRecord copy = new DonationRecord();
        copy.id = source.id;
        copy.source = source.source;
        copy.donorName = source.donorName;
        copy.amountKopecks = source.amountKopecks;
        copy.amountRaw = source.amountRaw;
        copy.createdAt = source.createdAt;
        copy.status = source.status;
        copy.note = source.note;
        copy.decidedBy = source.decidedBy;
        copy.decidedAt = source.decidedAt;
        copy.grantedTo = source.grantedTo;
        copy.days = source.days;
        copy.suggestedName = source.suggestedName;
        copy.detectedAt = source.detectedAt;
        return copy;
    }

    /* ------------------------------------------------------------------ *
     *  Persisted model
     * ------------------------------------------------------------------ */

    /** One authenticating IP session of an account. */
    public static final class SessionEntry {
        public String ip = "";
        public String uuid = "";
        public long createdAt;
        public long lastSeenAt;
        public String source = "";

        public long ageMillis(long nowMillis) {
            return Math.max(0L, nowMillis - lastSeenAt);
        }
    }

    /** Failed-auth counter with a sliding window and an optional block deadline. */
    public static final class AttemptRecord {
        public int count;
        public long windowStart;
        public long blockedUntil;
        /** Most recent failure time for backoff; zero in pre-backoff-timestamp stores. */
        public long lastFailureAt;
        public String lastIp = "";
        public int totalFailures;

        public AttemptRecord copy() {
            AttemptRecord copy = new AttemptRecord();
            copy.count = count;
            copy.windowStart = windowStart;
            copy.blockedUntil = blockedUntil;
            copy.lastFailureAt = lastFailureAt;
            copy.lastIp = lastIp;
            copy.totalFailures = totalFailures;
            return copy;
        }
    }

    /** Chat mute of a player. */
    public static final class MuteEntry {
        public long until;
        public String reason = "";
        public String author = "";
        public long createdAt;
        public String playerName = "";

        public long remainingMillis(long nowMillis) {
            return Math.max(0L, until - nowMillis);
        }
    }

    /** One DonatePay transaction from the journal. */
    public static final class DonationRecord {
        public long id;
        public String donorName = "";
        /** Источник доната: donatepay (пусто/отсутствует у старых записей) или easydonate. */
        public String source = DONATION_SOURCE_DONATEPAY;
        public long amountKopecks;
        public String amountRaw = "";
        public long createdAt;
        public String status = DonationStatus.PENDING_REVIEW.name();
        public String note = "";
        public String decidedBy = "";
        public long decidedAt;
        public String grantedTo = "";
        public int days;
        public String suggestedName = "";
        public long detectedAt;

        public DonationStatus donationStatus() {
            return DonationStatus.parse(status);
        }

        public DonationRecord copy() {
            return copyDonation(this);
        }

        public String amountRubles() {
            long rubles = amountKopecks / 100;
            long kopecks = Math.abs(amountKopecks % 100);
            return kopecks == 0 ? Long.toString(rubles) : rubles + "." + (kopecks < 10 ? "0" + kopecks : kopecks);
        }
    }

    /** An account of a player: pass, credentials, 2FA, sessions, ignore list and mute. */
    public static final class PlayerAccount {
        public long rewardBoostMillis;
        private BoostIntent boostCompensationIntent;
        /** Идемпотентные игровые выдачи; не журнал оплаты и не платные права. */
        public Map<String,Integer> rewardBoostReceipts=new LinkedHashMap<>();
        public Map<String, Double> rewardBoostFractions = new LinkedHashMap<>();
        public String uuid = "";
        public String playerName = "";
        public String canonicalName = "";
        public long passUntil;
        /** Ступень донатного ранга: 0 — без ранга, 1..5 (1.4.167). */
        public int rankLevel;
        /** Ранг выдан навсегда: миграция с проходки или ручная выдача. */
        public boolean rankPermanent;
        /** Временная ступень выше постоянной (подписка поверх «навсегда»); 0 — нет. */
        public int tempRankLevel;
        /** Когда выдан текущий ранг (мс). */
        public long rankGrantedAt;
        public boolean trialConsumed;
        public long trialGrantedAt;
        public long trialUntil;
        public String lastGrantSource = "";
        public long lastGrantAt;
        public int lastGrantDays;
        /** 1.4.184: длительность последней награды в часах (награды больше не в сутках). */
        public int lastGrantHours;
        // In-memory only: restart invalidates all future web sessions.
        private transient long webSecurityRevision;
        // Stable account-scoped ID, unrelated to unverified observed Minecraft UUIDs.
        // Legacy accounts are deliberately left empty until an explicit migration.
        private String webAccountId = "";
        public String passwordHash = "";
        public long registeredAt;
        public String totpSecret = "";
        public long totpEnabledAt;
        public long lastTotpStep = -1;
        public String lastAuthIp = "";
        public long lastAuthAt;
        public boolean loginFrozen;
        public long loginFrozenAt;
        public Set<String> ignoredPlayers = new LinkedHashSet<>();
        public List<SessionEntry> sessions = new ArrayList<>();
        public Set<Long> expiryWarningsSent = new LinkedHashSet<>();
        public MuteEntry mute;
        public long totalPaidKopecks;
        public int paymentsCount;
        public long lastPaymentAt;
        /**
         * Купленные товары каталога: id товара → момент окончания (мс).
         *
         * <p>Поле появилось в 1.4.110; у старых файлов его нет, поэтому все методы
         * {@link RegistrationStore} проверяют карту на {@code null}.</p>
         */
        public Map<String, Long> entitlements = new LinkedHashMap<>();
        /** Независимые сроки оплаченных пакетов. Старый формат без поля читается как одно право. */
        public Map<String, java.util.List<Long>> entitlementPackages = new LinkedHashMap<>();

        public boolean isTrialOnly() {
            return trialGrantedAt > 0 && "trial".equals(lastGrantSource) && paymentsCount == 0;
        }

        /**
         * Ступень действующего ранга: 0 — ранга нет, 1..5 — лестница донатных рангов.
         *
         * <p>Аккаунты, созданные до 1.4.167, хранят только {@code passUntil}; для них
         * действующий срок считается первой ступенью — миграция поднимет их до
         * постоянного ранга, но даже без неё игрок не теряет оплаченное.</p>
         */
        public int effectiveRank(long nowMillis) {
            int permanent = rankPermanent ? Math.max(1, rankLevel) : 0;
            int temporary = 0;
            if (passUntil > nowMillis) {
                temporary = Math.max(1, tempRankLevel > 0 ? tempRankLevel : rankLevel);
            }
            return Math.max(permanent, temporary);
        }

        public boolean hasActivePass(long nowMillis) {
            return effectiveRank(nowMillis) > 0;
        }

        /** Есть ли действующий ранг (то же, что {@link #hasActivePass}, но по смыслу 1.4.167). */
        public boolean hasRank(long nowMillis) {
            return effectiveRank(nowMillis) > 0;
        }

        /**
         * Момент окончания ранга: {@code 0} — навсегда или ранга нет.
         *
         * <p>Постоянный ранг возвращает ноль даже если рядом остался старый
         * {@code passUntil}: «навсегда» важнее даты.</p>
         */
        public long rankUntilMillis() {
            return rankPermanent ? 0L : passUntil;
        }

        public boolean isRegistered() {
            return passwordHash != null && !passwordHash.isBlank();
        }

        public boolean isTotpEnabled() {
            return totpSecret != null && !totpSecret.isBlank();
        }
    }

    private static final class StoreData {
        private Map<String, PaymentReceipt> paymentReceipts = new LinkedHashMap<>();
        private Map<String, PaymentReceipt> storeDeliveries = new LinkedHashMap<>();
        int version;
        /** Версия схемы рангов: 1 — миграция с проходки выполнена (1.4.167). */
        int rankSchemaVersion;
        Map<String, PlayerAccount> accounts = new LinkedHashMap<>();
        Set<String> trialUsedUuids = new LinkedHashSet<>();
        Set<String> processedDonationIds = new LinkedHashSet<>();
        long donationCursor;
        boolean donationCursorInitialized;
        /** Курсоры опроса по источникам (donatepay живёт в старых полях — обратная совместимость). */
        Map<String, Long> donationCursorsBySource = new LinkedHashMap<>();
        Map<String, AttemptRecord> accountAttempts = new LinkedHashMap<>();
        Map<String, AttemptRecord> ipAttempts = new LinkedHashMap<>();
        List<DonationRecord> donations = new ArrayList<>();
        Map<String, String> paymentCodes = new LinkedHashMap<>();
        /** Сквозной счётчик продаж каталога: id в журнале отрицательные, чтобы не путать с донатами. */
        long shopSaleSequence;
    }
}
