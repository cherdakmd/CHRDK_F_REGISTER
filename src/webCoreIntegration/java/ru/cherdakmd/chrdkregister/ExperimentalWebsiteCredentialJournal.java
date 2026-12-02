package ru.cherdakmd.chrdkregister;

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
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Isolated test-only persistence prototype, never installed in a plugin.
 * Checksums detect malformed or partial records, NOT malicious changes or a
 * clean rollback of the file. No automatic repair or compaction is performed.
 */
final class ExperimentalWebsiteCredentialJournal implements AutoCloseable {
    private static final String HEADER="CHRDK-WEBSITE-CREDENTIALS-TEST-2\n";
    private static final int MAX_BYTES=4*1024*1024;
    private static final byte[] PENDING="CHRDK-WEBSITE-WRITE-TEST-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RECOVER="CHRDK-WEBSITE-REVOKE-ALL-TEST-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final String HASH_FORMAT="website_pbkdf2_sha256\\$600000\\$[A-Za-z0-9_-]{22}\\$[A-Za-z0-9_-]{43}";
    record Entry(UUID accountId,String name,String hash) {
        @Override public String toString() { return "WebsiteCredentialEntry[redacted]"; }
    }
    private final Path file,pendingFile,recoveryFile;
    private final Object fileKey;
    private final FileChannel channel;
    private final FileLock lock;
    private final Map<String,Entry> entries=new HashMap<>();
    private long sequence,expectedSize;
    private String previous="0".repeat(64);
    private boolean closed,poisoned,pending;
    private Object pendingKey;

    static ExperimentalWebsiteCredentialJournal createNew(Path directory) throws IOException {
        return new ExperimentalWebsiteCredentialJournal(directory,true);
    }
    static ExperimentalWebsiteCredentialJournal openExisting(Path directory) throws IOException {
        return new ExperimentalWebsiteCredentialJournal(directory,false);
    }
    private ExperimentalWebsiteCredentialJournal(Path directory,boolean create) throws IOException {
        Path dir=directory.toAbsolutePath().normalize();
        if (create) Files.createDirectories(dir);
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Credential directory unavailable");
        restrict(dir,true);
        file=dir.resolve("website-credentials.log"); pendingFile=dir.resolve("website-write.pending");
        recoveryFile=dir.resolve("website-recovery.pending");
        FileChannel opened=null; FileLock acquired=null;
        try {
            requireAbsent(recoveryFile);
            if (create) {
                try { Files.createFile(file,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
                catch (UnsupportedOperationException ignored) { Files.createFile(file); }
            }
            var initial=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!initial.isRegularFile() || initial.fileKey()==null) throw new IOException("Credential file identity unavailable");
            opened=FileChannel.open(file,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            var current=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!current.isRegularFile() || !initial.fileKey().equals(current.fileKey()))
                throw new IOException("Credential file changed during open");
            fileKey=initial.fileKey();
            restrict(file,false);
            try { acquired=opened.tryLock(); } catch (OverlappingFileLockException e) { throw new IOException("Credential journal already open",e); }
            if (acquired==null) throw new IOException("Credential journal already open");
            requireAbsent(recoveryFile); requireNoPendingMarker();
            if (create) {
                writeFully(opened,ByteBuffer.wrap(HEADER.getBytes(StandardCharsets.US_ASCII)));
                opened.force(true);
                try (var parent=FileChannel.open(dir,StandardOpenOption.READ)) { parent.force(true); }
            }
            channel=opened; lock=acquired; load();
        } catch (IOException | RuntimeException failure) {
            if (acquired!=null) try { acquired.release(); } catch (IOException e) { failure.addSuppressed(e); }
            if (opened!=null) try { opened.close(); } catch (IOException e) { failure.addSuppressed(e); }
            throw failure;
        }
    }
    synchronized Map<String,Entry> snapshot() throws IOException {
        ensureUsable(); if (pending) throw new IOException("Credential write in progress");
        return Map.copyOf(entries);
    }
    /** Force hashed credential before reporting success. Run off the game thread. */
    synchronized void put(UUID accountId,String name,String hash) throws IOException {
        ensureUsable(); if (pending) throw new IOException("Credential write in progress");
        putInternal(accountId,name,hash);
    }
    /** Test-only durable intent. An incomplete write prevents subsequent open. */
    synchronized void beginPendingWrite() throws IOException {
        ensureUsable();
        if (pending) throw new IOException("Credential write in progress");
        try {
            requireNoPendingMarker();
            try { Files.createFile(pendingFile,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
            catch (UnsupportedOperationException ignored) { Files.createFile(pendingFile); }
            var initial=Files.readAttributes(pendingFile,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!initial.isRegularFile() || initial.fileKey()==null) throw new IOException("Pending marker identity unavailable");
            try (var marker=FileChannel.open(pendingFile,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                writeFully(marker,ByteBuffer.wrap(PENDING)); marker.force(true);
            }
            try (var directory=FileChannel.open(pendingFile.getParent(),StandardOpenOption.READ)) { directory.force(true); }
            pendingKey=initial.fileKey(); pending=true;
            verifyPendingMarker();
        } catch (IOException | RuntimeException error) {
            poisoned=true;
            if (error instanceof IOException e) throw e;
            throw new IOException("Cannot begin test credential write",error);
        }
    }
    synchronized void putPending(UUID accountId,String name,String hash) throws IOException {
        ensureUsable(); if (!pending) throw new IOException("No credential write reserved");
        putInternal(accountId,name,hash);
    }
    synchronized void finishPendingWrite() throws IOException {
        ensureUsable(); if (!pending) throw new IOException("No credential write reserved");
        try {
            Files.delete(pendingFile);
            try (var directory=FileChannel.open(pendingFile.getParent(),StandardOpenOption.READ)) { directory.force(true); }
            pending=false; pendingKey=null;
        } catch (IOException | RuntimeException error) {
            poisoned=true;
            if (error instanceof IOException e) throw e;
            throw new IOException("Cannot finish test credential write",error);
        }
    }
    private static void requireAbsent(Path path) throws IOException {
        try {
            Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            throw new IOException("Unfinished test credential operation requires review");
        } catch (java.nio.file.NoSuchFileException absent) { /* only a proven absent path permits open */ }
    }
    private void requireNoPendingMarker() throws IOException { requireAbsent(pendingFile); }
    private void verifyPendingMarker() throws IOException {
        var attrs=Files.readAttributes(pendingFile,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || pendingKey==null || !pendingKey.equals(attrs.fileKey()) || attrs.size()!=PENDING.length)
            throw new IOException("Pending marker changed");
        try (var in=Files.newInputStream(pendingFile,LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(in.readNBytes(PENDING.length+1),PENDING)) throw new IOException("Pending marker changed");
        }
    }
    private void putInternal(UUID accountId,String name,String hash) throws IOException {
        Entry entry=validated(accountId,name,hash);
        Entry old=entries.get(entry.name());
        if (old!=null && !old.accountId().equals(accountId)) throw new IOException("Name already bound");
        String body=(sequence+1)+"|"+accountId+"|"+entry.name()+"|"+hash+"|"+previous;
        String digest=digest(body); byte[] line=(body+"|"+digest+"\n").getBytes(StandardCharsets.US_ASCII);
        try {
            if (expectedSize>MAX_BYTES-line.length) throw new IOException("Credential journal capacity reached");
            channel.position(expectedSize); writeFully(channel,ByteBuffer.wrap(line)); channel.force(true);
            expectedSize+=line.length; sequence++; previous=digest; apply(entry);
        } catch (IOException | RuntimeException failure) {
            poisoned=true;
            if (failure instanceof IOException e) throw e;
            throw new IOException("Credential journal write failed",failure);
        }
    }
    private void load() throws IOException {
        long size=channel.size();
        if (size<HEADER.length() || size>MAX_BYTES) throw new IOException("Invalid credential journal size");
        ByteBuffer bytes=ByteBuffer.allocate((int)size); channel.position(0);
        while (bytes.hasRemaining()) if (channel.read(bytes)<=0) throw new IOException("Truncated credential journal");
        String text=new String(bytes.array(),StandardCharsets.US_ASCII);
        if (!text.startsWith(HEADER) || !text.endsWith("\n")) throw new IOException("Invalid credential journal header or tail");
        String[] lines=text.substring(HEADER.length()).split("\n",-1);
        for (int i=0;i<lines.length-1;i++) {
            String[] fields=lines[i].split("\\|",-1);
            if (fields.length!=6 || !fields[0].equals(Long.toString(sequence+1)) || !fields[4].equals(previous)
                    || !fields[5].matches("[0-9a-f]{64}")) throw new IOException("Invalid credential record");
            String body=String.join("|",fields[0],fields[1],fields[2],fields[3],fields[4]);
            if (!MessageDigest.isEqual(digest(body).getBytes(StandardCharsets.US_ASCII),fields[5].getBytes(StandardCharsets.US_ASCII)))
                throw new IOException("Credential record checksum mismatch");
            UUID id;
            try { id=UUID.fromString(fields[1]); } catch (IllegalArgumentException e) { throw new IOException("Invalid credential identity",e); }
            if (!id.toString().equals(fields[1])) throw new IOException("Invalid credential identity");
            Entry entry=validated(id,fields[2],fields[3]);
            Entry old=entries.get(entry.name());
            if (old!=null && !old.accountId().equals(id)) throw new IOException("Credential name collision");
            apply(entry); sequence++; previous=fields[5];
        }
        expectedSize=size;
    }
    private void apply(Entry entry) {
        entries.entrySet().removeIf(item -> item.getValue().accountId().equals(entry.accountId()));
        entries.put(entry.name(),entry);
    }
    private static Entry validated(UUID id,String name,String hash) throws IOException {
        if (id==null || id.version()!=4 || name==null || !name.matches("[A-Za-z0-9_]{1,16}")
                || hash==null || !hash.matches(HASH_FORMAT)) throw new IOException("Invalid credential record");
        return new Entry(id,name.toLowerCase(Locale.ROOT),hash);
    }
    private void ensureUsable() throws IOException {
        try {
            if (closed || poisoned || !channel.isOpen() || !lock.isValid()) throw new IOException("Credential journal unavailable");
            var attrs=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || !fileKey.equals(attrs.fileKey()) || attrs.size()!=expectedSize || channel.size()!=expectedSize)
                throw new IOException("Credential journal changed");
            requireAbsent(recoveryFile);
            if (pending) verifyPendingMarker(); else requireNoPendingMarker();
        } catch (IOException | RuntimeException failure) {
            poisoned=true;
            if (failure instanceof IOException e) throw e;
            throw new IOException("Credential journal unavailable",failure);
        }
    }
    /**
     * DESTRUCTIVE, test-only rehearsal: revoke ALL site credentials after an
     * interrupted write or explicitly selected rollback. Only while every test
     * service is stopped. No game, forum, backup or real server is touched.
     * An interrupted reset remains guarded and can be repeated. Not a production
     * recovery protocol: external rollback, marker loss and panel lifecycle are
     * not protected. Never call this with real account data.
     */
    static void revokeAllForRecoveryTest(Path directory,java.util.function.Consumer<String> hook) throws IOException {
        java.util.Objects.requireNonNull(hook);
        Path dir=directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Test directory unavailable");
        Path file=dir.resolve("website-credentials.log"), pending=dir.resolve("website-write.pending");
        Path recovery=dir.resolve("website-recovery.pending");
        var attrs=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.fileKey()==null) throw new IOException("Test journal identity unavailable");
        try (var channel=FileChannel.open(file,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            FileLock acquired;
            try { acquired=channel.tryLock(); } catch (OverlappingFileLockException e) { throw new IOException("Test journal is in use",e); }
            if (acquired==null) throw new IOException("Test journal is in use");
            try (acquired) {
                requireSameFile(file,attrs.fileKey());
                boolean existing=existsNoFollow(recovery);
                if (existsNoFollow(pending) && !Files.isRegularFile(pending,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Invalid pending test write");
                if (existing) verifyRecoveryMarker(recovery);
                else {
                    // A fresh reset only accepts an existing test journal header.
                    ByteBuffer header=ByteBuffer.allocate(HEADER.length()); channel.position(0);
                    while (header.hasRemaining()) if (channel.read(header)<=0) throw new IOException("Invalid test journal header");
                    if (!java.util.Arrays.equals(header.array(),HEADER.getBytes(StandardCharsets.US_ASCII)))
                        throw new IOException("Invalid test journal header");
                    try { Files.createFile(recovery,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
                    catch (UnsupportedOperationException ignored) { Files.createFile(recovery); }
                    try (var marker=FileChannel.open(recovery,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                        writeFully(marker,ByteBuffer.wrap(RECOVER)); marker.force(true);
                    }
                    forceDirectory(dir); verifyRecoveryMarker(recovery);
                }
                hook.accept("guarded");
                requireSameFile(file,attrs.fileKey()); verifyRecoveryMarker(recovery);
                channel.truncate(0); hook.accept("truncated");
                channel.position(0); writeFully(channel,ByteBuffer.wrap(HEADER.getBytes(StandardCharsets.US_ASCII)));
                hook.accept("header-written"); channel.force(true); hook.accept("journal-forced");
                requireSameFile(file,attrs.fileKey()); verifyRecoveryMarker(recovery);
                if (existsNoFollow(pending)) {
                    if (!Files.isRegularFile(pending,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid pending test write");
                    Files.delete(pending); forceDirectory(dir);
                }
                hook.accept("write-marker-removed");
                requireSameFile(file,attrs.fileKey()); verifyRecoveryMarker(recovery);
                Files.delete(recovery); forceDirectory(dir); hook.accept("complete");
            }
        }
    }
    private static boolean existsNoFollow(Path path) throws IOException {
        try { Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); return true; }
        catch (java.nio.file.NoSuchFileException absent) { return false; }
    }
    private static void requireSameFile(Path file,Object key) throws IOException {
        var attrs=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || !key.equals(attrs.fileKey())) throw new IOException("Test journal changed");
    }
    private static void verifyRecoveryMarker(Path marker) throws IOException {
        var attrs=Files.readAttributes(marker,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size()!=RECOVER.length) throw new IOException("Invalid test recovery marker");
        try (var input=Files.newInputStream(marker,LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(input.readNBytes(RECOVER.length+1),RECOVER)) throw new IOException("Invalid test recovery marker");
        }
    }
    private static void forceDirectory(Path dir) throws IOException {
        try (var parent=FileChannel.open(dir,StandardOpenOption.READ)) { parent.force(true); }
    }
    private static void writeFully(FileChannel channel,ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) if (channel.write(bytes)<=0) throw new IOException("Incomplete credential write");
    }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static void restrict(Path path,boolean dir) throws IOException {
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException ignored) { }
    }
    @Override public synchronized void close() throws IOException {
        if (!closed) { closed=true; try { lock.release(); } finally { channel.close(); } }
    }
}
