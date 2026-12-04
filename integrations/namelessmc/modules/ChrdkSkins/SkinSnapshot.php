<?php
declare(strict_types=1);

/** Read only the current, verified Minecraft account's whitelisted skin snapshot. */
final class ChrdkSkinSnapshot {
    public static function read(string $uuid, ?int $userId = null): ?array {
        if ($userId !== null && $userId <= 0) return null;
        if (!preg_match('/\A(?:[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\z/iD', $uuid)) return null;
        $hex = strtolower(str_replace('-', '', $uuid));
        $canonical = substr($hex, 0, 8) . '-' . substr($hex, 8, 4) . '-' . substr($hex, 12, 4) . '-' . substr($hex, 16, 4) . '-' . substr($hex, 20);
        try {
            $pdo = DB::getInstance()->getPDO();
            $q = $pdo->prepare('SELECT p.value FROM nl2_users_placeholders p WHERE p.server_id = ? AND p.uuid = ? AND p.name = ? AND EXISTS (SELECT 1 FROM nl2_users_integrations ui JOIN nl2_integrations i ON i.id = ui.integration_id WHERE i.name = ? AND i.enabled = 1 AND ui.verified = 1 AND (ui.identifier = ? OR ui.identifier = ?) AND (? IS NULL OR ui.user_id = ?)) LIMIT 1');
            $q->execute([1, hex2bin($hex), 'chrdkprofile_snapshot', 'Minecraft', $hex, $canonical, $userId, $userId]);
            $value = $q->fetchColumn();
            return is_string($value) ? self::parse($value) : null;
        } catch (Throwable $e) { return null; }
    }

    public static function parse(string $value): ?array {
        if (strlen($value) > 4096) return null;
        try { $data = json_decode($value, true, 8, JSON_THROW_ON_ERROR); }
        catch (Throwable $e) { return null; }
        if (!is_array($data) || ($data['v'] ?? null) !== 1 || !is_array($data['skin'] ?? null)) return null;
        $hash = $data['skin']['texture'] ?? null;
        $model = $data['skin']['model'] ?? null;
        if (!is_string($hash) || !preg_match('/\A[a-f0-9]{32,64}\z/D', $hash)
            || !is_string($model) || !in_array($model, ['classic', 'slim'], true)) return null;
        return ['texture' => $hash, 'model' => $model];
    }
}
