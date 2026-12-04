<?php
declare(strict_types=1);

/** Fixed-host, bounded PNG fetching and face rendering. No player-supplied URLs. */
final class ChrdkSkinImages {
    private const LIMIT = 131072;
    public static function validHash(string $hash): bool { return preg_match('/\A[a-f0-9]{32,64}\z/D', $hash) === 1; }
    public static function validPng(string $png): bool {
        if (strlen($png) > self::LIMIT || !str_starts_with($png, "\x89PNG\r\n\x1a\n")) return false;
        $info = @getimagesizefromstring($png);
        return is_array($info) && ($info['mime'] ?? '') === 'image/png' && $info[0] === 64 && in_array($info[1], [32, 64], true);
    }
    public static function fetch(string $hash): ?string {
        if (!self::validHash($hash) || !function_exists('curl_init')) return null;
        $dir = ROOT_PATH . '/cache/chrdk-skins';
        $file = $dir . '/' . $hash . '.png';
        if (is_file($file) && !is_link($file) && filesize($file) <= self::LIMIT) {
            $png = @file_get_contents($file);
            if (is_string($png) && self::validPng($png)) return $png;
        }
        $curl = curl_init('https://textures.minecraft.net/texture/' . $hash);
        if ($curl === false) return null;
        $png = '';
        curl_setopt_array($curl, [
            CURLOPT_FOLLOWLOCATION => false, CURLOPT_CONNECTTIMEOUT => 3, CURLOPT_TIMEOUT => 8,
            CURLOPT_PROTOCOLS => CURLPROTO_HTTPS, CURLOPT_SSL_VERIFYPEER => true, CURLOPT_SSL_VERIFYHOST => 2,
            CURLOPT_WRITEFUNCTION => static function ($ch, string $bytes) use (&$png): int {
                if (strlen($png) + strlen($bytes) > self::LIMIT) return 0;
                $png .= $bytes; return strlen($bytes);
            },
        ]);
        $ok = curl_exec($curl) !== false && (int)curl_getinfo($curl, CURLINFO_RESPONSE_CODE) === 200;
        curl_close($curl);
        if (!$ok || !self::validPng($png)) return null;
        // Cache is content-addressed, bounded per file, optional, and never served directly.
        if ((is_dir($dir) || @mkdir($dir, 0750)) && !is_link($dir)) {
            $temp = @tempnam($dir, 'tmp-');
            if (is_string($temp)) {
                if (@file_put_contents($temp, $png, LOCK_EX) === strlen($png)) @rename($temp, $file);
                @unlink($temp);
            }
            if (random_int(1, 100) === 1) {
                foreach (glob($dir . '/*.png') ?: [] as $entry) {
                    if (!is_link($entry) && is_file($entry) && filemtime($entry) < time() - 30 * 86400) @unlink($entry);
                }
            }
        }
        return $png;
    }

    public static function face(string $png, int $size): ?string {
        if (!self::validPng($png) || !function_exists('imagecreatefromstring')) return null;
        $skin = @imagecreatefromstring($png);
        if ($skin === false) return null;
        $size = max(8, min(256, $size));
        $face = imagecreatetruecolor($size, $size);
        if ($face === false) return null;
        imagealphablending($face, false);
        imagesavealpha($face, true);
        $clear = imagecolorallocatealpha($face, 0, 0, 0, 127);
        imagefill($face, 0, 0, $clear);
        imagecopyresized($face, $skin, 0, 0, 8, 8, $size, $size, 8, 8);
        imagealphablending($face, true);
        imagecopyresized($face, $skin, 0, 0, 40, 8, $size, $size, 8, 8);
        ob_start(); imagepng($face); $result = ob_get_clean();
        return is_string($result) ? $result : null;
    }
}
