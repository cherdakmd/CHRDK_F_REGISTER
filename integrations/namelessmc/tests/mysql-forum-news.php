<?php
// Disposable CI database only. Never point this test at a live site.
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
require_once __DIR__ . '/../modules/ChrdkReleases/ForumNewsPublisher.php';
function checkNews(bool $ok, string $msg): void { if (!$ok) throw new RuntimeException($msg); }
function releaseNews(int $id, string $tag, int $timestamp, bool $rc = false): array {
    return ['id' => $id, 'tag_name' => $tag, 'name' => '<script>игровой релиз</script>', 'draft' => false, 'prerelease' => $rc, 'published_at' => gmdate('Y-m-d\TH:i:s\Z', $timestamp)];
}
function countNews(PDO $db, string $table): int { return (int) $db->query("SELECT COUNT(*) FROM $table")->fetchColumn(); }
$db = new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4', 'root', 'ci-only-password', [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
$db->exec("CREATE TABLE nl2_users (id INT PRIMARY KEY, username VARCHAR(20) NOT NULL) ENGINE=InnoDB");
$db->exec("CREATE TABLE nl2_forums (id INT PRIMARY KEY, forum_order INT NOT NULL DEFAULT 1, forum_title VARCHAR(150) NOT NULL DEFAULT 'Новости', forum_type VARCHAR(255) NOT NULL DEFAULT 'forum', redirect_forum BOOLEAN NOT NULL DEFAULT 0, last_post_date INT NULL, last_user_posted INT NULL, last_topic_posted INT NULL) ENGINE=InnoDB");
$db->exec("CREATE TABLE nl2_topics (id INT AUTO_INCREMENT PRIMARY KEY, forum_id INT NOT NULL, topic_title VARCHAR(150) NOT NULL, topic_creator INT NOT NULL, topic_last_user INT NOT NULL, topic_date INT NOT NULL, topic_reply_date INT NOT NULL, labels VARCHAR(128) NULL) ENGINE=InnoDB");
$db->exec("CREATE TABLE nl2_posts (id INT AUTO_INCREMENT PRIMARY KEY, forum_id INT NOT NULL, topic_id INT NOT NULL, post_creator INT NOT NULL, post_content TEXT NOT NULL, post_date DATETIME NOT NULL, created INT NOT NULL) ENGINE=InnoDB");
foreach (explode(';', file_get_contents(__DIR__ . '/../modules/ChrdkReleases/forum-news-schema.sql')) as $sql) if (trim($sql) !== '') $db->exec($sql);
$db->exec("INSERT INTO nl2_users VALUES (7, 'dedworkshop')");
$db->exec("INSERT INTO nl2_forums (id) VALUES (12)");
$baseline = 1781520000;
$old = releaseNews(1, 'old', $baseline - 60);
$sameSecond = releaseNews(2, 'same-second', $baseline);
$initial = json_encode([$old, $sameSecond], JSON_THROW_ON_ERROR);
try { ChrdkForumNewsPublisher::publish($db, 12, 7, 'wrongname', $baseline, $initial); throw new RuntimeException('bad initial username accepted'); }
catch (RuntimeException $e) { if ($e->getMessage() !== 'Forum or author configuration is invalid') throw $e; }
checkNews(ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline, $initial) === [], 'initial scan published history');
checkNews(ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 10, $initial) === [], 'baseline repeated');
$new = releaseNews(3, 'v1-rc.1', $baseline + 3, true);
$future = json_encode([$new, $old, $sameSecond], JSON_THROW_ON_ERROR);
$ids = ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 10, $future);
checkNews(count($ids) === 1 && countNews($db, 'nl2_posts') === 1 && countNews($db, 'nl2_topics') === 1, 'release not published');
checkNews(ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 20, $future) === [], 'duplicate');
$content = $db->query('SELECT post_content FROM nl2_posts')->fetchColumn();
checkNews(str_contains($content, '&lt;script&gt;') && !str_contains($content, '<script>') && str_contains($content, 'Предварительная версия (RC)'), 'post escaping or RC label');
checkNews((int) $db->query('SELECT last_topic_posted FROM nl2_forums WHERE id = 12')->fetchColumn() === $ids[0], 'forum latest topic');
try { ChrdkForumNewsPublisher::publish($db, 12, 7, 'wrongname', $baseline + 20, $future); throw new RuntimeException('wrong author accepted'); } catch (RuntimeException $e) { if ($e->getMessage() !== 'Publisher destination changed; explicit migration required') throw $e; }
$db->exec("CREATE TRIGGER test_post_fail BEFORE INSERT ON nl2_posts FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'forced failure'");
$second = json_encode([releaseNews(4, 'stable-2', $baseline + 30)], JSON_THROW_ON_ERROR);
try { ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 40, $second); throw new RuntimeException('expected failure'); } catch (PDOException $e) {}
checkNews(countNews($db, 'nl2_topics') === 1 && countNews($db, 'nl2_posts') === 1 && countNews($db, 'nl2_chrdk_news_items') === 3, 'failed publication did not roll back');
$db->exec('DROP TRIGGER test_post_fail');
checkNews(count(ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 50, $second)) === 1, 'retry failed');
// Minecraft verification can rename the same Nameless user; the original fixed
// settings/state token is preserved while the actual author remains user ID 7.
$db->exec("UPDATE nl2_users SET username = 'kalinin_play' WHERE id = 7");
$renamed = json_encode([releaseNews(99, 'stable-after-rename', $baseline + 60)], JSON_THROW_ON_ERROR);
$renamedIds = ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 70, $renamed);
checkNews(count($renamedIds) === 1, 'same author ID after rename must publish');
checkNews((int) $db->query('SELECT topic_creator FROM nl2_topics WHERE id = ' . (int)$renamedIds[0])->fetchColumn() === 7, 'wrong author ID after rename');
checkNews($db->query('SELECT username FROM nl2_chrdk_news_state WHERE id = 1')->fetchColumn() === 'dedworkshop', 'binding token must stay unchanged');
checkNews(ChrdkForumNewsPublisher::publish($db, 12, 7, 'dedworkshop', $baseline + 80, $renamed) === [], 'rename must not duplicate release');
try { ChrdkForumNewsPublisher::publish($db, 12, 8, 'dedworkshop', $baseline + 80, $renamed); throw new RuntimeException('other account accepted'); }
catch (RuntimeException $e) { if ($e->getMessage() !== 'Forum or author configuration is invalid') throw $e; }
$db->exec("UPDATE nl2_users SET username = 'dedworkshop' WHERE id = 7");
echo "Forum writer: baseline, RC, deduplication, author rename, escaping, rollback and retry passed on disposable MySQL\n";
