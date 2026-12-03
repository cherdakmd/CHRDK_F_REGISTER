<?php
declare(strict_types=1);

/**
 * Transactional NamelessMC 2.2.5 forum writer. Not invoked automatically yet.
 * Call only with a freshly fetched GitHub releases list, never a stale cache.
 * The two CHRDK tables must already have been installed by an administrator.
 */
final class ChrdkForumNewsPublisher {
    private const TAG_URL = 'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/';

    /** Parse an entire bounded GitHub releases response, not the widget's five-item snapshot. */
    public static function parse(string $json): array {
        if (strlen($json) > 1048576) throw new UnexpectedValueException('Response too large');
        if (!is_array(json_decode($json, false, 64, JSON_THROW_ON_ERROR))) throw new UnexpectedValueException('Invalid release list');
        $items = json_decode($json, true, 64, JSON_THROW_ON_ERROR);
        if (!is_array($items) || !array_is_list($items) || count($items) > 30) throw new UnexpectedValueException('Invalid release list');
        $out = [];
        foreach ($items as $item) {
            if (!is_array($item) || !isset($item['draft'], $item['prerelease']) || !is_bool($item['draft']) || !is_bool($item['prerelease'])) {
                throw new UnexpectedValueException('Invalid release entry');
            }
            if ($item['draft']) continue;
            $tag = $item['tag_name'] ?? null;
            if (!is_string($tag) || !preg_match('/\A[A-Za-z0-9._-]{1,100}\z/D', $tag)) continue;
            if ($item['prerelease'] && !preg_match('/(?:\A|[._-])rc(?:[._-]?[0-9]+)?(?:[._-]|\z)/i', $tag)) continue;
            $id = $item['id'] ?? null;
            $published = $item['published_at'] ?? null;
            if (!is_int($id) || $id < 1 || !is_string($published) || !preg_match('/\A\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z\z/D', $published)) {
                throw new UnexpectedValueException('Missing release identity or publication date');
            }
            $date = DateTimeImmutable::createFromFormat('!Y-m-d\TH:i:s\Z', $published, new DateTimeZone('UTC'));
            if (!$date || $date->format('Y-m-d\TH:i:s\Z') !== $published) throw new UnexpectedValueException('Invalid publication date');
            if (isset($out[$id])) throw new UnexpectedValueException('Duplicate release ID');
            $name = $item['name'] ?? '';
            if (!is_string($name) || trim($name) === '') $name = $tag;
            $name = preg_replace('/[\x00-\x1F\x7F]+/u', ' ', $name);
            if ($name === null || !preg_match_all('/./us', trim($name), $characters)) throw new UnexpectedValueException('Invalid release title');
            $name = implode('', array_slice($characters[0], 0, 64));
            $out[$id] = ['id' => $id, 'tag' => $tag, 'title' => $name, 'published' => $date->getTimestamp(), 'prerelease' => $item['prerelease']];
        }
        return array_values($out);
    }

    /**
     * Initial successful scan establishes a cutoff and creates NO topics.
     * Returns the topic IDs created. Uses a locked state row and a unique GitHub
     * release ID in the same InnoDB transaction as the topic/post inserts.
     * $scanStarted is the UTC time immediately BEFORE fetching the GitHub response.
     */
    public static function publish(PDO $db, int $forumId, int $userId, string $username, int $scanStarted, string $json): array {
        if ($forumId < 1 || $userId < 1 || $username === '' || $scanStarted < 1 || $db->inTransaction() || $db->getAttribute(PDO::ATTR_ERRMODE) !== PDO::ERRMODE_EXCEPTION) throw new InvalidArgumentException('Invalid publisher configuration');
        $releases = self::parse($json);
        // An all-transactional schema is essential: otherwise a rollback could duplicate posts.
        $required = ['nl2_forums', 'nl2_users', 'nl2_topics', 'nl2_posts', 'nl2_chrdk_news_state', 'nl2_chrdk_news_items'];
        $q = $db->query("SELECT TABLE_NAME, ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('nl2_forums','nl2_users','nl2_topics','nl2_posts','nl2_chrdk_news_state','nl2_chrdk_news_items')");
        $engines = $q->fetchAll(PDO::FETCH_KEY_PAIR);
        foreach ($required as $table) if (strtolower((string) ($engines[$table] ?? '')) !== 'innodb') throw new RuntimeException('Missing or non-transactional table: ' . $table);
        $db->beginTransaction();
        try {
            $db->exec('INSERT IGNORE INTO nl2_chrdk_news_state (id, cutoff) VALUES (1, NULL)');
            $state = $db->query('SELECT cutoff, forum_id, user_id, username FROM nl2_chrdk_news_state WHERE id = 1 FOR UPDATE')->fetch(PDO::FETCH_ASSOC);
            if (!$state) throw new RuntimeException('Missing publisher state');
            $q = $db->prepare('SELECT forum_type, redirect_forum FROM nl2_forums WHERE id = ? FOR UPDATE');
            $q->execute([$forumId]); $forum = $q->fetch(PDO::FETCH_ASSOC);
            $q = $db->prepare('SELECT username FROM nl2_users WHERE id = ? FOR UPDATE');
            $q->execute([$userId]); $user = $q->fetch(PDO::FETCH_ASSOC);
            if (!$forum || $forum['forum_type'] !== 'forum' || (int) $forum['redirect_forum'] !== 0 || !$user || !is_string($user['username']) || $user['username'] === '') throw new RuntimeException('Forum or author configuration is invalid');
            if ($state['cutoff'] === null) {
                // At initial binding the admin's name must match the account. Later,
                // Nameless may rename that same account after Minecraft verification.
                // The persisted ID, forum ID and original configuration token remain
                // fixed; forum posts are authored by ID, not by the old username.
                if ($user['username'] !== $username) throw new RuntimeException('Forum or author configuration is invalid');
                $q = $db->prepare('INSERT INTO nl2_chrdk_news_items (release_id, topic_id) VALUES (?, NULL)');
                foreach ($releases as $release) $q->execute([$release['id']]);
                $q = $db->prepare('UPDATE nl2_chrdk_news_state SET cutoff = ?, forum_id = ?, user_id = ?, username = ? WHERE id = 1');
                $q->execute([$scanStarted, $forumId, $userId, $username]);
                $db->commit();
                return [];
            }
            if ((int) $state['forum_id'] !== $forumId || (int) $state['user_id'] !== $userId || $state['username'] !== $username) throw new RuntimeException('Publisher destination changed; explicit migration required');
            $cutoff = (int) $state['cutoff'];
            usort($releases, static fn(array $a, array $b): int => [$a['published'], $a['id']] <=> [$b['published'], $b['id']]);
            $created = [];
            foreach ($releases as $r) {
                // Equality is intentionally accepted: GitHub timestamps have one-second precision.
                if ($r['published'] < $cutoff) continue;
                $q = $db->prepare('SELECT topic_id FROM nl2_chrdk_news_items WHERE release_id = ?');
                $q->execute([$r['id']]);
                if ($q->fetchColumn() !== false) continue;
                $now = time();
                $q = $db->prepare('INSERT INTO nl2_topics (forum_id, topic_title, topic_creator, topic_last_user, topic_date, topic_reply_date, labels) VALUES (?, ?, ?, ?, ?, ?, ?)');
                $q->execute([$forumId, $r['title'], $userId, $userId, $now, $now, '']);
                $topicId = (int) $db->lastInsertId();
                $kind = $r['prerelease'] ? 'Предварительная версия (RC)' : 'Стабильный релиз';
                $url = self::TAG_URL . $r['tag'];
                $content = '<p>' . $kind . ': <strong>' . htmlspecialchars($r['title'], ENT_QUOTES | ENT_SUBSTITUTE, 'UTF-8') . '</strong></p>'
                    . '<p><a href="' . htmlspecialchars($url, ENT_QUOTES, 'UTF-8') . '">Посмотреть релиз на GitHub</a></p>'
                    . '<p>Публикация на GitHub не означает, что обновление установлено на сервере.</p>';
                $q = $db->prepare('INSERT INTO nl2_posts (forum_id, topic_id, post_creator, post_content, post_date, created) VALUES (?, ?, ?, ?, ?, ?)');
                $q->execute([$forumId, $topicId, $userId, $content, date('Y-m-d H:i:s', $now), $now]);
                $q = $db->prepare('INSERT INTO nl2_chrdk_news_items (release_id, topic_id) VALUES (?, ?)');
                $q->execute([$r['id'], $topicId]);
                $q = $db->prepare('UPDATE nl2_forums SET last_post_date = ?, last_user_posted = ?, last_topic_posted = ? WHERE id = ? AND (last_post_date IS NULL OR last_post_date <= ?)');
                $q->execute([$now, $userId, $topicId, $forumId, $now]);
                $created[] = $topicId;
            }
            $db->commit();
            return $created;
        } catch (Throwable $e) {
            if ($db->inTransaction()) $db->rollBack();
            throw $e;
        }
    }
}
