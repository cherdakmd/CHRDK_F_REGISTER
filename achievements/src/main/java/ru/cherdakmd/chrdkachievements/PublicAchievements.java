package ru.cherdakmd.chrdkachievements;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Projection for public profiles. An explicit metric allowlist prevents newly added
 * security or financial achievements from becoming public by default. */
final class PublicAchievements {
    private static final Set<AchievementMetric> ALLOWED = Set.of(
            AchievementMetric.PLAY_SECONDS, AchievementMetric.JOINS, AchievementMetric.DISTANCE_BLOCKS,
            AchievementMetric.BLOCKS_MINED, AchievementMetric.ORES_MINED, AchievementMetric.MOBS_KILLED,
            AchievementMetric.BOSSES_KILLED, AchievementMetric.FISH_CAUGHT, AchievementMetric.ITEMS_CRAFTED,
            AchievementMetric.CHAT_MESSAGES, AchievementMetric.BLOCKS_PLACED, AchievementMetric.ITEMS_ENCHANTED,
            AchievementMetric.POTIONS_BREWED, AchievementMetric.VILLAGER_TRADES, AchievementMetric.FOOD_EATEN,
            AchievementMetric.ANIMALS_TAMED, AchievementMetric.BEDS_SLEPT, AchievementMetric.NETHER_VISITS,
            AchievementMetric.END_VISITS, AchievementMetric.ARROWS_SHOT, AchievementMetric.DAMAGE_DEALT,
            AchievementMetric.DAMAGE_TAKEN, AchievementMetric.DEATHS, AchievementMetric.SHIELD_BLOCKS,
            AchievementMetric.TOOLS_BROKEN);
    private PublicAchievements() { }

    /** A UUID is resolved by the caller, not accepted as evidence that the account exists. */
    static List<String> unlocked(AchievementStore store, UUID id) {
        if (store == null || id == null) throw new IllegalArgumentException("Missing source or UUID");
        Set<String> unlocked = store.unlocked(id.toString());
        // Iterate only the active server catalogue. Unknown/historical ids and client-provided strings
        // never enter the projection; order is stable and independent of stored set order.
        return AchievementRegistry.all().stream()
                .filter(def -> ALLOWED.contains(def.metric()) && unlocked.contains(def.id()))
                .map(AchievementDef::id).toList();
    }
}
