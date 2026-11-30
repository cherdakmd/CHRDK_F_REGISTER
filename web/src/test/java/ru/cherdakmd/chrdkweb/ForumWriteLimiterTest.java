package ru.cherdakmd.chrdkweb;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ForumWriteLimiterTest {
    @Test void rollingLimitsArePerAccountAndExpireExactlyAtWindow() {
        var time=new AtomicLong(0); var limit=new ForumWriteLimiter(time::get);
        UUID alice=UUID.randomUUID(), bob=UUID.randomUUID();
        for (int i=0;i<5;i++) assertTrue(limit.allow(alice,true));
        assertFalse(limit.allow(alice,true));
        assertTrue(limit.allow(bob,true));
        for (int i=0;i<25;i++) assertTrue(limit.allow(alice,false));
        assertFalse(limit.allow(alice,false));
        time.set(Duration.ofMinutes(1).toNanos()-1); assertFalse(limit.allow(alice,true));
        time.incrementAndGet(); assertTrue(limit.allow(alice,true));
    }
    @Test void simultaneousWritesCannotExceedLimit() throws Exception {
        var limit=new ForumWriteLimiter(() -> 0L); UUID player=UUID.randomUUID();
        try (var pool=Executors.newFixedThreadPool(20)) {
            var start=new CountDownLatch(1);
            var tasks=java.util.stream.IntStream.range(0,80).mapToObj(i -> pool.submit(() -> {
                start.await(); return limit.allow(player,false);
            })).toList();
            start.countDown(); int accepted=0;
            for (var task:tasks) if(task.get(5,TimeUnit.SECONDS)) accepted++;
            assertEquals(30,accepted);
        }
    }
    @Test void capacityRejectsNewAccountsRatherThanDiscardingActiveLimits() {
        var time=new AtomicLong(0); var limit=new ForumWriteLimiter(time::get);
        UUID first=UUID.randomUUID(); assertTrue(limit.allow(first,true));
        for(int i=1;i<5000;i++) assertTrue(limit.allow(UUID.randomUUID(),false));
        assertFalse(limit.allow(UUID.randomUUID(),false));
        for(int i=1;i<5;i++) assertTrue(limit.allow(first,true));
        assertFalse(limit.allow(first,true));
        time.set(Duration.ofMinutes(1).toNanos());
        assertTrue(limit.allow(UUID.randomUUID(),false));
    }
    @Test void backwardsClockCannotClearActiveLimits() {
        var time=new AtomicLong(Duration.ofMinutes(2).toNanos()); var limit=new ForumWriteLimiter(time::get);
        UUID player=UUID.randomUUID();
        for(int i=0;i<5;i++) assertTrue(limit.allow(player,true));
        time.set(0); assertFalse(limit.allow(player,true));
    }
}
