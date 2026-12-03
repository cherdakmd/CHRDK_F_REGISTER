package ru.cherdakmd.chrdkprofile;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import ru.cherdakmd.chrdkachievements.ChrdkAchievementsApi;
import ru.cherdakmd.chrdkranks.ChrdkRanksApi;
import ru.cherdakmd.chrdkskills.ChrdkSkillsApi;

final class ProfileSnapshotTest {
    @Test void includesOnlySafeGameplayFieldsAndNoUnknownSkills() {
        UUID id = UUID.randomUUID();
        ChrdkRanksApi ranks = mock(ChrdkRanksApi.class);
        ChrdkSkillsApi skills = mock(ChrdkSkillsApi.class);
        ChrdkAchievementsApi achievements = mock(ChrdkAchievementsApi.class);
        when(ranks.publicTitle(id)).thenReturn(Optional.of(new ChrdkRanksApi.PublicTitle("abc", "Шахтёр")));
        when(skills.publicLevels(id)).thenReturn(Optional.of(Map.of("mining", 42, "private", 99, "fishing", 0)));
        when(achievements.publicUnlockedIds(id)).thenReturn(Optional.of(List.of("one", "two")));
        var json = JsonParser.parseString(ProfileSnapshot.build(id, ranks, skills, achievements)).getAsJsonObject();
        assertEquals(1, json.get("v").getAsInt());
        assertEquals("Шахтёр", json.get("title").getAsString());
        assertEquals(42, json.getAsJsonObject("skills").get("mining").getAsInt());
        assertEquals(1, json.getAsJsonObject("skills").size());
        assertEquals(2, json.get("achievements").getAsInt());
        assertFalse(json.toString().contains(id.toString()));
        assertFalse(json.toString().contains("one"));
    }
    @Test void extraFieldNamesAreExplicitlyAllowed() {
        var json = JsonParser.parseString(ProfileSnapshot.build(UUID.randomUUID(), null, null, null,
                Map.of("rebirths", 3, "balance", 987, "online", true))).getAsJsonObject();
        assertEquals(3, json.get("rebirths").getAsInt());
        assertFalse(json.has("balance")); assertFalse(json.has("online"));
    }
    @Test void unknownIsNotInventedAndIndependentSourcesSurviveErrors() {
        UUID id = UUID.randomUUID();
        ChrdkRanksApi ranks = mock(ChrdkRanksApi.class);
        ChrdkSkillsApi skills = mock(ChrdkSkillsApi.class);
        ChrdkAchievementsApi achievements = mock(ChrdkAchievementsApi.class);
        when(ranks.publicTitle(id)).thenThrow(new IllegalStateException());
        when(skills.publicLevels(id)).thenReturn(Optional.empty());
        when(achievements.publicUnlockedIds(id)).thenReturn(Optional.of(List.of()));
        var json = JsonParser.parseString(ProfileSnapshot.build(id, ranks, skills, achievements)).getAsJsonObject();
        assertFalse(json.has("title")); assertFalse(json.has("skills"));
        assertEquals(0, json.get("achievements").getAsInt());
        assertEquals(ProfileSnapshot.UNAVAILABLE, ProfileSnapshot.build(id, null, null, null));
        assertEquals(ProfileSnapshot.UNAVAILABLE, ProfileSnapshot.build(null, ranks, skills, achievements));
    }
}
