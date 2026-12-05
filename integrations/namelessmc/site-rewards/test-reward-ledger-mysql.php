<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
require_once __DIR__ . '/RewardLedger.php';
function ledgerCheck(bool $condition, string $message): void { if (!$condition) throw new RuntimeException($message); }
function denied(callable $call): void {
    try { $call(); } catch (RuntimeException $e) { return; }
    throw new RuntimeException('Expected request to be denied');
}
$db = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
$db->exec('CREATE TEMPORARY TABLE nl2_users (id INT UNSIGNED PRIMARY KEY, active BOOLEAN NOT NULL) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_integrations (id INT PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_users_integrations (id INT PRIMARY KEY AUTO_INCREMENT, user_id INT UNSIGNED, integration_id INT, identifier VARCHAR(64), verified BOOLEAN) ENGINE=InnoDB');
foreach (explode(';', file_get_contents(__DIR__ . '/reward-ledger-schema.sql')) as $sql) {
    if (trim($sql) !== '') $db->exec(str_replace('CREATE TABLE', 'CREATE TEMPORARY TABLE', $sql));
}
$db->exec("INSERT INTO nl2_users VALUES (1,1),(2,1),(3,1),(4,1),(5,1),(6,0)");
$db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1)");
$db->exec("INSERT INTO nl2_users_integrations (user_id,integration_id,identifier,verified) VALUES (1,1,'00112233445566778899aabbccddeeff',1),(2,1,'11112233445566778899aabbccddeeff',1),(3,1,'22222233445566778899aabbccddeeff',1),(4,1,'33332233445566778899aabbccddeeff',0)");
function setDbTime(PDO $db, int $time): void { $db->exec('SET timestamp = ' . $time); }
function reserved(PDO $db, int $user, string $kind): array {
    $result = ChrdkSiteRewardLedger::reserve($db, $user, $kind);
    ledgerCheck($result['status'] === 'reserved', 'reservation expected');
    return $result;
}
$t = 1700000000; setDbTime($db, $t);
// Currency/schema metadata is checked before an account or claim is created.
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='diamonds-v0' WHERE id=1");
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 1, 'registration'));
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='coins-v1', schema_version=1 WHERE id=1");
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 1, 'registration'));
$db->exec('DELETE FROM nl2_chrdk_sr_metadata');
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 1, 'registration'));
ledgerCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_accounts')->fetchColumn() === 0, 'invalid metadata must not create accounts');
ledgerCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_claims')->fetchColumn() === 0, 'invalid metadata must not create claims');
$db->exec("INSERT INTO nl2_chrdk_sr_metadata VALUES (1,3,'coins-v1')");
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 4, 'daily'));
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 5, 'daily'));
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 6, 'daily'));
$first = reserved($db, 1, 'registration');
ledgerCheck($first['amount'] === 10000 && $first['amount_minor'] === 1000000 && $first['currency_epoch'] === 'coins-v1'
    && $first['artifact'] === null && $first['day'] === 0, 'registration reward');
$row = $db->query("SELECT currency_epoch, amount_minor FROM nl2_chrdk_sr_claims WHERE claim_kind='registration'")->fetch(PDO::FETCH_ASSOC);
ledgerCheck($row['currency_epoch'] === 'coins-v1' && (int)$row['amount_minor'] === 1000000, 'persisted registration currency and hundredths');
ledgerCheck(ChrdkSiteRewardLedger::reserve($db, 1, 'registration')['status'] === 'already_claimed', 'duplicate registration');
$day1 = reserved($db, 1, 'daily');
ledgerCheck($day1['amount'] === 1000 && $day1['amount_minor'] === 100000 && $day1['currency_epoch'] === 'coins-v1'
    && $day1['day'] === 1 && $day1['artifact'] === 'dyhanie-gor', 'first daily');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_delivery WHERE state='PENDING'")->fetchColumn() === 3, 'registration coin and daily coin/artifact reserved separately');
ledgerCheck(ChrdkSiteRewardLedger::reserve($db, 1, 'daily')['status'] === 'cooldown', 'same-time double click');
setDbTime($db, $t + 86399);
ledgerCheck(ChrdkSiteRewardLedger::reserve($db, 1, 'daily')['wait_seconds'] === 1, 'cooldown boundary');
setDbTime($db, $t + 86400);
ledgerCheck(reserved($db, 1, 'daily')['day'] === 2, '24h day two');
setDbTime($db, $t + 86400 + 172801);
$reset = reserved($db, 1, 'daily');
ledgerCheck($reset['day'] === 1 && $reset['artifact'] === null, 'missed streak must not farm day-one artifact');
// Complete one 30-day cycle for a second account, exactly 24 hours between claims.
$total = 0; $ids = [];
for ($i = 0; $i < 30; $i++) {
    setDbTime($db, $t + $i * 86400);
    $claim = reserved($db, 2, 'daily');
    ledgerCheck($claim['day'] === $i + 1, 'cycle day');
    $total += $claim['amount']; $ids[] = $claim['claim_id'];
}
ledgerCheck($total === 300000 && count(array_unique($ids)) === 30, 'cycle total and unique claims');
ledgerCheck((int)$db->query("SELECT SUM(amount_minor) FROM nl2_chrdk_sr_claims WHERE site_user_id=2 AND claim_kind='daily'")->fetchColumn() === 30000000, 'cycle total in hundredths of coins');
ledgerCheck((int)$db->query("SELECT amount_minor FROM nl2_chrdk_sr_claims WHERE site_user_id=2 AND claim_kind='daily' AND day_no=30")->fetchColumn() === 10000000, 'day 30 in hundredths of coins');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE currency_epoch <> 'coins-v1'")->fetchColumn() === 0, 'every obligation has coin epoch');
setDbTime($db, $t + 30 * 86400);
$cycle2 = reserved($db, 2, 'daily');
ledgerCheck($cycle2['day'] === 1 && $cycle2['artifact'] === 'dyhanie-gor', 'new cycle artifact');
ledgerCheck((int)$db->query('SELECT cycle_no FROM nl2_chrdk_sr_accounts WHERE site_user_id=2')->fetchColumn() === 2, 'cycle counter');
// A verified relink to a different UUID cannot acquire a new reward history.
$db->exec("UPDATE nl2_users_integrations SET identifier='99992233445566778899aabbccddeeff' WHERE user_id=1");
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 1, 'registration'));
$db->exec("UPDATE nl2_users_integrations SET identifier='00112233445566778899aabbccddeeff' WHERE user_id=3");
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 3, 'registration'));
// A failed claim insert rolls back account creation and does not grant an entitlement.
$db->exec("UPDATE nl2_users_integrations SET identifier='22222233445566778899aabbccddeeff' WHERE user_id=3");
$db->exec('ALTER TABLE nl2_chrdk_sr_claims ADD CONSTRAINT test_amount CHECK (site_user_id <> 3 OR amount_minor < 1000000)');
try { ChrdkSiteRewardLedger::reserve($db, 3, 'registration'); throw new RuntimeException('expected SQL failure'); }
catch (PDOException $e) {}
ledgerCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_accounts WHERE site_user_id=3')->fetchColumn() === 0, 'failed reserve must roll back account');
$db->exec('ALTER TABLE nl2_chrdk_sr_claims DROP CHECK test_amount');
ledgerCheck(reserved($db, 3, 'registration')['amount'] === 10000, 'retry after rollback');
// Reject the second (artifact) insert after the coin task has been inserted.
$db->exec("UPDATE nl2_chrdk_sr_delivery SET state='REVIEW' WHERE component='artifact'");
$db->exec("ALTER TABLE nl2_chrdk_sr_delivery ADD CONSTRAINT test_no_pending_artifact CHECK (component <> 'artifact' OR state <> 'PENDING')");
$tasksBefore=(int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_delivery')->fetchColumn();
try { ChrdkSiteRewardLedger::reserve($db, 3, 'daily'); throw new RuntimeException('expected artifact task failure'); }
catch (PDOException $e) {}
ledgerCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_delivery')->fetchColumn() === $tasksBefore, 'coin task rolled back with artifact failure');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE site_user_id=3 AND claim_kind='daily'")->fetchColumn() === 0, 'claim rolled back with artifact failure');
ledgerCheck((int)$db->query('SELECT last_day FROM nl2_chrdk_sr_accounts WHERE site_user_id=3')->fetchColumn() === 0, 'artifact failure did not advance day');
$db->exec('ALTER TABLE nl2_chrdk_sr_delivery DROP CHECK test_no_pending_artifact');
// A missing amount column must roll back the whole reservation, not just its insert.
$db->exec('ALTER TABLE nl2_chrdk_sr_claims RENAME COLUMN amount_minor TO test_old_amount');
try { ChrdkSiteRewardLedger::reserve($db, 3, 'daily'); throw new RuntimeException('expected missing-column SQL failure'); }
catch (PDOException $e) {}
ledgerCheck((int)$db->query('SELECT last_day FROM nl2_chrdk_sr_accounts WHERE site_user_id=3')->fetchColumn() === 0, 'missing column did not advance day');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE site_user_id=3 AND claim_kind='daily'")->fetchColumn() === 0, 'missing column did not reserve');
$db->exec('ALTER TABLE nl2_chrdk_sr_claims RENAME COLUMN test_old_amount TO amount_minor');
$db->exec('DROP TEMPORARY TABLE nl2_chrdk_sr_delivery');
try { ChrdkSiteRewardLedger::reserve($db, 3, 'daily'); throw new RuntimeException('expected missing delivery table'); }
catch (PDOException $e) {}
ledgerCheck((int)$db->query('SELECT last_day FROM nl2_chrdk_sr_accounts WHERE site_user_id=3')->fetchColumn() === 0, 'failed task insertion did not advance day');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE site_user_id=3 AND claim_kind='daily'")->fetchColumn() === 0, 'failed task insertion rolled back claim');
ledgerCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_milestones WHERE game_uuid=UNHEX('22222233445566778899aabbccddeeff')")->fetchColumn() === 0, 'failed task insertion did not reserve artifact');
$db->exec('DROP TEMPORARY TABLE nl2_chrdk_sr_metadata');
denied(fn() => ChrdkSiteRewardLedger::reserve($db, 1, 'registration'));
$db->exec('SET timestamp = 0');
echo "Site reward ledger: currency epoch, exact coin minor amounts, binding, concurrency prerequisites and rollback OK\n";
