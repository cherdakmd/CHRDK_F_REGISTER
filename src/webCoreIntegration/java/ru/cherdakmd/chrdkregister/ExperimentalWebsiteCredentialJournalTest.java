package ru.cherdakmd.chrdkregister;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentalWebsiteCredentialJournalTest {
    @TempDir Path root;
    @Test void survivesReopenAndStoresOnlySaltedHash() throws Exception {
        var id=UUID.randomUUID(); String raw="separate-website-password",hash=WebsitePasswordHasher.hash(raw);
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.put(id,"Alice",hash);
            assertEquals(id,journal.snapshot().get("alice").accountId());
            assertFalse(journal.snapshot().get("alice").toString().contains(hash));
            assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        }
        assertFalse(Files.readString(root.resolve("website-credentials.log")).contains(raw));
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(root)) {
            var entry=journal.snapshot().get("alice"); assertNotNull(entry);
            assertTrue(WebsitePasswordHasher.verify(raw,entry.hash())); assertFalse(WebsitePasswordHasher.verify("wrong-password",entry.hash()));
            journal.put(id,"Alice",WebsitePasswordHasher.hash("replacement-website-password"));
        }
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(root)) {
            assertFalse(WebsitePasswordHasher.verify(raw,journal.snapshot().get("alice").hash()));
            assertTrue(WebsitePasswordHasher.verify("replacement-website-password",journal.snapshot().get("alice").hash()));
        }
    }
    @Test void missingTruncatedAndCorruptStateAreNeverRecreatedSilently() throws Exception {
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.put(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("separate-website-password"));
        }
        Path file=root.resolve("website-credentials.log"); byte[] original=Files.readAllBytes(file);
        Files.write(file,java.util.Arrays.copyOf(original,original.length-1));
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        Files.write(file,original); String changed=new String(original,StandardCharsets.US_ASCII).replace("alice","alixe");
        Files.writeString(file,changed,StandardCharsets.US_ASCII);
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
    }
    @Test void separatePasswordBindingSurvivesRestartAndJournalLossRevokesSessions() throws Exception {
        var player=new ru.cherdakmd.chrdkregister.api.CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
        String pending;
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root);
             var site=new ExperimentalSeparateWebsiteCredentials(new Object(),player::equals,journal,id -> id.equals(player.accountId()) ? player : null)) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            assertNotNull(site.authenticate("Alice","separate-website-password"));
            pending=site.issueForAuthenticatedGamePlayer(player);
        }
        try (var journal=ExperimentalWebsiteCredentialJournal.openExisting(root);
             var site=new ExperimentalSeparateWebsiteCredentials(new Object(),player::equals,journal,id -> id.equals(player.accountId()) ? player : null)) {
            assertFalse(site.bind(pending,"replacement-website-password"));
            var session=site.authenticate("Alice","separate-website-password"); assertNotNull(session);
            Files.delete(root.resolve("website-credentials.log"));
            assertFalse(site.valid(session)); assertNull(site.authenticate("Alice","separate-website-password"));
        }
    }
    @Test void differentIdentityCannotTakeBoundNameAndDeletedFileFailsClosed() throws Exception {
        var id=UUID.randomUUID();
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.put(id,"Alice",WebsitePasswordHasher.hash("separate-website-password"));
            assertThrows(java.io.IOException.class,() -> journal.put(UUID.randomUUID(),"ALICE",WebsitePasswordHasher.hash("other-website-password")));
            assertEquals(id,journal.snapshot().get("alice").accountId());
            Files.delete(root.resolve("website-credentials.log"));
            assertThrows(java.io.IOException.class,journal::snapshot);
        }
    }
    @Test void unexpectedPendingMarkerAlwaysBlocksReopenWithoutRepair() throws Exception {
        try (var ignored=ExperimentalWebsiteCredentialJournal.createNew(root)) { }
        Path marker=root.resolve("website-write.pending");
        Files.writeString(marker,"invalid");
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        assertEquals("invalid",Files.readString(marker)); Files.delete(marker);
        Files.createDirectory(marker);
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        assertTrue(Files.isDirectory(marker)); Files.delete(marker);
        Files.createSymbolicLink(marker,root.resolve("missing-target"));
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        assertTrue(Files.isSymbolicLink(marker));
    }

    @Test void replacementWithSameSizeWhileOpenIsDeniedAndCannotBeReenabled() throws Exception {
        Path file=root.resolve("website-credentials.log"), original=root.resolve("original.log"), replacement=root.resolve("replacement.log");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.put(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("separate-website-password"));
            byte[] bytes=Files.readAllBytes(file); Files.write(replacement,bytes);
            Files.move(file,original); Files.move(replacement,file);
            assertEquals((long)bytes.length,Files.size(file)); // same length and content, different file object
            assertThrows(java.io.IOException.class,journal::snapshot);
            Files.delete(file); Files.move(original,file);
            assertThrows(java.io.IOException.class,journal::snapshot); // no automatic re-enable
        }
    }

    @Test void replacingFileInvalidatesExistingSiteEvidence() throws Exception {
        var player=new ru.cherdakmd.chrdkregister.api.CoreWebGateway.Principal(UUID.randomUUID(),"Alice",1,UUID.randomUUID());
        Path file=root.resolve("website-credentials.log"), original=root.resolve("old.log"), copy=root.resolve("copy.log");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root);
             var site=new ExperimentalSeparateWebsiteCredentials(new Object(),player::equals,journal,id -> id.equals(player.accountId()) ? player : null)) {
            assertTrue(site.bind(site.issueForAuthenticatedGamePlayer(player),"separate-website-password"));
            var evidence=site.authenticate("Alice","separate-website-password"); assertNotNull(evidence);
            Files.write(copy,Files.readAllBytes(file)); Files.move(file,original); Files.move(copy,file);
            assertFalse(site.valid(evidence));
            Files.delete(file); Files.move(original,file);
            assertFalse(site.valid(evidence)); assertNull(site.authenticate("Alice","separate-website-password"));
        }
    }

    @Test void unexpectedMarkerDuringUsePoisonsJournal() throws Exception {
        Path marker=root.resolve("website-write.pending");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            Files.writeString(marker,"unexpected");
            assertThrows(java.io.IOException.class,journal::snapshot);
            Files.delete(marker);
            assertThrows(java.io.IOException.class,journal::snapshot); // never resumes automatically
        }
    }
    @Test void substitutedPendingMarkerCannotCompleteTheWrite() throws Exception {
        Path marker=root.resolve("website-write.pending"), old=root.resolve("old-marker"), copy=root.resolve("copy-marker");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.beginPendingWrite(); Files.write(copy,Files.readAllBytes(marker));
            Files.move(marker,old); Files.move(copy,marker);
            String hash=WebsitePasswordHasher.hash("separate-website-password");
            assertThrows(java.io.IOException.class,() -> journal.putPending(UUID.randomUUID(),"Alice",hash));
            Files.delete(marker); Files.move(old,marker);
            assertThrows(java.io.IOException.class,journal::finishPendingWrite);
        }
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
        assertTrue(Files.exists(marker));
    }
    @Test void modifiedPendingMarkerCannotCompleteTheWrite() throws Exception {
        Path marker=root.resolve("website-write.pending");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.beginPendingWrite(); byte[] contents=Files.readAllBytes(marker); contents[0]^=1;
            Files.write(marker,contents); // same path and length, changed contents
            assertThrows(java.io.IOException.class,journal::finishPendingWrite);
        }
        assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
    }

    @Test void unexpectedRecoveryMarkerPoisonsRunningJournalAndBlocksOpen() throws Exception {
        Path marker=root.resolve("website-recovery.pending");
        try (var journal=ExperimentalWebsiteCredentialJournal.createNew(root)) {
            journal.put(UUID.randomUUID(),"Alice",WebsitePasswordHasher.hash("separate-website-password"));
            Files.writeString(marker,"unexpected");
            assertThrows(java.io.IOException.class,journal::snapshot);
            assertThrows(java.io.IOException.class,() -> ExperimentalWebsiteCredentialJournal.openExisting(root));
            Files.delete(marker);
            assertThrows(java.io.IOException.class,journal::snapshot);
        }
    }

}
