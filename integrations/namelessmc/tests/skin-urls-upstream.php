<?php
declare(strict_types=1);
$root = $argv[1] ?? '';
class Config { public static bool $friendly = true; public static function exists(): bool { return true; } public static function get(string $key) { return match ($key) { 'core.hostname' => 'site.example', 'core.friendly' => self::$friendly, default => null }; } }
class HttpUtils { public static function getProtocol(): string { return 'https'; } public static function getPort(): int { return 443; } }
define('CONFIG_PATH', '/subdir');
require_once $root . '/core/classes/Core/URL.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinUrls.php';
$uuid='00112233445566778899aabbccddeeff'; $hash=str_repeat('a',64);
$friendly=ChrdkSkinUrls::image($uuid,$hash,'skin');
if ($friendly !== 'https://site.example/subdir/chrdk-skin/?u='.$uuid.'&v='.$hash.'&type=skin&s=128') throw new RuntimeException('Friendly subdirectory URL: '.$friendly);
Config::$friendly=false;
$nonFriendly=ChrdkSkinUrls::image($uuid,$hash,'face',64);
if ($nonFriendly !== 'https://site.example/subdir/index.php?route=/chrdk-skin/&u='.$uuid.'&v='.$hash.'&type=face&s=64') throw new RuntimeException('Non-friendly subdirectory URL: '.$nonFriendly);
echo "Upstream Nameless URL builder friendly, non-friendly and subdirectory passed\n";
