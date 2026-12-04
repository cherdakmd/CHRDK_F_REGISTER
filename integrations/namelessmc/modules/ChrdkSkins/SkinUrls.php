<?php
declare(strict_types=1);
final class ChrdkSkinUrls {
    public static function image(string $uuid, string $hash, string $type, int $size = 128): string {
        $query = http_build_query(['u' => $uuid, 'v' => $hash, 'type' => $type, 's' => max(8, min(256, $size))], '', '&', PHP_QUERY_RFC3986);
        return rtrim(URL::getSelfURL(), '/') . URL::build('/chrdk-skin', $query);
    }
}
