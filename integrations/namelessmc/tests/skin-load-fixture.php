<?php
declare(strict_types=1);
// Concurrent HTTP fixture: real cache and route, simulated identity and Mojang loader.
$path = parse_url($_SERVER['REQUEST_URI'], PHP_URL_PATH);
if ($path === '/avatar-retry.js') {
    header('Content-Type: application/javascript');
    readfile(__DIR__ . '/../modules/ChrdkSkins/assets/avatar-retry.js'); exit;
}
if ($path === '/fixture-page') {
    header('Content-Type: text/html; charset=UTF-8');
    for ($i=1; $i<=20; $i++) {
        $hash = str_pad(dechex($i), 64, '0', STR_PAD_LEFT);
        echo '<img alt="test avatar" src="/chrdk-skin/?u=00112233445566778899aabbccddeeff&amp;v=' . $hash . '&amp;type=face&amp;s=64">';
    }
    echo '<script src="/avatar-retry.js"></script>'; exit;
}
require_once getenv('NAMELESS_TEST_ROOT') . '/core/classes/Avatars/AvatarSourceBase.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinCache.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinAvatarSource.php';
class ChrdkSkinSnapshot {
    public static function read(string $uuid): ?array {
        return ['texture'=>$_GET['v'], 'model'=>'classic'];
    }
}
class ChrdkSkinImages {
    private static function cache(): ChrdkSkinCache { return new ChrdkSkinCache(getenv('CHRDK_FIXTURE_DIR')); }
    public static function validHash(string $hash): bool { return preg_match('/\A[a-f0-9]{64}\z/D', $hash) === 1; }
    public static function cached(string $hash): ?string { return self::cache()->cached($hash, static fn($x) => str_starts_with($x, 'png:') || str_starts_with($x, "\x89PNG")); }
    public static function fetch(string $hash, ?string &$status = null): ?string {
        return self::cache()->get($hash, static fn($x) => str_starts_with($x, 'png:') || str_starts_with($x, "\x89PNG"), static function($hash) {
            $log = getenv('CHRDK_FIXTURE_DIR') . '/loader-events.log';
            file_put_contents($log, "start\n", FILE_APPEND | LOCK_EX);
            usleep(250000);
            file_put_contents($log, "end\n", FILE_APPEND | LOCK_EX);
            $png = getenv('CHRDK_FIXTURE_PNG');
            return $png ? file_get_contents($png) : 'png:' . $hash;
        }, $status);
    }
    public static function face(string $skin, int $size): ?string { return $skin; }
}
class URL { public static function getSelfURL(): string { return 'https://site.example/'; } }
class PreviousSource extends AvatarSourceBase {
    public function getUrlToFormat(string $perspective): string { return 'https://old.example/{identifier}/{size}.png'; }
}
class AvatarSource {
    public static function getActiveSource(): AvatarSourceBase { return new ChrdkSkinAvatarSource(new PreviousSource()); }
}
require __DIR__ . '/../modules/ChrdkSkins/pages/image.php';
