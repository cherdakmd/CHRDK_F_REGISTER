<?php
declare(strict_types=1);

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
$skin = ChrdkSkinSnapshot::read($uuid);
if ($skin === null || !hash_equals($skin['texture'], $hash)) { http_response_code(404); exit; }
$png = ChrdkSkinImages::fetch($hash);
if ($png === null) { http_response_code(404); exit; }
if ($type === 'face') $png = ChrdkSkinImages::face($png, (int)$size);
if ($png === null) { http_response_code(404); exit; }
header('Content-Type: image/png');
header('X-Content-Type-Options: nosniff');
// Recheck confirmed binding on every request, including after unlink or skin change.
header('Cache-Control: no-store');
header('Content-Length: ' . strlen($png));
if (($_SERVER['REQUEST_METHOD'] ?? '') === 'GET') echo $png;
