package ru.cherdakmd.chrdkregister;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Проверяем все игровые модули, чтобы новый источник не вернул обход оплаты. */
class RewardBoundaryTest {
    @Test void addonsNeverCallPaidGrantApisOrDispatchArbitraryConsoleRewards() throws Exception {
        Pattern paid = Pattern.compile("\\.grant(?:Pass|PassHours|Rank|RankPermanent|Entitlement)\\s*\\(");
        var modules = new java.util.HashSet<String>();
        try (var folders = Files.list(Path.of("."))) {
            for (Path folder : folders.filter(Files::isDirectory).toList()) {
                Path sources = folder.resolve("src/main/java");
                if (!Files.isDirectory(sources)) continue;
                modules.add(folder.getFileName().toString());
                try (var paths = Files.walk(sources)) {
                    for (Path source : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                        String text = Files.readString(source);
                        assertFalse(paid.matcher(text).find(), "paid reward API in " + source);
                        assertFalse(text.contains("dispatchCommand("), "arbitrary console reward in " + source);
                    }
                }
            }
        }
        var expected = new java.util.HashSet<String>();
        var includes = Pattern.compile("^include\\s+['\"]([^'\"]+)['\"]", Pattern.MULTILINE)
                .matcher(Files.readString(Path.of("settings.gradle")));
        while (includes.find()) expected.add(includes.group(1));
        assertFalse(expected.isEmpty());
        // Изолированная рыбалка намеренно ещё не входит в сборку или релиз,
        // но её источники также должны проходить аудит платных выдач.
        assertFalse(expected.contains("fishing"), "прототип рыбалки не должен попадать в основной комплект");
        assertFalse(Files.exists(Path.of("fishing/src/main/resources/plugin.yml")));
        assertTrue(Files.isRegularFile(Path.of("fishing/src/main/resources/plugin.yml.in")));
        expected.add("fishing");
        // Независимый сайт и прототипы не входят в основной Gradle-комплект,
        // но их исходники тоже должны проходить тот же аудит.
        for (String independent : java.util.List.of("web", "random-box", "coin-economy")) {
            assertFalse(expected.contains(independent), independent + " не должен входить в основной комплект");
            expected.add(independent);
        }
        assertEquals(expected, modules, "аудит охватывает все модули сборки и независимые исходники");
    }

    @Test void oldAnnouncementsAndMessagesStopPromisingPaidTime() {
        assertEquals("+2 ч. буста", GameplayRewardTexts.message("CHRDK_DailyRewards", "awarded", "+2 ч. ранга"));
        assertEquals("+2 ч. буста", GameplayRewardTexts.message("CHRDK_Achievements", "reward-hours", "+2 ч. проходки"));
        assertEquals("30 дней ранга", GameplayRewardTexts.message("CHRDK_Core", "shop.name", "30 дней ранга"));
        assertFalse(GameplayRewardTexts.announcement("Ваш приветственный ранг активен").contains("приветственный ранг"));
        assertFalse(GameplayRewardTexts.message("CHRDK_BattlePass", "reward", "+2 ч. ранга <gray>до</gray> <aqua>%until%</aqua>").contains("%until%"));
    }

    @Test void paymentSuffixDoesNotBecomeAnOptionalDurationOrGiftSender() {
        String[] raw = {"shopbuy", "Free", "nick-aurora", "30", "payment=trademc:123"};
        assertEquals("trademc:123", PaymentConfirmation.reference(raw));
        assertArrayEquals(new String[] {"shopbuy", "Free", "nick-aurora", "30"}, PaymentConfirmation.arguments(raw));
        assertEquals("", PaymentConfirmation.reference(new String[] {"shopbuy", "Free", "nick-aurora"}));
    }
}
