<?php
declare(strict_types=1);
require_once __DIR__ . '/RewardPolicy.php';

function check(bool $condition, string $message): void { if (!$condition) throw new RuntimeException($message); }
function invalid(callable $call): void {
    try { $call(); } catch (InvalidArgumentException $e) { return; }
    throw new RuntimeException('Invalid input was accepted');
}

$all = [];
for ($day = 1; $day <= 30; $day++) $all[] = ChrdkSiteRewardPolicy::amount($day);
check(array_sum($all) === 300000, '30 daily rewards must total 300000');
check($all[0] === 1000 && $all[29] === 100000, 'first and final rewards');
check(ChrdkSiteRewardPolicy::REGISTRATION === 10000, 'separate one-time reward');
for ($i = 1; $i < count($all); $i++) check($all[$i] > $all[$i-1], 'rewards must increase every day');
invalid(fn() => ChrdkSiteRewardPolicy::amount(0));
invalid(fn() => ChrdkSiteRewardPolicy::amount(31));
$milestones = [1=>'dyhanie-gor', 5=>'nochnoj-svetlyak', 7=>'ruka-rudokopa', 14=>'kamen-stojkosti', 30=>'oskolok-vechnosti'];
$registry = file_get_contents(__DIR__ . '/../../../artifacts/src/main/java/ru/cherdakmd/chrdkartifacts/ArtifactRegistry.java');
check(is_string($registry), 'artifact registry unavailable');
for ($day = 1; $day <= 30; $day++) {
    $id = ChrdkSiteRewardPolicy::artifactForDay($day);
    check($id === ($milestones[$day] ?? null), 'artifact milestone schedule');
    if ($id !== null) check(str_contains($registry, 'register("' . $id . '", GOOD,'), 'artifact missing or not good');
}
invalid(fn() => ChrdkSiteRewardPolicy::artifactForDay(0));
invalid(fn() => ChrdkSiteRewardPolicy::artifactForDay(31));

$first = ChrdkSiteRewardPolicy::evaluate(null, 0, 1000000);
check($first === ['available'=>true, 'day'=>1, 'amount'=>1000, 'wait_seconds'=>0, 'reset'=>false], 'first day');
$last = 1000000;
$before = ChrdkSiteRewardPolicy::evaluate($last, 1, $last + 86399);
check(!$before['available'] && $before['wait_seconds'] === 1 && $before['day'] === 2, 'before 24 hours');
$exact = ChrdkSiteRewardPolicy::evaluate($last, 1, $last + 86400);
check($exact['available'] && $exact['day'] === 2 && $exact['amount'] === 1100, 'exact 24 hours');
$boundary = ChrdkSiteRewardPolicy::evaluate($last, 18, $last + 172800);
check($boundary['available'] && $boundary['day'] === 19 && !$boundary['reset'], 'exact 48 hours');
$missed = ChrdkSiteRewardPolicy::evaluate($last, 18, $last + 172801);
check($missed['available'] && $missed['day'] === 1 && $missed['reset'], 'after 48 hours');
$completed = ChrdkSiteRewardPolicy::evaluate($last, 30, $last + 86400);
check($completed['available'] && $completed['day'] === 1 && !$completed['reset'], 'cycle restart');

// Simulate two complete exact-24h cycles; registration remains a separate constant.
$lastTime = null; $lastDay = 0; $now = 1000000; $total = 0;
for ($index = 0; $index < 60; $index++) {
    $state = ChrdkSiteRewardPolicy::evaluate($lastTime, $lastDay, $now);
    check($state['available'] && $state['day'] === ($index % 30) + 1, 'two-cycle progression');
    $total += $state['amount']; $lastDay = $state['day']; $lastTime = $now; $now += 86400;
}
check($total === 600000, 'two complete daily cycles');
invalid(fn() => ChrdkSiteRewardPolicy::evaluate(null, 1, 100));
invalid(fn() => ChrdkSiteRewardPolicy::evaluate(101, 1, 100));
invalid(fn() => ChrdkSiteRewardPolicy::evaluate(0, 0, 100));
invalid(fn() => ChrdkSiteRewardPolicy::evaluate(0, 31, 100));
invalid(fn() => ChrdkSiteRewardPolicy::evaluate(null, 0, -1));
echo "Site reward policy: 30 increasing rewards, sum, cooldown, boundary and fail-closed inputs OK\n";
