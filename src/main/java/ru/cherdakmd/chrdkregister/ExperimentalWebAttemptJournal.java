package ru.cherdakmd.chrdkregister;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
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
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Isolated web-only attempt budget. NOT connected to plugin lifecycle or HTTP.
 * All admitted attempts, successful or not, are forced to disk before password
 * verification. This does not replace or serialize the game throttle.
 * File and backups contain pseudonymous, reversible-by-guessing identifiers.
 */
final class ExperimentalWebAttemptJournal implements Closeable {
    private static final String HEADER="CHRDK-WEB-ATTEMPTS-1|600000|1000|5|20\n";
    private static final long WINDOW=600_000L;
    private static final int GLOBAL_LIMIT=1000, ACCOUNT_LIMIT=5, IP_LIMIT=20;
    private static final int DEFAULT_MAX_BYTES=8*1024*1024;
    private static final Pattern HASH=Pattern.compile("[0-9a-f]{64}");
    private final FileChannel channel;
    private final FileLock lock;
    private final int maxBytes;
    private final Writer writer;
    private final ArrayDeque<Entry> entries=new ArrayDeque<>();
    private final Map<String,Integer> accounts=new HashMap<>(), peers=new HashMap<>();
    private long lastTime=-1;
    private boolean poisoned, closed;
    private record Entry(long time,String account,String peer) { }
    @FunctionalInterface interface Writer { void write(FileChannel channel,ByteBuffer buffer) throws IOException; }

    static ExperimentalWebAttemptJournal createNew(Path dir) throws IOException {
        return new ExperimentalWebAttemptJournal(dir,true,DEFAULT_MAX_BYTES,ExperimentalWebAttemptJournal::writeFully);
    }
    static ExperimentalWebAttemptJournal openExisting(Path dir) throws IOException {
        return new ExperimentalWebAttemptJournal(dir,false,DEFAULT_MAX_BYTES,ExperimentalWebAttemptJournal::writeFully);
    }
    // Size and writer injection exist for failure tests, not runtime configuration.
    ExperimentalWebAttemptJournal(Path directory,boolean create,int maxBytes,Writer writer) throws IOException {
        Objects.requireNonNull(directory); this.writer=Objects.requireNonNull(writer);
        if (maxBytes<256 || maxBytes>DEFAULT_MAX_BYTES) throw new IllegalArgumentException("Invalid capacity");
        this.maxBytes=maxBytes;
        Path dir=directory.toAbsolutePath().normalize();
        if(create) Files.createDirectories(dir);
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid attempt directory");
        restrict(dir,true);
        Path file=dir.resolve("web-attempts.log");
        FileChannel opened=null; FileLock acquired=null;
        try {
            if(create) {
                try { Files.createFile(file,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
                catch(UnsupportedOperationException e) { Files.createFile(file); }
            }
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid attempt journal");
            opened=FileChannel.open(file,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            restrict(file,false);
            try { acquired=opened.tryLock(); }
            catch(OverlappingFileLockException e) { throw new IOException("Attempt journal already open",e); }
            if(acquired==null) throw new IOException("Attempt journal already open");
            if(create) {
                writeFully(opened,ByteBuffer.wrap(HEADER.getBytes(StandardCharsets.US_ASCII))); opened.force(true);
                try (var parent=FileChannel.open(dir,StandardOpenOption.READ)) { parent.force(true); }
            }
            channel=opened; lock=acquired; load();
        } catch(IOException | RuntimeException e) {
            if(acquired!=null) try { acquired.release(); } catch(IOException suppressed) { e.addSuppressed(suppressed); }
            if(opened!=null) try { opened.close(); } catch(IOException suppressed) { e.addSuppressed(suppressed); }
            throw e;
        }
    }
    /**
     * Serializes the budget and durable reservation. Caller supplies a server-side
     * trusted peer and clock. Run off the game thread; this can wait for disk.
     */
    synchronized boolean reserve(String name,InetAddress peer,long now) throws IOException {
        ensureUsable();
        if(name==null || !name.matches("[A-Za-z0-9_]{1,16}") || peer==null || now<0) return false;
        if(now<lastTime) return false; // no window shortening on backward clock movement
        purge(now);
        String account=hash("account|"+name.toLowerCase(Locale.ROOT));
        String address=hash("peer|"+HexFormat.of().formatHex(peer.getAddress()));
        if(entries.size()>=GLOBAL_LIMIT || accounts.getOrDefault(account,0)>=ACCOUNT_LIMIT || peers.getOrDefault(address,0)>=IP_LIMIT) return false;
        String body=now+"|"+account+"|"+address;
        byte[] line=(body+"|"+hash(body)+"\n").getBytes(StandardCharsets.US_ASCII);
        try {
            long pos=channel.size();
            if(pos>maxBytes-line.length) throw new IOException("Attempt journal capacity reached");
            channel.position(pos);
            ByteBuffer buffer=ByteBuffer.wrap(line); writer.write(channel,buffer);
            if(buffer.hasRemaining() || channel.position()!=pos+line.length) throw new IOException("Incomplete attempt journal write");
            channel.force(true);
        } catch(IOException | RuntimeException e) {
            poisoned=true;
            if(e instanceof IOException ioe) throw ioe;
            throw new IOException("Attempt journal write failed",e);
        }
        add(new Entry(now,account,address));
        return true;
    }
    synchronized void ensureUsable() throws IOException {
        if(closed || poisoned || !channel.isOpen() || !lock.isValid()) throw new IOException("Attempt journal unavailable");
    }
    private void load() throws IOException {
        long size=channel.size();
        if(size<HEADER.length() || size>maxBytes) throw new IOException("Invalid attempt journal size");
        ByteBuffer bytes=ByteBuffer.allocate((int)size); channel.position(0);
        while(bytes.hasRemaining()) if(channel.read(bytes)<=0) throw new IOException("Truncated attempt journal");
        String text=new String(bytes.array(),StandardCharsets.US_ASCII);
        if(!text.startsWith(HEADER) || !text.endsWith("\n")) throw new IOException("Invalid attempt journal header or tail");
        String[] lines=text.substring(HEADER.length()).split("\n",-1);
        for(int i=0;i<lines.length-1;i++) {
            String[] parts=lines[i].split("\\|",-1);
            if(parts.length!=4 || !HASH.matcher(parts[1]).matches() || !HASH.matcher(parts[2]).matches() || !HASH.matcher(parts[3]).matches()) throw new IOException("Malformed attempt record");
            long time;
            try { time=Long.parseLong(parts[0]); } catch(NumberFormatException e) { throw new IOException("Invalid timestamp",e); }
            if(time<0 || time<lastTime || !Long.toString(time).equals(parts[0]) || !hash(parts[0]+"|"+parts[1]+"|"+parts[2]).equals(parts[3])) throw new IOException("Invalid attempt record");
            purge(time);
            if(entries.size()>=GLOBAL_LIMIT || accounts.getOrDefault(parts[1],0)>=ACCOUNT_LIMIT || peers.getOrDefault(parts[2],0)>=IP_LIMIT) throw new IOException("Attempt journal exceeds limits");
            add(new Entry(time,parts[1],parts[2]));
        }
        channel.position(size);
    }
    private void add(Entry entry) {
        entries.addLast(entry); accounts.merge(entry.account,1,Integer::sum); peers.merge(entry.peer,1,Integer::sum); lastTime=entry.time;
    }
    private void purge(long now) {
        while(!entries.isEmpty() && now-entries.peekFirst().time>=WINDOW) {
            Entry e=entries.removeFirst(); decrement(accounts,e.account); decrement(peers,e.peer);
        }
    }
    private static void decrement(Map<String,Integer> counts,String key) {
        counts.compute(key,(k,v) -> v==1 ? null : v-1);
    }
    private static void writeFully(FileChannel channel,ByteBuffer buffer) throws IOException {
        while(buffer.hasRemaining()) if(channel.write(buffer)<=0) throw new IOException("Incomplete journal write");
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable",e); }
    }
    private static void restrict(Path path,boolean dir) throws IOException {
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------")); }
        catch(UnsupportedOperationException ignored) { /* secure ACLs separately on non-POSIX systems */ }
    }
    @Override public synchronized void close() throws IOException {
        if(!closed) { closed=true; try { lock.release(); } finally { channel.close(); } }
    }
}
