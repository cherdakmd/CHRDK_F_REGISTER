package ru.cherdakmd.chrdkregister;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Objects;

/**
 * Experimental bootstrap for isolated tests. This class is NOT called by the
 * plugin lifecycle. A real integration must decide independently whether a
 * journal is required and fail startup when it is missing; never silently call
 * provision() as a recovery strategy. Protect and back up all files together.
 */
final class TotpReplayBootstrap implements Closeable {
    private static final String READY = "CHRDK-TOTP-REPLAY-READY-1\n";
    private static final String MARKER = "totp-replay.ready";
    private final TotpReplayJournal journal;
    private TotpReplayBootstrap(TotpReplayJournal journal) { this.journal=journal; }

    /** Explicit one-time provisioning; never overwrite existing or partial data. */
    static TotpReplayBootstrap provision(RegistrationStore store, Path directory) throws IOException {
        Objects.requireNonNull(store); Objects.requireNonNull(directory);
        synchronized (store) {
            Path dir=directory.toAbsolutePath().normalize();
            if (Files.exists(dir.resolve(MARKER), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Replay marker already exists");
            TotpReplayJournal journal=TotpReplayJournal.createNew(dir);
            try {
                store.seedExperimentalTotpReplayJournal(journal);
                writeMarker(dir);
                store.installExperimentalTotpReplayGuard(journal);
                return new TotpReplayBootstrap(journal);
            } catch (IOException | RuntimeException error) {
                try { journal.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
                // Partial files deliberately remain. Recovery must be manual.
                throw error;
            }
        }
    }
    /** Open only an already completed migration; no implicit initialization. */
    static TotpReplayBootstrap openRequired(RegistrationStore store, Path directory) throws IOException {
        Objects.requireNonNull(store); Objects.requireNonNull(directory);
        synchronized (store) {
            Path dir=directory.toAbsolutePath().normalize();
            if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Replay directory unavailable");
            Path marker=dir.resolve(MARKER);
            if (!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Replay marker unavailable");
            byte[] bytes;
            try (var input=Files.newInputStream(marker,LinkOption.NOFOLLOW_LINKS)) { bytes=input.readNBytes(65); }
            if (!Arrays.equals(bytes, READY.getBytes(StandardCharsets.US_ASCII))) throw new IOException("Replay migration incomplete");
            TotpReplayJournal journal=TotpReplayJournal.openExisting(dir);
            try {
                store.installExperimentalTotpReplayGuard(journal);
                return new TotpReplayBootstrap(journal);
            } catch (IOException | RuntimeException error) {
                try { journal.close(); } catch (IOException suppressed) { error.addSuppressed(suppressed); }
                throw error;
            }
        }
    }
    private static void writeMarker(Path dir) throws IOException {
        Path marker=dir.resolve(MARKER);
        try { Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException unavailable) { Files.createFile(marker); }
        try (var channel=FileChannel.open(marker,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer data=ByteBuffer.wrap(READY.getBytes(StandardCharsets.US_ASCII));
            while (data.hasRemaining()) if (channel.write(data) <= 0) throw new IOException("Incomplete marker write");
            channel.force(true);
        }
        try (var parent=FileChannel.open(dir,StandardOpenOption.READ)) { parent.force(true); }
    }
    @Override public void close() throws IOException { journal.close(); }
}
