package ru.cherdakmd.chrdkskills;

import org.bukkit.entity.Player;

/**
 * Публичный API навыков для других аддонов (регистрируется в ServicesManager).
 *
 * <p>Нужен механикам, которых нет в ванильных событиях: событие арены, награда
 * за квест, руда из кастомного генератора. Аддоны адресуют навык строкой
 * ({@link SkillType#id()}) и не зависят от внутренних классов; неизвестный ид
 * не бросает исключение, а возвращает 0/{@code false}.</p>
 *
 * <p>Опыт в {@link #addXp} начисляется как есть (без множителя «за действие»),
 * но с учётом уровня и вех: аддон сам решает, сколько дать, а навык — когда
 * поздравить и какую награду выдать.</p>
 */
public interface ChrdkSkillsApi {

    /** Накопленный опыт навыка (0 для неизвестного ида). */
    long xp(Player player, String skillId);

    /** Текущий уровень навыка, 1..max-level. */
    int level(Player player, String skillId);

    /** Суммарный уровень всех навыков. */
    int totalLevel(Player player);

    /**
     * Уровни доступных навыков по уже проверенному UUID, включая офлайн-игрока.
     * Только id и уровень: опыт, награды, атрибуты и предметы не выдаются.
     * Optional.empty означает неподдерживаемый или недоступный источник либо
     * отсутствие записи игрока; пустая карта — источник работает, но все навыки
     * отключены. Не подтверждает существование аккаунта или право публикации.
     */
    default java.util.Optional<java.util.Map<String, Integer>> publicLevels(java.util.UUID playerId) {
        return java.util.Optional.empty();
    }

    /**
     * Суммарная ступень престижа по всем навыкам: старая шкала, перерождение
     * равно 10 ступеням (0 и выше, потолок 100 в контрактах аддонов).
     *
     * <p>Добавлено 7 ноября 2026 как {@code default}-метод: аддоны читают престиж
     * мягко, без поднятия {@code API_VERSION} и без обязательной пересборки
     * сторонних реализаций. Неизвестный игрок и старая реализация дают 0.</p>
     */
    default int totalPrestige(Player player) {
        return 0;
    }

    /**
     * Начисляет опыт за действие с множителями конфига (как событие сервера).
     *
     * @param units число действий (блоков, рыб, пунктов урона)
     * @return сколько уровней прибавилось (0 — ни одного)
     */
    int award(Player player, String skillId, long units);

    /** Начисляет фиксированный опыт без множителей. */
    boolean addXp(Player player, String skillId, long xp);

    /** Суммарная величина активного эффекта навыка (0, если перк не открыт). */
    double perk(Player player, String skillId, String kind);

    /**
     * Сумма распределённых очков атрибутов (ранг атрибутов для порогов тиров).
     * Дефолт — 0: старые реализации API совместимы без пересборки.
     */
    default int attributeSum(Player player) {
        return 0;
    }

    /** Очки стойкости: компенсируют пробивание защиты высшими тирами. */
    default int stamina(Player player) {
        return 0;
    }

    /**
     * Уровень ветки билда ({@code warrior}, {@code archer}, {@code mage},
     * {@code cleric}, {@code priest}, {@code rogue}). Без поддержки — 0.
     */
    default int branchLevel(Player player, String branchId) {
        return 0;
    }
}
