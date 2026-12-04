<?php
require_once __DIR__ . '/SkinSnapshot.php';
require_once __DIR__ . '/SkinAvatarSource.php';
require_once __DIR__ . '/SkinUrls.php';
require_once __DIR__ . '/SkinCache.php';
require_once __DIR__ . '/SkinImages.php';
require_once __DIR__ . '/module.php';
$module = new ChrdkSkins_Module($pages);
try {
    // Core must already have selected its normal source. Never modify the DB setting.
    $fallback = AvatarSource::getActiveSource();
    if (!($fallback instanceof ChrdkSkinAvatarSource)) {
        AvatarSource::registerSource(new ChrdkSkinAvatarSource($fallback));
        AvatarSource::setActiveSource('CHRDK server skin');
    }
} catch (Throwable $e) {
    // Fail open to the previously configured avatar source, not to a site error.
    error_log('CHRDK skin avatar source unavailable.');
}
