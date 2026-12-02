<?php
declare(strict_types=1);

// Public read-only bridge. Never send passwords, cookies, bearer tokens or private data here.
// The upstream is deliberately fixed: this is not a general proxy or a login API.
const UPSTREAM = 'https://web-api.chrdk.space:18566';
// Separate opt-in for the pinned mTLS backend; default preserves existing deployments.
const PUBLIC_BRIDGE_MTLS = false;
const MAX_RESPONSE = 5000000;
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('X-Content-Type-Options: nosniff');

function reject(int $status): never {
    http_response_code($status);
    if ($status === 405) header('Allow: GET');
    echo '{"error":"unavailable"}';
    exit;
}
function private_proxy_file(string $environment, bool $secret): string {
    $docroot = realpath($_SERVER['DOCUMENT_ROOT'] ?? '');
    if (!is_string($docroot) || $docroot === '/') reject(503);
    $path = getenv($environment);
    if ($path === false) {
        // For hosts without environment settings, the owner may place these two
        // fixed files beside (never inside) the document root. No browser input
        // can choose a file. An explicitly empty environment variable is an error.
        $filename = match ($environment) {
            'CHRDK_WEB_PROXY_CERT' => 'proxy-client.pem',
            'CHRDK_WEB_PROXY_KEY' => 'proxy-client.key',
            'CHRDK_WEB_SERVER_CA' => 'web-server-ca.pem',
            default => null,
        };
        if ($filename === null) reject(503);
        $path = dirname($docroot) . '/chrdk-web-private/' . $filename;
    }
    if (!is_string($path) || $path === '' || $path[0] !== '/' || is_link($path)
        || !is_file($path) || !is_readable($path)) reject(503);
    $real = realpath($path);
    $permissions = fileperms($path);
    $directory = realpath(dirname($path));
    $directoryPermissions = is_string($directory) ? fileperms($directory) : false;
    if (!is_string($real) || $real === $docroot || str_starts_with($real, rtrim($docroot, '/') . '/')
        || !is_int($permissions) || ($secret && ($permissions & 0077) !== 0)
        || !is_int($directoryPermissions) || ($directoryPermissions & 0022) !== 0) reject(503);
    return $real;
}
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'GET') reject(405);
$query = $_SERVER['QUERY_STRING'] ?? '';
if (!is_string($query) || strlen($query) > 1200 || !function_exists('curl_init')) reject(503);

// Parse once without PHP's name normalization or duplicate parameter overwriting.
$params = [];
foreach (explode('&', $query) as $part) {
    $at = strpos($part, '=');
    if ($at === false || $at === 0) reject(400);
    $key = substr($part, 0, $at);
    if (!in_array($key, ['route', 'page', 'sort', 'category', 'q'], true) || array_key_exists($key, $params)) reject(400);
    $raw = substr($part, $at + 1);
    if (preg_match('/%(?![0-9a-fA-F]{2})/', $raw)) reject(400);
    $value = urldecode($raw);
    if (strlen($value) > 480 || !preg_match('//u', $value) || preg_match('/[\x00-\x1f\x7f]/', $value)) reject(400);
    $params[$key] = $value;
}
$route = $params['route'] ?? '';
unset($params['route']);
if ($route === 'news' && !$params) $path = '/api/news';
elseif ($route === 'chat' && !$params) $path = '/api/chat';
elseif ($route === 'forum') {
    $path = '/api/forum';
    if ($params) $path .= '?' . http_build_query($params, '', '&', PHP_QUERY_RFC3986);
} else reject(400);

$clientHeaders = ['Accept: application/json', 'Connection: close'];
$proxyCert = null; $proxyKey = null; $serverCa = null;
if (PUBLIC_BRIDGE_MTLS) {
    // Read-only calls still authenticate the proxy and its trusted visitor address.
    // Browser-provided forwarded headers and credentials are never relayed.
    $visitor = $_SERVER['REMOTE_ADDR'] ?? '';
    $packed = is_string($visitor) ? @inet_pton($visitor) : false;
    $visitor = is_string($packed) ? @inet_ntop($packed) : false;
    if (!is_string($visitor)) reject(403);
    $proxyCert = private_proxy_file('CHRDK_WEB_PROXY_CERT', false);
    $proxyKey = private_proxy_file('CHRDK_WEB_PROXY_KEY', true);
    $serverCa = private_proxy_file('CHRDK_WEB_SERVER_CA', false);
    $clientHeaders[] = 'X-Chrdk-Client-IP: ' . $visitor;
}
$ch = curl_init(UPSTREAM . $path);
if ($ch === false) reject(503);
$body = '';
$tooLarge = false;
$options = [
    CURLOPT_HTTPGET => true,
    CURLOPT_SSL_VERIFYPEER => true,
    CURLOPT_SSL_VERIFYHOST => 2,
    CURLOPT_PROTOCOLS => CURLPROTO_HTTPS,
    CURLOPT_FOLLOWLOCATION => false,
    CURLOPT_CONNECTTIMEOUT => 2,
    CURLOPT_TIMEOUT => 6,
    CURLOPT_NOSIGNAL => true,
    CURLOPT_HTTPHEADER => $clientHeaders,
    CURLOPT_USERAGENT => 'CHRDK-Web-public-read-only/0.3',
    CURLOPT_WRITEFUNCTION => static function ($curl, string $chunk) use (&$body, &$tooLarge): int {
        if (strlen($body) + strlen($chunk) > MAX_RESPONSE) { $tooLarge = true; return 0; }
        $body .= $chunk;
        return strlen($chunk);
    },
];
if (PUBLIC_BRIDGE_MTLS) {
    $options[CURLOPT_SSLCERT] = $proxyCert;
    $options[CURLOPT_SSLKEY] = $proxyKey;
    $options[CURLOPT_CAINFO] = $serverCa;
}
if (!curl_setopt_array($ch, $options)) { curl_close($ch); reject(503); }
$ok = curl_exec($ch);
$status = curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
$contentType = curl_getinfo($ch, CURLINFO_CONTENT_TYPE);
curl_close($ch);
if ($tooLarge || $ok === false || $status !== 200 || !is_string($contentType)
        || !preg_match('~^application/json(?:\s*;|$)~i', $contentType)) reject(503);
json_decode($body, true, 64);
if (json_last_error() !== JSON_ERROR_NONE) reject(503);
echo $body;
