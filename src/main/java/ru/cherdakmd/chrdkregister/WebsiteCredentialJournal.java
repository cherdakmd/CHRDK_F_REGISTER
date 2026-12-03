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
 * Website-only credential log. Not wired to the live plugin yet: lifecycle,
 * authorization and safe recovery must be integrated before installation.
 * Stores website-only hashes; callers must never supply game credentials.
 * Checksums are not an anti-rollback anchor.
 */
final class WebsiteCredentialJournal implements AutoCloseable {
    private static final String HEADER="CHRDK-WEBSITE-CREDENTIALS-1\n";
    private static final int MAX_BYTES=4*1024*1024;
    private static final byte[] PENDING="CHRDK-WEBSITE-WRITE-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final String HASH_FORMAT="website_pbkdf2_sha256\\$600000\\$[A-Za-z0-9_-]{22}\\$[A-Za-z0-9_-]{43}";
    /** A healthy journal is temporarily unavailable while a write is pending. */
    static final class WriteInProgressException extends IOException {
        WriteInProgressException() { super("Credential write in progress"); }
    }
    record Entry(UUID accountId,String name,String hash) {
        @Override public String toString() { return "WebsiteCredentialEntry[redacted]"; }
    }
    private final Path file,pendingFile,recoveryFile;
    private final Object fileKey;
    private final FileChannel channel;
    private final FileLock lock;
    private final Map<String,Entry> entries=new HashMap<>();
    private long sequence,expectedSize;
    private byte[] expectedBytes;
    private String previous="0".repeat(64);
    private boolean closed,poisoned,pending;
    private Object pendingKey;

    static WebsiteCredentialJournal createNew(Path directory) throws IOException {
        return new WebsiteCredentialJournal(directory,true);
    }
    static WebsiteCredentialJournal openExisting(Path directory) throws IOException {
        return new WebsiteCredentialJournal(directory,false);
    }
    private WebsiteCredentialJournal(Path directory,boolean create) throws IOException {
        Path dir=directory.toAbsolutePath().normalize();
        if (create) Files.createDirectories(dir);
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Credential directory unavailable");
        restrict(dir,true);
        file=dir.resolve("website-credentials.log"); pendingFile=dir.resolve("website-write.pending");
        recoveryFile=dir.resolve("website-recovery.pending");
        FileChannel opened=null; FileLock acquired=null;
        try {
            requireAbsent(recoveryFile); requireNoPendingMarker();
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
        ensureUsable(); if (pending) throw new WriteInProgressException();
        return Map.copyOf(entries);
    }
    /** Force hashed credential before reporting success. Run off the game thread. */
    synchronized void put(UUID accountId,String name,String hash) throws IOException {
        ensureUsable(); if (pending) throw new IOException("Credential write in progress");
        putInternal(accountId,name,hash);
    }
    /** A name belongs to another identity; no pending marker or record was created. */
    static final class NameConflictException extends IOException {
        NameConflictException() { super("Credential name already bound"); }
    }
    /**
     * Check the prospective name and create the pending marker under one journal
     * lock. A known conflict is rejected before durable intent, so it cannot
     * interrupt unrelated identities. This does not authorize a name transfer.
     */
    synchronized void beginPendingWriteFor(UUID accountId,String name,String hash) throws IOException {
        ensureUsable();
        if (pending) throw new IOException("Credential write in progress");
        Entry entry=validated(accountId,name,hash);
        Entry old=entries.get(entry.name());
        if (old!=null && !old.accountId().equals(accountId)) throw new NameConflictException();
        beginPendingWrite();
    }
    /** Durable intent. An incomplete write prevents subsequent open. */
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
            throw new IOException("Cannot begin credential write",error);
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
            throw new IOException("Cannot finish credential write",error);
        }
    }
    private static void requireAbsent(Path path) throws IOException {
        try {
            Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            throw new IOException("Unfinished credential operation requires review");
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
            byte[] next=java.util.Arrays.copyOf(expectedBytes,expectedBytes.length+line.length);
            System.arraycopy(line,0,next,expectedBytes.length,line.length); expectedBytes=next;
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
        expectedSize=size; expectedBytes=bytes.array();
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
            if (!attrs.isRegularFile() || !fileKey.equals(attrs.fileKey()) || attrs.size()!=expectedSize || channel.size()!=expectedSize
                    || expectedBytes==null || expectedBytes.length!=expectedSize)
                throw new IOException("Credential journal changed");
            var buffer=ByteBuffer.allocate(8192); int offset=0;
            while (offset<expectedBytes.length) {
                buffer.clear(); buffer.limit(Math.min(buffer.capacity(),expectedBytes.length-offset));
                int count=channel.read(buffer,offset);
                if (count<=0) throw new IOException("Credential journal truncated");
                for (int i=0;i<count;i++) if (buffer.get(i)!=expectedBytes[offset+i]) throw new IOException("Credential journal changed");
                offset+=count;
            }
            attrs=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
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
