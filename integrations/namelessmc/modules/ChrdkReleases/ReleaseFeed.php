<?php
/** Public releases only. This module has no GitHub token, writes no forum posts and never reads credentials. */
final class ChrdkReleaseFeed {
    private const SOURCE = 'https://api.github.com/repos/cherdakmd/CHRDK_F_REGISTER/releases?per_page=30';
    private const TAG_URL = 'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/';
    private const INTERVAL = 600;
    private const RETRY = 120;
    private const LIMIT = 1048576;

    /** Invalid responses fail rather than replace a good snapshot. */
    public static function parse(string $json): array {
        $data = json_decode($json, true, 64, JSON_THROW_ON_ERROR);
        if (!is_array($data) || !array_is_list($data)) throw new UnexpectedValueException('Invalid release list');
        $releases = [];
        foreach ($data as $item) {
            if (!is_array($item) || !isset($item['draft'], $item['prerelease'])
                || !is_bool($item['draft']) || !is_bool($item['prerelease']) || $item['draft']) continue;
            $tag = $item['tag_name'] ?? null;
            if (!is_string($tag) || !preg_match('/\A[A-Za-z0-9._-]{1,100}\z/D', $tag)) continue;
            // GitHub marks many internal site/tool previews as prereleases. Only RC tags
            // are intended as player-facing prerelease news; keep all stable releases.
            if ($item['prerelease'] && !preg_match('/(?:\A|[._-])rc(?:[._-]?[0-9]+)?(?:[._-]|\z)/i', $tag)) continue;
            $name = $item['name'] ?? '';
            if (!is_string($name) || trim($name) === '') $name = $tag;
            // Limit bytes; escaping on output substitutes any incomplete UTF-8 sequence.
            $name = substr($name, 0, 300);
            $date = $item['published_at'] ?? '';
            if (!is_string($date) || !preg_match('/\A\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z\z/D', $date)) $date = '';
            $releases[] = ['title' => $name, 'tag' => $tag, 'url' => self::TAG_URL . $tag,
                'date' => $date === '' ? '' : substr($date, 0, 10), 'prerelease' => $item['prerelease']];
            if (count($releases) === 5) break;
        }
        return $releases;
    }

    public static function download(): string {
        if (!function_exists('curl_init')) throw new RuntimeException('cURL unavailable');
        $curl = curl_init(self::SOURCE);
        if ($curl === false) throw new RuntimeException('cURL unavailable');
        $body = '';
        $oversized = false;
        curl_setopt_array($curl, [
            CURLOPT_RETURNTRANSFER => false, CURLOPT_FOLLOWLOCATION => false,
            CURLOPT_SSL_VERIFYPEER => true, CURLOPT_SSL_VERIFYHOST => 2,
            CURLOPT_CONNECTTIMEOUT => 3, CURLOPT_TIMEOUT => 6,
            CURLOPT_HTTPHEADER => ['Accept: application/vnd.github+json', 'User-Agent: CHRDK-NamelessMC/0.1'],
            CURLOPT_WRITEFUNCTION => static function ($ch, string $chunk) use (&$body, &$oversized): int {
                if (strlen($body) + strlen($chunk) > self::LIMIT) { $oversized = true; return 0; }
                $body .= $chunk;
                return strlen($chunk);
            },
        ]);
        try {
            if (curl_exec($curl) === false || $oversized || curl_getinfo($curl, CURLINFO_RESPONSE_CODE) !== 200) {
                throw new RuntimeException('GitHub unavailable');
            }
        } finally { curl_close($curl); }
        return $body;
    }

    /** @return array{releases:array,status:string} */
    public static function load(Cache $cache, string $lockPath, ?callable $fetch = null, ?int $now = null): array {
        $now ??= time();
        $cache->setCache('chrdk_github_releases_v2');
        $old = $cache->retrieve('snapshot');
        if (!is_array($old) || !isset($old['releases'], $old['status'], $old['next']) || !is_array($old['releases'])) $old = null;
        if ($old !== null && is_int($old['next']) && $old['next'] > $now) return ['releases' => $old['releases'], 'status' => $old['status']];
        $hadSuccess = $old !== null && in_array($old['status'], ['ready', 'stale'], true);
        $fallback = ['releases' => $hadSuccess ? $old['releases'] : [], 'status' => $hadSuccess ? 'stale' : 'unavailable'];
        $lock = @fopen($lockPath, 'c');
        if ($lock === false) return $fallback;
        if (!flock($lock, LOCK_EX | LOCK_NB)) {
            fclose($lock);
            return $fallback;
        }
        try {
            // Another request may have refreshed between the first read and lock acquisition.
            $cache->setCache('chrdk_github_releases_v2');
            $fresh = $cache->retrieve('snapshot');
            if (is_array($fresh) && isset($fresh['next'], $fresh['releases'], $fresh['status']) && is_int($fresh['next']) && $fresh['next'] > $now && is_array($fresh['releases'])) {
                return ['releases' => $fresh['releases'], 'status' => $fresh['status']];
            }
            try {
                $json = ($fetch ?? [self::class, 'download'])();
                if (!is_string($json) || strlen($json) > self::LIMIT) throw new RuntimeException('Invalid response');
                $snapshot = ['releases' => self::parse($json), 'status' => 'ready', 'next' => $now + self::INTERVAL];
            } catch (Throwable $e) {
                $hadSuccess = $old !== null && in_array($old['status'], ['ready', 'stale'], true);
                $snapshot = ['releases' => $hadSuccess ? $old['releases'] : [], 'status' => $hadSuccess ? 'stale' : 'unavailable', 'next' => $now + self::RETRY];
            }
            $cache->setCache('chrdk_github_releases_v2');
            $cache->store('snapshot', $snapshot);
            return ['releases' => $snapshot['releases'], 'status' => $snapshot['status']];
        } finally { flock($lock, LOCK_UN); fclose($lock); }
    }
}
