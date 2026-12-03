<?php
declare(strict_types=1);
require_once __DIR__ . '/../modules/ChrdkReleases/ForumNewsPublisher.php';
function assertForum(bool $ok, string $msg): void { if (!$ok) throw new RuntimeException($msg); }
function sampleRelease(int $id, string $tag, bool $rc = false): array {
    return ['id' => $id, 'tag_name' => $tag, 'name' => '<script>test</script>', 'draft' => false, 'prerelease' => $rc, 'published_at' => '2026-06-15T10:20:30Z'];
}
$rows = [sampleRelease(1, 'stable'), sampleRelease(2, 'v1-rc.3', true), sampleRelease(3, 'preview', true)];
$r = ChrdkForumNewsPublisher::parse(json_encode($rows));
assertForum(count($r) === 2 && $r[1]['id'] === 2 && $r[1]['prerelease'] === true, 'stable + RC filter');
assertForum(ChrdkForumNewsPublisher::parse('[]') === [], 'empty list');
foreach (['{}', '[{}]', json_encode([$rows[0], $rows[0]]), json_encode([array_merge($rows[0], ['published_at'=>'2026-02-30T00:00:00Z'])])] as $bad) {
    try { ChrdkForumNewsPublisher::parse($bad); throw new RuntimeException('invalid response accepted'); } catch (UnexpectedValueException $e) {}
}
echo "Forum news parser checks passed\n";
