package ru.cherdakmd.chrdkprofile;

import com.google.gson.Gson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ru.cherdakmd.chrdkachievements.ChrdkAchievementsApi;
import ru.cherdakmd.chrdkranks.ChrdkRanksApi;
import ru.cherdakmd.chrdkskills.ChrdkSkillsApi;

/** Exactly the gameplay fields intended for the public website, not a general serializer. */
final class ProfileSnapshot {
    static final String UNAVAILABLE = "unavailable";
    private static final Gson GSON = new Gson();
    private static final List<String> SKILLS = List.of("mining", "woodcutting", "digging", "farming", "fishing", "combat", "archery", "defense", "alchemy", "enchanting");
    private ProfileSnapshot() { }

    static String build(UUID player, ChrdkRanksApi ranks, ChrdkSkillsApi skills, ChrdkAchievementsApi achievements) {
        return build(player, ranks, skills, achievements, Map.of());
    }
    static String build(UUID player, ChrdkRanksApi ranks, ChrdkSkillsApi skills, ChrdkAchievementsApi achievements, Map<String, Object> extras) {
        if (player == null) return UNAVAILABLE;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("v", 1);
        try {
            if (ranks != null) ranks.publicTitle(player).ifPresent(title -> {
                String name = title.name();
                if (name != null && name.length() <= 100 && name.codePoints().noneMatch(Character::isISOControl)) out.put("title", name);
            });
        } catch (RuntimeException | LinkageError ignored) { /* absent source != no title */ }
        try {
            if (skills != null) skills.publicLevels(player).ifPresent(levels -> {
                Map<String, Integer> selected = new LinkedHashMap<>();
                for (String key : SKILLS) {
                    Integer value = levels.get(key);
                    if (value != null && value >= 1 && value <= 10000) selected.put(key, value);
                }
                if (!selected.isEmpty()) out.put("skills", selected);
            });
        } catch (RuntimeException | LinkageError ignored) { /* unavailable */ }
        try {
            if (achievements != null) achievements.publicUnlockedIds(player).ifPresent(ids -> {
                if (ids.size() <= 100000) out.put("achievements", ids.size());
            });
        } catch (RuntimeException | LinkageError ignored) { /* unavailable */ }
        // Never serialize arbitrary plugin-provided keys, even when capture changes.
        if (extras != null) for (String key : List.of("statistics", "blocks_mined", "playtime_seconds", "rebirths", "paid_rank", "guild", "skin")) {
            if (extras.containsKey(key)) out.put(key, extras.get(key));
        }
        return out.size() == 1 ? UNAVAILABLE : GSON.toJson(out);
    }
}
