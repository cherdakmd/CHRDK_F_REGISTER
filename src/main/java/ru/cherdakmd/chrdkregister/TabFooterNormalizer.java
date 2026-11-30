package ru.cherdakmd.chrdkregister;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Рантайм-совместимость подвала TAB без перезаписи владельческого config.yml.
 *
 * <p>Раньше в {@code tablist.footer} было две строки про один и тот же срок:
 * крупный {@code %chrdksocial_status%} и «Привязка / Проход» с двумя счётчиками.
 * Снятые подстановки удаляются при чтении конфига без его перезаписи; другой текст сохраняется. Строка-подсказка
 * {@code %auth_hint%} скрывается, только если она состоит лишь из этой
 * подстановки и повторяет уже показанный статус «в игре».</p>
 */
public final class TabFooterNormalizer {

    /** Одна строка социального статуса в эталонном config.yml. */
    public static final String SOCIAL_LINE = "%chrdksocial_tab%";
    /** Маркер строки, которую нужно убрать целиком, а не оставить пустой. */
    public static final String HIDE_LINE = "\u0000chrdk-hide-line\u0000";

    private static final Pattern SOCIAL_TOKEN = Pattern.compile("%chrdksocial_[a-z0-9_]+%", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKUP = Pattern.compile("<[^>]*>|&[0-9a-fk-orA-FK-OR]");
    private static final String LEGACY_AUTH_HINT = "вы в игре";

    private TabFooterNormalizer() {
    }

    /** Убирает социальные подстановки без изменения файла и без потери других данных строки. */
    public static List<String> normalizeFooter(List<String> footer) {
        if (footer == null || footer.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(footer.size());
        for (String raw : footer) {
            String line = raw == null ? "" : raw;
            String cleaned = stripRemovedSocial(line);
            if (!HIDE_LINE.equals(cleaned)) out.add(cleaned);
        }
        return List.copyOf(out);
    }

    /** Убирает все старые PAPI-токены; чистые стоковые социальные строки скрываются. */
    public static String stripRemovedSocial(String line) {
        if (line == null || !SOCIAL_TOKEN.matcher(line).find()) return line;
        String cleaned = SOCIAL_TOKEN.matcher(line).replaceAll("");
        String skeleton = MARKUP.matcher(cleaned).replaceAll("")
                .replaceAll("[\\s│|·•:–—-]+", " ").trim().toLowerCase(Locale.ROOT);
        if (skeleton.isEmpty() || skeleton.equals("привязка проход")) return HIDE_LINE;
        return cleaned;
    }

    /** True для строк вида {@code <gray>%auth_hint%</gray>} без соседнего текста. */
    public static boolean isAuthHintOnlyLine(String line) {
        if (line == null || !line.contains("%auth_hint%")) return false;
        String skeleton = MARKUP.matcher(line.replace("%auth_hint%", "")).replaceAll("");
        skeleton = skeleton.replace("│", "").replace("|", "")
                .replace("·", "").replace("•", "").trim();
        return skeleton.isEmpty();
    }

    /** Прячем только исторический дубль «Вы в игре» рядом со статусом «в игре». */
    public static boolean isRedundantAuthenticatedHint(PresentationContext presentation) {
        if (presentation == null) return false;
        String status = presentation.authStatus() == null ? ""
                : presentation.authStatus().toLowerCase(Locale.ROOT);
        String hint = presentation.authHint() == null ? ""
                : presentation.authHint().toLowerCase(Locale.ROOT);
        return status.equals("в игре") && hint.startsWith(LEGACY_AUTH_HINT);
    }

    /** Совместимость для вызовов старого интерфейса нормализатора. */
    public static String hideUnresolvedSocialLine(String template) {
        return stripRemovedSocial(template);
    }
}
