package ru.cherdakmd.chrdkregister.api;

import com.google.gson.*;
import ru.cherdakmd.chrdkregister.storage.StorageIo;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Один pending на модуль. Публикация source.next разрешена только после авторитетной банковской квитанции.
 *  Барьер записи (force+atomic replace) выполняется потоком {@link StorageIo} с ограничением ожидания:
 *  диск не ответил за таймаут — операция отклоняется и журнал карантинится (fail-closed), а не висит. */
public final class ChargeJournal {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int MAX_STATE = 16 * 1024 * 1024, MAX_INVENTORY = 4 * 1024 * 1024;
    public record Pending(BankCharge payment, String beforeInventory, String afterInventory, String beforeState, String afterState) { }
    private static final class Data {
        int schema = 1;
        String source;
        UUID lineage;
        long sequence;
        Pending pending;
    }
    @FunctionalInterface public interface WriteCheckpoint { void afterReplace() throws IOException; }
    private final Path file;
    private final WriteCheckpoint checkpoint;
    private final StorageIo io;
    private Data data;
    private boolean healthy = true;
    public ChargeJournal(Path folder, String source, UUID lineage) throws IOException { this(folder, source, lineage, () -> { }); }
    public ChargeJournal(Path folder, String source, UUID lineage, WriteCheckpoint checkpoint) throws IOException { this(folder, source, lineage, checkpoint, StorageIo.shared()); }
    public ChargeJournal(Path folder, String source, UUID lineage, WriteCheckpoint checkpoint, StorageIo io) throws IOException { this(folder,source,lineage,checkpoint,io,true); }
    ChargeJournal(Path folder, String source, UUID lineage, boolean createFresh) throws IOException { this(folder,source,lineage,()->{},StorageIo.shared(),createFresh); }
    private ChargeJournal(Path folder, String source, UUID lineage, WriteCheckpoint checkpoint, StorageIo io, boolean createFresh) throws IOException {
        file = folder.resolve("bank-charge.json"); this.checkpoint = Objects.requireNonNull(checkpoint); this.io = Objects.requireNonNull(io, "io");
        if (source == null || !source.matches("[a-z][a-z0-9-]{0,47}") || lineage == null) throw new IllegalArgumentException("source identity");
        if (Files.exists(file)) {
            try {
                if (Files.size(file) > 64L * 1024 * 1024) throw new IllegalArgumentException("journal capacity");
                var object = JsonParser.parseString(Files.readString(file)).getAsJsonObject(); FinanceNumbers.requireIntegral(object);
                if (object.has("currencyEpoch")) throw new IOException("Unsupported charge currency epoch; source unchanged");
                for (String field : List.of("schema", "source", "lineage", "sequence"))
                    if (!object.has(field)) throw new IllegalArgumentException("missing " + field);
                data = JSON.fromJson(object, Data.class); validate(data);
                if (!source.equals(data.source) || !lineage.equals(data.lineage)) throw new IllegalArgumentException("journal lineage");
            } catch (RuntimeException error) { healthy = false; throw new IOException("Повреждён bank-charge.json; не удаляйте журнал", error); }
        } else {
            var fresh = new Data(); fresh.source = source; fresh.lineage = lineage;
            if(createFresh) write(fresh); else data=fresh;
        }
    }
    /** Lineage, записанный в bank-charge.json; null — файла ещё нет. Повреждённый файл — ошибка. */
    public static UUID recordedLineage(Path folder) throws IOException {
        var existing = readExisting(folder);
        return existing == null ? null : existing.lineage;
    }

    /** Переопознать незафиксированный журнал зарегистрированным lineage банка. Идентичность
     *  bank-charge.json обязана следовать за paid-actions.json, иначе повторное открытие журнала
     *  видит несогласованные lineage и останавливает модуль (production-отказ Claims 2.0.3). */
    public static boolean adoptLineage(Path folder, String source, UUID external) throws IOException {
        Objects.requireNonNull(external, "lineage");
        var existing = readExisting(folder);
        if (existing == null) return true;
        if (!source.equals(existing.source) || existing.pending != null || existing.sequence != 0) return false;
        if (external.equals(existing.lineage)) return true;
        existing.lineage = external;
        StorageIo.shared().run(() -> writeTo(folder.resolve("bank-charge.json"), existing, () -> { }));
        return true;
    }

    private static Data readExisting(Path folder) throws IOException {
        Path file = folder.resolve("bank-charge.json");
        if (!Files.exists(file)) return null;
        try {
            if (Files.size(file) > 64L * 1024 * 1024) throw new IllegalArgumentException("journal capacity");
            var object = JsonParser.parseString(Files.readString(file)).getAsJsonObject(); FinanceNumbers.requireIntegral(object);
            if (object.has("currencyEpoch")) throw new IOException("Unsupported charge currency epoch; source unchanged");
            for (String field : List.of("schema", "source", "lineage", "sequence"))
                if (!object.has(field)) throw new IllegalArgumentException("missing " + field);
            var data = JSON.fromJson(object, Data.class); validate(data);
            return data;
        } catch (RuntimeException error) { throw new IOException("Повреждён bank-charge.json; не удаляйте журнал", error); }
    }

    public synchronized boolean healthy() { return healthy; }
    public synchronized Pending pending() { return data.pending; }
    public synchronized long nextSequence() { return data.sequence + 1; }
    private void writable() { if (!healthy) throw new IllegalStateException("charge journal quarantined"); }
    private static void validate(Data d) {
        if (d == null || d.schema != 1 || d.source == null || d.lineage == null || d.sequence < 0 || d.sequence == Long.MAX_VALUE)
            throw new IllegalArgumentException("charge journal");
        if (d.pending == null) return;
        var p = d.pending; var c = p.payment;
        if (c == null || !c.valid() || !d.source.equals(c.source()) || !d.lineage.equals(c.lineage()) || c.sequence() != d.sequence + 1
                || p.beforeInventory == null || p.afterInventory == null || p.beforeState == null || p.afterState == null
                || p.beforeState.equals(p.afterState) || (c.cash() == 0) != p.beforeInventory.equals(p.afterInventory)
                || p.beforeInventory.length() > MAX_INVENTORY || p.afterInventory.length() > MAX_INVENTORY
                || p.beforeState.getBytes(StandardCharsets.UTF_8).length > MAX_STATE || p.afterState.getBytes(StandardCharsets.UTF_8).length > MAX_STATE
                || !c.inventoryHash().equals(AuctionPayment.hash(p.beforeInventory, p.afterInventory))
                || !c.stateHash().equals(AuctionPayment.hash(p.beforeState, p.afterState))) throw new IllegalArgumentException("charge intent");
    }
    private void write(Data next) throws IOException {
        validate(next); // валидация намерения не карантинирует журнал
        try {
            io.run(() -> writeTo(file, next, checkpoint));
            data = next;
        } catch (IOException | RuntimeException error) { healthy = false; throw error; }
    }
    private static void writeTo(Path file, Data next, WriteCheckpoint checkpoint) throws IOException {
        validate(next);
        Files.createDirectories(file.getParent()); Path temp = file.resolveSibling("bank-charge.json.tmp");
        byte[] bytes = JSON.toJson(next).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 64 * 1024 * 1024) throw new IllegalArgumentException("journal capacity");
        Files.write(temp, bytes);
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        checkpoint.afterReplace();
        try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { directory.force(true); }
    }
    public synchronized BankCharge prepare(UUID payer, long price, long debit, long cash, long change,
                                            String beforeInventory, String afterInventory, String beforeState, String afterState) throws IOException {
        writable(); if (data.pending != null) throw new IllegalStateException("unfinished charge");
        var c = new BankCharge(data.source, data.lineage, nextSequence(), UUID.randomUUID(), payer, price, debit, cash, change,
                AuctionPayment.hash(beforeInventory, afterInventory), AuctionPayment.hash(beforeState, afterState));
        var next = copy(); next.pending = new Pending(c, beforeInventory, afterInventory, beforeState, afterState); write(next); return c;
    }
    public synchronized BankCharge prepareMinor(UUID payer,long price,long debit,long cash,long change,int rateBps,
            String beforeInventory,String afterInventory,String beforeState,String afterState)throws IOException {
        writable();if(data.pending!=null)throw new IllegalStateException("unfinished charge");
        var c=new BankCharge(data.source,data.lineage,nextSequence(),UUID.randomUUID(),payer,price,debit,cash,change,
                AuctionPayment.hash(beforeInventory,afterInventory),AuctionPayment.hash(beforeState,afterState),true,rateBps);
        var next=copy();next.pending=new Pending(c,beforeInventory,afterInventory,beforeState,afterState);write(next);return c;
    }
    private Data copy() { return JSON.fromJson(JSON.toJson(data), Data.class); }
    public synchronized void complete(BankCharge verifiedCommitted) throws IOException {
        writable(); requirePending(verifiedCommitted); var next = copy(); next.sequence = verifiedCommitted.sequence(); next.pending = null; write(next);
    }
    public synchronized void rollback(BankCharge verifiedMissing) throws IOException {
        writable(); requirePending(verifiedMissing); var next = copy(); next.pending = null; write(next);
    }
    /** Архивировать потерянное намерение до ручного согласования с подтверждённым курсором банка.
     * Не решает, была ли старая операция оплачена; вызывающий обязан выполнить все проверки. */
    public synchronized void archiveAndRebase(BankCharge payment, long bankSequence) throws IOException {
        writable(); requirePending(payment);
        if (!"generator-upgrades".equals(data.source) || data.sequence != 0 || payment.sequence() != 1
                || payment.cash() != 0 || payment.change() != 0 || payment.debit() != payment.price()
                || bankSequence <= payment.sequence() || bankSequence == Long.MAX_VALUE)
            throw new IllegalArgumentException("unsafe journal rebase");
        Path archive = file.resolveSibling("bank-charge-lost-" + payment.transaction() + ".json");
        try { io.run(() -> {
            byte[] original = Files.readAllBytes(file);
            if (!JSON.toJson(data).equals(JSON.toJson(readExisting(file.getParent()))))
                throw new IOException("journal changed on disk");
            if (Files.exists(archive)) {
                if (!Arrays.equals(original, Files.readAllBytes(archive))) throw new IOException("different recovery archive exists");
            } else {
                try (FileChannel channel = FileChannel.open(archive, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    var bytes = java.nio.ByteBuffer.wrap(original);
                    while (bytes.hasRemaining()) channel.write(bytes);
                    channel.force(true);
                }
                try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { directory.force(true); }
            }
        }); } catch (IOException | RuntimeException error) { healthy = false; throw error; }
        var next = copy(); next.sequence = bankSequence; next.pending = null; write(next);
    }
    private void requirePending(BankCharge payment) {
        if (payment == null || data.pending == null || !data.pending.payment.equals(payment)) throw new IllegalArgumentException("pending identity");
    }
}
