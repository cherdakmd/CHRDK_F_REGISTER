<?php
declare(strict_types=1);

/** A per-request wrapper, preserving the administrator's original fallback source. */
final class ChrdkSkinAvatarSource extends AvatarSourceBase {
    private AvatarSourceBase $fallback;
    private array $memo = [];
    private array $issued = [];
    public function __construct(AvatarSourceBase $fallback) {
        $this->_name = 'CHRDK server skin';
        $this->_base_url = URL::getSelfURL();
        $this->_perspectives_map = ['face' => 'avatar', 'head' => 'head'];
        $this->fallback = $fallback;
    }
    public function getUrlToFormat(string $perspective): string {
        // Generic callers without an account retain the old provider.
        return $this->fallback->getUrlToFormat($perspective);
    }
    public function getAvatar(string $uuid, string $perspective, int $size = 128): string {
        // UUID-only calls cannot prove which website user is being displayed.
        return $this->fallback->getAvatar($uuid, $perspective, $size);
    }
    public function getAvatarForUser(string $uuid, int $userId, string $perspective, int $size = 128): string {
        $key = $userId . ':' . $uuid;
        if (!array_key_exists($key, $this->memo)) $this->memo[$key] = ChrdkSkinSnapshot::read($uuid, $userId);
        $skin = $this->memo[$key];
        if ($skin === null) return $this->fallback->getAvatar($uuid, $perspective, $size);
        $url = ChrdkSkinUrls::image($uuid, $skin['texture'], 'face', $size);
        $this->issued[$url] = true;
        return $url;
    }
    /** Only URLs issued in this request may bypass NamelessMC's remote HEAD check. */
    public function isIssuedUrl(string $url): bool { return isset($this->issued[$url]); }

    /** For a browser redirect, never accept a target supplied by the requester. */
    public function fallbackUrl(string $uuid, int $size): ?string {
        try {
            $url = $this->fallback->getAvatar($uuid, 'face', max(8, min(256, $size)));
            if (preg_match('/[\x00-\x20\x7f]/', $url)) return null;
            $parts = parse_url($url);
            if (!is_array($parts) || !in_array(strtolower($parts['scheme'] ?? ''), ['http', 'https'], true)
                || empty($parts['host']) || isset($parts['user']) || isset($parts['pass'])) return null;
            parse_str($parts['query'] ?? '', $query);
            if (str_contains($parts['path'] ?? '', '/chrdk-skin') || (is_string($query['route'] ?? null) && str_contains($query['route'], '/chrdk-skin'))) return null;
            return $url;
        } catch (Throwable $e) { return null; }
    }
}
