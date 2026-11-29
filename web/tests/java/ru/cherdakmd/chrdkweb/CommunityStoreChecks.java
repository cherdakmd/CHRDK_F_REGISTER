package ru.cherdakmd.chrdkweb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone smoke checks; run with assertions enabled. */
public final class CommunityStoreChecks {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("chrdk-web-test-");
        var alice = new CommunityStore.Identity(UUID.randomUUID(), "Alice_1");
        String topic;
        try (var store = new CommunityStore(root)) {
            topic = store.createTopic(alice,"Hello", "Привет <script>alert(1)</script>");
            store.addReply(alice,topic,"Здравствуйте");
            store.addFeedback(alice,"PRIVATE_FEEDBACK_CHECK");
            String publicView = store.publicJson();
            assert publicView.contains("Hello") && publicView.contains("Здравствуйте") : publicView;
            assert !publicView.contains("PRIVATE_FEEDBACK_CHECK") && !publicView.contains(alice.accountId().toString());
            try (var ignored = new CommunityStore(root)) { throw new AssertionError("Concurrent process lock not enforced"); } catch (java.io.IOException expected) { }
            try { store.addReply(alice,topic," "); throw new AssertionError("Empty accepted"); } catch (IllegalArgumentException expected) { }
            try { store.addFeedback(alice,"x\u0000y"); throw new AssertionError("Control char accepted"); } catch (IllegalArgumentException expected) { }
            try { store.createTopic(null,"h","b"); throw new AssertionError("Missing identity accepted"); } catch (IllegalArgumentException expected) { }
            var error = new AtomicReference<Throwable>();
            var start = new CountDownLatch(1);
            var threads = new Thread[8];
            for (int i=0;i<threads.length;i++) {
                threads[i]=new Thread(() -> { try { start.await(); store.addReply(alice,topic,"parallel"); } catch(Throwable e) { error.set(e); } });
                threads[i].start();
            }
            start.countDown(); for (Thread t:threads) t.join();
            if (error.get() != null) throw new AssertionError(error.get());
            assert store.publicJson().split("parallel",-1).length == 9;
        }
        try (var store = new CommunityStore(root)) {
            assert store.publicJson().contains("Hello") : "lost data after restart";
            assert store.publicJson().split("parallel",-1).length == 9;
            assert !store.publicJson().contains("PRIVATE_FEEDBACK_CHECK");
        }
        Path unwritable = Files.createTempDirectory("chrdk-web-fail-");
        try (var store = new CommunityStore(unwritable)) {
            Files.createDirectory(unwritable.resolve("community.json"));
            try { store.createTopic(alice,"Uncommitted", "Failure"); throw new AssertionError("Write unexpectedly succeeded"); }
            catch (java.io.IOException expected) { }
            assert !store.publicJson().contains("Uncommitted") : "memory mutated despite failed write";
        }
        Files.writeString(root.resolve("community.json"),"{ broken");
        try (var ignored = new CommunityStore(root)) { throw new AssertionError("Corrupt data accepted"); } catch (java.io.IOException expected) { }
        assert Files.readString(root.resolve("community.json")).equals("{ broken") : "corrupt data overwritten";
        String releases = ReleaseFeed.parse("[{\"tag_name\":\"rc.63\",\"draft\":false,\"prerelease\":true,\"html_url\":\"https://bad.invalid\"},{\"tag_name\":\"missing-flags\"}]");
        assert releases.contains("github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/rc.63") && !releases.contains("bad.invalid") && !releases.contains("missing-flags");
        System.out.println("Community persistence, privacy, locking, validation, concurrency and feed: OK");
    }
}
