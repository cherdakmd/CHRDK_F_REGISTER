package ru.cherdakmd.pvpprobe;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConsentLedgerTest {
    @Test void bothPlayersMustConsentInSameWorldAndConsentIsSingleUse() {
        var ledger=new ConsentLedger(); var a=UUID.randomUUID(); var b=UUID.randomUUID(); var world=UUID.randomUUID();
        ledger.grant(a,world,10); assertFalse(ledger.consume(a,b,world,20));
        ledger.grant(b,UUID.randomUUID(),10); assertFalse(ledger.consume(a,b,world,20));
        ledger.grant(b,world,10); assertFalse(ledger.consume(a,a,world,20));
        assertTrue(ledger.consume(a,b,world,20)); assertFalse(ledger.consume(a,b,world,20));
    }
    @Test void expiredRevokedAndClockRollbackFailClosed() {
        var ledger=new ConsentLedger(); var a=UUID.randomUUID(); var b=UUID.randomUUID(); var world=UUID.randomUUID();
        ledger.grant(a,world,100); ledger.grant(b,world,100);
        assertFalse(ledger.consume(a,b,world,99));
        assertFalse(ledger.consume(a,b,world,120_000_000_100L));
        ledger.grant(a,world,1000); ledger.grant(b,world,1000); ledger.revoke(a);
        assertFalse(ledger.consume(a,b,world,1001)); ledger.grant(a,world,1000);
        ledger.clear(); assertFalse(ledger.consume(a,b,world,1001));
    }
}
