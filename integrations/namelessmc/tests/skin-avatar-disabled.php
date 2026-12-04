<?php
declare(strict_types=1);
// Patched upstream class must behave normally when ChrdkSkins is entirely absent.
$root=$argv[1]??''; $patched=$argv[2]??'';
define('ROOT_PATH', sys_get_temp_dir());
require_once $root . '/core/classes/Avatars/AvatarSourceBase.php';
require_once $patched;
class Settings { public static function get(string $key): bool { return true; } }
class Cache { public function __construct($config) {} public function setCache(string $name): void {} public function isCached(string $key): bool { return false; } public function store(string $key, $value, int $ttl): void {} }
class HttpClient { public static int $heads=0; public static function createClient(): self { return new self(); } public function head(string $url): self { self::$heads++; return $this; } public function getHeaders(): array { return ['Content-Type'=>['image/png']]; } }
class OldAvatar extends AvatarSourceBase { public function __construct() { $this->_name='old'; } public function getUrlToFormat(string $perspective): string { return 'https://old.example/{identifier}/{size}'; } }
$source=new OldAvatar(); AvatarSource::registerSource($source); AvatarSource::setActiveSource('old');
$user=(object)['id'=>1,'uuid'=>str_repeat('a',32),'username'=>'Tester'];
$url=AvatarSource::getAvatarFromUserData($user);
if (!str_starts_with($url,'https://old.example/') || HttpClient::$heads !== 1 || class_exists('ChrdkSkinAvatarSource',false)) throw new RuntimeException('Disabled module changed upstream avatar behavior');
echo "Patched Nameless avatar source works with ChrdkSkins absent\n";
