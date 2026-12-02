package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated temporary data only. No plugin or website is registered here. */
class WebsiteCredentialJournalTest {
    @TempDir Path root;
    private static String hash(String password) { return WebsitePasswordHasher.hash(password); }
    @Test void passwordHashPersistsAndReplacementSurvivesRestart() throws Exception {
        UUID id=UUID.randomUUID(); String old="synthetic-website-password", replacement="synthetic-new-website-password";
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(id,"Alice",hash(old));
            assertEquals(id,journal.snapshot().get("alice").accountId());
            assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        }
        assertFalse(Files.readString(root.resolve("website-credentials.log")).contains(old));
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            assertTrue(WebsitePasswordHasher.verify(old,journal.snapshot().get("alice").hash()));
            journal.put(id,"Alice",hash(replacement));
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            String saved=journal.snapshot().get("alice").hash();
            assertFalse(WebsitePasswordHasher.verify(old,saved)); assertTrue(WebsitePasswordHasher.verify(replacement,saved));
        }
    }
    @Test void missingOrDuplicateInitializationDoesNotCreateOrOverwrite() throws Exception {
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        try (var journal=WebsiteCredentialJournal.createNew(root)) { journal.put(UUID.randomUUID(),"Alice",hash("synthetic-website-password")); }
        byte[] original=Files.readAllBytes(root.resolve("website-credentials.log"));
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.createNew(root));
        assertArrayEquals(original,Files.readAllBytes(root.resolve("website-credentials.log")));
    }
    @Test void incompleteWriteBlocksAllReopenWithoutRepair() throws Exception {
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.beginPendingWrite(); journal.putPending(UUID.randomUUID(),"Alice",hash("synthetic-website-password"));
            assertThrows(IOException.class,journal::snapshot);
        }
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        assertTrue(Files.exists(root.resolve("website-write.pending")));
    }
    @Test void finishedPendingWriteIsDurableAndVisibleOnlyAfterFinish() throws Exception {
        UUID id=UUID.randomUUID();
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.beginPendingWrite(); journal.putPending(id,"Alice",hash("synthetic-website-password"));
            assertThrows(IOException.class,journal::snapshot); journal.finishPendingWrite();
            assertEquals(id,journal.snapshot().get("alice").accountId());
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) { assertEquals(id,journal.snapshot().get("alice").accountId()); }
    }
    @Test void existingNameCannotBeClaimedByDifferentIdentity() throws Exception {
        UUID id=UUID.randomUUID();
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(id,"Alice",hash("synthetic-website-password"));
            assertThrows(IOException.class,() -> journal.put(UUID.randomUUID(),"ALICE",hash("synthetic-other-password")));
            assertEquals(id,journal.snapshot().get("alice").accountId());
        }
    }
    @Test void corruptTailAndRecordAreRejectedWithoutRepair() throws Exception {
        try (var journal=WebsiteCredentialJournal.createNew(root)) { journal.put(UUID.randomUUID(),"Alice",hash("synthetic-website-password")); }
        Path file=root.resolve("website-credentials.log"); byte[] original=Files.readAllBytes(file);
        Files.write(file,java.util.Arrays.copyOf(original,original.length-1));
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        Files.writeString(file,new String(original,StandardCharsets.US_ASCII).replace("alice","alixe"));
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
    }
    @Test void unexpectedOrChangedPendingMarkerPoisonsCurrentInstance() throws Exception {
        Path marker=root.resolve("website-write.pending");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.beginPendingWrite(); byte[] contents=Files.readAllBytes(marker); contents[0]^=1; Files.write(marker,contents);
            assertThrows(IOException.class,journal::finishPendingWrite);
        }
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        assertTrue(Files.exists(marker));
    }
    @Test void sameSizeModificationOrReplacementWhileOpenPoisonsInstance() throws Exception {
        Path file=root.resolve("website-credentials.log"), saved=root.resolve("saved"), copy=root.resolve("copy");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(UUID.randomUUID(),"Alice",hash("synthetic-website-password"));
            byte[] good=Files.readAllBytes(file), bad=good.clone(); bad[bad.length-2]^=1;
            Files.write(file,bad); assertThrows(IOException.class,journal::snapshot);
            Files.write(file,good); assertThrows(IOException.class,journal::snapshot);
        }
        try (var journal=WebsiteCredentialJournal.openExisting(root)) {
            Files.write(copy,Files.readAllBytes(file)); Files.move(file,saved); Files.move(copy,file);
            assertThrows(IOException.class,journal::snapshot); Files.delete(file); Files.move(saved,file);
            assertThrows(IOException.class,journal::snapshot);
        }
    }
    @Test void deletedFileAndRestoredFileCannotReactivateOpenInstance() throws Exception {
        Path file=root.resolve("website-credentials.log"), saved=root.resolve("saved");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            journal.put(UUID.randomUUID(),"Alice",hash("synthetic-website-password")); Files.move(file,saved);
            assertThrows(IOException.class,journal::snapshot); Files.move(saved,file);
            assertThrows(IOException.class,journal::snapshot);
        }
    }
    @Test void unexpectedRecoveryMarkerPreventsUseAndDoesNotCreateNewJournal() throws Exception {
        Path marker=root.resolve("website-recovery.pending");
        try (var journal=WebsiteCredentialJournal.createNew(root)) {
            Files.writeString(marker,"unexpected"); assertThrows(IOException.class,journal::snapshot);
            Files.delete(marker); assertThrows(IOException.class,journal::snapshot);
        }
        Files.writeString(marker,"unexpected");
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.openExisting(root));
        Files.delete(root.resolve("website-credentials.log"));
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.createNew(root));
        assertFalse(Files.exists(root.resolve("website-credentials.log")));
    }

    @Test void pendingMarkerPreventsCreationOfMissingJournal() throws Exception {
        Files.writeString(root.resolve("website-write.pending"),"unfinished");
        assertThrows(IOException.class,() -> WebsiteCredentialJournal.createNew(root));
        assertFalse(Files.exists(root.resolve("website-credentials.log")));
    }

}
