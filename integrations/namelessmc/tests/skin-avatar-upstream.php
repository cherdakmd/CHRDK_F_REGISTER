<?php
declare(strict_types=1);
$root = $argv[1] ?? ''; $patched = $argv[2] ?? '';
require_once $root . '/core/classes/Avatars/AvatarSourceBase.php';
require_once $patched;
require_once __DIR__ . '/../modules/ChrdkSkins/SkinSnapshot.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinUrls.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinAvatarSource.php';
function avatarCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
class URL { public static function getSelfURL(): string { return 'https://site.example/'; } public static function build(string $path, string $params): string { return $path . '?' . $params; } }
class Settings { public static function get(string $name): bool { return true; } }
class Cache { public function __construct($options) {} public function setCache($name): void {} public function isCached($key): bool { return false; } public function store($key, $value, $ttl): void {} }
class HttpClient { public static int $requests = 0; public static bool $valid = true; public static function createClient(): self { return new self(); } public function head($url): self { self::$requests++; return $this; } public function getHeaders(): array { return self::$valid ? ['Content-Type'=>['image/png']] : []; } }
class DB { public static ?self $db = null; public object $pdo; public static function getInstance(): self { if (!self::$db) { self::$db = new self(); self::$db->pdo = new class { public $value; public function prepare($sql) { return new class($this) { public function __construct(private object $pdo) {} private array $params = []; public function execute($params): void { $this->params=$params; } public function fetchColumn() { return ($this->params[6] ?? 0) === 1 ? $this->pdo->value : false; } }; } }; } return self::$db; } public function getPDO(): object { return $this->pdo; } }
class OldSource extends AvatarSourceBase { public function __construct() { $this->_name='old'; } public function getUrlToFormat(string $perspective): string { return 'https://old.example/{identifier}/{size}'; } }
define('ROOT_PATH', sys_get_temp_dir());
$uuid='00112233445566778899aabbccddeeff'; $hash=str_repeat('a',64); $data=(object)['id'=>1,'uuid'=>$uuid,'username'=>'Tester'];
DB::getInstance()->pdo->value = json_encode(['v'=>1,'skin'=>['texture'=>$hash,'model'=>'slim']], JSON_THROW_ON_ERROR);
$old = new OldSource(); $source = new ChrdkSkinAvatarSource($old);
AvatarSource::registerSource($old); AvatarSource::registerSource($source); AvatarSource::setActiveSource('CHRDK server skin');
$url = AvatarSource::getAvatarFromUserData($data);
avatarCheck(str_contains($url, '/chrdk-skin?') && HttpClient::$requests === 0, 'managed avatar must not self-request');
avatarCheck(!$source->isIssuedUrl('https://site.example/chrdk-skin?u=forged'), 'arbitrary URL not trusted');
$data->id=2;
avatarCheck(str_starts_with(AvatarSource::getAvatarFromUserData($data), 'https://old.example/') && HttpClient::$requests === 1, 'another user cannot inherit verified UUID skin');
avatarCheck(str_starts_with(AvatarSource::getAvatarFromUUID($uuid), 'https://old.example/'), 'UUID-only caller cannot authorize a user');
$data->id=1; HttpClient::$requests=0;
DB::getInstance()->pdo->value = false;
$missing = new ChrdkSkinAvatarSource($old); AvatarSource::registerSource($missing);
// Use a different UUID to avoid the first wrapper's request-local memo.
$data->uuid = str_repeat('b',32);
$url = AvatarSource::getAvatarFromUserData($data);
avatarCheck(str_starts_with($url, 'https://old.example/') && HttpClient::$requests === 1, 'old source keeps original HEAD');
HttpClient::$valid = false; $data->uuid = str_repeat('c',32);
avatarCheck(str_starts_with(AvatarSource::getAvatarFromUserData($data), 'https://api.dicebear.com/') && HttpClient::$requests === 2, 'old source invalid fallback unchanged');
AvatarSource::setActiveSource('old'); HttpClient::$valid = true;
avatarCheck(str_starts_with(AvatarSource::getAvatarFromUserData($data), 'https://old.example/') && HttpClient::$requests === 3, 'module disabled retains upstream behavior');
echo "Patched upstream AvatarSource avoids self-HEAD and preserves fallback behavior\n";
