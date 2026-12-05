package ru.cherdakmd.chrdkregister.api;

import com.google.gson.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** API 20: неизменяемая цена once-награды и денежное обязательство в одном replace.
 * Это журнал наград, не расходуемый кошелёк; старые выданные вехи импортируются с нулём. */
public final class MilestoneStore {
    private static final Gson JSON=new GsonBuilder().setPrettyPrinting().create();
    private static final class Data {
        int schema=1;
        UUID lineage=UUID.randomUUID();
        String source;
        boolean imported,registered;
        Map<UUID,Map<String,Long>> awards=new LinkedHashMap<>();
    }
    private final Path file;
    private final String source;
    private final ChargeJournal.WriteCheckpoint checkpoint;
    private Data data;
    private boolean healthy=true;
    public MilestoneStore(Path folder,String source) throws IOException { this(folder,source,()->{}); }
    /**
     * Открывает журнал источника в его собственной подпапке dataFolder/source:
     * два источника одного плагина больше не спорят за один файл (регресс
     * 2.0.11–2.0.12 — CHRDK_Skills не мог включиться: «skill-crystals» и
     * «skills-awards» делили milestone-awards.json). Легаси-файл
     * dataFolder/milestone-awards.json при первом открытии копируется в подпапку,
     * если его source совпадает; файл с чужим source не трогается. Старый файл
     * остаётся на месте — на него можно откатиться прежними сборками, поэтому
     * не удаляйте его.
     */
    public static MilestoneStore openIn(Path dataFolder,String source) throws IOException {
        if(source==null||!source.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException("award namespace");
        Path folder=dataFolder.resolve(source);
        Path target=folder.resolve("milestone-awards.json");
        Path legacy=dataFolder.resolve("milestone-awards.json");
        if(!Files.exists(target)&&Files.exists(legacy)) {
            if(Files.size(legacy)>32L*1024*1024) throw new IllegalArgumentException("award capacity");
            String legacySource;
            try {
                var legacyRoot=StrictFinancialJson.read(legacy);
                legacySource=legacyRoot.get("source").getAsString();
                if(source.equals(legacySource)&&legacyRoot.has("currencyEpoch"))
                    throw new IOException("Unsupported award currency epoch; source unchanged");
            } catch(RuntimeException error) {
                throw new IOException("Повреждён milestone-awards.json; не сбрасывайте журнал наград",error);
            }
            if(source.equals(legacySource)) {
                byte[] bytes=Files.readAllBytes(legacy);
                Files.createDirectories(folder);
                var temp=target.resolveSibling("milestone-awards.json.tmp"); Files.write(temp,bytes);
                try(var c=FileChannel.open(temp,StandardOpenOption.WRITE)) { c.force(true); }
                Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                try(var c=FileChannel.open(folder,StandardOpenOption.READ)) { c.force(true); }
            }
        }
        return new MilestoneStore(folder,source);
    }
    public MilestoneStore(Path folder,String source,ChargeJournal.WriteCheckpoint checkpoint) throws IOException {
        if(source==null||!source.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException("award namespace");
        this.source=source; file=folder.resolve("milestone-awards.json"); this.checkpoint=Objects.requireNonNull(checkpoint);
        if (!Files.exists(file)) { var fresh=new Data(); fresh.source=source; write(fresh); return; }
        try {
            if (Files.size(file)>32L*1024*1024) throw new IllegalArgumentException("award capacity");
            var object=StrictFinancialJson.read(file); FinanceNumbers.requireIntegral(object);
            if(object.has("currencyEpoch")) throw new IOException("Unsupported award currency epoch; source unchanged");
            for(String key:List.of("schema","source","lineage","imported","registered","awards"))
                if(!object.has(key)||object.get(key).isJsonNull()) throw new IllegalArgumentException("missing "+key);
            if(!object.get("schema").isJsonPrimitive()||!object.get("schema").getAsJsonPrimitive().isNumber()
                    ||!object.get("registered").isJsonPrimitive()||!object.get("registered").getAsJsonPrimitive().isBoolean()
                    ||!object.get("imported").isJsonPrimitive()||!object.get("imported").getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("award metadata type");
            MilestoneMigration.uuid(object.get("lineage").getAsString());
            for(var player:object.getAsJsonObject("awards").entrySet()) {
                MilestoneMigration.uuid(player.getKey());
                for(var award:player.getValue().getAsJsonObject().entrySet()) {
                    if(!award.getValue().isJsonPrimitive()||!award.getValue().getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("award amount type");
                }
            }
            data=JSON.fromJson(object,Data.class); validate(data);
            if(!source.equals(data.source)) throw new IllegalArgumentException("award source namespace");
        } catch(RuntimeException error) { healthy=false; throw new IOException("Повреждён milestone-awards.json; не сбрасывайте журнал наград",error); }
    }
    static void validKey(String key) {
        if(key==null||!key.matches("[a-z0-9][a-z0-9:_-]{0,119}")) throw new IllegalArgumentException("award key");
    }
    private static void validate(Data d) {
        if(d==null||d.schema!=1||d.source==null||!d.source.matches("[a-z][a-z0-9-]{0,47}")||d.lineage==null||d.awards==null||!d.imported&&(!d.awards.isEmpty()||d.registered)) throw new IllegalArgumentException("award source");
        for(var player:d.awards.entrySet()) {
            if(player.getKey()==null||player.getValue()==null||player.getValue().isEmpty()) throw new IllegalArgumentException("award owner");
            long total=0;
            for(var row:player.getValue().entrySet()) {
                validKey(row.getKey());
                if(row.getValue()==null||row.getValue()<0||row.getValue()>1_000_000) throw new IllegalArgumentException("award amount");
                total=Math.addExact(total,row.getValue());
            }
        }
    }
    private Data copy() { return JSON.fromJson(JSON.toJson(data),Data.class); }
    private void writable() { if(!healthy) throw new IllegalStateException("award source quarantined"); }
    private void write(Data next) throws IOException {
        writable(); validate(next);
        try {
            Files.createDirectories(file.getParent()); byte[] bytes=JSON.toJson(next).getBytes(StandardCharsets.UTF_8);
            if(bytes.length>32*1024*1024) throw new IllegalArgumentException("award capacity");
            var temp=file.resolveSibling("milestone-awards.json.tmp"); Files.write(temp,bytes);
            try(var c=FileChannel.open(temp,StandardOpenOption.WRITE)) { c.force(true); }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            checkpoint.afterReplace();
            try(var c=FileChannel.open(file.getParent(),StandardOpenOption.READ)) { c.force(true); }
            data=next;
        } catch(IOException error) { healthy=false; throw error; }
    }
    public synchronized boolean healthy() { return healthy; }
    public synchronized String source() { return source; }
    public synchronized UUID lineage() { return data.lineage; }
    public synchronized boolean imported() { return data.imported; }
    public synchronized boolean registered() { return data.registered; }
    public synchronized void markRegistered() throws IOException { writable(); if(data.registered) return; var n=copy(); n.registered=true; write(n); }
    /**
     * Принимает lineage, уже закреплённый банком, когда локальный журнал ещё не
     * помечал источник зарегистрированным и не содержит денежных обязательств.
     * Это исправляет расхождение после восстановления milestone-awards.json из другой
     * копии; выдавать награды под чужим lineage нельзя.
     */
    public synchronized void adoptLineage(UUID external) throws IOException {
        writable(); Objects.requireNonNull(external, "lineage");
        if (data.registered || !totals().isEmpty())
            throw new IllegalStateException("award lineage is already backed by local obligations");
        var n = copy(); n.lineage = external; n.registered = true; write(n);
    }
    public synchronized void initialize(Map<UUID,Set<String>> legacy) throws IOException {
        writable(); if(data.imported) return; var n=copy(); n.imported=true;
        for(var player:legacy.entrySet()) {
            if(player.getKey()==null||player.getValue()==null) throw new IllegalArgumentException("legacy owner");
            if(!player.getValue().isEmpty()) {
                var rows=new LinkedHashMap<String,Long>(); for(String key:player.getValue()) { validKey(key); rows.put(key,0L); }
                n.awards.put(player.getKey(),rows);
            }
        }
        write(n);
    }
    /** true = финансовое обязательство уже durable, в том числе при повторе/новой цене. */
    public synchronized boolean reserve(UUID owner,String key,long amount) throws IOException {
        validKey(key); return reserveAll(owner,Map.of(key,amount));
    }
    /** Один переход XP может закрыть несколько уровней: все once-записи публикуются вместе. */
    public synchronized boolean reserveAll(UUID owner,Map<String,Long> awards) throws IOException {
        writable();
        if(!data.imported||owner==null||awards==null) throw new IllegalArgumentException("award reservation");
        for(var row:awards.entrySet()) {
            validKey(row.getKey());
            if(row.getValue()==null||row.getValue()<0||row.getValue()>1_000_000) throw new IllegalArgumentException("award amount");
        }
        if(awards.isEmpty()||claimed(owner).containsAll(awards.keySet())) return true;
        var n=copy(); var rows=n.awards.computeIfAbsent(owner,id->new LinkedHashMap<>());
        awards.forEach(rows::putIfAbsent); write(n); return true;
    }
    /** -1 — веха ещё не принята; ноль также может означать историческую already-paid отметку. */
    public synchronized long amount(UUID owner,String key) { var rows=data.awards.get(owner); return rows==null?-1:rows.getOrDefault(key,-1L); }
    public synchronized Set<String> claimed(UUID owner) { var rows=data.awards.get(owner); return rows==null?Set.of():Set.copyOf(rows.keySet()); }
    public synchronized Map<UUID,Set<String>> keysSnapshot() {
        var out=new LinkedHashMap<UUID,Set<String>>();
        data.awards.forEach((owner,rows)->out.put(owner,Set.copyOf(rows.keySet())));
        return Map.copyOf(out);
    }
    public synchronized Map<UUID,Long> totals() {
        var totals=new LinkedHashMap<UUID,Long>();
        data.awards.forEach((owner,rows)->{long total=0; for(long amount:rows.values()) total=Math.addExact(total,amount); if(total>0) totals.put(owner,total);});
        return Collections.unmodifiableMap(totals);
    }
}
