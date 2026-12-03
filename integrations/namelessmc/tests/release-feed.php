<?php
declare(strict_types=1);
require_once __DIR__ . '/../modules/ChrdkReleases/ReleaseFeed.php';
final class Cache {
    public array $entries = [];
    private string $name = '';
    public function setCache(string $name): self { $this->name = $name; return $this; }
    public function retrieve(string $key) { return $this->entries[$this->name][$key] ?? null; }
    public function store(string $key, $value): self { $this->entries[$this->name][$key] = $value; return $this; }
}
class TemplateEngine {}
abstract class WidgetBase {
    protected string $_module, $_name, $_description, $_content;
    protected ?TemplateEngine $_engine = null;
    public function display(): string { return $this->_content; }
    abstract public function initialise(): void;
}
require_once __DIR__ . '/../modules/ChrdkReleases/ReleaseWidget.php';
function check(bool $value, string $message): void { if (!$value) throw new RuntimeException($message); }
function release(string $tag, string $name, bool $pre = false, bool $draft = false): array {
    return ['tag_name' => $tag, 'name' => $name, 'draft' => $draft, 'prerelease' => $pre, 'published_at' => '2026-06-15T10:20:30Z'];
}
$data = [release('stable', '<script>alert(1)</script>'), release('rc-1', 'RC 1', true),
    release('site-design-preview-3', 'Technical preview', true),
    release('site-cert-console-0.1', 'Certificate tool', true),
    release('hidden', 'draft', false, true), release('../bad', 'bad')];
$json = json_encode($data, JSON_THROW_ON_ERROR);
$parsed = ChrdkReleaseFeed::parse($json);
check(count($parsed) === 2, 'draft and invalid tag must be rejected');
check($parsed[1]['prerelease'] && $parsed[1]['url'] === 'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/rc-1', 'RC and fixed URL');
$rcCases = [release('gameplay-2.0.26-rc.64', 'RC', true), release('v2.0.20-RC1', 'RC', true),
    release('v1-source-1', 'Not RC', true), release('v1-rcandidate', 'Not RC', true), release('v1-beta', 'Beta', true)];
check(count(ChrdkReleaseFeed::parse(json_encode($rcCases))) === 2, 'only RC-tagged prereleases');
$html = ChrdkReleaseWidget::render(['releases' => $parsed, 'status' => 'ready']);
check(str_contains($html, '&lt;script&gt;') && !str_contains($html, '<script>'), 'HTML escaped');
check(str_contains($html, 'Предварительная версия') && str_contains($html, 'не означает'), 'RC and installed-version notices');
check(str_contains(ChrdkReleaseWidget::render(['releases' => $parsed, 'status' => 'stale']), 'устареть'), 'stale notice');
try { ChrdkReleaseFeed::parse('{"message":"rate limit"}'); throw new RuntimeException('invalid object accepted'); } catch (UnexpectedValueException $e) {}
$cache = new Cache();
// The old cache contains unfiltered previews; the new version must not reuse it.
$cache->setCache('chrdk_github_releases')->store('snapshot', [
    'releases' => [['title' => 'old preview']], 'status' => 'ready', 'next' => 9999,
]);
$lock = sys_get_temp_dir() . '/chrdk-feed-test-' . getmypid() . '.lock';
$calls = 0;
$fetch = function () use (&$calls, $json): string { $calls++; return $json; };
$a = ChrdkReleaseFeed::load($cache, $lock, $fetch, 1000);
$b = ChrdkReleaseFeed::load($cache, $lock, $fetch, 1001);
check($a['status'] === 'ready' && $b === $a && $calls === 1, 'successful refresh and caching');
$failed = fn() => throw new RuntimeException('unavailable');
$c = ChrdkReleaseFeed::load($cache, $lock, $failed, 1601);
check($c['status'] === 'stale' && count($c['releases']) === 2, 'last known good on failure');
$d = ChrdkReleaseFeed::load($cache, $lock, $fetch, 1602);
check($d['status'] === 'stale' && $calls === 1, 'failure retry is throttled');
$e = ChrdkReleaseFeed::load($cache, $lock, $fetch, 1722);
check($e['status'] === 'ready' && $calls === 2, 'recovery');
$failedCache = new Cache();
$f = ChrdkReleaseFeed::load($failedCache, $lock, $failed, 1000);
check($f === ['releases' => [], 'status' => 'unavailable'], 'initial failure');
$locked = fopen($lock, 'c');
check(flock($locked, LOCK_EX | LOCK_NB), 'acquire test lock');
$blocked = ChrdkReleaseFeed::load($cache, $lock, $fetch, 2500);
check($blocked['status'] === 'stale' && count($blocked['releases']) === 2 && $calls === 2, 'busy lock preserves snapshot without fetching');
$blockedEmpty = ChrdkReleaseFeed::load($failedCache, $lock, $fetch, 2500);
check($blockedEmpty['status'] === 'unavailable' && $blockedEmpty['releases'] === [], 'busy lock after failed first fetch is unavailable');
flock($locked, LOCK_UN); fclose($locked);
check(ChrdkReleaseFeed::parse('[]') === [], 'empty release list');
check(count(ChrdkReleaseFeed::parse(json_encode(array_fill(0, 10, release('v1', 'a'))))) === 5, 'output bound');
@unlink($lock);
echo "release feed tests passed\n";
if (isset($argv[1])) {
    $live = ChrdkReleaseFeed::parse(file_get_contents($argv[1]));
    check(count($live) > 0, 'public GitHub response parsed empty');
    echo 'Parsed ' . count($live) . " public GitHub releases\n";
}
