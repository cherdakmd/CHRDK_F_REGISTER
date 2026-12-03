<?php
declare(strict_types=1);
class Cache {
    private string $name = ''; public array $data = [];
    public function setCache(string $name): self { $this->name = $name; return $this; }
    public function retrieve(string $key) { return $this->data[$this->name][$key] ?? null; }
    public function store(string $key, $value): self { $this->data[$this->name][$key] = $value; return $this; }
}
require_once __DIR__ . '/../modules/ChrdkReleases/ForumNewsRunner.php';
function checkRunner(bool $ok, string $msg): void { if (!$ok) throw new RuntimeException($msg); }
$file = sys_get_temp_dir() . '/chrdk-news-runner-' . bin2hex(random_bytes(8));
$c = new Cache(); $config = ['enabled'=>true, 'forum_id'=>1, 'user_id'=>7, 'username'=>'dedworkshop']; $calls = 0; $writes = 0;
$getConfig = function () use (&$config) { return $config; };
$fetch = function () use (&$calls) { $calls++; return '[]'; };
$publish = function ($settings, $start, $json) use (&$writes) { $writes++; checkRunner($start === 1000 && $json === '[]', 'scan time or data wrong'); return []; };
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, $publish, 1000) === 'ready', 'first scan');
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, $publish, 1001) === 'waiting' && $calls === 1 && $writes === 1, 'throttle');
$lock = fopen($file, 'c'); flock($lock, LOCK_EX);
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, $publish, 2000) === 'busy', 'concurrent runner');
flock($lock, LOCK_UN); fclose($lock);
$config['enabled'] = false;
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, $publish, 2000) === 'disabled', 'disabled');
$config['enabled'] = true;
$failed = fn() => throw new RuntimeException('network');
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $failed, $publish, 2000) === 'error', 'network failure');
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, $publish, 2001) === 'waiting' && $writes === 1, 'failure retry');
checkRunner(ChrdkForumNewsRunner::tick($file, $c, $getConfig, $fetch, fn() => [], 2120) === 'ready', 'recovery');
unlink($file);
echo "Forum news runner throttle, disable, lock and retry passed\n";
