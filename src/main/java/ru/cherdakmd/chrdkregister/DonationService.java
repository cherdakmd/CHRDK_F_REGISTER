package ru.cherdakmd.chrdkregister;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Turns DonatePay transactions into pass grants and keeps a journal of every payment.
 *
 * <p>Nothing is dropped silently: a payment that cannot be matched to a nickname automatically is stored in
 * the journal with a {@code PENDING_*} status, shown by {@code /pass pending}, and resolved by an administrator
 * ({@code /pass approve}, {@code /pass reject}) or by the paying player ({@code /pass claim}).</p>
 */
public final class DonationService {
    /** Callback used to notify a player whose pass was granted or extended. */
    public interface PassNotifier {
        /**
         * Проходка продлена платёжной транзакцией.
         *
         * @param paid {@code false} для тестовой оплаты ({@code /pass testpay}) — LuckPerms-группа
         *             проходки в этом случае не выдаётся
         */
        void onPassGranted(String playerName, long passUntil, String sourceDescription, boolean paid);

        /** Перегрузка для реальной оплаты. */
        default void onPassGranted(String playerName, long passUntil, String sourceDescription) {
            onPassGranted(playerName, passUntil, sourceDescription, true);
        }
    }

    /** Callback used to chat with the paying player when the payment is below the auto-grant minimum. */
    public interface PendingNotifier {
        void onDonationPending(String donorName, String amountRubles, int minRubles);
    }

    /** Result of processing one transaction. */
    public record Outcome(
            RegistrationStore.DonationStatus status,
            String playerName,
            long passUntil,
            int days,
            String note,
            String suggestion
    ) {
        public boolean granted() {
            return status == RegistrationStore.DonationStatus.GRANTED;
        }
    }

    private final RegistrationStore store;
    private final java.util.function.Supplier<PluginConfig> configSupplier;
    private final AuditLog audit;
    private final NotificationService notifications;
    private final Logger logger;
    private final PassNotifier notifier;
    private volatile PendingNotifier pendingNotifier;
    private volatile Messages messages;

    public DonationService(
            RegistrationStore store,
            java.util.function.Supplier<PluginConfig> configSupplier,
            AuditLog audit,
            NotificationService notifications,
            Logger logger,
            Messages messages,
            PassNotifier notifier
    ) {
        this.store = store;
        this.configSupplier = configSupplier;
        this.audit = audit;
        this.notifications = notifications;
        this.logger = logger;
        this.messages = messages;
        this.notifier = notifier;
    }

    /** Обновляет тексты после {@code /pass reload}. */
    public void setMessages(Messages messages) {
        this.messages = messages;
    }

    /** Подписать внешний слушатель «донат ниже минимума» (пишет игроку в чат, если он онлайн). */
    public void setPendingNotifier(PendingNotifier pendingNotifier) {
        this.pendingNotifier = pendingNotifier;
    }

    /** Текст по ключу из messages.yml (для уведомлений и записей журнала). */
    private String text(String key, Object... placeholders) {
        if (messages == null) return key;
        return messages.plain(key, placeholders);
    }

    /**
     * Processes one DonatePay transaction: grants the pass when the donor name is unambiguous, otherwise
     * journals the payment with a pending status. The transaction is always marked as processed.
     */
    public Outcome process(DonatePayClient.Transaction transaction, long nowMillis, boolean pollMode) {
        return process(transaction, nowMillis, pollMode, RegistrationStore.DONATION_SOURCE_DONATEPAY);
    }

    /** Обработка платежа от произвольного провайдера (источник записывается в журнал). */
    public synchronized Outcome process(DonatePayClient.Transaction transaction, long nowMillis,
                           boolean pollMode, String source) {
        if (store.isDonationProcessed(source, transaction.id())) {
            return new Outcome(RegistrationStore.DonationStatus.REJECTED, "", 0, 0, "Already processed", "");
        }
        PluginConfig config = configSupplier.get();
        int amountRubles = toRubles(transaction.amount());
        int days = config.daysForAmount(amountRubles);
        // Тестовой считается и явная пометка провайдера, и синтетическая транзакция
        // /pass testpay (отрицательный id из тестового диапазона).
        boolean testPayment = transaction.testPayment() || transaction.id() < 0;
        List<String> suggestions = suggest(transaction.donorName(), config);

        RegistrationStore.DonationStatus status;
        String note = "";
        String grantedTo = "";
        long passUntil = 0;

        if (testPayment) {
            status = RegistrationStore.DonationStatus.REJECTED;
            note = "Тестовая транзакция: платные права не выдаются";
        } else if (!transaction.isSuccessfulDonation()) {
            status = RegistrationStore.DonationStatus.REJECTED;
            note = text("donation.reason.not-successful");
        } else if (amountRubles < config.minimumDonationRubles()) {
            status = RegistrationStore.DonationStatus.PENDING_AMOUNT;
            note = text("donation.reason.below-minimum", "price", config.minimumDonationRubles());
        } else {
            String donorName = transaction.donorName().trim();
            // Ник в комментарии важнее поля имени: донатер может оплатить ранг другу.
            // Если явно указанный ник не найден — дни получает стример из конфига.
            String explicitCommentName = null;
            Optional<RegistrationStore.PlayerAccount> explicitCommentAccount = Optional.empty();
            String knownCommentName = null;
            for (DonationCommentParser.Candidate candidate : DonationCommentParser.candidates(transaction.comment())) {
                Optional<RegistrationStore.PlayerAccount> account = store.getAccount(candidate.nickname());
                if (candidate.explicit() && explicitCommentName == null) {
                    explicitCommentName = candidate.nickname();
                    explicitCommentAccount = account;
                }
                if (account.isPresent() && knownCommentName == null) {
                    knownCommentName = account.get().playerName;
                }
            }
            String grantName = null;
            boolean viaCode = false;
            boolean viaComment = false;
            boolean viaStreamer = false;
            String unknownCommentName = "";
            if (explicitCommentName != null) {
                if (explicitCommentAccount.isPresent()) {
                    grantName = explicitCommentAccount.get().playerName;
                    viaComment = true;
                } else {
                    unknownCommentName = explicitCommentName;
                    grantName = streamerTarget(config);
                    viaStreamer = grantName != null;
                }
            } else if (knownCommentName != null) {
                grantName = knownCommentName;
                viaComment = true;
            }
            if (!unknownCommentName.isBlank()) {
                // Подсказки админу полезнее искать по нику из комментария, а не по имени плательщика.
                suggestions = suggest(unknownCommentName, config);
            }
            if (grantName == null && explicitCommentName == null) {
                grantName = AccessManager.isValidMinecraftName(donorName) ? donorName : null;
                // «Nick 4821»: имя с платёжным кодом тоже матчится автоматически — иначе
                // инструкция «укажите ник и код» вела донат в вечный pending
                if (grantName == null) {
                    Optional<String> coded = matchByPaymentCode(config.paymentCodeEnabled(), store, donorName);
                    if (coded.isPresent()) {
                        grantName = coded.get();
                        viaCode = true;
                    }
                }
            }
            if (grantName == null) {
                status = RegistrationStore.DonationStatus.PENDING_NAME;
                note = explicitCommentName != null
                        ? text("donation.reason.streamer-not-configured", "name", explicitCommentName)
                        : text("donation.reason.name-mismatch");
            } else {
                String reference = (source == null || source.isBlank() ? RegistrationStore.DONATION_SOURCE_DONATEPAY : source)
                        + ":" + transaction.id();
                var known = store.getAccount(grantName);
                boolean exactCase = !config.strictCaseMatch() || known.isEmpty()
                        || known.get().playerName.equals(grantName);
                Optional<RegistrationStore.PlayerAccount> granted = Optional.empty();
                if (exactCase && store.reservePayment(reference, "provider:" + source,
                        "auto " + grantName + " " + amountRubles, nowMillis)) {
                    granted = store.grantPassFromDonation(grantName, transaction.createdAt(), nowMillis,
                            days * 86_400_000L, config.strictCaseMatch(), false);
                }
                if (granted.isPresent()) {
                    store.finishPayment(reference, "GRANTED");
                    status = RegistrationStore.DonationStatus.GRANTED;
                    grantedTo = granted.get().playerName;
                    passUntil = granted.get().passUntil;
                    if (viaCode) {
                        note = text("donation.reason.code-match");
                    } else if (viaStreamer) {
                        note = text("donation.reason.streamer-fallback",
                                "name", unknownCommentName, "streamer", grantedTo);
                    } else if (viaComment) {
                        note = text("donation.reason.comment-match", "name", grantedTo);
                    }
                    if (!testPayment) {
                        store.addPayment(grantedTo, transaction.amount()
                                .multiply(BigDecimal.valueOf(100))
                                .setScale(0, RoundingMode.HALF_UP)
                                .longValueExact(), nowMillis);
                    }
                } else {
                    status = RegistrationStore.DonationStatus.PENDING_REVIEW;
                    note = text("donation.reason.case-mismatch");
                }
            }
        }

        RegistrationStore.DonationRecord journal = new RegistrationStore.DonationRecord();
        journal.id = transaction.id();
        journal.source = source == null || source.isBlank()
                ? RegistrationStore.DONATION_SOURCE_DONATEPAY : source;
        journal.donorName = transaction.donorName();
        journal.amountKopecks = transaction.amount()
                .multiply(BigDecimal.valueOf(100))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact();
        journal.amountRaw = transaction.amount().toPlainString();
        journal.createdAt = transaction.createdAt();
        journal.detectedAt = nowMillis;
        journal.status = status.name();
        journal.note = note;
        if (testPayment) {
            journal.note = text("donation.note.test-payment")
                    + (note == null || note.isBlank() ? "" : "; " + note);
        }
        journal.grantedTo = grantedTo;
        journal.days = status == RegistrationStore.DonationStatus.GRANTED ? days : 0;
        journal.suggestedName = suggestions.isEmpty() ? "" : suggestions.get(0);
        store.recordDonation(journal);
        store.markDonationProcessed(journal.source, transaction.id());
        if (status == RegistrationStore.DonationStatus.GRANTED) {
            store.updateDonation(transaction.id(), status.name(), note, "", 0, grantedTo, days);
        }

        String donor = transaction.donorName();
        String amount = formatRubles(journal.amountKopecks);
        switch (status) {
            case GRANTED -> {
                logger.info("DonatePay pass granted to " + grantedTo + " (" + amount + " RUB, #"
                        + transaction.id() + ", " + days + " дн." + (testPayment ? ", тест" : "") + ").");
                audit.log(AuditLog.PASS_GRANT_DONATEPAY, "donatepay", grantedTo, "",
                        AuditLog.details("donation", transaction.id(), "amount", amount, "days", days));
                notifications.notify("pass.granted", text("donation.notify.granted-title"),
                        messages == null ? "" : messages.raw("donation.notify.granted-body",
                                "player", grantedTo, "amount", amount, "days", days),
                        "good");
                notifyOnline(grantedTo, passUntil, sourceLabel(source) + " " + amount + "₽", !testPayment);
            }
            case PENDING_AMOUNT, PENDING_NAME, PENDING_REVIEW -> {
                logger.warning("DonatePay donation #" + transaction.id() + " from '" + donor
                        + "' (" + amount + " RUB) needs review: " + note
                        + (suggestions.isEmpty() ? "" : " — похоже на " + String.join(", ", suggestions)));
                audit.log(AuditLog.DONATION_PENDING, "donatepay", donor, "",
                        AuditLog.details("donation", transaction.id(), "amount", amount, "reason", note,
                                "suggestions", String.join(", ", suggestions)));
                notifications.notify("donate.pending", text("donation.notify.pending-title"),
                        messages == null ? "" : messages.raw("donation.notify.pending-body",
                                "id", transaction.id(), "donor", donor, "amount", amount, "reason", note,
                                "suggestions", suggestions.isEmpty()
                                        ? text("common.none") : String.join(", ", suggestions)),
                        "warn");
                if (status == RegistrationStore.DonationStatus.PENDING_AMOUNT
                        && pendingNotifier != null) {
                    pendingNotifier.onDonationPending(donor, amount, config.minimumDonationRubles());
                }
            }
            default -> {
                if (pollMode) {
                    logger.fine("DonatePay transaction #" + transaction.id() + " skipped: " + note);
                }
            }
        }
        return new Outcome(status, grantedTo, passUntil, days, note, journal.suggestedName);
    }

    /** Допустимые фильтры журнала донатов (/pass donations). */
    public static final List<String> JOURNAL_FILTERS =
            List.of("all", "granted", "pending", "rejected", "name", "amount", "review");

    /**
     * Чистый матчер фильтра журнала: «pending» объединяет все очереди ожидания,
     * «name»/«amount»/«review» — конкретные причины ручного разбора.
     */
    public static boolean journalFilterMatches(RegistrationStore.DonationStatus status, String filter) {
        return switch (filter) {
            case "all" -> true;
            case "granted" -> status == RegistrationStore.DonationStatus.GRANTED;
            case "pending" -> status.isPending();
            case "rejected" -> status == RegistrationStore.DonationStatus.REJECTED;
            case "name" -> status == RegistrationStore.DonationStatus.PENDING_NAME;
            case "amount" -> status == RegistrationStore.DonationStatus.PENDING_AMOUNT;
            case "review" -> status == RegistrationStore.DonationStatus.PENDING_REVIEW;
            default -> false;
        };
    }

    /** Returns pending (unmatched) journal entries, newest first. */
    public List<RegistrationStore.DonationRecord> pending(int limit) {
        List<RegistrationStore.DonationRecord> result = new ArrayList<>();
        for (RegistrationStore.DonationRecord record : store.listDonations(null, 0)) {
            if (record.donationStatus().isPending()) {
                result.add(record);
                if (limit > 0 && result.size() >= limit) break;
            }
        }
        return result;
    }

    public int pendingCount() {
        return store.countDonations(RegistrationStore.DonationStatus.PENDING_NAME)
                + store.countDonations(RegistrationStore.DonationStatus.PENDING_AMOUNT)
                + store.countDonations(RegistrationStore.DonationStatus.PENDING_REVIEW);
    }

    /**
     * Manually approves a pending payment and grants the pass to the given player.
     *
     * @param days pass length in days; {@code <= 0} uses the tier matching the paid amount
     */
    public synchronized boolean approve(long donationId, String playerName, int days, String adminName, long nowMillis) {
        if (!AccessManager.isValidMinecraftName(playerName)) return false;
        PluginConfig config = configSupplier.get();
        Optional<RegistrationStore.DonationRecord> existing = store.getDonation(donationId);
        if (existing.isEmpty()) return false;
        RegistrationStore.DonationRecord record = existing.get();
        if (!record.donationStatus().isPending() || record.id < 0
                || record.amountKopecks < config.minimumDonationRubles() * 100L) return false;
        int grantDays = config.daysForAmount((int) (record.amountKopecks / 100L));
        if (days > 0 && days != grantDays) return false;
        if (!store.reservePayment(record.source + ":" + donationId, adminName,
                "approve " + playerName + " " + grantDays, nowMillis)) return false;
        long passUntil = store.grantPassManual(playerName, nowMillis, grantDays * 86_400_000L,
                record.source + ":#" + donationId).passUntil;
        store.addPayment(playerName, record.amountKopecks, nowMillis);
        store.finishPayment(record.source + ":" + donationId, "GRANTED");
        store.updateDonation(donationId, RegistrationStore.DonationStatus.GRANTED.name(),
                record.note + (record.note.isBlank() ? "" : "; ") + text("donation.label.approved"),
                adminName, nowMillis, playerName, grantDays);
        audit.log(AuditLog.DONATION_APPROVED, adminName, playerName, "",
                AuditLog.details("donation", donationId, "amount", formatRubles(record.amountKopecks),
                        "days", grantDays, "donorName", record.donorName));
        notifications.notify("pass.granted", text("donation.notify.approved-title"),
                messages == null ? "" : messages.raw("donation.notify.approved-body",
                        "id", donationId, "donor", record.donorName, "player", playerName,
                        "days", grantDays, "amount", formatRubles(record.amountKopecks)),
                "good");
        notifyOnline(playerName, passUntil,
                text("donation.label.approved-source",
                        "service", EasyDonateClient.SOURCE.equals(record.source) ? "EasyDonate" : "DonatePay",
                        "id", donationId), true);
        return true;
    }

    /** Rejects a pending payment; the donation stays in the journal with the decision recorded. */
    public boolean reject(long donationId, String adminName, String reason, long nowMillis) {
        Optional<RegistrationStore.DonationRecord> existing = store.getDonation(donationId);
        if (existing.isEmpty()) return false;
        RegistrationStore.DonationRecord record = existing.get();
        store.updateDonation(donationId, RegistrationStore.DonationStatus.REJECTED.name(),
                (reason == null || reason.isBlank()) ? text("donation.label.rejected") : reason,
                adminName, nowMillis, "", 0);
        audit.log(AuditLog.DONATION_REJECTED, adminName, record.donorName, "",
                AuditLog.details("donation", donationId, "amount", formatRubles(record.amountKopecks),
                        "reason", reason));
        return true;
    }

    /**
     * Lets a player confirm that a pending payment belongs to them. Only allowed when the donor name
     * plausibly matches their nickname, so nobody can claim someone else's donation.
     */
    public String claim(long donationId, String playerName, String ipAddress, long nowMillis) {
        Optional<RegistrationStore.DonationRecord> existing = store.getDonation(donationId);
        if (existing.isEmpty()) {
            return "donation.claim.not-found";
        }
        RegistrationStore.DonationRecord record = existing.get();
        boolean viaCode = matchByPaymentCode(configSupplier.get().paymentCodeEnabled(), store, record.donorName)
                .map(owner -> owner.equalsIgnoreCase(playerName)).orElse(false);
        if (!record.donationStatus().isPending()) {
            return "donation.claim.already-processed";
        }
        if (!viaCode && !DonorNameMatcher.looksLikeDonor(record.donorName, playerName)) {
            return "donation.claim.name-mismatch";
        }
        if (!approve(donationId, playerName, 0, playerName + text("donation.label.self-claimed"), nowMillis)) {
            return "donation.claim.review-required";
        }
        audit.log(AuditLog.DONATION_CLAIMED, playerName, playerName, ipAddress,
                AuditLog.details("donation", donationId, "donorName", record.donorName));
        return "";
    }

    /**
     * Ник стримера из конфига для донатов с несуществующим ником в комментарии.
     * Возвращает {@code null}, если ключ пуст или не похож на Minecraft-ник: тогда платёж
     * остаётся в очереди ручного разбора, а не уходит «в никуда».
     */
    private String streamerTarget(PluginConfig config) {
        String configured = config.donatePayStreamerNickname();
        if (!AccessManager.isValidMinecraftName(configured)) return null;
        String trimmed = configured.trim();
        return store.getAccount(trimmed).map(account -> account.playerName).orElse(trimmed);
    }

    /** Платёжный код в имени донатера: игрок-владелец кода, если функция кодов включена. */
    public static Optional<String> matchByPaymentCode(boolean codeEnabled, RegistrationStore store,
                                                      String donorName) {
        if (!codeEnabled || donorName == null || store == null) {
            return Optional.empty();
        }
        return store.findPlayerByPaymentCode(donorName.trim());
    }

    /** Player-facing payment hint: either "Nick 4821" or just the nickname. */
    public String paymentHint(String playerName) {
        PluginConfig config = configSupplier.get();
        if (!config.paymentCodeEnabled()) {
            return playerName;
        }
        String code = store.getOrCreatePaymentCode(playerName, () -> generateCode(config.paymentCodeDigits()));
        return code.isBlank() ? playerName : playerName + " " + code;
    }

    /** Public payment code of a player, if one has been generated. */
    public Optional<String> paymentCode(String playerName) {
        return store.getPaymentCode(playerName);
    }

    /** Human-readable suggestions of real players the donor name could mean. */
    public List<String> suggest(String donorName, PluginConfig config) {
        if (!config.donateFuzzyMatch() || donorName == null || donorName.isBlank()) return List.of();
        return store.suggestPlayersForDonor(donorName.trim(), 3);
    }

    private void notifyOnline(String playerName, long passUntil, String source, boolean paid) {
        if (notifier != null) {
            notifier.onPassGranted(playerName, passUntil, source, paid);
        }
    }

    /** Человекочитаемое имя источника доната для нотификаций игроку («TradeMC 159₽»). */
    private static String sourceLabel(String source) {
        if (RegistrationStore.DONATION_SOURCE_TRADEMC.equals(source)) return "TradeMC";
        if (EasyDonateClient.SOURCE.equals(source)) return "EasyDonate";
        if (RegistrationStore.DONATION_SOURCE_DONATEPAY.equals(source)) return "DonatePay";
        return source == null || source.isBlank() ? "Donation" : source;
    }

    private static String generateCode(int digits) {
        int bound = (int) Math.pow(10, Math.clamp(digits, 3, 8));
        int value = java.util.concurrent.ThreadLocalRandom.current().nextInt(bound / 10, bound);
        return Integer.toString(value);
    }

    public static int toRubles(BigDecimal amount) {
        if (amount == null) return 0;
        return amount.setScale(0, RoundingMode.DOWN).intValue();
    }

    public static String formatRubles(long kopecks) {
        long rubles = kopecks / 100;
        long rest = Math.abs(kopecks % 100);
        return rest == 0 ? Long.toString(rubles)
                : rubles + "." + (rest < 10 ? "0" + rest : Long.toString(rest));
    }

    /** Formats the tier table shown to players using the configured texts ({@code pass.tier-line}). */
    public static String describeTiers(PluginConfig config, Messages messages) {
        List<String> lines = new ArrayList<>();
        for (PluginConfig.PassTier tier : config.passTiers()) {
            lines.add(messages.raw("pass.tier-line",
                    "price", tier.amountRubles(),
                    "days", tier.days(),
                    "label", tier.label() == null || tier.label().isBlank() ? "" : " (" + tier.label() + ")"));
        }
        return String.join("; ", lines);
    }

    /** Logs a mismatch that a strict-case configuration produced (helper for audit readability). */
    public static String describeDonor(String donorName) {
        return donorName == null ? "" : donorName.trim().toLowerCase(Locale.ROOT);
    }

    /** Returns the journal details of a payment as a string map for admin output. */
    public static Map<String, String> describeRecord(RegistrationStore.DonationRecord record) {
        return Map.of(
                "id", Long.toString(record.id),
                "donor", record.donorName,
                "amount", formatRubles(record.amountKopecks),
                "status", record.status,
                "suggested", record.suggestedName == null ? "" : record.suggestedName);
    }
}
