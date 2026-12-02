package ru.cherdakmd.chrdkregister;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import ru.cherdakmd.chrdkregister.api.CoreWebGateway;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated tests: not a production login or an actual game account integration. */
class ExperimentalWebLoginCodesTest {
    private static CoreWebGateway.Principal principal() { return new CoreWebGateway.Principal(UUID.randomUUID(),"Alice",4,UUID.randomUUID()); }
    @Test void oneUseNoSecretsInStringAndReplacement() {
        try(var codes=new ExperimentalWebLoginCodes(2,Duration.ofMinutes(2))) {
            var account=principal(); var first=codes.issue(account); var next=codes.issue(account);
            assertEquals(32,next.secret().length()); assertNotEquals(first.secret(),next.secret());
            assertFalse(next.toString().contains(next.secret()));
            assertNull(codes.consume(first.secret())); assertEquals(account,codes.consume(next.secret()));
            assertNull(codes.consume(next.secret())); assertNull(codes.consume("bad"));
        }
    }
    @Test void expireRevokeCapacityAndCloseFailClosed() {
        var clock=new AtomicLong(); var account=principal(); var another=principal();
        var codes=new ExperimentalWebLoginCodes(1,Duration.ofSeconds(10),new SecureRandom(),clock::get);
        var code=codes.issue(account);
        assertThrows(IllegalStateException.class,()->codes.issue(another));
        clock.set(Duration.ofSeconds(10).toNanos()); assertNull(codes.consume(code.secret()));
        code=codes.issue(another); codes.revoke(another.accountId()); assertNull(codes.consume(code.secret()));
        code=codes.issue(account); codes.close(); assertNull(codes.consume(code.secret()));
        assertThrows(IllegalStateException.class,()->codes.issue(account));
    }
    @Test void concurrentConsumeHasExactlyOneWinner() throws Exception {
        try(var codes=new ExperimentalWebLoginCodes(2,Duration.ofMinutes(1)); var pool=Executors.newFixedThreadPool(12)) {
            var account=principal(); var code=codes.issue(account).secret(); var start=new CountDownLatch(1);
            var tasks=new java.util.ArrayList<java.util.concurrent.Future<CoreWebGateway.Principal>>();
            for(int i=0;i<12;i++) tasks.add(pool.submit(()->{start.await(); return codes.consume(code);}));
            start.countDown(); int successes=0;
            for(var task:tasks) if(account.equals(task.get())) successes++;
            assertEquals(1,successes);
        }
    }
    @Test void invalidPrincipalIsRejectedAndClockGoingBackInvalidatesCode() {
        var clock=new AtomicLong(20);
        try(var codes=new ExperimentalWebLoginCodes(1,Duration.ofSeconds(1),new SecureRandom(),clock::get)) {
            assertThrows(IllegalArgumentException.class,()->codes.issue(new CoreWebGateway.Principal(UUID.randomUUID(),"bad name",0,UUID.randomUUID())));
            var secret=codes.issue(principal()).secret(); clock.set(19); assertNull(codes.consume(secret));
        }
    }
}
