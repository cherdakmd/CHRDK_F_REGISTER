package ru.cherdakmd.chrdkregister;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Durable checkpoint of account security state for a future Core/web lifecycle.
 * The checkpoint is written BEFORE an accepted game-side security change. If a
 * crash leaves Core's data behind it, reopening rejects the mismatch rather than
 * reviving the old credential on the website. No passwords, hashes, TOTP secrets
 * or account names are stored in plaintext; the digests remain sensitive.
 *
 * This is not registered by the plugin lifecycle yet. Checksums do not detect a
 * coordinated rollback of both Core and this checkpoint. The calling thread does
 * synchronous disk I/O: production needs an asynchronous game command lifecycle.
 */
final class WebSecurityStateJournal implements AutoCloseable {
    private static final byte[] MAGIC="CHRDK-WEB-SECURITY-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] READY="CHRDK-WEB-SECURITY-READY-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_ACCOUNTS=50_000, MAX_BYTES=4_000_000;
    private final Path directory, file, marker;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private Map<String,String> state;
    private long sequence;
    private byte[] expectedDisk;
    private volatile boolean poisoned, closed;

    static WebSecurityStateJournal provision(Path path,Map<String,String> initial) throws IOException {
        return new WebSecurityStateJournal(path,true,initial);
    }
    static WebSecurityStateJournal openRequired(Path path) throws IOException {
        return new WebSecurityStateJournal(path,false,null);
    }
    private WebSecurityStateJournal(Path path,boolean create,Map<String,String> initial) throws IOException {
        Objects.requireNonNull(path);
        directory=path.toAbsolutePath().normalize();
        if (create) Files.createDirectories(directory);
        if (!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Security checkpoint directory unavailable");
        restrict(directory,true);
        file=directory.resolve("security-state.bin"); marker=directory.resolve("security-state.ready");
        var lockPath=directory.resolve("security-state.lock");
        if (Files.exists(lockPath,LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(lockPath,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Security checkpoint lock unavailable");
        FileChannel acquiredChannel=null; FileLock acquiredLock=null;
        try {
            acquiredChannel=FileChannel.open(lockPath,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            restrict(lockPath,false);
            try { acquiredLock=acquiredChannel.tryLock(); }
            catch (OverlappingFileLockException e) { throw new IOException("Security checkpoint already in use",e); }
            if (acquiredLock==null) throw new IOException("Security checkpoint already in use");
            lockChannel=acquiredChannel; lock=acquiredLock;
            if (create) {
                // Partial or old files are never automatically overwritten.
                if (Files.exists(file,LinkOption.NOFOLLOW_LINKS) || Files.exists(marker,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Security checkpoint already exists or provisioning was interrupted");
                state=checked(initial); sequence=1;
                expectedDisk=encode(state,sequence);
                writeInitial(expectedDisk);
                writeReady();
            } else {
                if (!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)
                        || !Arrays.equals(readBounded(marker,READY.length),READY)) throw new IOException("Security checkpoint marker unavailable");
                expectedDisk=readBounded(file,MAX_BYTES);
                decode(expectedDisk);
            }
        } catch (IOException | RuntimeException e) {
            if (acquiredLock!=null) try { acquiredLock.release(); } catch (IOException suppressed) { e.addSuppressed(suppressed); }
            if (acquiredChannel!=null) try { acquiredChannel.close(); } catch (IOException suppressed) { e.addSuppressed(suppressed); }
            throw e;
        }
    }
    synchronized boolean matches(Map<String,String> expected) throws IOException {
        ensureUsable(); return state.equals(checked(expected));
    }
    synchronized boolean matchesAccount(String key,String fingerprint) throws IOException {
        ensureUsable(); validateDigest(key); validateDigest(fingerprint);
        return fingerprint.equals(state.get(key));
    }
    /** Writes one account's proposed state before mutating in-memory Core credentials. */
    synchronized void record(String key,String fingerprint) throws IOException {
        ensureUsable(); validateDigest(key);
        if (fingerprint!=null) validateDigest(fingerprint);
        var next=new TreeMap<>(state);
        if (fingerprint==null) next.remove(key); else next.put(key,fingerprint);
        if (next.size()>MAX_ACCOUNTS || sequence==Long.MAX_VALUE) throw new IOException("Security checkpoint capacity reached");
        if (next.equals(state)) return;
        byte[] bytes=encode(next,sequence+1); Path temp=null;
        try {
            try {
                temp=Files.createTempFile(directory,".security-state-",".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } catch (UnsupportedOperationException unavailable) {
                temp=Files.createTempFile(directory,".security-state-",".tmp");
            }
            restrict(temp,false);
            try (var channel=FileChannel.open(temp,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS)) {
                writeFully(channel,bytes); channel.force(true);
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            forceDirectory();
            state=Map.copyOf(next); sequence++; expectedDisk=bytes;
        } catch (IOException | RuntimeException e) {
            poisoned=true;
            if (e instanceof IOException io) throw io;
            throw new IOException("Security checkpoint update failed",e);
        } finally {
            if (temp!=null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
    }
    synchronized void poison() { poisoned=true; }
    private void ensureUsable() throws IOException {
        try {
            if (closed || poisoned || !lock.isValid() || !lockChannel.isOpen()
                    || !Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)
                    || !Arrays.equals(readBounded(marker,READY.length),READY)
                    || !MessageDigest.isEqual(readBounded(file,MAX_BYTES),expectedDisk))
                throw new IOException("Security checkpoint unavailable or changed");
        } catch (IOException | RuntimeException failure) {
            poisoned=true;
            if (failure instanceof IOException e) throw e;
            throw new IOException("Security checkpoint unavailable",failure);
        }
    }
    private void writeInitial(byte[] bytes) throws IOException {
        createPrivate(file);
        try (var channel=FileChannel.open(file,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            writeFully(channel,bytes); channel.force(true);
        }
        forceDirectory();
    }
    private void writeReady() throws IOException {
        createPrivate(marker);
        try (var channel=FileChannel.open(marker,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            writeFully(channel,READY); channel.force(true);
        }
        forceDirectory();
    }
    private static void createPrivate(Path path) throws IOException {
        try { Files.createFile(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException unavailable) { Files.createFile(path); }
        restrict(path,false);
    }
    private static void writeFully(FileChannel channel,byte[] bytes) throws IOException {
        var buf=ByteBuffer.wrap(bytes); while (buf.hasRemaining()) if (channel.write(buf)<=0) throw new IOException("Incomplete security checkpoint");
    }
    private void forceDirectory() throws IOException { try (var channel=FileChannel.open(directory,StandardOpenOption.READ)) { channel.force(true); } }
    private static byte[] readBounded(Path path,int max) throws IOException {
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Security checkpoint file unavailable");
        try (var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes=input.readNBytes(max+1);
            if (bytes.length>max) throw new IOException("Security checkpoint too large");
            return bytes;
        }
    }
    private static Map<String,String> checked(Map<String,String> map) throws IOException {
        if (map==null || map.size()>MAX_ACCOUNTS) throw new IOException("Invalid security checkpoint");
        var result=new TreeMap<String,String>();
        for (var entry:map.entrySet()) { validateDigest(entry.getKey()); validateDigest(entry.getValue()); result.put(entry.getKey(),entry.getValue()); }
        return Map.copyOf(result);
    }
    private static void validateDigest(String value) throws IOException {
        if (value==null || !value.matches("[0-9a-f]{64}")) throw new IOException("Invalid security checkpoint digest");
    }
    private static byte[] encode(Map<String,String> source,long seq) throws IOException {
        var map=new TreeMap<>(checked(source));
        var out=new ByteArrayOutputStream();
        try (var data=new DataOutputStream(out)) {
            data.write(MAGIC); data.writeLong(seq); data.writeInt(map.size());
            for (var entry:map.entrySet()) { data.write(HexFormat.of().parseHex(entry.getKey())); data.write(HexFormat.of().parseHex(entry.getValue())); }
            data.flush(); byte[] prefix=out.toByteArray(); data.write(hash(prefix));
        }
        byte[] bytes=out.toByteArray(); if (bytes.length>MAX_BYTES) throw new IOException("Security checkpoint too large"); return bytes;
    }
    private void decode(byte[] bytes) throws IOException {
        int prefix=MAGIC.length+Long.BYTES+Integer.BYTES;
        if (bytes.length<prefix+32 || !Arrays.equals(Arrays.copyOf(bytes,MAGIC.length),MAGIC)) throw new IOException("Invalid security checkpoint header");
        byte[] expected=hash(Arrays.copyOf(bytes,bytes.length-32));
        if (!MessageDigest.isEqual(expected,Arrays.copyOfRange(bytes,bytes.length-32,bytes.length))) throw new IOException("Invalid security checkpoint checksum");
        var buffer=ByteBuffer.wrap(bytes); buffer.position(MAGIC.length);
        long nextSequence=buffer.getLong(); int count=buffer.getInt();
        if (nextSequence<1 || count<0 || count>MAX_ACCOUNTS || bytes.length!=prefix+(long)count*64+32)
            throw new IOException("Invalid security checkpoint length");
        var loaded=new TreeMap<String,String>(); String previous=null;
        for (int i=0;i<count;i++) {
            byte[] key=new byte[32],value=new byte[32]; buffer.get(key); buffer.get(value);
            String k=HexFormat.of().formatHex(key);
            if (previous!=null && previous.compareTo(k)>=0) throw new IOException("Invalid security checkpoint ordering");
            loaded.put(k,HexFormat.of().formatHex(value)); previous=k;
        }
        state=Map.copyOf(loaded); sequence=nextSequence;
    }
    static String accountKey(String canonicalName) { return digest("account",canonicalName); }
    static String fingerprint(String id,String passwordHash,String totpSecret,boolean frozen) {
        if (id==null || passwordHash==null || totpSecret==null) throw new IllegalArgumentException("Incomplete account security state");
        try { if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Invalid account identity"); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Invalid account identity",e); }
        return digest("security-v1",id,passwordHash,totpSecret,frozen ? "1" : "0");
    }
    private static String digest(String... parts) {
        try {
            var bytes=new ByteArrayOutputStream();
            try (var out=new DataOutputStream(bytes)) {
                for (String part:parts) { byte[] value=Objects.requireNonNull(part).getBytes(StandardCharsets.UTF_8); out.writeInt(value.length); out.write(value); }
            }
            return HexFormat.of().formatHex(hash(bytes.toByteArray()));
        } catch (IOException impossible) { throw new IllegalStateException(impossible); }
    }
    private static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void restrict(Path path,boolean directory) throws IOException {
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException ignored) { }
    }
    // In-memory status only, for isolated split-check experiments. It does not
    // establish on-disk health, prevent concurrent close, or authorize access.
    boolean experimentalLocallyOpen() { return !closed && !poisoned; }
    @Override public synchronized void close() throws IOException {
        if (!closed) { closed=true; try { lock.release(); } finally { lockChannel.close(); } }
    }
}
