<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
function raceCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
$name = 'site_reward_ci_' . bin2hex(random_bytes(8));
$root = new PDO('mysql:host=127.0.0.1;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
$root->exec('CREATE DATABASE `' . $name . '`');
try {
    $db = new PDO('mysql:host=127.0.0.1;dbname=' . $name . ';charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
    $db->exec('CREATE TABLE nl2_users (id INT UNSIGNED PRIMARY KEY, active BOOLEAN NOT NULL) ENGINE=InnoDB');
    $db->exec('CREATE TABLE nl2_integrations (id INT PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN) ENGINE=InnoDB');
    $db->exec('CREATE TABLE nl2_users_integrations (id INT PRIMARY KEY AUTO_INCREMENT, user_id INT UNSIGNED, integration_id INT, identifier VARCHAR(64), verified BOOLEAN) ENGINE=InnoDB');
    foreach (explode(';', file_get_contents(__DIR__ . '/reward-ledger-schema.sql')) as $sql) if (trim($sql) !== '') $db->exec($sql);
    $db->exec('INSERT INTO nl2_users VALUES (1,1)');
    $db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1)");
    $db->exec("INSERT INTO nl2_users_integrations (user_id,integration_id,identifier,verified) VALUES (1,1,'00112233445566778899aabbccddeeff',1)");
    foreach (['registration'=>'already_claimed', 'daily'=>'cooldown'] as $kind => $otherStatus) {
        // Hold the account row while children start, then release them together.
        $db->beginTransaction();
        $db->query('SELECT id FROM nl2_users WHERE id = 1 FOR UPDATE')->fetchColumn();
        $workers = [];
        for ($i = 0; $i < 8; $i++) {
            $pipes = [];
            $proc = proc_open([PHP_BINARY, __DIR__ . '/concurrency-worker.php', $name, $kind], [0=>['pipe','r'], 1=>['pipe','w'], 2=>['pipe','w']], $pipes);
            if (!is_resource($proc)) throw new RuntimeException('Cannot start race worker');
            fclose($pipes[0]); $workers[] = [$proc, $pipes];
        }
        usleep(500000);
        $db->commit();
        $counts = ['reserved'=>0, $otherStatus=>0];
        foreach ($workers as [$proc, $pipes]) {
            $out = stream_get_contents($pipes[1]); $err = stream_get_contents($pipes[2]);
            fclose($pipes[1]); fclose($pipes[2]); $code = proc_close($proc);
            raceCheck($code === 0, 'worker failed: ' . $err);
            $result = json_decode($out, true, 8, JSON_THROW_ON_ERROR);
            raceCheck(isset($counts[$result['status']]), 'unexpected race status');
            $counts[$result['status']]++;
        }
        raceCheck($counts['reserved'] === 1 && $counts[$otherStatus] === 7, 'race accepted duplicate');
        $q = $db->prepare('SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE claim_kind = ?');
        $q->execute([$kind]); raceCheck((int)$q->fetchColumn() === 1, 'duplicate claim rows');
    }
    raceCheck((int)$db->query('SELECT COUNT(*) FROM nl2_chrdk_sr_milestones')->fetchColumn() === 1, 'duplicate milestone');
    raceCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_claims WHERE currency_epoch='coins-v1' AND ((claim_kind='registration' AND amount_minor=1000000) OR (claim_kind='daily' AND amount_minor=100000))")->fetchColumn() === 2, 'race currency and amounts');
    raceCheck((int)$db->query("SELECT COUNT(*) FROM nl2_chrdk_sr_delivery WHERE state='PENDING'")->fetchColumn() === 3, 'race reserved exactly three component tasks');
    $id = strtolower((string)$db->query("SELECT HEX(claim_id) FROM nl2_chrdk_sr_claims WHERE claim_kind='registration'")->fetchColumn());
    $db->beginTransaction();
    $q=$db->prepare("SELECT state FROM nl2_chrdk_sr_delivery WHERE claim_id=UNHEX(?) AND component='coin' FOR UPDATE"); $q->execute([$id]); $q->fetchColumn();
    $workers=[];
    for ($i=0; $i<8; $i++) {
        $pipes=[]; $proc=proc_open([PHP_BINARY, __DIR__ . '/delivery-concurrency-worker.php', $name, $id], [0=>['pipe','r'], 1=>['pipe','w'], 2=>['pipe','w']], $pipes);
        if (!is_resource($proc)) throw new RuntimeException('Cannot start delivery race worker');
        fclose($pipes[0]); $workers[]=[$proc,$pipes];
    }
    usleep(500000); $db->commit(); $started=0; $notStarted=0;
    foreach ($workers as [$proc,$pipes]) {
        $out=trim(stream_get_contents($pipes[1])); $err=stream_get_contents($pipes[2]);
        fclose($pipes[1]); fclose($pipes[2]); $code=proc_close($proc);
        raceCheck($code===0,'delivery worker failed: '.$err);
        if ($out==='started') $started++; elseif ($out==='not_started') $notStarted++; else throw new RuntimeException('Unexpected delivery worker result');
    }
    raceCheck($started===1 && $notStarted===7,'only one delivery attempt begins');
    $q=$db->prepare("SELECT state FROM nl2_chrdk_sr_delivery WHERE claim_id=UNHEX(?) AND component='coin'"); $q->execute([$id]);
    raceCheck($q->fetchColumn()==='EXECUTING','started intent persisted');
    echo "Site rewards: eight concurrent reservations and eight delivery starts each accept one\n";
} finally {
    if (isset($db) && $db->inTransaction()) $db->rollBack();
    $root->exec('DROP DATABASE `' . $name . '`');
}
