<?php
declare(strict_types=1);
session_start();
require_once getenv('NAMELESS_TEST_ROOT') . '/core/classes/Avatars/AvatarSourceBase.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinAvatarSource.php';
class ChrdkSkinSnapshot {
    public static function read(string $uuid): ?array {
        if (($_GET['fixture'] ?? '') === 'unlinked') return null;
        return ['texture'=>str_repeat('a',64), 'model'=>'slim'];
    }
}
class ChrdkSkinImages {
    public static function validHash(string $hash): bool { return preg_match('/\A[a-f0-9]{32,64}\z/D', $hash) === 1; }
    public static function fetch(string $hash, ?string &$status = null): ?string {
        $status = ($_GET['fixture'] ?? '') === 'busy' ? 'retry' : 'error';
        if (session_status() === PHP_SESSION_ACTIVE) throw new RuntimeException('session lock held');
        return in_array($_GET['fixture'] ?? '', ['failed', 'busy'], true) ? null : 'mock-skin-png';
    }
    public static function cached(string $hash): ?string {
        if (session_status() === PHP_SESSION_ACTIVE) throw new RuntimeException('session lock held');
        return in_array($_GET['fixture'] ?? '', ['failed', 'head-miss'], true) ? null : 'mock-skin-png';
    }
    public static function face(string $skin, int $size): ?string { return 'mock-face-png'; }
}
class URL { public static function getSelfURL(): string { return 'https://site.example/'; } }
class PreviousSource extends AvatarSourceBase {
    public function getUrlToFormat(string $perspective): string { return 'https://old.example/{identifier}/{size}.png'; }
}
class AvatarSource {
    public static function getActiveSource(): AvatarSourceBase { return new ChrdkSkinAvatarSource(new PreviousSource()); }
}
require __DIR__ . '/../modules/ChrdkSkins/pages/image.php';
