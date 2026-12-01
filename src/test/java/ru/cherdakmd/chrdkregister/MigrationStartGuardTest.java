package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MigrationStartGuardTest {
    @TempDir Path plugins;

    @Test void markerOfAnyTypeBlocksAndAbsenceAllowsStartup() throws Exception {
        Path data=plugins.resolve("plugin"), marker=plugins.resolve(MigrationStartGuard.MARKER);
        MigrationStartGuard.requireClear(data);
        Files.writeString(marker,"anything, including a partial transaction");
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(data));
        Files.delete(marker); Files.createDirectory(marker);
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(data));
        Files.delete(marker); Files.createSymbolicLink(marker,plugins.resolve("missing"));
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(data));
        Files.delete(marker); MigrationStartGuard.requireClear(data);
    }
    @Test void unavailableParentFailsClosed() throws Exception {
        Path missing=plugins.resolve("missing/plugin");
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(missing));
        Files.writeString(plugins.resolve("not-a-directory"),"x");
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(plugins.resolve("not-a-directory/plugin")));
        assertThrows(IOException.class,() -> MigrationStartGuard.requireClear(null));
    }
}
