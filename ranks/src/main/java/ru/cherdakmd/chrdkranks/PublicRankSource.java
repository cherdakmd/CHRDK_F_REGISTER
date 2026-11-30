package ru.cherdakmd.chrdkranks;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import ru.cherdakmd.chrdkregister.Messages;

/** Projection of the playtime ladder, without hours, commands, donor rank or rewards. */
final class PublicRankSource {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private PublicRankSource() { }

    static Optional<ChrdkRanksApi.PublicTitle> read(PlaytimeStore store, List<RankLadder.Rank> ladder, UUID playerId) {
        if (store == null || playerId == null || ladder == null || ladder.isEmpty()) return Optional.empty();
        var seconds = store.secondsSnapshot(playerId);
        if (seconds.isEmpty()) return Optional.empty();
        int index = RankLadder.tierIndex(ladder, seconds.getAsLong());
        if (index < 0) return Optional.of(new ChrdkRanksApi.PublicTitle("", ""));
        RankLadder.Rank rank = ladder.get(index);
        String id = rank.id(), raw = rank.displayName();
        if (id == null || !ID.matcher(id).matches() || raw == null || raw.length() > 512) return Optional.empty();
        try {
            String name = Messages.stripFormatting(raw).strip();
            if (name.isBlank() || name.length() > 100 || name.chars().anyMatch(Character::isISOControl)) return Optional.empty();
            return Optional.of(new ChrdkRanksApi.PublicTitle(id, name));
        } catch (RuntimeException | LinkageError error) { return Optional.empty(); }
    }
}
