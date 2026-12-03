<?php
declare(strict_types=1);

/** Best-effort traffic-driven scheduler; no background daemon or external endpoint. */
final class ChrdkForumNewsRunner {
    /**
     * Configuration is read after the lock. A shared lock prevents a settings
     * change from racing a worker on the same host. The database state row is
     * the ultimate duplicate fence if the filesystem lock disappears.
     * @return string disabled|busy|waiting|ready|error
     */
    public static function tick(string $lockPath, Cache $cache, callable $config, callable $fetch, callable $publish, ?int $now = null): string {
        $now ??= time();
        $lock = @fopen($lockPath, 'c');
        if (!$lock) return 'error';
        if (!flock($lock, LOCK_EX | LOCK_NB)) { fclose($lock); return 'busy'; }
        try {
            $settings = $config();
            if (!is_array($settings) || ($settings['enabled'] ?? null) !== true) return 'disabled';
            if (!is_int($settings['forum_id'] ?? null) || $settings['forum_id'] < 1 || !is_int($settings['user_id'] ?? null) || $settings['user_id'] < 1 || !is_string($settings['username'] ?? null) || $settings['username'] === '') {
                throw new RuntimeException('Invalid publisher settings');
            }
            $cache->setCache('chrdk_forum_news_runner');
            $next = $cache->retrieve('next');
            if (is_int($next) && $next > $now && $next <= $now + 600) return 'waiting';
            try {
                // Capture before network call, so releases published during the first
                // request are not silently excluded by a later local cutoff.
                $json = $fetch();
                if (!is_string($json)) throw new RuntimeException('Invalid response');
                $ids = $publish($settings, $now, $json);
                if (!is_array($ids)) throw new RuntimeException('Invalid result');
                $cache->setCache('chrdk_forum_news_runner');
                $cache->store('next', $now + 600);
                $cache->store('last', ['time' => $now, 'status' => 'ready', 'created' => count($ids)]);
                return 'ready';
            } catch (Throwable $e) {
                $cache->setCache('chrdk_forum_news_runner');
                $cache->store('next', $now + 120);
                $cache->store('last', ['time' => $now, 'status' => 'error']);
                // Do not expose DB data, request parameters or exception messages in public pages.
                error_log('CHRDK forum news: publication failed; see module configuration.');
                return 'error';
            }
        } finally { flock($lock, LOCK_UN); fclose($lock); }
    }
}
