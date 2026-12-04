<?php
declare(strict_types=1);

// Core starts a PHP session for all pages. This public image never modifies it;
// release its lock before any database, PNG processing or potentially slow download.
if (session_status() === PHP_SESSION_ACTIVE) session_write_close();

// Public image only for a currently verified UUID and its current snapshot.
$uuid = $_GET['u'] ?? '';
$hash = $_GET['v'] ?? '';
$type = $_GET['type'] ?? '';
$size = $_GET['s'] ?? '128';
if (!in_array($_SERVER['REQUEST_METHOD'] ?? '', ['GET', 'HEAD'], true) || !is_string($uuid) || !is_string($hash)
    || !ChrdkSkinImages::validHash($hash) || !in_array($type, ['face', 'skin'], true)
    || !is_string($size) || !ctype_digit($size) || strlen($size) > 4) {
    http_response_code(404); exit;
}
// Do not redirect malformed identifiers or take a redirect target from the request.
if (!preg_match('/\A(?:[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\z/iD', $uuid)) { http_response_code(404); exit; }
$fallback = static function () use ($uuid, $size, $type): void {
    if ($type === 'face') {
        try {
            $source = AvatarSource::getActiveSource();
            $target = $source instanceof ChrdkSkinAvatarSource ? $source->fallbackUrl($uuid, (int)$size) : null;
            if ($target !== null) {
                header('Cache-Control: no-store');
                header('Location: ' . $target, true, 302);
                exit;
            }
        } catch (Throwable $e) { /* Retain the 404 fallback. */ }
    }
    http_response_code(404); exit;
};
$skin = ChrdkSkinSnapshot::read($uuid);
if ($skin === null || !hash_equals($skin['texture'], $hash)) $fallback();
$status = 'error';
try {
    // HEAD must never cause network I/O; only GET is allowed to warm the cache.
    $png = ($_SERVER['REQUEST_METHOD'] === 'HEAD') ? ChrdkSkinImages::cached($hash) : ChrdkSkinImages::fetch($hash, $status);
    if ($png !== null && $type === 'face') $png = ChrdkSkinImages::face($png, (int)$size);
} catch (Throwable $e) { $png = null; }
if ($png === null) {
    // Only an opt-in browser retry sees 503. Ordinary images keep the old fallback.
    if (($_GET['retry'] ?? '') === '1' && $status === 'retry' && $_SERVER['REQUEST_METHOD'] === 'GET') {
        http_response_code(503);
        header('Retry-After: 1');
        header('Cache-Control: no-store');
        exit;
    }
    $fallback();
}
header('Content-Type: image/png');
header('X-Content-Type-Options: nosniff');
// Recheck confirmed binding on every request, including after unlink or skin change.
header('Cache-Control: no-store');
header('Content-Length: ' . strlen($png));
if (($_SERVER['REQUEST_METHOD'] ?? '') === 'GET') echo $png;
