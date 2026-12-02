<?php
declare(strict_types=1);

// NOT DEPLOYED. Do not enable until production Core authentication, authorization,
// rate limiting, TLS termination, proxy identity and recovery are verified end-to-end.
// Never use this bridge to bypass missing Core checks. No passwords belong in logs.
const PRIVATE_BRIDGE_ENABLED = false;
const PUBLIC_HOST = 'chrdk.space';
const PUBLIC_ORIGIN = 'https://chrdk.space';
const UPSTREAM = 'https://web-api.chrdk.space:18566';
const COOKIE_NAME = '__Host-chrdk_session';
const MAX_RESPONSE = 1000000;
ini_set('display_errors', '0');
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('X-Content-Type-Options: nosniff');
header('Referrer-Policy: no-referrer');

function reject(int $status): never {
    http_response_code($status);
    if ($status === 405) header('Allow: POST');
    echo '{"ok":false}';
    exit;
}
function token_ok(string $token): bool {
    if (!preg_match('/^[A-Za-z0-9_-]{43}$/D', $token)) return false;
    $bytes = base64_decode(strtr($token, '-_', '+/') . '=', true);
    return is_string($bytes) && strlen($bytes) === 32 && rtrim(strtr(base64_encode($bytes), '+/', '-_'), '=') === $token;
}
function session_cookie(string $header): ?string {
    if (strlen($header) > 4096 || preg_match('/[^\x20-\x7e]/', $header)) return null;
    $found = null;
    foreach (explode(';', $header) as $part) {
        $pair = trim($part); $at = strpos($pair, '=');
        if ($at === false || $at === 0) return null;
        if (substr($pair, 0, $at) !== COOKIE_NAME) continue;
        $value = substr($pair, $at + 1);
        if ($found !== null || !token_ok($value)) return null;
        $found = $value;
    }
    return $found;
}
function allowed_set_cookie(string $value): bool {
    // The upstream may only set the one host-only secure cookie. Never copy other headers.
    $pattern = '/^' . preg_quote(COOKIE_NAME, '/') . '=([A-Za-z0-9_-]{43}); Path=\/; Secure; HttpOnly; SameSite=Strict(?:; Max-Age=([1-9][0-9]{0,6}))?$/D';
    if (!preg_match($pattern, $value, $matches) || !token_ok($matches[1])) return false;
    return !isset($matches[2]) || (int)$matches[2] <= 2592000;
}

if (!PRIVATE_BRIDGE_ENABLED) reject(503);
// Experimental proxy credentials are kept outside the web document root. Never
// accept a certificate, key or visitor address supplied by an HTTP header.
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
// Only the web server's local HTTPS indication is trusted; forwarded headers never count.
// If the host terminates TLS elsewhere this intentionally fails closed until configured safely.
if (!in_array($_SERVER['HTTPS'] ?? '', ['on', '1'], true)
    || ($_SERVER['HTTP_HOST'] ?? '') !== PUBLIC_HOST
    || ($_SERVER['HTTP_ORIGIN'] ?? '') !== PUBLIC_ORIGIN) reject(403);
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') reject(405);
$route = $_SERVER['QUERY_STRING'] ?? '';
if ($route === 'route=login') { $path = '/api/auth/login'; $maxBody = 4096; }
elseif ($route === 'route=bind') { $path = '/api/auth/bind'; $maxBody = 4096; }
elseif ($route === 'route=forum') { $path = '/api/forum/actions'; $maxBody = 24000; }
elseif ($route === 'route=feedback') { $path = '/api/feedback/actions'; $maxBody = 24000; }
elseif ($route === 'route=session') { $path = '/api/auth/session'; $maxBody = 256; }
elseif ($route === 'route=logout') { $path = '/api/auth/logout'; $maxBody = 256; }
else reject(400);
if (!function_exists('curl_init') || !function_exists('curl_setopt_array')) reject(503);
if (strtolower($_SERVER['CONTENT_TYPE'] ?? '') !== 'application/json'
    || isset($_SERVER['HTTP_TRANSFER_ENCODING']) || isset($_SERVER['HTTP_CONTENT_ENCODING'])
    || isset($_SERVER['HTTP_EXPECT'])) reject(400);
$length = $_SERVER['CONTENT_LENGTH'] ?? '';
if (!is_string($length) || !preg_match('/^[1-9][0-9]{0,4}$/D', $length) || (int)$length > $maxBody) reject(400);
$body = file_get_contents('php://input', false, null, 0, $maxBody + 1);
if (!is_string($body) || strlen($body) !== (int)$length || strlen($body) > $maxBody) reject(400);
$visitor = $_SERVER['REMOTE_ADDR'] ?? '';
$packed = is_string($visitor) ? @inet_pton($visitor) : false;
$visitor = is_string($packed) ? @inet_ntop($packed) : false;
if (!is_string($visitor)) reject(403);
$proxyCert = private_proxy_file('CHRDK_WEB_PROXY_CERT', false);
$proxyKey = private_proxy_file('CHRDK_WEB_PROXY_KEY', true);
// A pinned local CA/certificate can replace the system trust store. If a path
// is explicitly configured or a fixed file exists, it must pass the same
// outside-document-root and directory-permission checks; it never silently falls back.
$caEnvironment = getenv('CHRDK_WEB_SERVER_CA');
$docrootForCa = realpath($_SERVER['DOCUMENT_ROOT'] ?? '');
if (!is_string($docrootForCa) || $docrootForCa === '/') reject(503);
$fixedCa = dirname($docrootForCa) . '/chrdk-web-private/web-server-ca.pem';
$serverCa = ($caEnvironment !== false || file_exists($fixedCa) || is_link($fixedCa))
    ? private_proxy_file('CHRDK_WEB_SERVER_CA', false) : null;
$headers = ['Accept: application/json', 'Content-Type: application/json', 'Origin: ' . PUBLIC_ORIGIN, 'Connection: close', 'Expect:', 'X-Chrdk-Client-IP: ' . $visitor];
// Binding uses the one-time game code, not an existing web session.
if ($route !== 'route=login' && $route !== 'route=bind') {
    $token = session_cookie($_SERVER['HTTP_COOKIE'] ?? '');
    if ($token === null) reject(403);
    $headers[] = 'Cookie: ' . COOKIE_NAME . '=' . $token;
    if ($route !== 'route=session') {
        $csrf = $_SERVER['HTTP_X_CSRF_TOKEN'] ?? '';
        if (!is_string($csrf) || !token_ok($csrf)) reject(403);
        $headers[] = 'X-CSRF-Token: ' . $csrf;
    }
}
$ch = curl_init(UPSTREAM . $path);
if ($ch === false) reject(503);
$response = ''; $cookies = []; $tooLarge = false; $badHeaders = false; $headerBytes = 0;
$options = [
    CURLOPT_POST => true,
    CURLOPT_POSTFIELDS => $body,
    CURLOPT_SSL_VERIFYPEER => true,
    CURLOPT_SSL_VERIFYHOST => 2,
    CURLOPT_SSLCERT => $proxyCert,
    CURLOPT_SSLKEY => $proxyKey,
    CURLOPT_PROTOCOLS => CURLPROTO_HTTPS,
    CURLOPT_FOLLOWLOCATION => false,
    CURLOPT_CONNECTTIMEOUT => 2,
    CURLOPT_TIMEOUT => 8,
    CURLOPT_NOSIGNAL => true,
    CURLOPT_HTTPHEADER => $headers,
    CURLOPT_USERAGENT => 'CHRDK-Web-private-bridge/0.1',
    CURLOPT_HEADERFUNCTION => static function ($curl, string $line) use (&$cookies, &$headerBytes, &$badHeaders): int {
        $headerBytes += strlen($line);
        if ($headerBytes > 8192) { $badHeaders = true; return 0; }
        if (stripos($line, 'Set-Cookie:') === 0) $cookies[] = trim(substr($line, strlen('Set-Cookie:')));
        return strlen($line);
    },
    CURLOPT_WRITEFUNCTION => static function ($curl, string $chunk) use (&$response, &$tooLarge): int {
        if (strlen($response) + strlen($chunk) > MAX_RESPONSE) { $tooLarge = true; return 0; }
        $response .= $chunk; return strlen($chunk);
    },
];
if ($serverCa !== null) $options[CURLOPT_CAINFO] = $serverCa;
if (!curl_setopt_array($ch, $options)) { curl_close($ch); reject(503); }
$ok = curl_exec($ch);
$status = curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
$contentType = curl_getinfo($ch, CURLINFO_CONTENT_TYPE);
curl_close($ch);
// Do not emit details from curl, PHP, upstream headers or failed requests.
if ($ok === false || $tooLarge || $badHeaders || !in_array($status, [200, 400, 403, 429, 503], true)
    || !is_string($contentType) || !preg_match('~^application/json(?:\s*;|$)~i', $contentType)) reject(503);
$data = json_decode($response, true, 64);
if (!is_array($data) || json_last_error() !== JSON_ERROR_NONE || !isset($data['ok']) || !is_bool($data['ok'])
    || ($status === 200) !== $data['ok']) reject(503);
// Do not pass error details or reflected credentials back to a browser, even
// if the trusted upstream accidentally emits extra fields or duplicate keys.
if ($status !== 200) {
    if ($cookies) reject(503);
    http_response_code($status);
    echo '{"ok":false}';
    exit;
}
if ($route === 'route=login' && $status === 200) {
    if (count($cookies) !== 1 || !allowed_set_cookie($cookies[0]) || count($data) !== 2
        || !isset($data['csrf']) || !is_string($data['csrf']) || !token_ok($data['csrf'])) reject(503);
    header('Set-Cookie: ' . $cookies[0], false);
} elseif ($route === 'route=logout' && $status === 200) {
    if (count($data) !== 1 || count($cookies) !== 1
        || $cookies[0] !== COOKIE_NAME . '=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0') reject(503);
    header('Set-Cookie: ' . $cookies[0], false);
} elseif ($cookies) reject(503);
// A successful binding must never set a cookie or return reflected secrets.
if ($route === 'route=bind' && $status === 200 && count($data) !== 1) reject(503);
if ($route === 'route=session' && $status === 200) {
    if (count($data) !== 3 || !isset($data['csrf'], $data['name']) || !is_string($data['csrf']) || !token_ok($data['csrf'])
        || !is_string($data['name']) || !preg_match('/^[A-Za-z0-9_]{1,16}$/D', $data['name'])) reject(503);
}
http_response_code($status);
// Identity endpoints have strictly validated primitive fields; re-encode them
// so duplicate JSON keys and ignored upstream formatting are never reflected.
// Forum/feedback successful responses retain their own validated contracts.
echo in_array($route, ['route=bind', 'route=login', 'route=session', 'route=logout'], true)
    ? json_encode($data, JSON_UNESCAPED_SLASHES) : $response;
