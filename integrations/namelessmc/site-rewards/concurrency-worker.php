<?php
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
if ($argc !== 3 || !preg_match('/\Asite_reward_ci_[0-9a-f]{16}\z/D', $argv[1]) || !in_array($argv[2], ['registration','daily'], true)) throw new InvalidArgumentException('Invalid fixture');
require_once __DIR__ . '/RewardLedger.php';
$db = new PDO('mysql:host=127.0.0.1;dbname=' . $argv[1] . ';charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
echo json_encode(ChrdkSiteRewardLedger::reserve($db, 1, $argv[2]), JSON_THROW_ON_ERROR), "\n";
