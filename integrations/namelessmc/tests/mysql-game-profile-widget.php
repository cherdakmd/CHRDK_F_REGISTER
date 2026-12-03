<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
$root = $argv[1] ?? '';
if (!is_file($root . '/core/classes/Widgets/ProfileWidgetBase.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
}
class TemplateEngine {}
class User {
    public function __construct(private ?Integration $i) {}
    public function getIntegration(string $name): ?Integration { return $name === 'Minecraft' ? $this->i : null; }
}
class Integration {
    public function __construct(private string $uuid, private bool $verified) {}
    public function exists(): bool { return true; }
    public function isVerified(): bool { return $this->verified; }
    public function data(): object { return (object)['identifier'=>$this->uuid]; }
}
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/ProfileWidgetBase.php';
require_once __DIR__ . '/../modules/ChrdkProfile/ProfileWidget.php';
function assertProfile(bool $v, string $message): void { if (!$v) throw new RuntimeException($message); }
$db = DB::getInstance()->getPDO();
$db->exec('CREATE TABLE nl2_users_placeholders (server_id INT NOT NULL, uuid VARBINARY(16) NOT NULL, name VARCHAR(186) NOT NULL, value TEXT NOT NULL, last_updated INT NOT NULL, PRIMARY KEY(server_id,uuid,name)) ENGINE=InnoDB');
$uuid = '00112233445566778899aabbccddeeff';
$insert = $db->prepare('INSERT INTO nl2_users_placeholders VALUES (?, ?, ?, ?, ?)');
$insert->execute([1, hex2bin($uuid), 'chrdkprofile_snapshot', '{"v":1,"title":"Игрок","skills":{"mining":35},"achievements":2}', time()-30]);
$insert->execute([2, hex2bin($uuid), 'chrdkprofile_snapshot', '{"v":1,"title":"WRONGSERVER"}', time()]);
$insert->execute([1, hex2bin('11112233445566778899aabbccddeeff'), 'chrdkprofile_snapshot', '{"v":1,"title":"WRONGUSER"}', time()]);
$insert->execute([1, hex2bin($uuid), 'other_snapshot', '{"v":1,"title":"WRONGNAME"}', time()]);
$widget = new ChrdkProfileWidget(new TemplateEngine());
$widget->initialise(new User(new Integration($uuid, false)));
assertProfile($widget->display() === '', 'unverified link must not display');
$widget->initialise(new User(new Integration($uuid, true)));
$html = $widget->display();
assertProfile(str_contains($html, 'Игрок') && str_contains($html, 'Шахтёрство') && str_contains($html, '35') && str_contains($html, 'достижений:</strong> 2'), 'snapshot not displayed');
assertProfile(!str_contains($html, 'WRONG') && str_contains($html, 'UTC'), 'wrong server, user or placeholder');
$db->exec("UPDATE nl2_users_placeholders SET value = 'unavailable' WHERE server_id=1 AND name='chrdkprofile_snapshot'");
$widget->initialise(new User(new Integration($uuid, true)));
assertProfile(str_contains($widget->display(), 'недоступны') && !str_contains($widget->display(), 'Игрок'), 'sentinel must hide earlier snapshot');
echo "Game profile real binary UUID, server isolation and unavailable sentinel: MySQL passed\n";
