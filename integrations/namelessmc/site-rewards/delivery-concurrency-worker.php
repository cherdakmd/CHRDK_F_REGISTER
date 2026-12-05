<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
if ($argc !== 3 || !preg_match('/\Asite_reward_ci_[0-9a-f]{16}\z/D', $argv[1]) || !preg_match('/\A[0-9a-f]{32}\z/D', $argv[2])) throw new InvalidArgumentException('Invalid fixture');
require_once __DIR__ . '/RewardDeliveryQueue.php';
$db = new PDO('mysql:host=127.0.0.1;dbname=' . $argv[1] . ';charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]);
$task = ChrdkSiteRewardDeliveryQueue::begin($db, $argv[2], 'coin');
echo $task === null ? "not_started\n" : "started\n";
