package ru.cherdakmd.chrdkclaims;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import ru.cherdakmd.chrdkregister.BankStore;
import ru.cherdakmd.chrdkregister.api.ClaimExchange;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

/** Real canonical source + real canonical Core. The test port models bank-only Claims settlement. */
class ClaimFinanceTest {
    @TempDir Path dir;
    final Logger log=Logger.getAnonymousLogger();
    final UUID owner=UUID.randomUUID(),buyer=UUID.randomUUID();
    final long now=System.currentTimeMillis();
    ClaimStore store; Bank bank;
    class Bank implements ClaimFinance.Bank {
        BankStore root=new BankStore(dir.resolve("root"),log);
        boolean hide,hideAfterCommit,refuse,legacyCurrency=true; int commits; long inventoryDiamonds=28; Runnable afterResolve=()->{};
        public boolean currencyReady() { return legacyCurrency; }
        Bank() {root.load();root.open(owner,"Owner");root.open(buyer,"Buyer");root.deposit(buyer,"Buyer",100);root.flush();}
        UUID id(String name) {return name.equalsIgnoreCase("Owner")?owner:name.equalsIgnoreCase("Buyer")?buyer:null;}
        public boolean ready(String name) {return !hide&&id(name)!=null&&root.importLegacyClaims(id(name),name,store.legacyTreasuryOf(name));}
        public long balance(String name) {return root.balance(id(name));}
        public long spendable(String name) {return balance(name);}
        public boolean exchange(Map<String,Long> deltas,String payer) {throw new AssertionError("legacy callback forbidden");}
        public boolean registered(UUID id) {return !hide&&root.claimSourceRegistered(id);}
        public boolean register(UUID id) {return !hide&&root.registerClaimSource(id);}
        public UUID registeredLineage() {return hide?null:root.incomeSourceLineage("claim-land");}
        public long sequence(UUID id) {return hide?-1L:root.claimSequence(id);}
        public Map<UUID,Long> resolve(Map<String,Long> changes,String payer) {
            var result=new LinkedHashMap<UUID,Long>();
            for(var e:changes.entrySet()) {
                if(!ready(e.getKey()))return null;
                long after=balance(e.getKey())+e.getValue();
                if(after<0||after>1_000_000_000L)return null;
                result.merge(id(e.getKey()),e.getValue(),Long::sum);
            }
            afterResolve.run();
            return result;
        }
        public ClaimExchange.Status status(ClaimExchange t) {return hide?ClaimExchange.Status.UNAVAILABLE:root.claimStatus(t);}
        public ClaimExchange.Status commit(ClaimExchange t) {commits++;if(refuse)return ClaimExchange.Status.MISSING;var result=root.commitClaim(t);if(hideAfterCommit){hide=true;return ClaimExchange.Status.UNAVAILABLE;}return result;}
    }
    void start() {store=new ClaimStore(dir.resolve("claims"),log);store.load();bank=new Bank();attach();}
    void attach() {store.accounts(bank);store.finance=new ClaimFinance(store,bank);assertTrue(store.finance.recover());}
    void restart() {store=new ClaimStore(dir.resolve("claims"),log);store.load();bank.hide=false;bank.hideAfterCommit=false;bank.root.load();attach();}
    Path file() {return dir.resolve("claims/claims-data.json");}
    Claim claim() {var c=new Claim("world",0,0,"Owner",now);c.members.add("Friend");c.setRole("Friend",Claim.Role.ACCESS);store.add(c);return c;}
    boolean buy() {return ClaimLand.buy(store,"world",0,0,"Buyer",30,now+ClaimMath.DAY_MILLIS);}
    @Test void unavailableCurrencyStopsBeforeSourceRegistrationOrFileCreation() {
        store=new ClaimStore(dir.resolve("fresh-claims"),log);store.load();bank=new Bank();bank.legacyCurrency=false;
        store.accounts(bank);store.finance=new ClaimFinance(store,bank);
        assertFalse(store.finance.binding());assertFalse(store.finance.recover());
        assertFalse(Files.exists(dir.resolve("fresh-claims/claims-data.json")));
        assertNull(bank.root.incomeSourceLineage("claim-land"));
    }
    @Test void currencyChangeAfterQuoteDoesNotPrepareOrCharge() throws Exception {
        start(); String before=Files.readString(file()); bank.afterResolve=()->bank.legacyCurrency=false;
        assertFalse(buy());assertEquals(0,bank.commits);assertEquals(100,bank.balance("Buyer"));
        assertNull(store.financialPending());assertEquals(before,Files.readString(file()));
    }
    @Test void pendingCommittedReceiptCannotPublishDomainInUnknownCurrency() throws Exception {
        start();bank.hideAfterCommit=true;assertFalse(buy());assertNotNull(store.financialPending());
        assertEquals(70,bank.balance("Buyer"));String pending=Files.readString(file());
        bank.hide=false;bank.hideAfterCommit=false;bank.legacyCurrency=false;
        assertFalse(store.finance.recover());assertNotNull(store.financialPending());assertNull(store.claimAt("world",0,0));
        assertEquals(pending,Files.readString(file()));assertEquals(1,bank.commits);
        bank.legacyCurrency=true;assertTrue(store.finance.recover());
        assertEquals("Buyer",store.claimAt("world",0,0).owner);assertEquals(70,bank.balance("Buyer"));assertEquals(1,bank.commits);
    }
    @Test void readReadyCannotRegisterImportFundsRecoverOrChangeEitherSnapshot() {
        start();String source=store.domainJson(),root=bank.root.snapshotJson();
        assertTrue(store.finance.readReady());assertEquals(source,store.domainJson());assertEquals(root,bank.root.snapshotJson());
        var fresh=new ClaimStore(dir.resolve("fresh"),log);fresh.load();
        assertFalse(new ClaimFinance(fresh,bank).readReady());assertFalse(fresh.financialRegistered());assertEquals(root,bank.root.snapshotJson());
        bank.hide=true;assertFalse(store.finance.readReady());assertEquals(source,store.domainJson());assertEquals(root,bank.root.snapshotJson());
    }
    @Test void circleBuysAllChunksInOneDurableTransaction() {
        start(); var cells=List.of(new ClaimCircle.Cell(2,0),new ClaimCircle.Cell(3,0),new ClaimCircle.Cell(4,0));
        assertTrue(ClaimLand.buyCircle(store,"world",cells,"Buyer",20,now+ClaimMath.DAY_MILLIS));
        assertEquals(40,bank.balance("Buyer")); assertEquals(60,store.diamondsSpent()); assertEquals(1,store.financialSequence());
        restart(); for(var cell:cells) assertEquals("Buyer",store.claimAt("world",cell.x(),cell.z()).owner);
        assertEquals(40,bank.balance("Buyer"));
    }
    @Test void circleRefusalNeverBuysOnlyPart() {
        start(); store.add(new Claim("world",4,0,"Owner",now));
        var cells=List.of(new ClaimCircle.Cell(0,0),new ClaimCircle.Cell(3,0));
        assertFalse(ClaimLand.buyCircle(store,"world",cells,"Buyer",20,now+1));
        assertNull(store.claimAt("world",0,0)); assertEquals(100,bank.balance("Buyer")); assertEquals(0,store.financialSequence());
        assertFalse(ClaimLand.buyCircle(store,"world",List.of(cells.get(0),cells.get(0)),"Buyer",20,now+1));
        assertNull(store.claimAt("world",0,0)); assertEquals(100,bank.balance("Buyer"));
    }
    @Test void circleUncertainCommitProtectsAllAndRecoversTogether() {
        start(); bank.hideAfterCommit=true;
        var cells=List.of(new ClaimCircle.Cell(0,0),new ClaimCircle.Cell(1,0));
        assertFalse(ClaimLand.buyCircle(store,"world",cells,"Buyer",20,now+1));
        assertNull(store.claimAt("world",0,0)); assertNull(store.claimAt("world",1,0));
        assertNotNull(store.protectedClaimAt("world",0,0)); assertNotNull(store.protectedClaimAt("world",1,0));
        assertEquals(60,bank.balance("Buyer")); restart();
        assertEquals("Buyer",store.claimAt("world",0,0).owner); assertEquals("Buyer",store.claimAt("world",1,0).owner);
        assertEquals(60,bank.balance("Buyer")); assertEquals(1,store.financialSequence());
    }
    @Test void circleBankRefusalLeavesNoDebitOrClaims() {
        start(); bank.refuse=true;
        var cells=List.of(new ClaimCircle.Cell(0,0),new ClaimCircle.Cell(1,0));
        assertFalse(ClaimLand.buyCircle(store,"world",cells,"Buyer",20,now+1));
        assertNull(store.claimAt("world",0,0)); assertNull(store.claimAt("world",1,0));
        assertEquals(100,bank.balance("Buyer")); assertEquals(0,store.financialSequence());
        assertNull(store.financialPending()); assertFalse(store.finance.busy());
    }
    @Test void circlePrepareFailureDoesNotDebitOrPartiallyClaim() throws Exception {
        start(); Files.createDirectory(dir.resolve("claims/claims-data.json.tmp"));
        var cells=List.of(new ClaimCircle.Cell(0,0),new ClaimCircle.Cell(1,0));
        assertFalse(ClaimLand.buyCircle(store,"world",cells,"Buyer",20,now+1));
        assertEquals(0,bank.commits); assertEquals(100,bank.balance("Buyer"));
        assertNull(store.claimAt("world",0,0)); assertNull(store.claimAt("world",1,0));
    }
    @Test void circleMergingOwnedTerritoryPreservesExistingPaymentAndRights() {
        start(); var old=new Claim("world",0,0,"Buyer",now+12345);
        old.members.add("Friend"); old.setRole("Friend",Claim.Role.CONTAINER); old.greeting="Hello";
        store.add(old);
        assertTrue(ClaimLand.buyCircle(store,"world",List.of(new ClaimCircle.Cell(1,0),new ClaimCircle.Cell(2,0)),"Buyer",20,now+ClaimMath.DAY_MILLIS));
        restart();
        assertEquals(now+12345,store.claimAt("world",0,0).paidUntil);
        for(int x=0;x<=2;x++) {
            var claim=store.claimAt("world",x,0);
            assertEquals(Claim.Role.CONTAINER,claim.memberRole("Friend")); assertEquals("Hello",claim.greeting);
        }
        assertEquals(60,bank.balance("Buyer"));
    }
    @Test void circleInsufficientFundsDoesNotMutate() {
        start(); var cells=List.of(new ClaimCircle.Cell(0,0),new ClaimCircle.Cell(1,0));
        assertFalse(ClaimLand.buyCircle(store,"world",cells,"Buyer",60,now+1));
        assertNull(store.claimAt("world",0,0)); assertNull(store.claimAt("world",1,0)); assertEquals(100,bank.balance("Buyer"));
    }
    @Test void newLandAndStatisticsAppearOnlyWithDurableDebit() {start();assertTrue(buy());assertEquals(70,bank.balance("Buyer"));assertEquals("Buyer",store.claimAt("world",0,0).owner);assertEquals(30,store.diamondsSpent());assertEquals(1,store.financialSequence());restart();assertEquals(30,store.diamondsSpent());assertEquals(70,bank.balance("Buyer"));}
    @Test void unknownCommitKeepsBeforeLiveAndProtectsPendingNewChunk() {start();bank.hideAfterCommit=true;assertFalse(buy());assertNull(store.claimAt("world",0,0));assertNotNull(store.protectedClaimAt("world",0,0));assertEquals(0,store.diamondsSpent());assertEquals(70,bank.balance("Buyer"));assertTrue(store.finance.busy());restart();assertEquals("Buyer",store.claimAt("world",0,0).owner);assertEquals(70,bank.balance("Buyer"));assertEquals(30,store.diamondsSpent());}
    @Test void pendingPreventsAnotherPurchaseEvenForAnotherChunk() {start();bank.hideAfterCommit=true;buy();assertFalse(ClaimLand.buy(store,"world",1,0,"Buyer",30,now+1));assertEquals(70,bank.balance("Buyer"));assertNull(store.claimAt("world",1,0));}
    @Test void knownBankRefusalCancelsWithoutDomainOrMoney() {start();bank.refuse=true;assertFalse(buy());assertFalse(store.finance.busy());assertNull(store.financialPending());assertNull(store.claimAt("world",0,0));assertEquals(100,bank.balance("Buyer"));}
    @Test void sourcePrepareFailureDoesNotCommitCore() throws Exception {start();Files.createDirectory(dir.resolve("claims/claims-data.json.tmp"));assertFalse(buy());assertEquals(0,bank.commits);assertEquals(100,bank.balance("Buyer"));assertNull(store.claimAt("world",0,0));}
    @Test void sourcePrepareAfterRenameAmbiguityRecoversCanonicalIntent() {start();var original=store;store=new ClaimStore(dir.resolve("claims"),log,()->{throw new IOException("prepare uncertain");});store.load();store.accounts(bank);store.finance=new ClaimFinance(store,bank);assertFalse(buy());assertFalse(store.moneyAvailable());assertEquals(100,bank.balance("Buyer"));restart();assertEquals("Buyer",store.claimAt("world",0,0).owner);assertEquals(70,bank.balance("Buyer"));assertNotEquals(original,store);}
    @Test void ackAfterRenameFailureDoesNotOverwriteCommittedDomainAtShutdown() throws Exception {start();final int[] writes={0};store=new ClaimStore(dir.resolve("claims"),log,()->{if(++writes[0]==2)throw new IOException("ack uncertain");});store.load();store.accounts(bank);store.finance=new ClaimFinance(store,bank);assertFalse(buy());assertEquals(70,bank.balance("Buyer"));String ack=Files.readString(file());store.markDirty();store.save();assertEquals(ack,Files.readString(file()));restart();assertEquals("Buyer",store.claimAt("world",0,0).owner);assertEquals(1,store.financialSequence());assertEquals(70,bank.balance("Buyer"));}
    @Test void registrationAckRestoresMissingCoreBindingOnlyBeforeFinancialHistory() {start();UUID lineage=store.financialLineage();bank.root=new BankStore(dir.resolve("empty-root"),log);bank.root.load();assertTrue(store.finance.recover());assertTrue(bank.root.claimSourceRegistered(lineage));bank.root.open(owner,"Owner");bank.root.open(buyer,"Buyer");bank.root.deposit(buyer,"Buyer",100);bank.root.flush();assertTrue(buy());assertEquals(1,store.financialSequence());
        bank.root=new BankStore(dir.resolve("older-root"),log);bank.root.load();assertFalse(store.finance.recover());assertFalse(bank.root.claimSourceRegistered(lineage));}
    @Test void firstRegistrationPersistsSourceBeforeCallingCore() {start();assertTrue(Files.isRegularFile(file()));UUID lineage=store.financialLineage();assertTrue(store.financialRegistered());assertTrue(bank.root.claimSourceRegistered(lineage));restart();assertEquals(lineage,store.financialLineage());}
    @Test void emptyBankLineageAdoptionPreservesClaimsAndTreasuryDomain() {
        store=new ClaimStore(dir.resolve("claims"),log);store.load();assertEquals(23,store.addTreasury("Owner",23));bank=new Bank();attach();
        var c=claim();c.greeting="welcome";store.setLimitOverride("Owner",7);String domain=store.domainJson();UUID old=store.financialLineage(),replacement=UUID.randomUUID();
        bank.root=new BankStore(dir.resolve("reset-core"),log);bank.root.load();bank.root.open(owner,"Owner");bank.root.open(buyer,"Buyer");assertTrue(bank.root.registerClaimSource(replacement));
        assertNotEquals(old,bank.registeredLineage());assertEquals(0,bank.sequence(replacement));assertEquals("lineage-mismatch-safe-to-adopt",store.finance.recoveryReason());
        assertTrue(store.finance.recover());assertEquals(replacement,store.financialLineage());assertTrue(store.financialRegistered());assertEquals(0,store.financialSequence());assertNull(store.financialPending());assertEquals(23,store.legacyTreasuryOf("Owner"));assertEquals(domain,store.domainJson());
        restart();assertEquals(replacement,store.financialLineage());assertEquals(23,store.legacyTreasuryOf("Owner"));assertEquals(domain,store.domainJson());assertTrue(store.finance.readReady());
    }
    @Test void differentBankLineageWithCommittedClaimCannotBeAdopted() {
        start();claim();String domain=store.domainJson();UUID old=store.financialLineage(),replacement=UUID.randomUUID();
        bank.root=new BankStore(dir.resolve("used-core"),log);bank.root.load();assertTrue(bank.root.registerClaimSource(replacement));
        var committed=new ClaimExchange(UUID.randomUUID(),replacement,1,"land-buy",Map.of(),ClaimExchange.hash("already committed"));assertEquals(ClaimExchange.Status.COMMITTED,bank.root.commitClaim(committed));
        assertFalse(store.finance.recover());assertEquals(old,store.financialLineage());assertEquals(0,store.financialSequence());assertNull(store.financialPending());assertEquals(domain,store.domainJson());assertEquals(1,bank.sequence(replacement));assertEquals("lineage-mismatch-financial-history",store.finance.recoveryReason());
    }
    @Test void localFinancialHistoryPreventsAdoptingAnEmptyDifferentCoreLineage() {
        start();assertTrue(buy());String domain=store.domainJson();UUID old=store.financialLineage(),replacement=UUID.randomUUID();
        bank.root=new BankStore(dir.resolve("history-core"),log);bank.root.load();assertTrue(bank.root.registerClaimSource(replacement));
        assertEquals(0,bank.sequence(replacement));assertFalse(store.finance.recover());assertEquals(old,store.financialLineage());assertEquals(1,store.financialSequence());assertNull(store.financialPending());assertEquals(domain,store.domainJson());assertEquals("lineage-mismatch-financial-history",store.finance.recoveryReason());
    }
    @Test void localPendingPreventsAdoptingAnEmptyDifferentCoreLineage() {
        start();bank.hideAfterCommit=true;assertFalse(buy());var pending=store.financialPending();assertNotNull(pending);String domain=store.domainJson();UUID old=store.financialLineage(),replacement=UUID.randomUUID();
        assertEquals(ClaimExchange.Status.COMMITTED,bank.root.claimStatus(pending.exchange()));
        bank.root=new BankStore(dir.resolve("pending-core"),log);bank.root.load();assertTrue(bank.root.registerClaimSource(replacement));bank.hide=false;bank.hideAfterCommit=false;
        assertEquals(0,bank.sequence(replacement));assertFalse(store.finance.recover());assertEquals(old,store.financialLineage());assertEquals(pending,store.financialPending());assertEquals(domain,store.domainJson());assertEquals("lineage-mismatch-financial-history",store.finance.recoveryReason());
    }
    @Test void coreHighWaterAheadOfLocalWithoutPendingRemainsBlockedAndVisible() {
        start();UUID lineage=store.financialLineage();var committed=new ClaimExchange(UUID.randomUUID(),lineage,1,"land-upkeep",Map.of(),ClaimExchange.hash("committed without local ack"));assertEquals(ClaimExchange.Status.COMMITTED,bank.root.commitClaim(committed));
        assertFalse(store.finance.readReady());assertFalse(store.finance.recover());assertEquals(lineage,store.financialLineage());assertEquals(0,store.financialSequence());assertNull(store.financialPending());assertEquals("sequence-mismatch",store.finance.recoveryReason());
    }
    @Test void missingRegistrationAckRetriesSamePersistedLineage() throws Exception {start();UUID lineage=store.financialLineage();var json=JsonParser.parseString(Files.readString(file())).getAsJsonObject();json.getAsJsonObject("finance").addProperty("registered",false);Files.writeString(file(),json.toString());restart();assertEquals(lineage,store.financialLineage());assertTrue(store.financialRegistered());}
    @Test void sellbackCreditAndRemovalAreRecoveredTogether() {start();var c=claim();bank.hideAfterCommit=true;assertFalse(ClaimLand.sellback(store,c,12));assertSame(c,store.claimAt("world",0,0));assertEquals(12,bank.balance("Owner"));restart();assertNull(store.claimAt("world",0,0));assertEquals(12,bank.balance("Owner"));}
    @Test void regionSaleMovesAllChunksRolesTaxAndAccountsOnce() {start();var c=claim();var adjacent=new Claim("world",1,0,"Owner",now);store.add(adjacent);c.salePrice=30;adjacent.salePrice=30;assertTrue(ClaimLand.trade(store,c,"Buyer",3));assertSame(c,store.claimAt("world",0,0));assertSame(adjacent,store.claimAt("world",1,0));assertEquals("Buyer",c.owner);assertEquals("Buyer",adjacent.owner);assertTrue(c.members.isEmpty());assertTrue(c.explicitRoles().isEmpty());assertEquals(3,store.taxBurned());assertEquals(27,bank.balance("Owner"));assertEquals(70,bank.balance("Buyer"));restart();assertEquals(3,store.taxBurned());}
    @Test void sellerCapRefusesEntireSaleAndKeepsMemberRoles() {start();var c=claim();c.salePrice=30;bank.root.setBalance(owner,"Owner",BankStore.MAX_BALANCE);assertFalse(ClaimLand.trade(store,c,"Buyer",3));assertEquals("Owner",c.owner);assertEquals(Claim.Role.ACCESS,c.roleOf("Friend"));assertEquals(100,bank.balance("Buyer"));assertEquals(0,store.taxBurned());}
    @Test void rentalPrepayDebtAndTenantAccessPublishTogetherAndPreserveReferences() {start();var c=claim();c.debtDays=2;c.rentOffer=30;assertNull(ClaimRentals.take(store,c,"Buyer",30,now,2));assertSame(c,store.claimAt("world",0,0));assertEquals("Buyer",c.tenant);assertEquals(24,bank.balance("Owner"));assertEquals(70,bank.balance("Buyer"));assertEquals(0,c.debtDays);assertEquals(now+ClaimMath.DAY_MILLIS,c.rentUntil);assertTrue(c.paidUntil>=c.rentUntil);restart();assertEquals("Buyer",store.claimAt("world",0,0).tenant);}
    @Test void rentalUnknownDoesNotGrantAccessAndPendingBlocksOfferStop() {start();var c=claim();c.rentOffer=30;bank.hideAfterCommit=true;assertEquals("finance.unavailable",ClaimRentals.take(store,c,"Buyer",30,now,2));assertEquals("",c.tenant);assertEquals("finance.unavailable",ClaimRentals.offer(store,c,"Owner",0,now));assertEquals("finance.unavailable",ClaimRentals.stop(store,c,"Buyer"));restart();assertEquals("Buyer",store.claimAt("world",0,0).tenant);assertEquals(70,bank.balance("Buyer"));}
    @Test void renewalUsesFrozenAgreedPriceAndNoDowntimeBackcharge() {start();var c=claim();c.rentOffer=10;assertNull(ClaimRentals.take(store,c,"Buyer",10,now,0));c.rentOffer=99;long late=now+30*ClaimMath.DAY_MILLIS;assertEquals(1,ClaimRentals.settle(store,c,late,0));assertEquals(late+ClaimMath.DAY_MILLIS,c.rentUntil);assertEquals(80,bank.balance("Buyer"));assertEquals(0,ClaimRentals.settle(store,c,late,0));}
    @Test void genuineShortageEndsRentalWithoutDebitButUnavailablePreservesIt() {start();var c=claim();c.rentOffer=100;assertNull(ClaimRentals.take(store,c,"Buyer",100,now,0));bank.hide=true;assertEquals(0,ClaimRentals.settle(store,c,now+ClaimMath.DAY_MILLIS,0));assertEquals("Buyer",c.tenant);bank.hide=false;assertEquals(-1,ClaimRentals.settle(store,c,now+ClaimMath.DAY_MILLIS,0));assertEquals("",c.tenant);assertEquals(0,bank.balance("Buyer"));}
    @Test void upkeepChargeDebtAndDateAreOneDomainTransition() {start();var c=claim();bank.root.deposit(owner,"Owner",12);c.debtDays=2;var step=ClaimUpkeep.day(store,c,3,3);assertNotNull(step);assertEquals(9,step.charged());assertEquals(0,c.debtDays);assertEquals(now+ClaimMath.DAY_MILLIS,c.paidUntil);assertEquals(3,bank.balance("Owner"));restart();assertEquals(now+ClaimMath.DAY_MILLIS,store.claimAt("world",0,0).paidUntil);}
    @Test void debtPaymentPublishesDecrementWithDebit() {start();var c=claim();c.debtDays=3;bank.root.deposit(owner,"Owner",7);assertEquals(6,ClaimUpkeep.debt(store,c,3));assertEquals(1,c.debtDays);assertEquals(1,bank.balance("Owner"));restart();assertEquals(1,store.claimAt("world",0,0).debtDays);}
    @Test void graceReleaseIsInSameDurableZeroMoneyTransition() {start();var c=claim();c.debtDays=3;bank.hideAfterCommit=true;assertNull(ClaimUpkeep.day(store,c,3,3));assertSame(c,store.claimAt("world",0,0));restart();assertNull(store.claimAt("world",0,0));assertEquals(0,bank.balance("Owner"));}
    @Test void upkeepUnavailableDoesNotAdvanceDateOrDebt() {start();var c=claim();bank.hide=true;assertNull(ClaimUpkeep.day(store,c,3,3));assertEquals(now,c.paidUntil);assertEquals(0,c.debtDays);}
    @Test void physicalInventoryCannotSupplementAnInsufficientPersonalBank() {start();bank.root.setBalance(buyer,"Buyer",2);assertFalse(buy());assertEquals(2,bank.balance("Buyer"));assertEquals(28,bank.inventoryDiamonds);assertNull(store.claimAt("world",0,0));assertEquals(0,bank.commits);}
    @Test void sourceRevisionChangeDuringBankResolutionCannotPublishAnObsoleteDomain() {start();bank.afterResolve=()->store.addNotice("Buyer","notice");assertFalse(buy());assertNull(store.claimAt("world",0,0));assertEquals(100,bank.balance("Buyer"));assertNull(store.financialPending());}
    @Test void autosaveCannotReplaceFrozenPendingWithStaleRam() throws Exception {start();bank.hideAfterCommit=true;buy();String wal=Files.readString(file());store.markDirty();store.save();assertEquals(wal,Files.readString(file()));restart();assertEquals(30,store.diamondsSpent());}
    @Test void canonicalLongDatesAndRoleMapsSurviveFrozenRestartExactly() {start();var c=claim();c.paidUntil=9_007_199_254_740_993L;c.members.add("Another");c.setRole("Another",Claim.Role.CONTAINER);bank.hideAfterCommit=true;assertFalse(ClaimLand.buy(store,"other",2,3,"Buyer",1,now+1));restart();assertEquals(9_007_199_254_740_993L,store.claimAt("world",0,0).paidUntil);assertEquals(Claim.Role.ACCESS,store.claimAt("world",0,0).roleOf("Friend"));assertEquals(Claim.Role.CONTAINER,store.claimAt("world",0,0).roleOf("Another"));}
    @Test void malformedFinancialMetadataKeepsLandProtectedAndOriginalUntouched() throws Exception {start();claim();store.save();var json=JsonParser.parseString(Files.readString(file())).getAsJsonObject();json.getAsJsonObject("finance").addProperty("sequence",1.5);String bad=json.toString();Files.writeString(file(),bad);store=new ClaimStore(dir.resolve("claims"),log);store.load();assertFalse(store.moneyAvailable());assertNotNull(store.claimAt("world",0,0));store.save();assertEquals(bad,Files.readString(file()));}
    @Test void liveRestoreCannotRewindFiscalLineage() {start();assertEquals(ClaimStore.RestoreResult.PROTECTED,store.restoreFrom("claims-data.json.bak"));}
    @Test void alteredLiveReferenceCannotOverwriteAcceptedWal() throws Exception {start();var c=claim();c.rentOffer=30;bank.hideAfterCommit=true;ClaimRentals.take(store,c,"Buyer",30,now,2);String wal=Files.readString(file());c.owner="Tampered";store.markDirty();store.save();assertEquals(wal,Files.readString(file()));bank.hide=false;assertFalse(store.finance.recover());assertFalse(store.moneyAvailable());restart();assertEquals("Owner",store.claimAt("world",0,0).owner);assertEquals("Buyer",store.claimAt("world",0,0).tenant);}
    @Test void pendingBlocksStoreMutatorsAndPreservesDeferredNotices() {start();var c=claim();store.addNotice("Owner","saved");c.rentOffer=30;bank.hideAfterCommit=true;ClaimRentals.take(store,c,"Buyer",30,now,2);assertThrows(IllegalStateException.class,()->store.remove(c));assertThrows(IllegalStateException.class,()->store.setLimitOverride("Owner",5));assertThrows(IllegalStateException.class,()->store.addNotice("Owner","new"));assertTrue(store.pollNotices("Owner").isEmpty());restart();assertEquals(List.of("saved"),store.pollNotices("Owner"));}
    @Test void mutableReferenceChangeWithoutRevisionIsDetectedAfterBankResolution() {start();var c=claim();bank.afterResolve=()->c.owner="External";assertFalse(ClaimLand.buy(store,"other",2,3,"Buyer",30,now+1));assertEquals("External",c.owner);assertNull(store.claimAt("other",2,3));assertNull(store.financialPending());assertEquals(100,bank.balance("Buyer"));}
    @Test void clampedCatchupDateIsFrozenWithThePaidDay() {start();var c=claim();bank.root.deposit(owner,"Owner",10);long clamp=now+100*ClaimMath.DAY_MILLIS;assertNotNull(ClaimUpkeep.day(store,c,3,3,clamp));assertEquals(clamp,c.paidUntil);restart();assertEquals(clamp,store.claimAt("world",0,0).paidUntil);assertEquals(7,bank.balance("Owner"));}
    @Test void futureSchemaRetainsKnownLandButRefusesAllFinancialWrites() throws Exception {start();claim();store.save();var json=JsonParser.parseString(Files.readString(file())).getAsJsonObject();json.addProperty("version",5);String bad=json.toString();Files.writeString(file(),bad);store=new ClaimStore(dir.resolve("claims"),log);store.load();assertFalse(store.moneyAvailable());assertNotNull(store.claimAt("world",0,0));store.save();assertEquals(bad,Files.readString(file()));}

    @Test void overflowingSpendStatisticRefusesWithoutTouchingBankOrInventory() {start();store.addDiamondsSpent(Long.MAX_VALUE);bank.root.setBalance(buyer,"Buyer",100);assertFalse(buy());assertEquals(100,bank.balance("Buyer"));assertEquals(28,bank.inventoryDiamonds);assertNull(store.claimAt("world",0,0));assertEquals(Long.MAX_VALUE,store.diamondsSpent());}
    @Test void unreadableSourceCannotMakeUnknownLandUnprotected() throws Exception {start();String bad="{ broken JSON";Files.writeString(file(),bad);store=new ClaimStore(dir.resolve("claims"),log);store.load();assertFalse(store.moneyAvailable());assertNotNull(store.protectedClaimAt("world",123,456));store.save();assertEquals(bad,Files.readString(file()));}
    @Test void liveReloadCannotEvadeThePendingGuard() {start();bank.hideAfterCommit=true;buy();assertThrows(IllegalStateException.class,store::load);assertNotNull(store.financialPending());}

    boolean shareClan(Claim.Role role) {
        return store.finance.execute("clan-share", shadow -> ClaimClanSharing.set(shadow,"world",0,0,"Owner","stable-clan",role),Boolean.TRUE::equals,false);
    }
    @Test void sharingIsDurableWithoutChangingAnyPersonalOrCollectiveBalance() {
        start(); var c=claim(); long before=bank.balance("Buyer");
        assertTrue(shareClan(Claim.Role.CONTAINER)); assertSame(c,store.claimAt("world",0,0));
        assertEquals("stable-clan",c.clanId()); assertEquals(before,bank.balance("Buyer")); assertEquals(0,bank.balance("Owner"));
        restart(); assertEquals("stable-clan",store.claimAt("world",0,0).clanId());
        assertEquals(Claim.Role.ACCESS,store.claimAt("world",0,0).roleOf("Friend"));
    }
    @Test void sharingUnknownCommitKeepsOldProtectionUntilExactFrozenRecovery() {
        start(); claim(); bank.hideAfterCommit=true; assertFalse(shareClan(Claim.Role.BUILD));
        assertEquals("",store.claimAt("world",0,0).clanId()); assertNotNull(store.financialPending());
        restart(); assertEquals("stable-clan",store.claimAt("world",0,0).clanId());
        assertEquals(1,store.financialSequence()); assertEquals(0,bank.balance("Owner"));
    }
    @Test void rejectedSharingNeverPublishesMetadata() {
        start(); claim(); bank.refuse=true; assertFalse(shareClan(Claim.Role.BUILD));
        assertEquals("",store.claimAt("world",0,0).clanId()); assertNull(store.financialPending());
    }
    @Test void saleClearsOldClanBindingInsideSameMoneyDomain() {
        start(); var c=claim(); c.shareClan("old-clan",Claim.Role.BUILD); c.salePrice=30;
        assertTrue(ClaimLand.trade(store,c,"Buyer",3)); assertEquals("",store.claimAt("world",0,0).clanId());
        restart(); assertEquals("",store.claimAt("world",0,0).clanId());
    }

}
