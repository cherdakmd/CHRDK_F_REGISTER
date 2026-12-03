<?php
// Tests real module -> runner -> publisher wiring with disposable MySQL and fake GitHub.
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
$upstream = $argv[1] ?? '';
$runtime = sys_get_temp_dir() . '/chrdk-news-module-' . bin2hex(random_bytes(8)); mkdir($runtime); mkdir($runtime.'/cache');
define('ROOT_PATH', $runtime); define('FRONT_END', true);
class Cache {
    public static array $data = []; private string $name = '';
    public function __construct($c = null) {}
    public function setCache($n): self { $this->name = $n; return $this; }
    public function retrieve($k) { return self::$data[$this->name][$k] ?? null; }
    public function store($k, $v): self { self::$data[$this->name][$k] = $v; return $this; }
}
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
}
class Settings { public static bool $enabled = false; public static function get($key, $default, $module) { return json_encode(['enabled'=>self::$enabled,'forum_id'=>12,'user_id'=>7,'username'=>'dedworkshop']); } }
class Util { public static function isModuleEnabled($name): bool { return true; } }
class ChrdkReleaseFeed {
    public static int $calls = 0;
    public static function download(): string { self::$calls++; return json_encode([['id'=>5,'tag_name'=>'v1-rc.5','name'=>'Module wiring','draft'=>false,'prerelease'=>true,'published_at'=>'2026-06-16T00:00:00Z']]); }
}
class User {}
class Pages { public function getActivePage(): array { return ['widgets'=>false]; } }
class Widgets {}
class TemplateBase {}
require_once $upstream . '/core/classes/Core/Module.php';
require_once __DIR__ . '/../modules/ChrdkReleases/ForumNewsPublisher.php';
require_once __DIR__ . '/../modules/ChrdkReleases/ForumNewsRunner.php';
require_once __DIR__ . '/../modules/ChrdkReleases/module.php';
$module = new ChrdkReleases_Module();
$call = fn() => $module->onPageLoad(new User(), new Pages(), new Cache(), null, [], new Widgets(), new TemplateBase());
$before = (int) DB::getInstance()->getPDO()->query('SELECT COUNT(*) FROM nl2_posts')->fetchColumn();
$call();
if (ChrdkReleaseFeed::$calls !== 0) throw new RuntimeException('disabled module fetched GitHub');
Settings::$enabled = true; $call(); $call();
$after = (int) DB::getInstance()->getPDO()->query('SELECT COUNT(*) FROM nl2_posts')->fetchColumn();
if (ChrdkReleaseFeed::$calls !== 1 || $after !== $before + 1) throw new RuntimeException('module wiring did not publish once and throttle');
echo "NamelessMC module -> scheduler -> transactional publisher wired and throttled (fixture GitHub, disposable MySQL)\n";
