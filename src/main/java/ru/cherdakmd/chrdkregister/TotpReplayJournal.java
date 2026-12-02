package ru.cherdakmd.chrdkregister;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Experimental durable high-water journal for TOTP steps. Not wired to login.
 * No password, code or TOTP secret is written. The UUID digest is pseudonymous,
 * not anonymous; secure the directory and backups like other account data.
 *
 * Open an existing journal, never silently create one on missing/corrupt data.
 * Creating a journal is a separate explicit provisioning operation; a future
 * integration must import existing high-water marks and coordinate backups,
 * account identity, reenrollment and ALL game/web verification paths first.
 */
final class TotpReplayJournal implements Closeable {
    private static final String HEADER = "CHRDK-TOTP-REPLAY-1\n";
    private static final int DEFAULT_MAX_BYTES = 8 * 1024 * 1024;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private final Path file;
    private final Object fileKey;
    private final FileChannel channel;
    private final FileLock lock;
    private final int maxBytes;
    private final JournalWriter writer;
    private final Map<String, Long> highWater = new HashMap<>();
    private volatile boolean closed, poisoned;
    private byte[] expected;

    @FunctionalInterface interface JournalWriter { void write(FileChannel channel, ByteBuffer data) throws IOException; }

    static TotpReplayJournal createNew(Path directory) throws IOException {
        return new TotpReplayJournal(directory, true, DEFAULT_MAX_BYTES, TotpReplayJournal::writeFully);
    }
    static TotpReplayJournal openExisting(Path directory) throws IOException {
        return new TotpReplayJournal(directory, false, DEFAULT_MAX_BYTES, TotpReplayJournal::writeFully);
    }
    // Package-private injection for capacity and write-failure tests only.
    TotpReplayJournal(Path directory, boolean create, int maxBytes, JournalWriter writer) throws IOException {
        Objects.requireNonNull(directory); Objects.requireNonNull(writer);
        if (maxBytes < 256 || maxBytes > DEFAULT_MAX_BYTES) throw new IllegalArgumentException("Invalid journal size");
        this.maxBytes=maxBytes; this.writer=writer;
        Path dir=directory.toAbsolutePath().normalize();
        if (create) Files.createDirectories(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid journal directory");
        restrict(dir, true);
        file=dir.resolve("totp-replay.log");
        boolean created=false;
        FileChannel opened=null; FileLock acquired=null;
        try {
            if (create) {
                try {
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                } catch (UnsupportedOperationException unsupported) { Files.createFile(file); }
                created=true;
            }
            // The parent directory must be controlled by the operator, not by untrusted users.
            var initial=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!initial.isRegularFile() || initial.fileKey()==null) throw new IOException("Replay journal identity unavailable");
            // NOFOLLOW_LINKS prevents a journal-file symlink from redirecting the write.
            opened=FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            var current=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!current.isRegularFile() || !initial.fileKey().equals(current.fileKey()))
                throw new IOException("Replay journal changed during open");
            fileKey=initial.fileKey();
            restrict(file, false);
            try { acquired=opened.tryLock(); }
            catch (OverlappingFileLockException e) { throw new IOException("Replay journal already open", e); }
            if (acquired == null) throw new IOException("Replay journal already open");
            if (created) {
                writeFully(opened, ByteBuffer.wrap(HEADER.getBytes(StandardCharsets.US_ASCII)));
                opened.force(true);
                // A directory fsync makes initial file creation durable where supported.
                try (FileChannel parent=FileChannel.open(dir, StandardOpenOption.READ)) { parent.force(true); }
            }
            this.channel=opened; this.lock=acquired;
            load();
        } catch (IOException | RuntimeException e) {
            if (acquired != null) try { acquired.release(); } catch (IOException suppressed) { e.addSuppressed(suppressed); }
            if (opened != null) try { opened.close(); } catch (IOException suppressed) { e.addSuppressed(suppressed); }
            // Do not delete a newly created but uncertain file: recovery must be explicit.
            throw e;
        }
    }
    synchronized long lastUsed(UUID accountId) throws IOException {
        ensureUsable(); Objects.requireNonNull(accountId);
        return highWater.getOrDefault(accountKey(accountId), -1L);
    }
    /**
     * Reserve a verified step only if newer than the durable high-water mark.
     * A successful return follows a complete write and fsync. The caller MUST
     * verify password and TOTP and serialize all channels for the same account.
     */
    synchronized boolean advance(UUID accountId, long step) throws IOException {
        ensureUsable(); Objects.requireNonNull(accountId);
        if (step < 0) throw new IllegalArgumentException("Invalid TOTP step");
        String key=accountKey(accountId);
        if (step <= highWater.getOrDefault(key, -1L)) return false;
        String data=key+"|"+step;
        byte[] line=(data+"|"+sha256(data)+"\n").getBytes(StandardCharsets.US_ASCII);
        long position;
        try {
            position=channel.size();
            if (position > maxBytes - line.length) throw new IOException("Replay journal capacity reached");
            channel.position(position);
            ByteBuffer buffer=ByteBuffer.wrap(line);
            writer.write(channel, buffer);
            if (buffer.hasRemaining() || channel.position() != position + line.length) throw new IOException("Incomplete replay journal write");
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            poisoned=true;
            if (e instanceof IOException ioe) throw ioe;
            throw new IOException("Replay journal write failed", e);
        }
        byte[] next=java.util.Arrays.copyOf(expected,expected.length+line.length);
        System.arraycopy(line,0,next,expected.length,line.length);
        expected=next; highWater.put(key, step);
        return true;
    }
    private void load() throws IOException {
        long size=channel.size();
        if (size < HEADER.length() || size > maxBytes) throw new IOException("Invalid replay journal size");
        ByteBuffer bytes=ByteBuffer.allocate((int)size); channel.position(0);
        while (bytes.hasRemaining()) if (channel.read(bytes) <= 0) throw new IOException("Truncated replay journal");
        String data=new String(bytes.array(), StandardCharsets.US_ASCII);
        if (!data.startsWith(HEADER) || !data.endsWith("\n")) throw new IOException("Invalid replay journal header or tail");
        String[] lines = data.substring(HEADER.length()).split("\n", -1);
        for (int i=0; i<lines.length-1; i++) {
            String line=lines[i];
            if (line.isEmpty()) throw new IOException("Empty replay journal record");
            String[] parts=line.split("\\|", -1);
            if (parts.length != 3 || !HASH.matcher(parts[0]).matches() || !HASH.matcher(parts[2]).matches()) throw new IOException("Malformed replay journal");
            long step;
            try { step=Long.parseLong(parts[1]); } catch (NumberFormatException e) { throw new IOException("Invalid replay step", e); }
            if (step < 0 || !Long.toString(step).equals(parts[1]) || !sha256(parts[0]+"|"+parts[1]).equals(parts[2])
                    || step <= highWater.getOrDefault(parts[0], -1L)) throw new IOException("Invalid replay journal sequence");
            highWater.put(parts[0], step);
        }
        expected=bytes.array(); channel.position(size);
    }
    private static void writeFully(FileChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) if (channel.write(data) <= 0) throw new IOException("Incomplete journal write");
    }
    private static String accountKey(UUID id) { return sha256("CHRDK-TOTP-REPLAY-1|"+id); }
    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    private static void restrict(Path path, boolean directory) throws IOException {
        try {
            Set<PosixFilePermission> mode=PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------");
            Files.setPosixFilePermissions(path, mode);
        } catch (UnsupportedOperationException ignored) { /* operator must secure ACLs on non-POSIX */ }
    }
    private void ensureUsable() throws IOException {
        try {
            if (closed || poisoned || !channel.isOpen() || !lock.isValid()) throw new IOException("Replay journal unavailable");
            verifyFileIdentityAndSize();
            // Experimental fail-closed integrity check: compare the open file with
            // the last loaded/forced bytes. This can be slow and is not an atomic
            // fence against a process modifying the file after this check.
            var buffer=ByteBuffer.allocate(8192); int offset=0;
            while (offset<expected.length) {
                buffer.clear(); buffer.limit(Math.min(buffer.capacity(),expected.length-offset));
                int count=channel.read(buffer,offset);
                if (count<=0) throw new IOException("Replay journal truncated");
                for (int i=0;i<count;i++) if (buffer.get(i)!=expected[offset+i]) throw new IOException("Replay journal changed");
                offset+=count;
            }
            verifyFileIdentityAndSize();
        } catch (IOException | RuntimeException failure) {
            poisoned=true;
            if (failure instanceof IOException e) throw e;
            throw new IOException("Replay journal unavailable",failure);
        }
    }
    private void verifyFileIdentityAndSize() throws IOException {
        var attrs=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || !fileKey.equals(attrs.fileKey()) || expected==null
                || attrs.size()!=expected.length || channel.size()!=expected.length)
            throw new IOException("Replay journal changed");
    }
    // In-memory status only, for isolated split-check experiments. It does not
    // establish on-disk health, prevent concurrent close, or authorize access.
    boolean experimentalLocallyOpen() { return !closed && !poisoned; }
    @Override public synchronized void close() throws IOException {
        if (!closed) { closed=true; try { lock.release(); } finally { channel.close(); } }
    }
}
