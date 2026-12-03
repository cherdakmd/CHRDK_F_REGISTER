package ru.cherdakmd.chrdkregister;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ник из комментария к донату важнее поля имени; неизвестный ник уходит стримеру из конфига. */
class DonationCommentTargetTest {
    private static final long NOW = 1_800_000_000_000L;

    @Test
    void commentNicknameWinsOverDonorName(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        store.registerPassword("Friend", UUID.randomUUID(), "Secret123", "192.0.2.1", NOW, 14);
        DonationService service = service(dir, store, config());

        DonationService.Outcome outcome = service.process(
                transaction(1, "Donor", 500, "ник: Friend"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertTrue(outcome.granted());
        assertEquals("Friend", outcome.playerName());
        assertTrue(store.hasActivePass("Friend", NOW + 1));
        assertFalse(store.hasActivePass("Donor", NOW + 1), "плательщик не должен получить чужой подарок");
    }

    @Test
    void bareMentionOfKnownPlayerIsUsed(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        store.registerPassword("Friend", UUID.randomUUID(), "Secret123", "192.0.2.1", NOW, 14);
        DonationService service = service(dir, store, config());

        DonationService.Outcome outcome = service.process(
                transaction(2, "Donor", 500, "Спасибо Friend за стрим"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertTrue(outcome.granted());
        assertEquals("Friend", outcome.playerName());
    }

    @Test
    void unknownCommentNicknameFallsBackToStreamer(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        DonationService service = service(dir, store, config());

        DonationService.Outcome outcome = service.process(
                transaction(3, "Donor", 500, "для Ghost"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertTrue(outcome.granted());
        assertEquals("kalinin_play", outcome.playerName(), "по умолчанию дни получает стример");
        assertTrue(store.hasActivePass("kalinin_play", NOW + 1));
        assertFalse(store.hasActivePass("Ghost", NOW + 1));
        assertFalse(store.hasActivePass("Donor", NOW + 1));
    }

    @Test
    void streamerNicknameResolvesAccountCase(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        store.registerPassword("Kalinin_Play", UUID.randomUUID(), "Secret123", "192.0.2.1", NOW, 14);
        DonationService service = service(dir, store, config());

        DonationService.Outcome outcome = service.process(
                transaction(4, "Donor", 500, "ник: Ghost"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertTrue(outcome.granted());
        assertEquals("Kalinin_Play", outcome.playerName(), "регистр берётся из существующего аккаунта");
    }

    @Test
    void noCommentNicknameKeepsDonorNameBehaviour(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        store.registerPassword("Donor", UUID.randomUUID(), "Secret123", "192.0.2.1", NOW, 14);
        DonationService service = service(dir, store, config());

        DonationService.Outcome outcome = service.process(
                transaction(5, "Donor", 500, "за проходку"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertTrue(outcome.granted());
        assertEquals("Donor", outcome.playerName());
    }

    @Test
    void blankStreamerLeavesUnknownCommentNicknamePending(@TempDir Path dir) {
        RegistrationStore store = new RegistrationStore(dir, Logger.getAnonymousLogger());
        DonationService service = service(dir, store, config(""));

        DonationService.Outcome outcome = service.process(
                transaction(6, "Donor", 500, "ник: Ghost"), NOW, false,
                RegistrationStore.DONATION_SOURCE_DONATEPAY);

        assertFalse(outcome.granted());
        assertEquals(RegistrationStore.DonationStatus.PENDING_NAME, outcome.status());
        assertFalse(store.hasActivePass("Ghost", NOW + 1));
        assertFalse(store.hasActivePass("Donor", NOW + 1));
    }

    private static DonationService service(Path dir, RegistrationStore store, PluginConfig config) {
        return new DonationService(
                store,
                () -> config,
                new AuditLog(dir, Logger.getAnonymousLogger(), config.timeZone()),
                new NotificationService(() -> config, Logger.getAnonymousLogger()),
                Logger.getAnonymousLogger(),
                Messages.from(DonationCommentTargetTest.class.getResourceAsStream("/messages.yml"),
                        null, Logger.getAnonymousLogger()),
                null);
    }

    private static PluginConfig config() {
        return config("kalinin_play");
    }

    private static PluginConfig config(String streamerNickname) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("donatepay.streamer-nickname", streamerNickname);
        return PluginConfig.fromBukkitConfig(yaml);
    }

    private static DonatePayClient.Transaction transaction(long id, String donor, int rubles, String comment) {
        return new DonatePayClient.Transaction(id, donor, BigDecimal.valueOf(rubles),
                "success", "donation", NOW, false, comment);
    }
}
