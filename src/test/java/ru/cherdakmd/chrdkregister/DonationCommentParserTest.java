package ru.cherdakmd.chrdkregister;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Разбор ника получателя из свободного комментария к донату. */
class DonationCommentParserTest {

    @Test
    void wholeCommentAsNicknameIsExplicit() {
        List<DonationCommentParser.Candidate> candidates = DonationCommentParser.candidates("Steve");
        assertEquals(1, candidates.size());
        assertEquals("Steve", candidates.get(0).nickname());
        assertTrue(candidates.get(0).explicit());
    }

    @Test
    void keywordMarksNicknameExplicit() {
        for (String comment : List.of(
                "ник: Steve",
                "никнейм Steve",
                "nick: Steve",
                "nickname - Steve",
                "для Steve",
                "на Steve",
                "игроку Steve",
                "получатель Steve",
                "кому Steve",
                "for Steve",
                "player Steve",
                "@Steve")) {
            List<DonationCommentParser.Candidate> candidates = DonationCommentParser.candidates(comment);
            assertEquals(1, candidates.size(), comment);
            assertEquals("Steve", candidates.get(0).nickname(), comment);
            assertTrue(candidates.get(0).explicit(), comment);
        }
    }

    @Test
    void bareMentionIsCandidateButNotExplicit() {
        List<DonationCommentParser.Candidate> candidates =
                DonationCommentParser.candidates("Спасибо Steve за стрим!");
        assertEquals(1, candidates.size());
        assertEquals("Steve", candidates.get(0).nickname());
        assertFalse(candidates.get(0).explicit());
    }

    @Test
    void russianTextAndNumbersAreNotNicknames() {
        assertTrue(DonationCommentParser.candidates("за проходку").isEmpty());
        assertTrue(DonationCommentParser.candidates("на 150 рублей").isEmpty());
        assertTrue(DonationCommentParser.candidates("ник: ab").isEmpty());
        assertTrue(DonationCommentParser.candidates("").isEmpty());
        assertTrue(DonationCommentParser.candidates(null).isEmpty());
    }

    @Test
    void urlsAndTagsAreIgnored() {
        assertTrue(DonationCommentParser.candidates("https://donatepay.ru/@Steve").isEmpty());
        assertTrue(DonationCommentParser.candidates("<gradient:red>привет</gradient>").isEmpty());
        assertEquals("Steve", DonationCommentParser.candidates("<red>Steve</red>").get(0).nickname());
    }

    @Test
    void duplicatesCollapseCaseInsensitively() {
        List<DonationCommentParser.Candidate> candidates =
                DonationCommentParser.candidates("ник: Steve, спасибо steve");
        assertEquals(1, candidates.size());
        assertEquals("Steve", candidates.get(0).nickname());
        assertTrue(candidates.get(0).explicit());
    }

    @Test
    void nicknameValidationFollowsMinecraftRules() {
        assertTrue(DonationCommentParser.isNickname("Steve_01"));
        assertFalse(DonationCommentParser.isNickname("ab"));
        assertFalse(DonationCommentParser.isNickname("123"));
        assertFalse(DonationCommentParser.isNickname("Стив"));
        assertFalse(DonationCommentParser.isNickname("bad name"));
        assertFalse(DonationCommentParser.isNickname("abcdefghijklmnopq"));
    }
}
