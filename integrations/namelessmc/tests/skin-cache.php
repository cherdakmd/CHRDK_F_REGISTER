<?php
declare(strict_types=1);
require_once __DIR__ . '/../modules/ChrdkSkins/SkinCache.php';
function cacheCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
$dir = sys_get_temp_dir() . '/chrdk-skin-cache-test-' . bin2hex(random_bytes(8));
$now = 1000.0; $loads = 0; $fail = false;
$cache = new ChrdkSkinCache($dir, static function() use (&$now): float { return $now; }, 2);
$valid = static fn(string $x): bool => str_starts_with($x, 'image:');
$loader = static function(string $hash) use (&$loads, &$fail): ?string { $loads++; return $fail ? null : 'image:' . $hash; };
$a = str_repeat('a',64); $b = str_repeat('b',64); $c = str_repeat('c',64); $d = str_repeat('d',64);
try {
    cacheCheck($cache->get('../evil', $valid, $loader) === null && $loads === 0, 'reject invalid hash');
    cacheCheck($cache->cached($a, $valid) === null && $loads === 0, 'cache-only lookup never loads');
    cacheCheck($cache->get($a, $valid, $loader) === 'image:' . $a && $loads === 1, 'download');
    cacheCheck($cache->cached($a, $valid) === 'image:' . $a && $loads === 1, 'cache-only hit');
    cacheCheck($cache->get($a, $valid, $loader) === 'image:' . $a && $loads === 1, 'cache hit');
    $status = null; cacheCheck($cache->get($b, $valid, $loader, $status) === null && $loads === 1 && $status === 'retry', 'global rate limit is retryable');
    $now += 2; $fail = true;
    cacheCheck($cache->get($b, $valid, $loader, $status) === null && $loads === 2 && $status === 'error', 'failed download not retryable');
    $now += 2; $fail = false;
    cacheCheck($cache->get($b, $valid, $loader) === null && $loads === 2, 'negative cache');
    $now += 61;
    cacheCheck($cache->get($b, $valid, $loader) === 'image:' . $b && $loads === 3, 'retry after failure');
    $now += 2; cacheCheck($cache->get($c, $valid, $loader) === 'image:' . $c, 'second download');
    cacheCheck(count(glob($dir . '/*.png.cache')) === 2, 'bounded positive cache');
    $lock = fopen($dir . '/fetch.lock.cache', 'c'); flock($lock, LOCK_EX | LOCK_NB);
    $now += 2; $before = $loads;
    cacheCheck($cache->get($d, $valid, $loader, $status) === null && $loads === $before && $status === 'retry', 'busy fetch is non-blocking');
    flock($lock, LOCK_UN); fclose($lock);
    $fail = true; cacheCheck($cache->get($d, $valid, $loader) === null, 'failure cached');
    $now += 2; $e=str_repeat('e',64); $cache->get($e, $valid, $loader);
    $now += 2; $f=str_repeat('f',64); $cache->get($f, $valid, $loader);
    cacheCheck(count(glob($dir . '/*.miss.cache')) <= 2, 'bounded negative cache');
    echo "Skin cache limits, rate, failures and locking passed\n";
} finally {
    foreach (glob($dir . '/*') ?: [] as $path) @unlink($path);
    @rmdir($dir);
}
