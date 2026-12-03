<?php
// Real Nameless 2.2.5 ServerInfoEndpoint, User::savePlaceholders and Placeholders,
// backed by disposable MySQL. Endpoint auth, HTTP, actual plugin and browser are
// not exercised; surrounding CMS services and integration identity are doubles.
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
$root = $argv[1] ?? '';
if (!is_file($root . '/modules/Core/includes/endpoints/ServerInfoEndpoint.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
define('ROOT_PATH', sys_get_temp_dir());
class FakeResult {
    public function __construct(private array $rows = []) {}
    public function count(): int { return count($this->rows); }
    public function first(): ?object { return $this->rows[0] ?? null; }
    public function results(): array { return $this->rows; }
}
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
    public function get(string $table, $where): FakeResult { if ($table === 'mc_servers' && (int)$where[1] === 1) return new FakeResult([(object)['bedrock'=>false]]); throw new RuntimeException('unexpected get'); }
    public function insert(string $table, array $data): bool { if ($table !== 'query_results') throw new RuntimeException('unexpected insert'); return true; }
    public function query(string $sql, array $params=[]): FakeResult {
        $stmt = $this->pdo->prepare($sql); $stmt->execute($params);
        return new FakeResult($stmt->columnCount() ? $stmt->fetchAll(PDO::FETCH_OBJ) : []);
    }
}
class CoreApiErrors { public const ERROR_UNABLE_TO_UPDATE_SERVER_INFO = 1; public const ERROR_INVALID_SERVER_ID = 2; }
class FakeResponse { public const HTTP_INTERNAL_SERVER_ERROR = 500; }
class_alias(FakeResponse::class, 'Symfony\\Component\\HttpFoundation\\Response');
class KeyAuthEndpoint { protected string $_route; protected string $_module; protected string $_description; protected string $_method; }
class Nameless2API {
    public const ERROR_INVALID_POST_CONTENTS = 1;
    public function validateParams($data, $required): void { foreach ($required as $r) if (!isset($data[$r])) throw new RuntimeException('missing input'); }
    public function getDb(): DB { return DB::getInstance(); }
    public function getLanguage(): object { return new class { function get($a,$b): string { return 'ok'; } }; }
    public function returnArray($x): void {}
    public function throwError(...$args): void { throw new RuntimeException('Fixture API error: ' . ($args[1] ?? 'unknown')); }
}
class Settings { public static function get(string $name, $default=null) { return $name === 'mc_integration' ? true : $default; } }
class Cache { public function __construct($o=null) {} public function setCache($n): self { return $this; } public function store($k,$v,$expiry=null): self { return $this; } }
class Integrations { public static function getInstance(): self { return new self(); } public function getIntegration($name): object { return new stdClass(); } }
class IntegrationUser {
    public static ?User $user = null; public static bool $verified = true; public static string $uuid = ''; public static string $name = '';
    private string $identifier;
    public function __construct($integration, string $uuid='', string $field='identifier') { $this->identifier=$uuid; }
    public function exists(): bool { return $this->identifier === self::$uuid && self::$user !== null; }
    public function isVerified(): bool { return self::$verified; }
    public function data(): object { return (object)['identifier'=>$this->identifier,'username'=>self::$name]; }
    public function getUser(): User { return self::$user; }
    public function getIntegration(): object { return new class { function isEnabled(): bool { return true; } }; }
}
class URL { public static function build(string $path, string $params = ""): string { return $path; } }
class TemplateEngine {}
class UserData {}
require_once $root . '/core/classes/Core/Instanceable.php';
require_once $root . '/core/classes/Misc/Placeholders.php';
require_once $root . '/core/classes/Core/User.php';
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/ProfileWidgetBase.php';
require_once $root . '/modules/Core/includes/endpoints/ServerInfoEndpoint.php';
require_once __DIR__ . '/../modules/ChrdkProfile/ProfileWidget.php';
function chk(bool $v, string $message): void { if (!$v) throw new RuntimeException($message); }
$db = DB::getInstance()->getPDO();
// Previous CI tests have created real-shape disposable placeholder tables.
$db->exec('DELETE FROM nl2_users_placeholders');
$uuid='00112233445566778899aabbccddeeff'; IntegrationUser::$uuid=$uuid; IntegrationUser::$name='ProfileTest';
$user=(new ReflectionClass(User::class))->newInstanceWithoutConstructor();
foreach (['_db'=>DB::getInstance(), '_data'=>new UserData(), '_integrations'=>['Minecraft'=>new IntegrationUser(null, $uuid)]] as $field=>$value) {
    $p=new ReflectionProperty(User::class, $field); $p->setValue($user, $value);
}
IntegrationUser::$user=$user;
$widget=new ChrdkProfileWidget(new TemplateEngine());
$send=static function(string $value) use ($uuid): void {
    $_POST=['server-id'=>1,'players'=>[$uuid=>['name'=>'ProfileTest','placeholders'=>['chrdkprofile_snapshot'=>$value]]]];
    (new ServerInfoEndpoint())->execute(new Nameless2API());
};
IntegrationUser::$verified=false;
$send('{"v":1,"title":"Игрок","skills":{"mining":35},"achievements":2}');
$widget->initialise($user); chk($widget->display()==='', 'unverified link must be invisible');
IntegrationUser::$verified=true;
$widget->initialise($user); $html=$widget->display();
chk(str_contains($html,'Игрок') && str_contains($html,'Шахтёрство') && str_contains($html,'35') && str_contains($html,'достижений:</strong> 2'), 'real Nameless User::savePlaceholders data not rendered');
$send('unavailable'); $widget->initialise($user);
chk(str_contains($widget->display(),'недоступны') && !str_contains($widget->display(),'Игрок'), 'unavailable must replace earlier snapshot');
$row=$db->query("SELECT show_on_profile,show_on_forum,leaderboard FROM nl2_placeholders_settings WHERE server_id=1 AND name='chrdkprofile_snapshot'")->fetch(PDO::FETCH_NUM);
chk($row === [0,0,0], 'Nameless registerPlaceholder must preserve hidden settings');
$p=new ReflectionProperty(User::class, '_integrations'); $p->setValue($user, []);
$widget->initialise($user); chk($widget->display()==='', 'unlink must hide retained record');
echo "Nameless 2.2.5 endpoint -> real User save -> MySQL -> profile view passed (fixture integration/API)\n";
