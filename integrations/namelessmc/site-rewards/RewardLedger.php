<?php
declare(strict_types=1);
require_once __DIR__ . '/RewardPolicy.php';

/**
 * EXPERIMENTAL, NOT CONNECTED TO A WEBSITE OR SERVER.
 * Reserves a fixed obligation, but does NOT issue money or deliver items.
 * A future HTTP controller must independently authenticate the website session,
 * enforce CSRF and derive userId from the session, NEVER from request parameters.
 */
final class ChrdkSiteRewardLedger {
    public const SCHEMA_VERSION = 3;
    public const CURRENCY_EPOCH = 'coins-v1';
    private const MINOR_PER_COIN = 100;

    /** @return array{status: string, claim_id?: string, amount?: int, amount_minor?: int, currency_epoch?: string, day?: int, artifact?: ?string, wait_seconds?: int} */
    public static function reserve(PDO $pdo, int $userId, string $kind): array {
        if ($pdo->inTransaction() || $userId < 1 || !in_array($kind, ['registration', 'daily'], true)
            || (int) $pdo->getAttribute(PDO::ATTR_ERRMODE) !== PDO::ERRMODE_EXCEPTION) {
            throw new InvalidArgumentException('Invalid request or database state');
        }
        $pdo->beginTransaction();
        try {
            // A missing/old/unrecognized journal cannot silently acquire coin
            // obligations. Shared locking allows concurrent claims while preventing
            // a metadata change from racing this transaction; it is not a bank check.
            $meta = $pdo->query('SELECT schema_version, currency_epoch FROM nl2_chrdk_sr_metadata WHERE id = 1 FOR SHARE')->fetchAll(PDO::FETCH_ASSOC);
            if (count($meta) !== 1 || self::number($meta[0]['schema_version']) !== self::SCHEMA_VERSION
                || !is_string($meta[0]['currency_epoch']) || $meta[0]['currency_epoch'] !== self::CURRENCY_EPOCH) {
                throw new RuntimeException('Unsupported reward journal currency or schema');
            }
            // Serialize requests and protect account existence, then lock the actual
            // binding against concurrent unlink/relink, never a client-supplied UUID.
            $q = $pdo->prepare('SELECT id, active FROM nl2_users WHERE id = ? FOR UPDATE');
            $q->execute([$userId]);
            $user = $q->fetch(PDO::FETCH_ASSOC);
            if (!is_array($user) || self::number($user['id']) !== $userId || self::number($user['active']) !== 1) {
                throw new RuntimeException('Account unavailable');
            }
            $q = $pdo->prepare('SELECT ui.identifier FROM nl2_users_integrations ui JOIN nl2_integrations i ON i.id = ui.integration_id WHERE ui.user_id = ? AND i.name = ? AND i.enabled = 1 AND ui.verified = 1 FOR UPDATE');
            $q->execute([$userId, 'Minecraft']);
            $rows = $q->fetchAll(PDO::FETCH_COLUMN);
            if (count($rows) !== 1 || !is_string($rows[0])) throw new RuntimeException('Verified Minecraft binding required');
            $identifier = $rows[0];
            if (!preg_match('/\A(?:[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\z/iD', $identifier)) {
                throw new RuntimeException('Invalid Minecraft binding');
            }
            $uuid = hex2bin(str_replace('-', '', strtolower($identifier)));
            if ($uuid === false) throw new RuntimeException('Invalid Minecraft binding');

            // Either uniqueness key can conflict. Never transfer existing reward
            // history to a different user or UUID after unlink/relink.
            $q = $pdo->prepare('INSERT INTO nl2_chrdk_sr_accounts (site_user_id, game_uuid) VALUES (?, ?) ON DUPLICATE KEY UPDATE site_user_id = site_user_id');
            $q->execute([$userId, $uuid]);
            $q = $pdo->prepare('SELECT site_user_id, game_uuid, registration_claimed, last_claim, last_day, cycle_no FROM nl2_chrdk_sr_accounts WHERE site_user_id = ? OR game_uuid = ? FOR UPDATE');
            $q->execute([$userId, $uuid]);
            $accounts = $q->fetchAll(PDO::FETCH_ASSOC);
            if (count($accounts) !== 1 || (int)$accounts[0]['site_user_id'] !== $userId
                || !is_string($accounts[0]['game_uuid']) || !hash_equals($uuid, $accounts[0]['game_uuid'])) {
                throw new RuntimeException('Reward identity requires review');
            }
            $account = $accounts[0];
            $registered = self::number($account['registration_claimed']);
            $lastDay = self::number($account['last_day']);
            $cycle = self::number($account['cycle_no']);
            $last = $account['last_claim'] === null ? null : self::number($account['last_claim']);
            $now = self::number($pdo->query('SELECT UNIX_TIMESTAMP()')->fetchColumn());
            if ($registered > 1 || $cycle < 1 || $cycle >= 4294967295) throw new RuntimeException('Invalid reward state');
            // Validate stored state even for a registration request.
            $next = ChrdkSiteRewardPolicy::evaluate($last, $lastDay, $now);
            if ($kind === 'registration' && $registered === 1) {
                $pdo->commit(); return ['status' => 'already_claimed'];
            }
            if ($kind === 'daily' && !$next['available']) {
                $pdo->commit(); return ['status' => 'cooldown', 'wait_seconds' => $next['wait_seconds']];
            }

            $id = random_bytes(16);
            $day = $kind === 'daily' ? $next['day'] : 0;
            $amount = $kind === 'daily' ? $next['amount'] : ChrdkSiteRewardPolicy::REGISTRATION;
            if (PHP_INT_SIZE < 8 || $amount < 1 || $amount > intdiv(PHP_INT_MAX, self::MINOR_PER_COIN)) {
                throw new RuntimeException('Reward amount outside exact integer range');
            }
            // Policy amounts already mean coins. This converts coins to hundredths,
            // not legacy diamonds to coins; it does not apply the migration rate.
            $amountMinor = $amount * self::MINOR_PER_COIN;
            if ($kind === 'daily' && $lastDay === 30) $cycle++;
            $artifact = $kind === 'daily' ? ChrdkSiteRewardPolicy::artifactForDay($day) : null;
            if ($artifact !== null) {
                $q = $pdo->prepare('SELECT claim_id FROM nl2_chrdk_sr_milestones WHERE game_uuid = ? AND cycle_no = ? AND day_no = ? FOR UPDATE');
                $q->execute([$uuid, $cycle, $day]);
                if ($q->fetchColumn() !== false) $artifact = null;
            }
            $q = $pdo->prepare('INSERT INTO nl2_chrdk_sr_claims (claim_id, site_user_id, game_uuid, claim_kind, cycle_no, day_no, currency_epoch, amount_minor, artifact_id, claimed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)');
            $q->execute([$id, $userId, $uuid, $kind, $cycle, $day, self::CURRENCY_EPOCH, $amountMinor, $artifact, $now]);
            // Freeze independent coin/item tasks in the very same transaction.
            // Reserving a task is not executing it or confirming delivery.
            $q = $pdo->prepare("INSERT INTO nl2_chrdk_sr_delivery (claim_id, component, state) VALUES (?, ?, 'PENDING')");
            $q->execute([$id, 'coin']);
            if ($artifact !== null) $q->execute([$id, 'artifact']);
            if ($artifact !== null) {
                $q = $pdo->prepare('INSERT INTO nl2_chrdk_sr_milestones (game_uuid, cycle_no, day_no, claim_id) VALUES (?, ?, ?, ?)');
                $q->execute([$uuid, $cycle, $day, $id]);
            }
            if ($kind === 'registration') {
                $q = $pdo->prepare('UPDATE nl2_chrdk_sr_accounts SET registration_claimed = 1 WHERE site_user_id = ?');
                $q->execute([$userId]);
            } else {
                $q = $pdo->prepare('UPDATE nl2_chrdk_sr_accounts SET last_claim = ?, last_day = ?, cycle_no = ? WHERE site_user_id = ?');
                $q->execute([$now, $day, $cycle, $userId]);
            }
            $pdo->commit();
            return ['status'=>'reserved', 'claim_id'=>bin2hex($id), 'amount'=>$amount, 'amount_minor'=>$amountMinor,
                'currency_epoch'=>self::CURRENCY_EPOCH, 'day'=>$day, 'artifact'=>$artifact];
        } catch (Throwable $e) {
            if ($pdo->inTransaction()) $pdo->rollBack();
            throw $e;
        }
    }

    private static function number(mixed $value): int {
        if (!is_int($value) && !(is_string($value) && preg_match('/\A(?:0|[1-9][0-9]{0,17})\z/D', $value))) {
            throw new RuntimeException('Invalid reward state');
        }
        $result = (int)$value;
        if ($result < 0) throw new RuntimeException('Invalid reward state');
        return $result;
    }
}
