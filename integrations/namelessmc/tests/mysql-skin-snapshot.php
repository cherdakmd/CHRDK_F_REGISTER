<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
}
require_once __DIR__ . '/../modules/ChrdkSkins/SkinSnapshot.php';
function skinDbCheck(bool $condition, string $message): void { if (!$condition) throw new RuntimeException($message); }
$db=DB::getInstance()->getPDO();
$db->exec('CREATE TEMPORARY TABLE nl2_users_placeholders (server_id INT NOT NULL, uuid VARBINARY(16) NOT NULL, name VARCHAR(186) NOT NULL, value TEXT NOT NULL, last_updated INT NOT NULL, PRIMARY KEY(server_id,uuid,name))');
$db->exec('CREATE TEMPORARY TABLE nl2_integrations (id INT NOT NULL PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN)');
$db->exec('CREATE TEMPORARY TABLE nl2_users_integrations (user_id INT, integration_id INT, identifier VARCHAR(64), verified BOOLEAN)');
$db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1), (2,'Discord',1)");
$hex='00112233445566778899aabbccddeeff'; $canonical='00112233-4455-6677-8899-aabbccddeeff'; $hash=str_repeat('a',64);
$value=json_encode(['v'=>1,'skin'=>['texture'=>$hash,'model'=>'slim']],JSON_THROW_ON_ERROR);
$stmt=$db->prepare('INSERT INTO nl2_users_placeholders VALUES (?,?,?,?,?)');
$stmt->execute([2, hex2bin($hex), 'chrdkprofile_snapshot', $value, time()]);
$stmt->execute([1, hex2bin($hex), 'other_snapshot', $value, time()]);
$db->prepare('INSERT INTO nl2_users_integrations VALUES (1,?,?,?)')->execute([1,$canonical,1]);
skinDbCheck(ChrdkSkinSnapshot::read($canonical) === null, 'wrong server or placeholder must not match');
$stmt->execute([1, hex2bin($hex), 'chrdkprofile_snapshot', $value, time()]);
skinDbCheck(ChrdkSkinSnapshot::read($canonical) === ['texture'=>$hash,'model'=>'slim'], 'verified account UUID');
skinDbCheck(ChrdkSkinSnapshot::read($canonical, 1) !== null && ChrdkSkinSnapshot::read($canonical, 2) === null, 'binding belongs to the displayed website user');
$db->prepare('INSERT INTO nl2_users_integrations VALUES (2,?,?,?)')->execute([1,$canonical,0]);
skinDbCheck(ChrdkSkinSnapshot::read($canonical, 2) === null, 'another user verified same UUID must not authorize unverified account');
$db->exec('DELETE FROM nl2_users_integrations WHERE user_id=2');
$changedHash=str_repeat('b',64);
$update=$db->prepare('UPDATE nl2_users_placeholders SET value=? WHERE server_id=1 AND name=?');
$update->execute([json_encode(['v'=>1,'skin'=>['texture'=>$changedHash,'model'=>'classic']], JSON_THROW_ON_ERROR),'chrdkprofile_snapshot']);
skinDbCheck(ChrdkSkinSnapshot::read($canonical) === ['texture'=>$changedHash,'model'=>'classic'], 'changed snapshot replaces old skin');
$update->execute(['{"v":1}','chrdkprofile_snapshot']);
skinDbCheck(ChrdkSkinSnapshot::read($canonical) === null, 'removed skin does not use stale snapshot');
$update->execute([$value,'chrdkprofile_snapshot']);

$db->exec('UPDATE nl2_users_integrations SET verified=0');
skinDbCheck(ChrdkSkinSnapshot::read($hex) === null, 'unverified denied');
$db->exec('UPDATE nl2_users_integrations SET verified=1, integration_id=2');
skinDbCheck(ChrdkSkinSnapshot::read($hex) === null, 'non-Minecraft denied');
$db->exec('UPDATE nl2_users_integrations SET integration_id=1');
$db->exec('UPDATE nl2_integrations SET enabled=0 WHERE id=1');
skinDbCheck(ChrdkSkinSnapshot::read($hex) === null, 'disabled integration denied');
$db->exec('UPDATE nl2_integrations SET enabled=1 WHERE id=1');
$db->exec("UPDATE nl2_users_placeholders SET value='unavailable' WHERE server_id=1 AND name='chrdkprofile_snapshot'");
skinDbCheck(ChrdkSkinSnapshot::read($hex) === null, 'unavailable sentinel');
$db->exec('DELETE FROM nl2_users_integrations');
skinDbCheck(ChrdkSkinSnapshot::read($hex) === null, 'unlinked denied');
echo "Verified binding, server and snapshot gating: MySQL passed\n";
