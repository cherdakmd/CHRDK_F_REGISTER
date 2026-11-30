package ru.cherdakmd.chrdkranks;

import java.util.Optional;
import java.util.UUID;

/** Read-only server-side source of playtime titles, not donation ranks or authorization. */
public interface ChrdkRanksApi {
    /** Empty id/name means a known player has not yet reached a title. */
    record PublicTitle(String id, String name) { }

    /**
     * Resolve a previously verified UUID, including offline players. An empty Optional
     * means the source/player data is unavailable, not that the player has no title.
     * The title is plain text; consumers must escape it when displaying it. This API
     * does not disclose the hours, reward, commands, UUID or donation status and does
     * not prove that an account exists or may be shown on the public website.
     */
    Optional<PublicTitle> publicTitle(UUID playerId);
}
