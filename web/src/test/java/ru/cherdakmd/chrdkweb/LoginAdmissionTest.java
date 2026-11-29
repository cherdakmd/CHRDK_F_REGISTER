package ru.cherdakmd.chrdkweb;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LoginAdmissionTest {
    private final AtomicLong clock = new AtomicLong();
    private InetAddress ip(int last) throws Exception { return InetAddress.getByAddress(new byte[]{10, 0, 0, (byte) last}); }
    private LoginAdmission admission(int concurrency, int global, int account, int ip, int keys) {
        return new LoginAdmission(concurrency, global, account, ip, keys, Duration.ofSeconds(10), clock::get);
    }
    @Test void limitsAllAttemptsPerAccountAndIpIncludingCaseVariants() throws Exception {
        try (var admission = admission(2, 20, 2, 3, 20)) {
            try (var permit = admission.acquire("Alice", ip(1))) { assertNotNull(permit); }
            try (var permit = admission.acquire("alice", ip(2))) { assertNotNull(permit); }
            assertNull(admission.acquire("ALICE", ip(3)));
            try (var permit = admission.acquire("Bob", ip(1))) { assertNotNull(permit); }
            try (var permit = admission.acquire("Carol", ip(1))) { assertNotNull(permit); }
            assertNull(admission.acquire("Dave", ip(1)));
            clock.set(Duration.ofSeconds(10).toNanos());
            try (var permit = admission.acquire("ALICE", ip(1))) { assertNotNull(permit); }
            assertNull(admission.acquire("bad name", ip(1)));
            assertNull(admission.acquire("Alice", null));
        }
    }
    @Test void capsGlobalVolumeConcurrencyAndReleasesOnce() throws Exception {
        try (var admission = admission(1, 2, 2, 2, 4)) {
            var permit = admission.acquire("Alice", ip(1)); assertNotNull(permit);
            assertNull(admission.acquire("Bob", ip(2)));
            permit.close(); permit.close();
            try (var second = admission.acquire("Bob", ip(2))) {
                assertNotNull(second); assertNull(admission.acquire("Carol", ip(3)));
            }
            assertNull(admission.acquire("Carol", ip(3)));
            clock.set(Duration.ofSeconds(10).toNanos());
            try (var next = admission.acquire("Carol", ip(3))) { assertNotNull(next); }
        }
    }
    @Test void boundedKeysFailClosedAndExpiredKeysAreReclaimed() throws Exception {
        try (var admission = admission(2, 20, 10, 10, 1)) {
            try (var permit = admission.acquire("Alice", ip(1))) { assertNotNull(permit); }
            assertNull(admission.acquire("Bob", ip(1)));
            assertNull(admission.acquire("Alice", ip(2)));
            clock.set(Duration.ofSeconds(10).toNanos());
            try (var permit = admission.acquire("Bob", ip(2))) { assertNotNull(permit); }
        }
    }
    @Test void concurrentAcquisitionCannotExceedCpuLimit() throws Exception {
        try (var admission = admission(2, 30, 30, 30, 30); var executor = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<LoginAdmission.Permit>>();
            for (int i=0; i<8; i++) { final int n=i; futures.add(executor.submit(() -> { start.await(); return admission.acquire("User" + n, ip(n)); })); }
            start.countDown(); var permits = new ArrayList<LoginAdmission.Permit>();
            for (var future : futures) { var p = future.get(5, TimeUnit.SECONDS); if (p != null) permits.add(p); }
            assertEquals(2, permits.size()); permits.forEach(LoginAdmission.Permit::close);
        }
    }
    @Test void sameAccountCannotRunInParallelEvenAcrossIpsAndWindowExpiry() throws Exception {
        try (var admission = admission(4, 20, 10, 10, 20)) {
            var first=admission.acquire("Alice",ip(1)); assertNotNull(first);
            assertFalse(first.toString().contains("alice"));
            assertNull(admission.acquire("ALICE",ip(2)));
            clock.set(Duration.ofSeconds(10).toNanos());
            assertNull(admission.acquire("alice",ip(3)));
            try (var other=admission.acquire("Bob",ip(2))) { assertNotNull(other); }
            first.close(); first.close();
            try (var replacement=admission.acquire("aLiCe",ip(4))) { assertNotNull(replacement); }
        }
    }
    @Test void concurrentSameAccountHasOneWinner() throws Exception {
        try (var admission=admission(8,30,30,30,30); var executor=Executors.newFixedThreadPool(8)) {
            var start=new CountDownLatch(1);
            var futures=new ArrayList<java.util.concurrent.Future<LoginAdmission.Permit>>();
            for (int i=0; i<8; i++) { final int n=i; futures.add(executor.submit(() -> {
                start.await(); return admission.acquire(n%2 == 0 ? "Alice" : "ALICE",ip(n));
            })); }
            start.countDown();
            var permits=new ArrayList<LoginAdmission.Permit>();
            for (var f : futures) { var p=f.get(5,TimeUnit.SECONDS); if (p != null) permits.add(p); }
            assertEquals(1,permits.size());
            permits.get(0).close();
            try (var next=admission.acquire("Alice",ip(9))) { assertNotNull(next); }
        }
    }
    @Test void closeRejectsFutureWorkAndAllowsInflightRelease() throws Exception {
        var admission = admission(1, 2, 2, 2, 2);
        var permit = admission.acquire("Alice", ip(1)); assertNotNull(permit);
        admission.close(); assertNull(admission.acquire("Bob", ip(2)));
        permit.close(); permit.close(); admission.close();
    }
    @Test void monotonicCounterWrapDoesNotProlongWindow() throws Exception {
        clock.set(Long.MAX_VALUE - 5);
        try (var admission = new LoginAdmission(1, 1, 1, 1, 1, Duration.ofNanos(10), clock::get)) {
            try (var permit = admission.acquire("Alice", ip(1))) { assertNotNull(permit); }
            clock.set(Long.MIN_VALUE + 2); assertNull(admission.acquire("Alice", ip(1)));
            clock.set(Long.MIN_VALUE + 4);
            try (var permit = admission.acquire("Alice", ip(1))) { assertNotNull(permit); }
        }
    }
}
