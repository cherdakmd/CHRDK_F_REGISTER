<?php
declare(strict_types=1);

/** A per-request wrapper, preserving the administrator's original fallback source. */
final class ChrdkSkinAvatarSource extends AvatarSourceBase {
    private AvatarSourceBase $fallback;
    private array $memo = [];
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
        if (!array_key_exists($uuid, $this->memo)) $this->memo[$uuid] = ChrdkSkinSnapshot::read($uuid);
        $skin = $this->memo[$uuid];
        if ($skin === null) return $this->fallback->getAvatar($uuid, $perspective, $size);
        return ChrdkSkinUrls::image($uuid, $skin['texture'], 'face', $size);
    }
}
