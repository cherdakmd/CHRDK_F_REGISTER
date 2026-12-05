<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
require_once __DIR__ . '/RewardJournalSnapshot.php';
require_once __DIR__ . '/RewardCoinReconciliation.php';
function snapshotCheck(bool $ok, string $message): void { if (!$ok) throw new RuntimeException($message); }
function snapshotDenied(callable $fn): void {
    try { $fn(); } catch (RuntimeException | InvalidArgumentException $expected) { return; }
    throw new RuntimeException('Expected snapshot refusal');
}
$name='site_reward_ci_'.bin2hex(random_bytes(8));
$root=new PDO('mysql:host=127.0.0.1;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]);
$root->exec('CREATE DATABASE `'.$name.'`');
try {
    $db=new PDO('mysql:host=127.0.0.1;dbname='.$name.';charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]);
    foreach (explode(';', file_get_contents(__DIR__.'/reward-ledger-schema.sql')) as $sql) if (trim($sql)!=='') $db->exec($sql);
    $empty=ChrdkSiteRewardJournalSnapshot::read($db,100);
    snapshotCheck($empty===['claims'=>[],'tasks'=>[]], 'fresh journal');
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,0));
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,10001));
    $db->beginTransaction(); snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100));
    snapshotCheck($db->inTransaction(), 'caller transaction not disturbed'); $db->rollBack();
    $db->exec('SET autocommit=0'); snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100)); $db->exec('SET autocommit=1');
    $db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='diamonds-v0'");
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100));
    snapshotCheck(!$db->inTransaction(), 'metadata failure rolled back');
    $db->exec("UPDATE nl2_chrdk_sr_metadata SET currency_epoch='coins-v1',schema_version=2");
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100));
    $db->exec('UPDATE nl2_chrdk_sr_metadata SET schema_version=3');

    $pipes=[]; $proc=proc_open([PHP_BINARY,__DIR__.'/snapshot-concurrency-worker.php',$name], [0=>['pipe','r'],1=>['pipe','w'],2=>['pipe','w']], $pipes);
    if (!is_resource($proc)) throw new RuntimeException('Cannot start writer');
    try {
        snapshotCheck(trim((string)fgets($pipes[1]))==='ready', 'writer ready');
        fwrite($pipes[0],"go\n"); fclose($pipes[0]);
        // Each snapshot must include complete atomic claim/task commits despite the writer.
        for ($i=0; $i<150; $i++) {
            $snapshot=ChrdkSiteRewardJournalSnapshot::read($db,100);
            snapshotCheck(ChrdkSiteRewardCoinReconciliation::inspect($snapshot['claims'],$snapshot['tasks'],[])==='clean','concurrent snapshot missed a claim or task');
            usleep(3000);
        }
        $out=stream_get_contents($pipes[1]); $err=stream_get_contents($pipes[2]);
        fclose($pipes[1]); fclose($pipes[2]); $code=proc_close($proc); $proc=null;
        snapshotCheck($code===0 && trim($out)==='done', 'writer failed: '.$err);
    } finally {
        if (is_resource($proc)) {
            foreach ($pipes as $pipe) if (is_resource($pipe)) fclose($pipe);
            proc_terminate($proc); proc_close($proc);
        }
    }
    $snapshot=ChrdkSiteRewardJournalSnapshot::read($db,100);
    snapshotCheck(count($snapshot['claims'])===40 && count($snapshot['tasks'])===80,'all complete rows captured');
    snapshotCheck(is_int($snapshot['claims'][0]['amount_minor']) && $snapshot['claims'][0]['amount_minor']===100000,'exact normalized integer');
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,39));
    snapshotCheck(!$db->inTransaction(),'limit failure rolled back');
    $db->exec('UPDATE nl2_chrdk_sr_claims SET amount_minor=100000000001 LIMIT 1');
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100));
    snapshotCheck(!$db->inTransaction(),'number failure rolled back');
    $db->exec('UPDATE nl2_chrdk_sr_claims SET amount_minor=100000');
    $db->exec('ALTER TABLE nl2_chrdk_sr_delivery ENGINE=MyISAM');
    snapshotDenied(fn()=>ChrdkSiteRewardJournalSnapshot::read($db,100));
    echo "Site rewards snapshot: bounded read-only MySQL view, invalid inputs and concurrent atomic writes OK\n";
} finally {
    if (isset($db) && $db->inTransaction()) $db->rollBack();
    $root->exec('DROP DATABASE `'.$name.'`');
}
