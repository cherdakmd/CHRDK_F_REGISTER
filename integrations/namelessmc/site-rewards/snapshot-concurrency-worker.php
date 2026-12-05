<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
if ($argc !== 2 || !preg_match('/\Asite_reward_ci_[0-9a-f]{16}\z/D', $argv[1])) throw new InvalidArgumentException('Invalid fixture');
$db=new PDO('mysql:host=127.0.0.1;dbname='.$argv[1].';charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]);
$claim=$db->prepare("INSERT INTO nl2_chrdk_sr_claims (claim_id,site_user_id,game_uuid,claim_kind,cycle_no,day_no,currency_epoch,amount_minor,artifact_id,claimed_at) VALUES (?,1,UNHEX('00112233445566778899aabbccddeeff'),'daily',1,1,'coins-v1',100000,'dyhanie-gor',1)");
$task=$db->prepare("INSERT INTO nl2_chrdk_sr_delivery (claim_id,component,state) VALUES (?,?,'PENDING')");
echo "ready\n"; flush();
if (trim((string)fgets(STDIN)) !== 'go') throw new RuntimeException('Missing start signal');
for ($i=0; $i<40; $i++) {
    $id=random_bytes(16);
    $db->beginTransaction();
    $claim->execute([$id]); $task->execute([$id,'coin']); $task->execute([$id,'artifact']);
    usleep(4000); // A partial transaction must never be exposed in the snapshot.
    $db->commit(); usleep(4000);
}
echo "done\n";
