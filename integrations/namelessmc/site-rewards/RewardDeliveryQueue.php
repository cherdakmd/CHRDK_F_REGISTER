<?php
declare(strict_types=1);
require_once __DIR__ . '/RewardLedger.php';

/**
 * EXPERIMENTAL internal queue, not a web endpoint or a payout adapter.
 * Caller must authenticate the worker and hold exclusive recovery ownership.
 * No method marks a task delivered: a future integration must independently
 * verify durable bank/item witnesses and specify recovery before adding one.
 */
final class ChrdkSiteRewardDeliveryQueue {
    private const MAX_MINOR = 100000000000;

    /**
     * Atomically begin at most one attempt. Null means not pending/missing.
     * A lost COMMIT acknowledgement can leave EXECUTING even when this throws.
     * Returns sensitive owner/claim data only to a trusted server-side worker.
     *
     * @return array{claim_id: string, game_uuid: string, component: string, currency_epoch: string, amount_minor: int, artifact_id: ?string}|null
     */
    public static function begin(PDO $pdo, string $claimId, string $component): ?array {
        $id = self::validateInput($pdo, $claimId, $component);
        $pdo->beginTransaction();
        try {
            self::verifyMetadata($pdo);
            $q = $pdo->prepare('SELECT d.state,c.game_uuid,c.claim_kind,c.cycle_no,c.day_no,c.currency_epoch,c.amount_minor,c.artifact_id FROM nl2_chrdk_sr_delivery d JOIN nl2_chrdk_sr_claims c ON c.claim_id=d.claim_id WHERE d.claim_id=? AND d.component=? FOR UPDATE');
            $q->execute([$id, $component]);
            $row = $q->fetch(PDO::FETCH_ASSOC);
            if ($row === false) { $pdo->commit(); return null; }
            if (!is_array($row) || !in_array($row['state'], ['PENDING', 'EXECUTING', 'REVIEW'], true)) throw new RuntimeException('Invalid delivery state');
            if ($row['state'] !== 'PENDING') { $pdo->commit(); return null; }
            $owner = $row['game_uuid']; $kind = $row['claim_kind']; $artifact = $row['artifact_id'];
            $cycle = self::number($row['cycle_no']); $day = self::number($row['day_no']);
            $amount = self::number($row['amount_minor']);
            if (!is_string($owner) || strlen($owner) !== 16 || $row['currency_epoch'] !== ChrdkSiteRewardLedger::CURRENCY_EPOCH
                || $amount < 1 || $amount > self::MAX_MINOR || $cycle < 1
                || !in_array($kind, ['registration','daily'], true)
                || ($kind === 'registration' && ($day !== 0 || $artifact !== null))
                || ($kind === 'daily' && ($day < 1 || $day > 30))
                || ($artifact !== null && (!is_string($artifact) || !preg_match('/\A[a-z0-9][a-z0-9_-]{0,63}\z/D', $artifact)))
                || ($component === 'artifact' && $artifact === null)) {
                throw new RuntimeException('Invalid frozen obligation');
            }
            $q = $pdo->prepare("UPDATE nl2_chrdk_sr_delivery SET state='EXECUTING' WHERE claim_id=? AND component=? AND state='PENDING'");
            $q->execute([$id, $component]);
            if ($q->rowCount() !== 1) throw new RuntimeException('Delivery state changed');
            $pdo->commit();
            return ['claim_id'=>$claimId, 'game_uuid'=>bin2hex($owner), 'component'=>$component,
                'currency_epoch'=>ChrdkSiteRewardLedger::CURRENCY_EPOCH, 'amount_minor'=>$amount, 'artifact_id'=>$artifact];
        } catch (Throwable $e) {
            if ($pdo->inTransaction()) $pdo->rollBack();
            throw $e;
        }
    }

    /** Only when the caller has stopped all attempts for this task: unknown outcome goes to REVIEW. */
    public static function quarantine(PDO $pdo, string $claimId, string $component): bool {
        $id = self::validateInput($pdo, $claimId, $component);
        $pdo->beginTransaction();
        try {
            self::verifyMetadata($pdo);
            $q = $pdo->prepare("UPDATE nl2_chrdk_sr_delivery SET state='REVIEW' WHERE claim_id=? AND component=? AND state='EXECUTING'");
            $q->execute([$id, $component]); $changed = $q->rowCount() === 1;
            $pdo->commit(); return $changed;
        } catch (Throwable $e) {
            if ($pdo->inTransaction()) $pdo->rollBack();
            throw $e;
        }
    }
    private static function validateInput(PDO $pdo, string $claimId, string $component): string {
        if ($pdo->inTransaction() || (int)$pdo->getAttribute(PDO::ATTR_ERRMODE) !== PDO::ERRMODE_EXCEPTION
            || !preg_match('/\A[0-9a-f]{32}\z/D', $claimId) || !in_array($component, ['coin','artifact'], true)
            || PHP_INT_SIZE < 8) throw new InvalidArgumentException('Invalid delivery request');
        $id = hex2bin($claimId);
        if ($id === false) throw new InvalidArgumentException('Invalid delivery request');
        return $id;
    }
    private static function verifyMetadata(PDO $pdo): void {
        $rows = $pdo->query('SELECT schema_version,currency_epoch FROM nl2_chrdk_sr_metadata WHERE id=1 FOR SHARE')->fetchAll(PDO::FETCH_ASSOC);
        if (count($rows) !== 1 || self::number($rows[0]['schema_version']) !== ChrdkSiteRewardLedger::SCHEMA_VERSION
            || $rows[0]['currency_epoch'] !== ChrdkSiteRewardLedger::CURRENCY_EPOCH) {
            throw new RuntimeException('Unsupported reward journal currency or schema');
        }
    }
    private static function number(mixed $value): int {
        if (!is_int($value) && !(is_string($value) && preg_match('/\A(?:0|[1-9][0-9]{0,17})\z/D', $value))) {
            throw new RuntimeException('Invalid delivery number');
        }
        $number = (int)$value;
        if ($number < 0) throw new RuntimeException('Invalid delivery number');
        return $number;
    }
}
