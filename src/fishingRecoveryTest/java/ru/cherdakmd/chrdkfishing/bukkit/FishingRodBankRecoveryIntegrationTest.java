package ru.cherdakmd.chrdkfishing.bukkit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkfishing.RodToken;
import ru.cherdakmd.chrdkfishing.RodUpgradeJournal;
import ru.cherdakmd.chrdkregister.BankStore;
import ru.cherdakmd.chrdkregister.api.AuctionPayment;
import ru.cherdakmd.chrdkregister.api.BankCharge;
import static org.junit.jupiter.api.Assertions.*;

/** Real Core bank and SQLite rod journal; native playerdata and transport faults are simulated. */
class FishingRodBankRecoveryIntegrationTest {
    @TempDir Path root;
    private static final String SOURCE="fishing-horizons-rod";
    private final UUID lineage=UUID.randomUUID(), owner=UUID.randomUUID(), rod=UUID.randomUUID();
    private final byte[] key=new byte[32];
    private Path file() { return root.resolve("rod.db"); }
    private BankStore reload() { var bank=new BankStore(root,Logger.getAnonymousLogger()); bank.load(); return bank; }
    private BankStore initialize() {
        var bank=reload(); assertTrue(bank.registerIncomeSource(SOURCE,lineage));
        assertEquals(1000,bank.depositMinor(owner,"Alice",1000,false)); return bank;
    }
    /** Mirrors CoreRodBank's bank-only BankCharge mapping, not the Bukkit player adapter. */
    private final class RealBank implements RodUpgradeJournal.Bank {
        final BankStore bank; boolean loseResponse;
        RealBank(BankStore bank) { this.bank=bank; }
        private BankCharge payment(RodUpgradeJournal.Charge c) {
            return new BankCharge(SOURCE,c.lineage(),c.sequence(),c.transaction(),c.owner(),c.minor(),c.minor(),0,0,
                    AuctionPayment.hash(c.before(),c.before()),AuctionPayment.hash(c.before(),c.after()),true,10000);
        }
        public long cursor(UUID id) { return bank.bankChargeSequence(SOURCE,id); }
        public RodUpgradeJournal.Status status(RodUpgradeJournal.Charge charge) {
            return RodUpgradeJournal.Status.valueOf(bank.bankChargeStatus(payment(charge)).name());
        }
        public void charge(RodUpgradeJournal.Charge charge) throws IOException {
            if (!bank.settleCharge(payment(charge))) return;
            if (loseResponse) { loseResponse=false; throw new IOException("Simulated lost debit reply"); }
        }
    }
    private static final class Inventory implements RodUpgradeJournal.Inventory {
        String snapshot="before"; UUID witness; int writes; boolean loseResponse;
        public RodUpgradeJournal.Transfer recover(UUID owner,UUID tx,String before,String after) throws IOException {
            if (tx.equals(witness)) return RodUpgradeJournal.Transfer.APPLIED;
            if (!snapshot.equals(before)) return RodUpgradeJournal.Transfer.CONFLICT;
            snapshot=after; witness=tx; writes++;
            if (loseResponse) { loseResponse=false; throw new IOException("Simulated uncertain playerdata save"); }
            return RodUpgradeJournal.Transfer.APPLIED;
        }
    }
    @Test void committedDebitAndPlayerTransferAreNotRepeatedAcrossRestarts() throws Exception {
        var initial=new RealBank(initialize()); initial.loseResponse=true; var inventory=new Inventory();
        var token=RodToken.issue(key,rod,2);
        try (var journal=new RodUpgradeJournal(file(),lineage,key,true)) {
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.prepare(owner,UUID.randomUUID(),null,token,100,"before","after",initial));
            assertThrows(IOException.class,() -> journal.recover(initial,inventory,true));
            assertEquals(900,reload().balanceMinor(owner)); assertEquals(0,inventory.writes);
        }
        var afterBank=new RealBank(reload()); inventory.loseResponse=true;
        try (var journal=new RodUpgradeJournal(file(),lineage,key,false)) {
            assertThrows(IOException.class,() -> journal.recover(afterBank,inventory,false));
            assertEquals(RodUpgradeJournal.Result.CONFLICT,journal.cancelUnpaid(afterBank));
        }
        var restarted=new RealBank(reload());
        try (var journal=new RodUpgradeJournal(file(),lineage,key,false)) {
            assertEquals(RodUpgradeJournal.Result.DONE,journal.recover(restarted,inventory,false));
            assertEquals(RodUpgradeJournal.Result.DONE,journal.recover(restarted,inventory,false));
            assertTrue(journal.current(token)); assertTrue(journal.ready(restarted)); assertNull(journal.pendingOwner());
            assertEquals(1,inventory.writes); assertEquals(900,reload().balanceMinor(owner));
        }
    }
    @Test void restoredOlderRodJournalCannotOperateAgainstNewerCoreBank() throws Exception {
        var bank=new RealBank(initialize());
        try (var journal=new RodUpgradeJournal(file(),lineage,key,true)) { assertTrue(journal.ready(bank)); }
        Path old=root.resolve("old.db"); Files.copy(file(),old);
        try (var journal=new RodUpgradeJournal(file(),lineage,key,false)) {
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.prepare(owner,UUID.randomUUID(),null,RodToken.issue(key,rod,2),100,"before","after",bank));
            assertEquals(RodUpgradeJournal.Result.DONE,journal.recover(bank,new Inventory(),true));
        }
        var restarted=new RealBank(reload());
        try (var journal=new RodUpgradeJournal(old,lineage,key,false)) {
            assertFalse(journal.ready(restarted));
            assertEquals(RodUpgradeJournal.Result.CONFLICT,journal.prepare(owner,UUID.randomUUID(),null,RodToken.issue(key,UUID.randomUUID(),2),100,"before","after",restarted));
            assertEquals(RodUpgradeJournal.Result.CONFLICT,journal.recover(restarted,new Inventory(),false));
            assertEquals(900,reload().balanceMinor(owner));
        }
    }
    @Test void unpaidPendingIntentIsNotChargedAutomaticallyAfterRestart() throws Exception {
        var bank=new RealBank(initialize()); var inventory=new Inventory();
        try (var journal=new RodUpgradeJournal(file(),lineage,key,true)) {
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.prepare(owner,UUID.randomUUID(),null,RodToken.issue(key,rod,2),100,"before","after",bank));
        }
        var restarted=new RealBank(reload());
        try (var journal=new RodUpgradeJournal(file(),lineage,key,false)) {
            assertEquals(RodUpgradeJournal.Result.WAIT,journal.recover(restarted,inventory,false));
            assertEquals(RodUpgradeJournal.Result.DONE,journal.cancelUnpaid(restarted));
            assertEquals(0,inventory.writes); assertEquals(1000,reload().balanceMinor(owner));
        }
    }
}
