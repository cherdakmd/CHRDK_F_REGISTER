package ru.cherdakmd.chrdkachievements;

import org.bukkit.entity.Player;

/**
 * Публичный API достижений для других аддонов (регистрируется в ServicesManager).
 *
 * <p>Нужен, чтобы механики вне ванильных событий — например, выдача артефакта
 * или победа в событии — могли двигать счётчик, не завися от внутренних классов.
 * Метрики адресуются строкой из {@link AchievementMetric#id()}, неизвестная
 * метрика возвращает 0 и ничего не ломает.</p>
 */
public interface ChrdkAchievementsApi {

    /**
     * Прибавляет прогресс и проверяет достижения.
     *
     * @return сколько достижений открылось
     */
    int addProgress(Player player, String metricId, long amount);

    /** Сколько достижений открыто у игрока. */
    int unlockedCount(Player player);

    boolean isUnlocked(Player player, String achievementId);

    /**
     * Публичные игровые достижения по уже проверенному UUID (включая офлайн-игрока).
     * Только проверенные идентификаторы: без данных безопасности, финансов и наград.
     * Empty Optional означает отсутствие поддержки или недоступность источника;
     * пустой список внутри Optional — нет подходящих достижений. Возвращаемый
     * список неизменяемый. Этот метод не устанавливает, существует ли игрок,
     * и не является разрешением на публикацию профиля или веб-авторизацией.
     * Доступен только доверенным серверным аддонам через ServicesManager.
     */
    default java.util.Optional<java.util.List<String>> publicUnlockedIds(java.util.UUID playerId) {
        return java.util.Optional.empty();
    }

    /** Админская выдача достижения; {@code true} — открылось впервые. */
    boolean grant(Player player, String achievementId);
}
