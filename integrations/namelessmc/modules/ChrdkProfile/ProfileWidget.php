<?php
declare(strict_types=1);

/** A narrow, read-only view of one explicitly permitted game snapshot. */
final class ChrdkProfileWidget extends ProfileWidgetBase {
    private const SERVER_ID = 1;
    private const PLACEHOLDER = 'chrdkprofile_snapshot';
    private const SKILLS = [
        'mining' => 'Шахтёрство', 'woodcutting' => 'Лесоруб', 'digging' => 'Землекоп',
        'farming' => 'Фермерство', 'fishing' => 'Рыбалка', 'combat' => 'Бой',
        'archery' => 'Стрельба', 'defense' => 'Защита', 'alchemy' => 'Алхимия',
        'enchanting' => 'Зачарование',
    ];

    private const STATISTICS = [
        'mob_kills' => 'Побеждено мобов', 'player_kills' => 'Побеждено игроков',
        'deaths' => 'Смертей', 'fish_caught' => 'Поймано рыбы',
        'animals_bred' => 'Разведено животных', 'jumps' => 'Прыжков',
    ];
    private const PAID_RANKS = [
        'wanderer' => 'Странник', 'pathfinder' => 'Следопыт', 'keeper' => 'Хранитель',
        'patron' => 'Меценат', 'founder' => 'Покровитель',
    ];
    private const GUILD_ROLES = ['leader' => 'Глава', 'officer' => 'Офицер', 'member' => 'Участник'];

    public function __construct(TemplateEngine $engine) {
        $this->_name = 'CHRDK Game Profile'; // Nameless 2.2.5 uses VARCHAR(20)
        $this->_description = 'Публичные игровые данные привязанного аккаунта CHRDK.';
        $this->_module = 'ChrdkProfile';
        $this->_engine = $engine;
        $this->_content = '';
    }

    public function initialise(User $user): void {
        $this->_content = '';
        try {
            $account = $user->getIntegration('Minecraft');
            if ($account === null || !$account->exists() || !$account->isVerified()) return;
            $identifier = $account->data()->identifier ?? null;
            if (!is_string($identifier)) return;
            $hex = str_replace('-', '', $identifier);
            if (!preg_match('/\A[0-9a-fA-F]{32}\z/D', $hex)) return;
            $uuid = hex2bin($hex);
            if ($uuid === false) return;
            $query = DB::getInstance()->getPDO()->prepare('SELECT value, last_updated FROM nl2_users_placeholders WHERE server_id = ? AND uuid = ? AND name = ? LIMIT 1');
            $query->execute([self::SERVER_ID, $uuid, self::PLACEHOLDER]);
            $row = $query->fetch(PDO::FETCH_ASSOC);
            $this->_content = self::render(is_array($row) ? $row : null, time());
        } catch (Throwable $e) {
            // Optional presentation must never reveal diagnostics or break the profile.
            $this->_content = self::render(null, time());
            error_log('CHRDK game profile: data unavailable.');
        }
    }

    /** Render only whitelisted public values. Tests can use synthetic records. */
    public static function render(?array $row, int $now): string {
        $head = '<section class="ui fluid card chrdk-game-profile"><div class="content"><h3 class="ui header">Игровой профиль</h3>';
        $end = '</div></section>';
        if (!$row || !isset($row['value'], $row['last_updated']) || !is_string($row['value']) || strlen($row['value']) > 4096
            || !is_numeric($row['last_updated'])) return $head . '<p>Игровые данные пока недоступны.</p>' . $end;
        $timestamp = (int) $row['last_updated'];
        if ($timestamp < 1 || $timestamp > $now + 300) return $head . '<p>Игровые данные пока недоступны.</p>' . $end;
        try { $data = json_decode($row['value'], true, 8, JSON_THROW_ON_ERROR); }
        catch (Throwable $e) { return $head . '<p>Игровые данные пока недоступны.</p>' . $end; }
        if (!is_array($data) || ($data['v'] ?? null) !== 1) return $head . '<p>Игровые данные пока недоступны.</p>' . $end;
        $output = '';
        $title = $data['title'] ?? null;
        if (is_string($title) && strlen($title) <= 400 && preg_match('//u', $title) && !preg_match('/[\x00-\x1f\x7f]/', $title)) {
            $label = $title === '' ? 'Пока нет' : $title;
            $output .= '<p><strong>Звание:</strong> ' . self::escape($label) . '</p>';
        }
        $skills = $data['skills'] ?? null;
        if (is_array($skills)) {
            $items = '';
            foreach (self::SKILLS as $id => $label) {
                $value = $skills[$id] ?? null;
                if (is_int($value) && $value >= 1 && $value <= 10000) {
                    $items .= '<li>' . self::escape($label) . ': <strong>' . $value . '</strong></li>';
                }
            }
            if ($items !== '') $output .= '<h4>Навыки</h4><ul>' . $items . '</ul>';
        }
        $achievements = $data['achievements'] ?? null;
        if (is_int($achievements) && $achievements >= 0 && $achievements <= 100000) {
            $output .= '<p><strong>Открыто игровых достижений:</strong> ' . $achievements . '</p>';
        }
        $rank = $data['paid_rank'] ?? null;
        if (is_string($rank) && isset(self::PAID_RANKS[$rank])) {
            $output .= '<p><strong>Платный ранг:</strong> ' . self::escape(self::PAID_RANKS[$rank]) . '</p>';
        }
        $rebirths = $data['rebirths'] ?? null;
        if (is_int($rebirths) && $rebirths >= 0 && $rebirths <= 1000000) {
            $output .= '<p><strong>Перерождений:</strong> ' . $rebirths . '</p>';
        }
        $seconds = $data['playtime_seconds'] ?? null;
        if (is_int($seconds) && $seconds >= 0 && $seconds <= 107374182) {
            $output .= '<p><strong>Игровое время:</strong> ' . intdiv($seconds, 3600) . ' ч ' . intdiv($seconds % 3600, 60) . ' мин</p>';
        }
        $guild = $data['guild'] ?? null;
        if (is_array($guild) && is_string($guild['name'] ?? null) && strlen($guild['name']) <= 128
            && trim($guild['name']) !== '' && preg_match('//u', $guild['name'])
            && !preg_match('/[\x00-\x1f\x7f]/', $guild['name'])
            && is_string($guild['role'] ?? null) && isset(self::GUILD_ROLES[$guild['role']])) {
            $output .= '<p><strong>Гильдия:</strong> ' . self::escape($guild['name']) . ' — '
                . self::escape(self::GUILD_ROLES[$guild['role']]) . '</p>';
        }
        $stats = $data['statistics'] ?? null;
        $items = '';
        if (is_array($stats)) foreach (self::STATISTICS as $key => $label) {
            $value = $stats[$key] ?? null;
            if (is_int($value) && $value >= 0 && $value <= 2147483647) {
                $items .= '<li>' . self::escape($label) . ': <strong>' . number_format($value, 0, '.', ' ') . '</strong></li>';
            }
        }
        $blocks = $data['blocks_mined'] ?? null;
        if (is_int($blocks) && $blocks >= 0 && $blocks <= 10000000000000) {
            $items .= '<li>Добыто блоков: <strong>' . number_format($blocks, 0, '.', ' ') . '</strong></li>';
        }
        if ($items !== '') $output .= '<h4>Статистика</h4><ul>' . $items . '</ul>';
        if ($output === '') return $head . '<p>Игровые данные пока недоступны.</p>' . $end;
        return $head . $output . '<p><small>Данные обновлены: ' . gmdate('d.m.Y H:i', $timestamp) . ' UTC. Значения могут устареть, пока игрок не в сети; число блоков собирается отдельно и может отставать до 2 минут.</small></p>' . $end;
    }

    private static function escape(string $value): string { return htmlspecialchars($value, ENT_QUOTES | ENT_SUBSTITUTE, 'UTF-8'); }
}
