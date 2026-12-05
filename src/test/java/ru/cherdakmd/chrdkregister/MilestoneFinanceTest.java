package ru.cherdakmd.chrdkregister;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.api.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class MilestoneFinanceTest {
    @TempDir Path dir;
    final UUID owner=UUID.randomUUID();
    static final String SOURCE="skills-awards";
    MilestoneStore load() throws Exception { return new MilestoneStore(dir,SOURCE); }
    MilestoneStore initialized() throws Exception { var s=load(); s.initialize(Map.of(owner,Set.of("level:10"))); return s; }
    BankStore bank() { var b=new BankStore(dir.resolve("core"),Logger.getAnonymousLogger()); b.load(); return b; }
    static final class Gateway implements MilestoneAwards.Bank {
        final BankStore bank;
        boolean available=true,known=true;
        Gateway(BankStore bank) { this.bank=bank; }
        public boolean available() { return available&&bank.available(); }
        public boolean registered(String s,UUID l) { return bank.incomeSourceAvailable(s,l); }
        public boolean register(String s,UUID l) { return bank.registerIncomeSource(s,l); }
        public UUID lineage(String s) { return bank.incomeSourceLineage(s); }
        public boolean known(UUID id) { return known; }
        public long credited(String s,UUID l,UUID id) { return bank.creditedEntitlement(s,l,id.toString(),id); }
        public boolean credit(String s,UUID l,UUID id,long total) { return bank.creditEntitlement(s,l,id.toString(),id,total); }
    }
    @Test void legacyClaimsImportOnceWithoutPayingOldPhysicalRewardsAgain() throws Exception {
        var s=initialized(); assertTrue(s.claimed(owner).contains("level:10")); assertTrue(s.totals().isEmpty());
        s.reserve(owner,"level:10",99); assertTrue(load().totals().isEmpty());
        s.initialize(Map.of(owner,Set.of("level:25"))); assertFalse(load().claimed(owner).contains("level:25"));
    }
    @Test void newClaimAndObligationFreezeTogetherBeforeBankAndLegacyMarker() throws Exception {
        var s=initialized(); assertTrue(s.reserve(owner,"level:25",17));
        s=load(); assertTrue(s.claimed(owner).contains("level:25")); assertEquals(17,s.totals().get(owner));
        assertTrue(s.reserve(owner,"level:25",99)); assertEquals(17,load().totals().get(owner));
        s.reserve(owner,"level:50",3); assertEquals(20,load().totals().get(owner));
    }
    @Test void realBankDeltaIsIdempotentAfterRestartSpendingAndFutureMilestone() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank();
        assertTrue(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17));
        assertEquals(17,b.balance(owner)); b.withdraw(owner,10); b.saveNow(); s=load(); b=bank();
        assertTrue(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); assertEquals(7,b.balance(owner));
        s.reserve(owner,"level:50",3); assertTrue(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,20)); assertEquals(10,b.balance(owner));
    }
    @Test void fullAndPartialBankCapPreserveRemainderAcrossBothRestarts() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank(); b.deposit(owner,"Alex",BankStore.MAX_BALANCE); b.saveNow();
        assertFalse(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); assertEquals(17,load().totals().get(owner));
        b.withdraw(owner,5); assertFalse(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); b=bank();
        assertEquals(5,b.creditedEntitlement(SOURCE,s.lineage(),owner.toString(),owner));
        b.withdraw(owner,12); assertTrue(MilestoneAwards.deliver(load(),new Gateway(b),SOURCE,owner,17));
        assertTrue(MilestoneAwards.deliver(load(),new Gateway(bank()),SOURCE,owner,17)); assertEquals(BankStore.MAX_BALANCE,bank().balance(owner));
    }
    @Test void bankUnavailableDoesNotPreventDurableQualificationOrInventMoney() throws Exception {
        var s=initialized(); var b=bank(); var gateway=new Gateway(b); gateway.available=false;
        s.reserve(owner,"level:25",17); assertFalse(MilestoneAwards.deliver(s,gateway,SOURCE,owner,17));
        assertEquals(0,b.balance(owner)); assertFalse(s.registered()); assertEquals(17,load().totals().get(owner));
        gateway.available=true; assertTrue(MilestoneAwards.deliver(s,gateway,SOURCE,owner,17));
    }
    @Test void unknownUuidRetainsIncomeWithoutCreatingBankAccountUntilKnown() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank(); var gateway=new Gateway(b); gateway.known=false;
        assertFalse(MilestoneAwards.deliver(s,gateway,SOURCE,owner,17)); assertFalse(b.knows(owner)); assertEquals(17,load().totals().get(owner));
        gateway.known=true; assertTrue(MilestoneAwards.deliver(s,gateway,SOURCE,owner,17)); assertEquals(17,b.balance(owner));
    }
    @Test void otherNamespaceCannotStealRegisteredLineageAndWrongGenerationDoesNotMint() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank(); b.registerIncomeSource(SOURCE,UUID.randomUUID());
        assertThrows(IllegalStateException.class,()->MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); assertEquals(0,b.balance(owner)); assertFalse(s.registered());
    }
    @Test void unbackedTotalIsRefusedEvenWhenApiCallerRequestsMore() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank();
        assertThrows(IllegalArgumentException.class,()->MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,18)); assertEquals(0,b.balance(owner));
    }
    @Test void olderSourceThanBankReceiptIsConflictNotNegativeDeltaOrReset() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank();
        assertTrue(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17));
        b.creditEntitlement(SOURCE,s.lineage(),owner.toString(),owner,20);
        assertThrows(IllegalStateException.class,()->MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); assertEquals(20,b.balance(owner));
    }
    @Test void beforeReplaceFailureCannotCreateClaimWithoutObligation() throws Exception {
        var s=initialized(); Files.createDirectory(dir.resolve("milestone-awards.json.tmp"));
        assertThrows(IOException.class,()->s.reserve(owner,"level:25",17)); assertFalse(s.healthy());
        assertFalse(load().claimed(owner).contains("level:25")); assertTrue(load().totals().isEmpty());
    }
    @Test void afterReplaceFailureQuarantinesAndReloadFindsClaimAndAmountTogether() throws Exception {
        initialized(); var s=new MilestoneStore(dir,SOURCE,()->{throw new IOException("after replace");});
        assertThrows(IOException.class,()->s.reserve(owner,"level:25",17)); assertFalse(s.healthy());
        assertTrue(load().claimed(owner).contains("level:25")); assertEquals(17,load().totals().get(owner));
        assertThrows(IllegalStateException.class,()->s.reserve(owner,"level:50",3));
    }
    @Test void failedBankCreditKeepsSourceAndCanBeRetriedAfterBankRepair() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank();
        b.registerIncomeSource(SOURCE,s.lineage()); s.markRegistered(); Files.createDirectory(dir.resolve("core/bank.json.tmp"));
        assertFalse(MilestoneAwards.deliver(s,new Gateway(b),SOURCE,owner,17)); assertEquals(17,load().totals().get(owner));
        Files.delete(dir.resolve("core/bank.json.tmp")); assertTrue(MilestoneAwards.deliver(load(),new Gateway(bank()),SOURCE,owner,17)); assertEquals(17,bank().balance(owner));
    }
    @Test void nullMissingFractionalAndInvalidOwnerMetadataNeverResetSource() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var file=dir.resolve("milestone-awards.json"); String good=Files.readString(file);
        for(String key:List.of("schema","source","lineage","imported","registered","awards")) {
            var json=JsonParser.parseString(good).getAsJsonObject(); json.remove(key); String bad=json.toString(); Files.writeString(file,bad);
            assertThrows(IOException.class,this::load); assertEquals(bad,Files.readString(file));
        }
        var json=JsonParser.parseString(good).getAsJsonObject(); json.getAsJsonObject("awards").getAsJsonObject(owner.toString()).addProperty("level:25",1.5);
        Files.writeString(file,json.toString()); assertThrows(IOException.class,this::load);
        json=JsonParser.parseString(good).getAsJsonObject(); json.getAsJsonObject("awards").add("0-0-0-0-1",new JsonObject()); Files.writeString(file,json.toString()); assertThrows(IOException.class,this::load);
    }
    @Test void invalidAwardAmountsAndKeysCannotChangeExistingAwards() throws Exception {
        var s=initialized();
        assertThrows(IllegalArgumentException.class,()->s.reserve(owner,"level:25",-1));
        assertThrows(IllegalArgumentException.class,()->s.reserve(owner,"level:25",1_000_001));
        assertThrows(IllegalArgumentException.class,()->s.reserve(null,"level:25",1));
        assertThrows(IllegalArgumentException.class,()->s.reserve(owner,"bad key",1)); assertTrue(load().totals().isEmpty());
    }
    @Test void zeroPriceMilestoneIsStillOnceAndDoesNotGainMoneyAfterConfigReload() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",0); s=load(); s.reserve(owner,"level:25",50); assertTrue(load().totals().isEmpty());
        assertTrue(load().claimed(owner).contains("level:25"));
    }
    @Test void multipleCrossedLevelsShareOneAtomicReservationAndKeepFrozenPrices() throws Exception {
        var s=initialized(); s.reserveAll(owner,Map.of("level:25",17L,"level:50",3L));
        s=load(); assertEquals(20,s.totals().get(owner)); assertTrue(s.claimed(owner).containsAll(Set.of("level:25","level:50")));
        s.reserveAll(owner,Map.of("level:25",99L,"level:50",99L)); assertEquals(17,s.amount(owner,"level:25")); assertEquals(3,s.amount(owner,"level:50"));
    }
    @Test void invalidOrFailedBatchDoesNotLeaveFirstCrossedLevelPaidAlone() throws Exception {
        var s=initialized(); assertThrows(IllegalArgumentException.class,()->s.reserveAll(owner,Map.of("level:25",17L,"level:50",-1L)));
        assertTrue(load().totals().isEmpty());
        Files.createDirectory(dir.resolve("milestone-awards.json.tmp"));
        assertThrows(IOException.class,()->s.reserveAll(owner,Map.of("level:25",17L,"level:50",3L)));
        assertFalse(load().claimed(owner).contains("level:25")); assertFalse(load().claimed(owner).contains("level:50"));
    }

    @Test void bankAfterReplaceFailureRecoversReceiptWithoutPayingAgain() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var bank=bank();
        bank.registerIncomeSource(SOURCE,s.lineage()); s.markRegistered();
        var ambiguous=new BankStore(dir.resolve("core"),Logger.getAnonymousLogger(),()->{throw new IOException("after bank replace");}); ambiguous.load();
        assertFalse(MilestoneAwards.deliver(s,new Gateway(ambiguous),SOURCE,owner,17)); assertFalse(ambiguous.available());
        var reboot=bank(); assertEquals(17,reboot.balance(owner));
        assertTrue(MilestoneAwards.deliver(load(),new Gateway(reboot),SOURCE,owner,17)); assertEquals(17,bank().balance(owner));
    }

    @Test void movingLedgerToAnotherModuleOrPassingAnotherNamespaceCannotMint() throws Exception {
        var s=initialized(); s.reserve(owner,"level:25",17); var b=bank();
        assertThrows(IOException.class,()->new MilestoneStore(dir,"achievements-awards"));
        assertThrows(IllegalArgumentException.class,()->MilestoneAwards.deliver(s,new Gateway(b),"achievements-awards",owner,17));
        assertEquals(0,b.balance(owner)); assertEquals(17,load().totals().get(owner));
    }

    @Test void lostCoreLineageBeforeFirstAwardIsRestoredWithoutObligations() throws Exception {
        var s=initialized(); var original=bank();
        assertFalse(MilestoneAwards.deliver(s,new Gateway(original),SOURCE,null,0));
        UUID lineage=s.lineage(); assertTrue(s.registered());
        var empty=new BankStore(dir.resolve("empty-core"),Logger.getAnonymousLogger());empty.load();
        assertFalse(MilestoneAwards.deliver(s,new Gateway(empty),SOURCE,null,0));
        assertTrue(empty.incomeSourceAvailable(SOURCE,lineage));
        s.reserve(owner,"level:25",17);
        var older=new BankStore(dir.resolve("older-core"),Logger.getAnonymousLogger());older.load();
        assertThrows(IllegalStateException.class,()->MilestoneAwards.deliver(s,new Gateway(older),SOURCE,owner,17));
        assertFalse(older.incomeSourceAvailable(SOURCE,lineage));
    }

    @Test void bankLineageIsAdoptedOnlyBeforeLocalObligationsExist() throws Exception {
        UUID bankLineage = UUID.randomUUID();
        var b = bank();
        assertTrue(b.registerIncomeSource(SOURCE, bankLineage));
        assertEquals(bankLineage, b.incomeSourceLineage(SOURCE));

        var s = initialized();
        assertNotEquals(bankLineage, s.lineage());
        assertFalse(s.registered());
        assertTrue(s.totals().isEmpty());
        s.adoptLineage(bankLineage);
        var adopted = load();
        assertEquals(bankLineage, adopted.lineage());
        assertTrue(adopted.registered());
        adopted.reserve(owner, "level:25", 17);
        assertTrue(MilestoneAwards.deliver(adopted, new Gateway(bank()), SOURCE, owner, 17));
        assertEquals(17, bank().balance(owner));
    }

    @Test void backedObligationsRefuseLineageAdoptionAndDoNotRewriteBank() throws Exception {
        var s = initialized();
        s.reserve(owner, "level:25", 17);
        UUID other = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> s.adoptLineage(other));
        assertEquals(17, load().totals().get(owner));

        var registered = initialized();
        registered.markRegistered();
        assertThrows(IllegalStateException.class, () -> registered.adoptLineage(other));
        assertTrue(load().registered());
    }

    @Test void twoSourcesInOnePluginFolderKeepSeparateJournals() throws Exception {
        var skills=MilestoneStore.openIn(dir,"skills-awards"); skills.initialize(Map.of());
        skills.reserve(owner,"level:25",17);
        var crystals=MilestoneStore.openIn(dir,"skill-crystals"); crystals.initialize(Map.of());
        String crystalKey="skill-crystal:"+UUID.randomUUID();
        crystals.reserve(owner,crystalKey,9);
        var reopened=MilestoneStore.openIn(dir,"skills-awards");
        assertEquals(17,reopened.totals().get(owner));
        assertFalse(reopened.claimed(owner).contains(crystalKey));
        assertEquals(9,MilestoneStore.openIn(dir,"skill-crystals").totals().get(owner));
    }

    @Test void taggedJournalRefusesLoadAndLegacyCopyWithoutWriting() throws Exception {
        var legacy=new MilestoneStore(dir,SOURCE);legacy.initialize(Map.of(owner,Set.of("level:10")));
        var file=dir.resolve("milestone-awards.json");
        var original=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        for(String epoch:List.of("\"coins-v1\"","\"diamonds-v0\"","null","true","{}")) {
            var tagged=original.deepCopy();tagged.add("currencyEpoch",JsonParser.parseString(epoch));
            String content=tagged.toString();Files.writeString(file,content);
            assertThrows(IOException.class,()->new MilestoneStore(dir,SOURCE));
            assertThrows(IOException.class,()->MilestoneStore.openIn(dir,SOURCE));
            assertEquals(content,Files.readString(file));
            assertFalse(Files.exists(dir.resolve(SOURCE).resolve("milestone-awards.json")));
        }
        Files.writeString(file,original.toString());
        assertTrue(MilestoneStore.openIn(dir,SOURCE).claimed(owner).contains("level:10"));
        var target=dir.resolve(SOURCE).resolve("milestone-awards.json");
        var tagged=JsonParser.parseString(Files.readString(target)).getAsJsonObject();tagged.addProperty("currencyEpoch","coins-v1");
        String content=tagged.toString();Files.writeString(target,content);
        assertThrows(IOException.class,()->MilestoneStore.openIn(dir,SOURCE));
        assertEquals(content,Files.readString(target));
    }
    @Test void legacyJournalIsClaimedCopyByItsSourceAndLeftInPlace() throws Exception {
        var legacy=new MilestoneStore(dir,SOURCE); legacy.initialize(Map.of(owner,Set.of("level:10")));
        legacy.reserve(owner,"level:25",17);
        String bytes=Files.readString(dir.resolve("milestone-awards.json"));
        var claimed=MilestoneStore.openIn(dir,SOURCE);
        assertEquals(17,claimed.totals().get(owner));
        assertTrue(claimed.claimed(owner).contains("level:10"));
        assertEquals(bytes,Files.readString(dir.resolve("milestone-awards.json")));
        claimed.reserve(owner,"level:50",3);
        assertEquals(20,MilestoneStore.openIn(dir,SOURCE).totals().get(owner));
        assertEquals(17,new MilestoneStore(dir,SOURCE).totals().get(owner));
    }

    @Test void foreignLegacyJournalIsLeftUntouchedAndCannotBeClaimed() throws Exception {
        var legacy=new MilestoneStore(dir,SOURCE); legacy.initialize(Map.of());
        legacy.reserve(owner,"level:25",17);
        String bytes=Files.readString(dir.resolve("milestone-awards.json"));
        var crystals=MilestoneStore.openIn(dir,"skill-crystals"); crystals.initialize(Map.of());
        assertTrue(crystals.totals().isEmpty());
        assertEquals(bytes,Files.readString(dir.resolve("milestone-awards.json")));
    }

    @Test void corruptLegacyJournalStillFailsLoudBeforeAnyClaim() throws Exception {
        Files.writeString(dir.resolve("milestone-awards.json"),"{не json");
        assertThrows(IOException.class,()->MilestoneStore.openIn(dir,SOURCE));
    }

}
