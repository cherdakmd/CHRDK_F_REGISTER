package ru.cherdakmd.chrdkregister;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts a Minecraft nickname from a free-form donation comment.
 *
 * <p>A donor can name the player who should receive the pass in several ways: the whole comment is
 * just a nickname ({@code "Steve"}), a keyword precedes it ({@code "ник: Steve"}, {@code "для Steve"},
 * {@code "@Steve"}), or the nickname is simply mentioned in the text ({@code "Спасибо Steve за стрим"}).
 * The parser never decides whether the account exists — it only returns ordered candidates; the
 * donation service resolves them against the storage and falls back to the configured streamer.</p>
 */
public final class DonationCommentParser {
    /** Nickname-like token: 3-16 ASCII letters/digits/underscores, at least one letter. */
    private static final Pattern NAME = Pattern.compile(
            "(?<![A-Za-z0-9_])([A-Za-z0-9_]{3,16})(?![A-Za-z0-9_])");
    /** Keyword explicitly pointing at a nickname: «ник: Steve», «для Steve», «nick Steve». */
    private static final Pattern EXPLICIT = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}_])"
                    + "(?:ник(?:нейм)?|nick(?:name)?|игрок[а-яё]*|для|получател[а-яё]*|кому|на|for|to|player|user)"
                    + "[\\s:=–—-]*@?([A-Za-z0-9_]{3,16})(?![A-Za-z0-9_])");
    /** «@Steve» — явное упоминание игрока. */
    private static final Pattern AT_NAME = Pattern.compile("@([A-Za-z0-9_]{3,16})(?![A-Za-z0-9_])");
    /** Ссылки вырезаем, чтобы слова из URL не принимались за ник. */
    private static final Pattern URL = Pattern.compile("(?iu)\\b(?:https?://|www\\.)\\S+");
    /** Служебная разметка (MiniMessage/теги) не должна попадать в кандидатов. */
    private static final Pattern TAGS = Pattern.compile("<[^>]{0,64}>");

    /**
     * A nickname found in the comment.
     *
     * @param nickname имя как написано в комментарии
     * @param explicit {@code true}, если текст явно указывает на получателя (ключевое слово, «@», весь комментарий)
     */
    public record Candidate(String nickname, boolean explicit) {
    }

    private DonationCommentParser() {
    }

    /**
     * Returns nickname candidates in priority order: explicit mentions first, then any other
     * nickname-like tokens. Duplicates are collapsed case-insensitively (the first spelling wins).
     */
    public static List<Candidate> candidates(String comment) {
        if (comment == null || comment.isBlank()) return List.of();
        String text = TAGS.matcher(URL.matcher(comment).replaceAll(" ")).replaceAll(" ");
        Map<String, Candidate> found = new LinkedHashMap<>();

        String whole = trimNonNameEdges(text);
        if (isNickname(whole)) {
            put(found, new Candidate(whole, true));
        }

        // «nick», «for», «player» сами выглядят как ник — запоминаем, где стоят ключевые
        // слова, чтобы не добавлять их отдельными кандидатами.
        List<int[]> keywordSpans = new ArrayList<>();
        Matcher explicit = EXPLICIT.matcher(text);
        while (explicit.find()) {
            keywordSpans.add(new int[]{explicit.start(), explicit.start(1)});
            String name = explicit.group(1);
            if (isNickname(name)) put(found, new Candidate(name, true));
        }

        Matcher at = AT_NAME.matcher(text);
        while (at.find()) {
            String name = at.group(1);
            if (isNickname(name)) put(found, new Candidate(name, true));
        }

        Matcher all = NAME.matcher(text);
        while (all.find()) {
            String name = all.group(1);
            if (isNickname(name) && !insideKeyword(keywordSpans, all.start())) {
                put(found, new Candidate(name, false));
            }
        }
        return List.copyOf(found.values());
    }

    /** True when the value can be a Minecraft nickname (3-16 ASCII letters/digits/underscores, ≥1 letter). */
    public static boolean isNickname(String value) {
        if (value == null) return false;
        String name = value.trim();
        if (name.length() < 3 || name.length() > 16) return false;
        boolean letter = false;
        for (int index = 0; index < name.length(); index++) {
            char character = name.charAt(index);
            boolean asciiLetter = (character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z');
            boolean digit = character >= '0' && character <= '9';
            if (!asciiLetter && !digit && character != '_') return false;
            if (asciiLetter) letter = true;
        }
        return letter;
    }

    private static boolean insideKeyword(List<int[]> spans, int position) {
        for (int[] span : spans) {
            if (position >= span[0] && position < span[1]) return true;
        }
        return false;
    }

    private static void put(Map<String, Candidate> found, Candidate candidate) {
        found.putIfAbsent(candidate.nickname().toLowerCase(Locale.ROOT), candidate);
    }

    /** Срезает пунктуацию/пробелы по краям, не трогая буквы (в том числе кириллицу). */
    private static String trimNonNameEdges(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && !Character.isLetterOrDigit(text.charAt(start)) && text.charAt(start) != '_') {
            start++;
        }
        while (end > start && !Character.isLetterOrDigit(text.charAt(end - 1)) && text.charAt(end - 1) != '_') {
            end--;
        }
        return text.substring(start, end);
    }
}
