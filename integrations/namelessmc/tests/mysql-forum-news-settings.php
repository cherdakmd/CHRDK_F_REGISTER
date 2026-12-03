<?php
// Admin form contract with disposable MySQL and Nameless-like test doubles.
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
$runtime = sys_get_temp_dir() . '/chrdk-news-settings-' . bin2hex(random_bytes(8)); mkdir($runtime); mkdir($runtime.'/cache'); define('ROOT_PATH', $runtime);
class FakeQuery { public function __construct(private PDOStatement $q) {} public function results(): array { return $this->q->fetchAll(PDO::FETCH_OBJ); } }
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
    public function query(string $sql): FakeQuery { return new FakeQuery($this->pdo->query($sql)); }
}
class Settings {
    public static ?string $config = null;
    public static function get(string $name, ?string $default = null, string $module = 'core'): ?string { return self::$config ?? $default; }
    public static function set(string $name, ?string $value, string $module = 'core'): void { self::$config = $value; }
}
class Token { public static bool $valid = true; public static function check(): bool { return self::$valid; } }
class Input { public static function exists(): bool { return count($_POST) > 0; } }
class Util { public static function isModuleEnabled(string $name): bool { return true; } }
class Cache { public function __construct($a) {} public function setCache($n): self { return $this; } public function retrieve($k) { return null; } public function store($k, $v): self { return $this; } }
class User { public static int $id = 7; public static string $name = 'dedworkshop'; public function hasPermission($p): bool { return true; } public function data(): object { return (object)['id'=>self::$id, 'username'=>self::$name]; } }
class Language { public function get($file, $key): string { return 'invalid token'; } }
class SmartyDouble { public array $values = []; public function assign(array $a): void { $this->values = $a; } }
$user = new User(); $language = new Language(); $smarty = new SmartyDouble();
$settingsFile = __DIR__ . '/../modules/ChrdkReleases/forum-news-settings.php';
function verifySettings(bool $ok, string $reason): void { if (!$ok) throw new RuntimeException($reason); }
$_POST = ['chrdk_enabled'=>'1', 'chrdk_forum'=>'12']; Token::$valid = false;
include $settingsFile;
verifySettings(Settings::$config === null && count($errors) === 1, 'invalid CSRF must not save');
Token::$valid = true; unset($errors, $success);
include $settingsFile;
$state = json_decode(Settings::$config, true);
verifySettings(($state['enabled'] ?? false) === true && $state['forum_id'] === 12 && $state['username'] === 'dedworkshop', 'enable must save');
verifySettings(($smarty->values['SETTINGS_TEMPLATE'] ?? '') === 'chrdk/forum_news.tpl', 'settings template');
$_POST = ['chrdk_forum'=>'12']; unset($errors, $success);
include $settingsFile;
verifySettings(json_decode(Settings::$config, true)['enabled'] === false, 'disable');
$_POST = ['chrdk_enabled'=>'1', 'chrdk_forum'=>'99999']; unset($errors, $success);
include $settingsFile;
verifySettings(json_decode(Settings::$config, true)['enabled'] === false && count($errors) === 1, 'invalid forum must not enable');
// Same account after a rename can re-enable without changing its fixed state token.
DB::getInstance()->getPDO()->exec("UPDATE nl2_users SET username = 'kalinin_play' WHERE id = 7");
User::$name = 'kalinin_play'; $_POST = ['chrdk_enabled'=>'1', 'chrdk_forum'=>'12']; unset($errors, $success);
include $settingsFile;
$renamedConfig = json_decode(Settings::$config, true);
verifySettings(($renamedConfig['enabled'] ?? false) === true && $renamedConfig['user_id'] === 7 && $renamedConfig['username'] === 'dedworkshop', 'rename must preserve binding token');
verifySettings(($smarty->values['CHRDK_NEWS_AUTHOR'] ?? '') === 'kalinin_play', 'show current author name');
// A different account is still not allowed to take over the fixed author.
User::$id = 8; unset($errors, $success); include $settingsFile;
verifySettings(count($errors) === 1 && json_decode(Settings::$config, true) === $renamedConfig, 'different user ID must not rebind');
DB::getInstance()->getPDO()->exec("UPDATE nl2_users SET username = 'dedworkshop' WHERE id = 7");
echo "Forum news admin form CSRF, author rename, disable and destination checks passed (test doubles + MySQL)\n";
