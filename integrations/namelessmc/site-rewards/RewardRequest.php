<?php
declare(strict_types=1);
require_once __DIR__ . '/RewardLedger.php';

/**
 * EXPERIMENTAL server-side request handler, NOT a registered page or endpoint.
 * Call only with NamelessMC's current authenticated session User and parsed
 * POST form. Never construct User from client input. This reserves an obligation;
 * it does NOT grant coins or artifacts or prove the game bank's currency.
 */
final class ChrdkSiteRewardRequest {
    /** @return array{http: int, body: array<string, mixed>} */
    public static function handle(PDO $pdo, User $sessionUser, string $method, array $form): array {
        if ($method !== 'POST') return self::error(405, 'method_not_allowed');
        try {
            if (session_status() !== PHP_SESSION_ACTIVE || !$sessionUser->isLoggedIn() || !$sessionUser->isValidated()) {
                return self::error(401, 'authentication_required');
            }
            $data = $sessionUser->data();
            $rawId = is_object($data) ? ($data->id ?? null) : null;
            if (PHP_INT_SIZE < 8 || !(is_int($rawId) || (is_string($rawId) && preg_match('/\A[1-9][0-9]{0,9}\z/D', $rawId)))
                || (int)$rawId < 1 || (int)$rawId > 4294967295) {
                return self::error(401, 'authentication_required');
            }
        } catch (Throwable $e) {
            return self::error(401, 'authentication_required');
        }
        // No owner, UUID, claim, amount or destination may be supplied in a form.
        if (count($form) !== 2 || !array_key_exists('kind', $form) || !array_key_exists('token', $form)
            || !is_string($form['kind']) || !in_array($form['kind'], ['registration', 'daily'], true)
            || !is_string($form['token']) || $form['token'] === '' || strlen($form['token']) > 256) {
            return self::error(400, 'invalid_request');
        }
        try {
            // Pass the submitted token explicitly: never let Token fall back to GET.
            if (!Token::check($form['token'])) return self::error(403, 'invalid_token');
        } catch (Throwable $e) {
            return self::error(403, 'invalid_token');
        }
        try {
            $result = ChrdkSiteRewardLedger::reserve($pdo, (int)$rawId, $form['kind']);
            return ['http' => $result['status'] === 'reserved' ? 202 : 200, 'body' => $result];
        } catch (Throwable $e) {
            // DB COMMIT may have succeeded despite a lost response; do not say
            // "not reserved", expose SQL details, or attempt compensation here.
            return self::error(503, 'unavailable');
        }
    }
    private static function error(int $http, string $status): array {
        return ['http' => $http, 'body' => ['status' => $status]];
    }
}
