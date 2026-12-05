<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
// Token is the pinned, unmodified NamelessMC 2.2.5 class. Only its session/config
// dependencies and the User object are fixtures; this is not a live-site test.
final class Config { public static function get(string $name): string { if ($name !== 'session.token_name') throw new RuntimeException('bad config'); return 'test_token'; } }
final class Session {
    public static function exists(string $name): bool { return array_key_exists($name, $_SESSION); }
    public static function get(string $name): mixed { return $_SESSION[$name] ?? null; }
}
final class User {
    public function __construct(public mixed $id, public bool $logged = true, public bool $validated = true) {}
    public function isLoggedIn(): bool { return $this->logged; }
    public function isValidated(): bool { return $this->validated; }
    public function data(): object { return (object)['id' => $this->id]; }
}
require_once '/tmp/Nameless-2.2.5/core/classes/Core/Token.php';
require_once __DIR__ . '/RewardRequest.php';
function requestCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
$db = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
$db->exec('CREATE TEMPORARY TABLE nl2_users (id INT UNSIGNED PRIMARY KEY, active BOOLEAN NOT NULL) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_integrations (id INT PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_users_integrations (id INT PRIMARY KEY AUTO_INCREMENT, user_id INT UNSIGNED, integration_id INT, identifier VARCHAR(64), verified BOOLEAN) ENGINE=InnoDB');
foreach (explode(';', file_get_contents(__DIR__ . '/reward-ledger-schema.sql')) as $sql) {
    if (trim($sql) !== '') $db->exec(str_replace('CREATE TABLE', 'CREATE TEMPORARY TABLE', $sql));
}
$db->exec('INSERT INTO nl2_users VALUES (1,1),(2,1),(3,0)');
$db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1)");
$db->exec("INSERT INTO nl2_users_integrations (user_id,integration_id,identifier,verified) VALUES (1,1,'00112233445566778899aabbccddeeff',1),(2,1,'11112233445566778899aabbccddeeff',0),(3,1,'22222233445566778899aabbccddeeff',1)");
session_start(); $_SESSION['test_token'] = 'fixture-session-csrf';
$form = ['kind' => 'registration', 'token' => 'fixture-session-csrf'];
$sessionUser = new User(1);
function request(PDO $db, User $user, string $method, array $form): array {
    return ChrdkSiteRewardRequest::handle($db, $user, $method, $form);
}
requestCheck(request($db, $sessionUser, 'GET', $form)['http'] === 405, 'GET must not mutate');
requestCheck(request($db, new User(1, false), 'POST', $form)['http'] === 401, 'guest');
requestCheck(request($db, new User(1, true, false), 'POST', $form)['http'] === 401, 'unvalidated account');
requestCheck(request($db, new User('01'), 'POST', $form)['http'] === 401, 'noncanonical session identity');
requestCheck(request($db, new User(4294967296), 'POST', $form)['http'] === 401, 'session identity out of range');
$_GET['token'] = 'fixture-session-csrf';
requestCheck(request($db, $sessionUser, 'POST', ['kind'=>'registration', 'token'=>'other'])['http'] === 403, 'wrong session token cannot fall back to GET');
requestCheck(request($db, $sessionUser, 'POST', ['kind'=>'registration', 'token'=>['fixture-session-csrf']])['http'] === 400, 'token type');
requestCheck(request($db, $sessionUser, 'POST', ['kind'=>'registration', 'token'=>''])['http'] === 400, 'empty token');
requestCheck(request($db, $sessionUser, 'POST', $form + ['user_id'=>'2'])['http'] === 400, 'user injection');
requestCheck(request($db, $sessionUser, 'POST', $form + ['uuid'=>'11112233445566778899aabbccddeeff'])['http'] === 400, 'uuid injection');
requestCheck(request($db, $sessionUser, 'POST', ['kind'=>'admin', 'token'=>'fixture-session-csrf'])['http'] === 400, 'unsupported kind');
requestCheck(request($db, new User(2), 'POST', $form)['http'] === 503, 'unverified binding');
requestCheck(request($db, new User(3), 'POST', $form)['http'] === 503, 'database inactive even if session data is stale');
requestCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_claims')->fetchColumn() === 0, 'denied requests must not create claims');
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='diamonds-v0'");
$unknown = request($db, $sessionUser, 'POST', $form);
requestCheck($unknown === ['http'=>503, 'body'=>['status'=>'unavailable']], 'journal error hides details and makes no success claim');
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='coins-v1'");
$first = request($db, $sessionUser, 'POST', $form);
requestCheck($first['http'] === 202 && $first['body']['status'] === 'reserved' && $first['body']['amount_minor'] === 1000000, 'reservation is not a delivery');
requestCheck((int)$db->query('SELECT site_user_id FROM nl2_chrdk_sr_claims')->fetchColumn() === 1, 'owner came from current session');
$again = request($db, $sessionUser, 'POST', $form);
requestCheck($again['http'] === 200 && $again['body']['status'] === 'already_claimed', 'idempotent retry');
$daily = request($db, $sessionUser, 'POST', ['kind'=>'daily', 'token'=>'fixture-session-csrf']);
requestCheck($daily['http'] === 202 && $daily['body']['amount_minor'] === 100000, 'daily uses same session');
session_write_close();
requestCheck(request($db, $sessionUser, 'POST', $form)['http'] === 401, 'no active PHP session');
requestCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_claims')->fetchColumn() === 2, 'only accepted obligations exist');
echo "Site reward request: Nameless token, session fixture, spoofing, active account and reserved-only status OK\n";
