<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
class DB {
    private static ?self $instance = null; private PDO $pdo;
    private function __construct() { $this->pdo = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
}
abstract class Module { public function __construct(...$args) {} }
require_once __DIR__ . '/../modules/ChrdkProfile/module.php';
$db = DB::getInstance()->getPDO();
$db->exec("CREATE TABLE nl2_placeholders_settings (server_id INT NOT NULL, name VARCHAR(186) NOT NULL, friendly_name VARCHAR(256) NULL, show_on_profile BOOLEAN NOT NULL DEFAULT 1, show_on_forum BOOLEAN NOT NULL DEFAULT 1, leaderboard BOOLEAN NOT NULL DEFAULT 0, leaderboard_title VARCHAR(36) NULL, leaderboard_sort VARCHAR(4) NOT NULL DEFAULT 'DESC', `order` INT NULL, PRIMARY KEY(server_id,name)) ENGINE=InnoDB");
$db->exec("INSERT INTO nl2_placeholders_settings (server_id,name) VALUES (1,'unrelated')");
$module = new ChrdkProfile_Module(); $module->onInstall();
$row = $db->query("SELECT show_on_profile,show_on_forum,leaderboard FROM nl2_placeholders_settings WHERE server_id=1 AND name='chrdkprofile_snapshot'")->fetch(PDO::FETCH_NUM);
if ($row !== [0,0,0]) throw new RuntimeException('Internal snapshot should default to hidden');
$db->exec("UPDATE nl2_placeholders_settings SET show_on_profile=1,show_on_forum=1,leaderboard=1 WHERE name='chrdkprofile_snapshot'");
$module->onEnable();
$row = $db->query("SELECT show_on_profile,show_on_forum,leaderboard FROM nl2_placeholders_settings WHERE server_id=1 AND name='chrdkprofile_snapshot'")->fetch(PDO::FETCH_NUM);
if ($row !== [0,0,0]) throw new RuntimeException('Enable did not close raw snapshot surfaces');
if ((int)$db->query("SELECT show_on_profile FROM nl2_placeholders_settings WHERE name='unrelated'")->fetchColumn() !== 1) throw new RuntimeException('Unrelated placeholder changed');
echo "Game profile hidden placeholder install/enable: MySQL passed\n";
