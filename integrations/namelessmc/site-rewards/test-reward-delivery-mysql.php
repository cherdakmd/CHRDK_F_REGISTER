<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
require_once __DIR__ . '/RewardDeliveryQueue.php';
require_once __DIR__ . '/RewardCoinReconciliation.php';
// Fixture-only normalization, not a production snapshot loader or consistency lock.
function fixtureSnapshots(PDO $db): array {
    $claims=$db->query('SELECT LOWER(HEX(claim_id)) claim_id, LOWER(HEX(game_uuid)) game_uuid, currency_epoch, amount_minor, artifact_id FROM nl2_chrdk_sr_claims')->fetchAll(PDO::FETCH_ASSOC);
    foreach ($claims as &$claim) $claim['amount_minor']=(int)$claim['amount_minor'];
    unset($claim);
    $tasks=$db->query('SELECT LOWER(HEX(claim_id)) claim_id, component, state FROM nl2_chrdk_sr_delivery')->fetchAll(PDO::FETCH_ASSOC);
    return [$claims,$tasks];
}
function deliveryCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
function deliveryDenied(callable $action): void {
    try { $action(); } catch (RuntimeException | InvalidArgumentException $expected) { return; }
    throw new RuntimeException('Expected delivery refusal');
}
$db = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
$db->exec('CREATE TEMPORARY TABLE nl2_users (id INT UNSIGNED PRIMARY KEY, active BOOLEAN NOT NULL) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_integrations (id INT PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN) ENGINE=InnoDB');
$db->exec('CREATE TEMPORARY TABLE nl2_users_integrations (id INT PRIMARY KEY AUTO_INCREMENT, user_id INT UNSIGNED, integration_id INT, identifier VARCHAR(64), verified BOOLEAN) ENGINE=InnoDB');
foreach (explode(';', file_get_contents(__DIR__ . '/reward-ledger-schema.sql')) as $sql) {
    if (trim($sql) !== '') $db->exec(str_replace('CREATE TABLE', 'CREATE TEMPORARY TABLE', $sql));
}
$db->exec('INSERT INTO nl2_users VALUES (1,1)');
$db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1)");
$db->exec("INSERT INTO nl2_users_integrations (user_id,integration_id,identifier,verified) VALUES (1,1,'00112233445566778899aabbccddeeff',1)");
$registration=ChrdkSiteRewardLedger::reserve($db,1,'registration');
$daily=ChrdkSiteRewardLedger::reserve($db,1,'daily');
$reg=$registration['claim_id']; $day=$daily['claim_id'];
[$claims,$tasks]=fixtureSnapshots($db);
deliveryCheck(ChrdkSiteRewardCoinReconciliation::inspect($claims,$tasks,[]) === 'clean', 'fixture snapshots agree before execution');
function state(PDO $db, string $id, string $kind): ?string {
    $q=$db->prepare('SELECT state FROM nl2_chrdk_sr_delivery WHERE claim_id=UNHEX(?) AND component=?');
    $q->execute([$id,$kind]); $v=$q->fetchColumn(); return $v === false ? null : $v;
}
deliveryCheck(state($db,$reg,'coin') === 'PENDING' && state($db,$reg,'artifact') === null, 'registration has only coin task');
deliveryCheck(state($db,$day,'coin') === 'PENDING' && state($db,$day,'artifact') === 'PENDING', 'daily has independent tasks');
deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,'G'.substr($reg,1),'coin'));
deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'command'));
$db->beginTransaction(); deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin')); $db->rollBack();
deliveryCheck(ChrdkSiteRewardDeliveryQueue::begin($db,str_repeat('0',32),'coin') === null, 'unknown task not created');
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='diamonds-v0'");
deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin'));
$db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='coins-v1'");
$q=$db->prepare("UPDATE nl2_chrdk_sr_claims SET currency_epoch='other' WHERE claim_id=UNHEX(?)"); $q->execute([$reg]);
deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin'));
deliveryCheck(state($db,$reg,'coin') === 'PENDING', 'bad frozen epoch did not start');
$q=$db->prepare("UPDATE nl2_chrdk_sr_claims SET currency_epoch='coins-v1' WHERE claim_id=UNHEX(?)"); $q->execute([$reg]);
$q=$db->prepare('UPDATE nl2_chrdk_sr_claims SET amount_minor=100000000001 WHERE claim_id=UNHEX(?)'); $q->execute([$reg]);
deliveryDenied(fn()=>ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin'));
$q=$db->prepare('UPDATE nl2_chrdk_sr_claims SET amount_minor=1000000 WHERE claim_id=UNHEX(?)'); $q->execute([$reg]);
$task=ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin');
deliveryCheck($task !== null && $task['claim_id']===$reg && $task['game_uuid']==='00112233445566778899aabbccddeeff'
    && $task['currency_epoch']==='coins-v1' && $task['amount_minor']===1000000 && $task['artifact_id']===null, 'frozen coin task');
deliveryCheck(state($db,$reg,'coin') === 'EXECUTING' && ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin') === null, 'no second attempt after lost response');
[$claims,$tasks]=fixtureSnapshots($db);
$key=substr($reg,0,8).'-'.substr($reg,8,4).'-'.substr($reg,12,4).'-'.substr($reg,16,4).'-'.substr($reg,20);
$receipt=['game_uuid'=>'00112233445566778899aabbccddeeff','key'=>$key,'amount_minor'=>1000000];
deliveryCheck(ChrdkSiteRewardCoinReconciliation::inspect($claims,$tasks,[$receipt]) === 'review', 'matching fake receipt does not confirm delivery');
$receipt['amount_minor']++;
deliveryCheck(ChrdkSiteRewardCoinReconciliation::inspect($claims,$tasks,[$receipt]) === 'conflict', 'wrong fake receipt conflicts');
deliveryCheck(ChrdkSiteRewardDeliveryQueue::quarantine($db,$reg,'coin'), 'uncertain attempt quarantined');
deliveryCheck(!ChrdkSiteRewardDeliveryQueue::quarantine($db,$reg,'coin') && ChrdkSiteRewardDeliveryQueue::begin($db,$reg,'coin') === null, 'review not auto-retried');
$artifact=ChrdkSiteRewardDeliveryQueue::begin($db,$day,'artifact');
deliveryCheck($artifact !== null && $artifact['artifact_id']==='dyhanie-gor' && state($db,$day,'coin') === 'PENDING', 'artifact does not complete or consume coin task');
deliveryCheck(ChrdkSiteRewardDeliveryQueue::quarantine($db,$day,'artifact'), 'item unknown outcome needs review');
echo "Site rewards delivery queue: atomic tasks, frozen amounts, currency gate and uncertain attempt quarantine OK\n";
