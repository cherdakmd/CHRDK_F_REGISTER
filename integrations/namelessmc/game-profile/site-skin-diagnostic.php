<?php
declare(strict_types=1);
// Temporary, single-use environment probe. Upload to the site root, run once, then remove.
// It does not load NamelessMC config or read credentials.
ini_set('display_errors', '0');
header('Content-Type: text/plain; charset=UTF-8');
header('Cache-Control: no-store');
if (($_SERVER['REQUEST_METHOD'] ?? 'GET') !== 'GET') { http_response_code(405); exit; }

echo 'PHP: ' . PHP_VERSION . "\n";
echo 'GD: ' . (function_exists('imagecreatefromstring') && function_exists('imagepng') ? 'OK' : 'MISSING') . "\n";
echo 'cURL: ' . (function_exists('curl_init') ? 'OK' : 'MISSING') . "\n";
$source = __DIR__ . '/core/classes/Avatars/AvatarSource.php';
$expected = 'ec54a8fa667754080e5ac1d807b7537570f5a159af64f56d4cab6c064cd0ffe2';
$sha = is_file($source) ? @hash_file('sha256', $source) : false;
echo 'Nameless file: ' . ($sha === false ? 'UNAVAILABLE' : (hash_equals($expected, $sha) ? 'MATCH' : 'DIFFERENT')) . "\n";
$cache = __DIR__ . '/cache';
if (!is_dir($cache) || is_link($cache) || !is_writable($cache)) {
    echo "Cache: NOT WRITABLE\nMojang: NOT TESTED\n"; exit;
}
echo "Cache: OK\n";

// Atomic marker ensures the publicly reachable probe can perform at most one fetch.
// An existing file is never overwritten or exposed; remove this marker after testing.
$marker = $cache . '/chrdk-skin-check-734c8f2b.marker';
$handle = @fopen($marker, 'x');
if ($handle === false) {
    if (is_file($marker) && !is_link($marker) && @filesize($marker) <= 100) {
        $prior = @file_get_contents($marker);
        if (is_string($prior) && preg_match('/\AMojang: (?:OK|FAILED) \(HTTP [0-9]{1,3}\)\n\z/D', $prior)) {
            echo $prior; exit;
        }
    }
    echo "Mojang: ALREADY RUNNING OR NOT TESTED\n"; exit;
}
@fwrite($handle, "Mojang: RUNNING\n");
@fflush($handle);
$result = "Mojang: FAILED (HTTP 0)\n";
if (function_exists('curl_init') && function_exists('getimagesizefromstring')) {
    $curl = curl_init('https://textures.minecraft.net/texture/cb50beab76e56472637c304a54b330780e278decb017707bf7604e484e4d6c9f');
    if ($curl !== false) {
        $png = '';
        curl_setopt_array($curl, [
            CURLOPT_FOLLOWLOCATION => false, CURLOPT_CONNECTTIMEOUT => 3, CURLOPT_TIMEOUT => 6,
            CURLOPT_SSL_VERIFYPEER => true, CURLOPT_SSL_VERIFYHOST => 2,
            CURLOPT_WRITEFUNCTION => static function ($ch, string $chunk) use (&$png): int {
                if (strlen($png) + strlen($chunk) > 131072) return 0;
                $png .= $chunk;
                return strlen($chunk);
            },
        ]);
        $ok = curl_exec($curl) !== false;
        $status = (int)curl_getinfo($curl, CURLINFO_RESPONSE_CODE);
        curl_close($curl);
        $info = $ok ? @getimagesizefromstring($png) : false;
        $valid = $ok && $status === 200 && is_array($info) && ($info['mime'] ?? '') === 'image/png'
            && $info[0] === 64 && in_array($info[1], [32, 64], true);
        $result = 'Mojang: ' . ($valid ? 'OK' : 'FAILED') . ' (HTTP ' . max(0, min(999, $status)) . ")\n";
    }
}
@rewind($handle); @ftruncate($handle, 0); @fwrite($handle, $result); @fclose($handle);
echo $result;
