package ru.cherdakmd.chrdkregister;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Startup fence for an interrupted experimental Core/Web migration.
 * Not an installer, process lock, or protection from deletion/rollback of the marker.
 * Both plugins inspect the SAME name in their common plugins directory.
 */
final class MigrationStartGuard {
    static final String MARKER = "CHRDK-Core-Web-migration.blocked";
    private MigrationStartGuard() { }

    static void requireClear(Path pluginDataDirectory) throws IOException {
        if (pluginDataDirectory == null) throw new IOException("Migration guard path unavailable");
        Path parent=pluginDataDirectory.toAbsolutePath().normalize().getParent();
        if (parent == null || !Files.readAttributes(parent, BasicFileAttributes.class).isDirectory())
            throw new IOException("Plugin directory unavailable");
        try {
            // The content and type are irrelevant: even a dangling symlink blocks startup.
            Files.readAttributes(parent.resolve(MARKER), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            // A vanished/inaccessible parent must not masquerade as an absent marker.
            if (!Files.readAttributes(parent, BasicFileAttributes.class).isDirectory())
                throw new IOException("Plugin directory unavailable");
            return;
        }
        throw new IOException("Unresolved Core/Web migration marker");
    }
}
