package ru.cherdakmd.chrdkrandombox;

import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class BoxJournalTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface interface TestOperation { void run() throws Exception; }
    private static void denied(TestOperation operation) throws Exception {
        try { operation.run(); } catch (SQLException | IllegalArgumentException expected) { return; }
        throw new AssertionError("expected denial");
    }
    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        var dir = Files.createTempDirectory("box-journal-"); var path = dir.resolve("journal.db");
        UUID lineage=UUID.randomUUID(), owner=UUID.randomUUID(), other=UUID.randomUUID(), request=UUID.randomUUID();
        var counter = new AtomicInteger();
        try {
            denied(() -> { try (var ignored = new BoxJournal(path,lineage,false)) { } });
            try (var store = new BoxJournal(path,lineage,true)) {
                check(store.grant("site","event-1",owner,2),"first grant");
                check(!store.grant("site","event-1",owner,2),"same grant idempotent");
                denied(() -> store.grant("site","event-1",other,2));
                denied(() -> store.grant("site","event-1",owner,3));
                denied(() -> store.grant("site","bad event",owner,1));
                check(store.balance(owner).keys()==2,"grant balance");
                try { store.open(UUID.randomUUID(),owner,BoxOdds.DEFAULT_CURVE,n -> { throw new IllegalStateException("selection failed"); }); throw new AssertionError("expected selector failure"); }
                catch (IllegalStateException expected) { }
                check(store.balance(owner).keys()==2,"failed draw rolls back");
                var opened=store.open(request,owner,BoxOdds.DEFAULT_CURVE,n -> { counter.incrementAndGet(); return new BoxJournal.Reward("slowness","duration=20"); });
                check(opened.sequence()==1 && opened.curseChance()==5500 && opened.state()==BoxJournal.State.PENDING,"first persisted result");
                var again=store.open(request,owner,BoxOdds.DEFAULT_CURVE,n -> { throw new AssertionError("rerolled"); });
                check(opened.equals(again) && counter.get()==1,"request is idempotent");
                denied(() -> store.open(request,other,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("other","x")));
                denied(() -> store.open(UUID.randomUUID(),owner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("other","x")));
                check(store.balance(owner).keys()==1 && store.balance(owner).openings()==1,"one key consumed");
                check(store.transition(request,BoxJournal.State.PENDING,BoxJournal.State.EXECUTING),"start witness");
            }
            denied(() -> { try (var ignored = new BoxJournal(path,UUID.randomUUID(),false)) { } });
            try (var store = new BoxJournal(path,lineage,false)) {
                check(store.opening(request).state()==BoxJournal.State.EXECUTING,"executing survives restart");
                check(store.quarantineInterrupted()==1 && store.opening(request).state()==BoxJournal.State.REVIEW,"uncertain delivery quarantined");
                denied(() -> store.transition(request,BoxJournal.State.REVIEW,BoxJournal.State.DELIVERED));
                denied(() -> store.open(UUID.randomUUID(),owner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("other","x")));
            }
            UUID raceOwner=UUID.randomUUID();
            try (var store = new BoxJournal(path,lineage,false)) { store.grant("manual","race-1",raceOwner,1); }
            var stores = new ArrayList<BoxJournal>();
            for (int i=0;i<8;i++) stores.add(new BoxJournal(path,lineage,false));
            var pool=Executors.newFixedThreadPool(8); var start=new CountDownLatch(1); var results=new ArrayList<Future<Boolean>>();
            try {
                for (var store:stores) results.add(pool.submit(() -> {
                    start.await();
                    try { store.open(UUID.randomUUID(),raceOwner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("diamond","amount=1000")); return true; }
                    catch (SQLException noKey) { if (!noKey.getMessage().equals("no keys")) throw noKey; return false; }
                }));
                start.countDown(); int won=0; for (var result:results) if (result.get(15,TimeUnit.SECONDS)) won++;
                check(won==1,"only one opening for one key");
                check(stores.get(0).balance(raceOwner).keys()==0 && stores.get(0).balance(raceOwner).openings()==1,"race balance");
            } finally {
                pool.shutdownNow(); pool.awaitTermination(5,TimeUnit.SECONDS);
                for (var store:stores) store.close();
            }
            UUID sharedOwner=UUID.randomUUID(), sharedRequest=UUID.randomUUID();
            try (var store = new BoxJournal(path,lineage,false)) { store.grant("manual","same-request",sharedOwner,1); }
            var sameStores = new ArrayList<BoxJournal>();
            for (int i=0;i<8;i++) sameStores.add(new BoxJournal(path,lineage,false));
            var samePool=Executors.newFixedThreadPool(8); var sameStart=new CountDownLatch(1);
            var sameResults=new ArrayList<Future<BoxJournal.Opening>>(); var sameDraws=new AtomicInteger();
            try {
                for (var store:sameStores) sameResults.add(samePool.submit(() -> {
                    sameStart.await();
                    return store.open(sharedRequest,sharedOwner,BoxOdds.DEFAULT_CURVE,n -> {
                        sameDraws.incrementAndGet(); return new BoxJournal.Reward("fixed","one");
                    });
                }));
                sameStart.countDown(); var expected=sameResults.get(0).get(15,TimeUnit.SECONDS);
                for (var result:sameResults) check(result.get(15,TimeUnit.SECONDS).equals(expected),"same request returns same outcome");
                check(sameDraws.get()==1 && sameStores.get(0).balance(sharedOwner).openings()==1,"one draw for repeated request");
            } finally {
                samePool.shutdownNow(); samePool.awaitTermination(5,TimeUnit.SECONDS);
                for (var store:sameStores) store.close();
            }
            UUID crashOwner=UUID.randomUUID(), crashRequest=UUID.randomUUID();
            String javaExe=java.nio.file.Path.of(System.getProperty("java.home"),"bin","java").toString();
            var process=new ProcessBuilder(javaExe,"-cp",System.getProperty("java.class.path"),
                    BoxJournalCrashWorker.class.getName(),path.toString(),crashOwner.toString(),crashRequest.toString())
                    .inheritIO().start();
            boolean finished=process.waitFor(15,TimeUnit.SECONDS);
            if (!finished) { process.destroyForcibly(); process.waitFor(); }
            check(finished,"crash worker timed out");
            check(process.exitValue()==77,"crash injection failed");
            try (var store = new BoxJournal(path,lineage,false)) {
                check(store.balance(crashOwner).keys()==0 && store.balance(crashOwner).openings()==0,"uncommitted rows rolled back");
                check(store.opening(crashRequest)==null,"uncommitted result rolled back");
            }
            UUID secondOwner=UUID.randomUUID(), first=UUID.randomUUID(), second=UUID.randomUUID();
            try (var store = new BoxJournal(path,lineage,false)) {
                store.grant("manual","two",secondOwner,2);
                store.open(first,secondOwner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("item","amount=1"));
                check(store.transition(first,BoxJournal.State.PENDING,BoxJournal.State.EXECUTING),"begin first");
                check(store.transition(first,BoxJournal.State.EXECUTING,BoxJournal.State.DELIVERED),"complete first");
                check(!store.transition(first,BoxJournal.State.EXECUTING,BoxJournal.State.DELIVERED),"no duplicate ack");
                var next=store.open(second,secondOwner,BoxOdds.DEFAULT_CURVE,n -> new BoxJournal.Reward("xp","amount=100"));
                check(next.sequence()==2 && next.curseChance()==5450,"next opening chance");
            }
            UUID engineOwner=UUID.randomUUID(), engineRequest=UUID.randomUUID();
            try (var store = new BoxJournal(path,lineage,false)) {
                var entries=java.util.List.of(new BoxOdds.Entry("prize",BoxOdds.Category.PRIZE,3),new BoxOdds.Entry("curse",BoxOdds.Category.CURSE,2));
                var draws=new AtomicInteger();
                var tickets=new BoxEngine.Tickets() {
                    public int nextCategory() { draws.incrementAndGet(); return 5499; }
                    public long nextEntry(long bound) { check(bound==2,"conditional curse weight"); return 1; }
                };
                var engine=new BoxEngine(store,BoxOdds.DEFAULT_CURVE,entries,java.util.Map.of("prize","item=book","curse","effect=slow"),tickets);
                denied(() -> engine.open(UUID.randomUUID(),engineOwner));
                check(draws.get()==0,"no draw without key");
                store.grant("site","engine-1",engineOwner,1);
                var selected=engine.open(engineRequest,engineOwner);
                check(selected.reward().id().equals("curse") && selected.reward().payload().equals("effect=slow") && selected.curseChance()==5500,"selection frozen");
                var changedEngine=new BoxEngine(store,BoxOdds.DEFAULT_CURVE,entries,java.util.Map.of("prize","changed","curse","changed"),tickets);
                check(changedEngine.open(engineRequest,engineOwner).equals(selected) && draws.get()==1,"retry preserves frozen payload");
                denied(() -> new BoxEngine(store,BoxOdds.DEFAULT_CURVE,entries,java.util.Map.of("prize","only one"),tickets));
            }
            System.out.println("Random box journal: grants, rollback, retries, restart quarantine, draw adapter and 8-way race OK");
        } finally {
            try (var files=Files.list(dir)) { for (var file:files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(dir);
        }
    }
}
