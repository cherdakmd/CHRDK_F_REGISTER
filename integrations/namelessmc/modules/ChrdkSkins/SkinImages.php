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
    public static function cached(string $hash): ?string {
        if (!self::validHash($hash)) return null;
        return (new ChrdkSkinCache(ROOT_PATH . '/cache/chrdk-skins'))->cached($hash, [self::class, 'validPng']);
    }
    public static function fetch(string $hash, ?string &$status = null): ?string {
        $status = 'error';
        if (!self::validHash($hash) || !function_exists('curl_init')) return null;
        $cache = new ChrdkSkinCache(ROOT_PATH . '/cache/chrdk-skins');
        return $cache->get($hash, [self::class, 'validPng'], [self::class, 'download'], $status);
    }

    /** Only called by the bounded cache with a validated hash. */
    public static function download(string $hash): ?string {
        if (!self::validHash($hash) || !function_exists('curl_init')) return null;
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
