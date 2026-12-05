<?php
declare(strict_types=1);
require_once __DIR__ . '/RewardLedger.php';

/**
 * EXPERIMENTAL: bounded, read-only MySQL/InnoDB journal snapshot, NOT a payout
 * authorization or cross-system lock. Caller supplies a dedicated connection.
 * All three schema-3 tables MUST be InnoDB, unmodified by DDL during the read.
 * A trustworthy caller must separately guarantee completeness and provenance,
 * and exclude all writers/restores across BOTH systems before relying on this
 * result and until any dependent action completes. This method does not do so.
 */
final class ChrdkSiteRewardJournalSnapshot {
    private const MAX_CLAIMS = 10000;
    private const MAX_MINOR = 100000000000;

    /** @return array{claims: array, tasks: array} No partial results on error. */
    public static function read(PDO $pdo, int $maxClaims): array {
        if (PHP_INT_SIZE < 8 || $maxClaims < 1 || $maxClaims > self::MAX_CLAIMS
            || $pdo->inTransaction() || $pdo->getAttribute(PDO::ATTR_DRIVER_NAME) !== 'mysql'
            || (int)$pdo->getAttribute(PDO::ATTR_ERRMODE) !== PDO::ERRMODE_EXCEPTION) {
            throw new InvalidArgumentException('Invalid snapshot connection or limit');
        }
        // A dedicated auto-commit connection prevents accidental reuse of a
        // caller's transaction or modifications to the caller's transaction.
        if ((int)$pdo->query('SELECT @@session.autocommit')->fetchColumn() !== 1) throw new InvalidArgumentException('Autocommit required');
        // MySQL MVCC cannot make a cross-table snapshot of non-InnoDB tables.
        // The dedicated connection must not contain shadowing temporary tables;
        // schema/engine DDL must be excluded externally for the entire read.
        $engines = $pdo->query("SELECT TABLE_NAME, ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('nl2_chrdk_sr_metadata','nl2_chrdk_sr_claims','nl2_chrdk_sr_delivery')")->fetchAll(PDO::FETCH_ASSOC);
        $found=[];
        foreach ($engines as $row) {
            if (!isset($row['TABLE_NAME'], $row['ENGINE']) || $row['ENGINE'] !== 'InnoDB' || isset($found[$row['TABLE_NAME']])) throw new RuntimeException('Unsupported journal engine');
            $found[$row['TABLE_NAME']]=true;
        }
        if (count($found) !== 3 || !isset($found['nl2_chrdk_sr_metadata'], $found['nl2_chrdk_sr_claims'], $found['nl2_chrdk_sr_delivery'])) throw new RuntimeException('Journal tables unavailable');
        $pdo->exec('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY');
        $pdo->beginTransaction();
        try {
            // First consistent read fixes the InnoDB MVCC view for all tables.
            $rows = $pdo->query('SELECT schema_version, currency_epoch FROM nl2_chrdk_sr_metadata WHERE id=1')->fetchAll(PDO::FETCH_ASSOC);
            if (count($rows) !== 1 || self::number($rows[0]['schema_version'], 65535) !== ChrdkSiteRewardLedger::SCHEMA_VERSION
                || $rows[0]['currency_epoch'] !== ChrdkSiteRewardLedger::CURRENCY_EPOCH) throw new RuntimeException('Unsupported journal schema or currency');
            $claimLimit = $maxClaims + 1;
            $taskLimit = $maxClaims * 2 + 1;
            $claims = $pdo->query('SELECT LOWER(HEX(claim_id)) AS claim_id, LOWER(HEX(game_uuid)) AS game_uuid, currency_epoch, amount_minor, artifact_id FROM nl2_chrdk_sr_claims LIMIT ' . $claimLimit)->fetchAll(PDO::FETCH_ASSOC);
            if (count($claims) > $maxClaims) throw new RuntimeException('Snapshot claim limit exceeded');
            foreach ($claims as &$claim) $claim['amount_minor'] = self::number($claim['amount_minor'], self::MAX_MINOR);
            unset($claim);
            $tasks = $pdo->query('SELECT LOWER(HEX(claim_id)) AS claim_id, component, state FROM nl2_chrdk_sr_delivery LIMIT ' . $taskLimit)->fetchAll(PDO::FETCH_ASSOC);
            if (count($tasks) > $maxClaims * 2) throw new RuntimeException('Snapshot task limit exceeded');
            $pdo->commit();
            return ['claims'=>$claims, 'tasks'=>$tasks];
        } catch (Throwable $e) {
            if ($pdo->inTransaction()) $pdo->rollBack();
            throw $e;
        }
    }
    private static function number(mixed $value, int $max): int {
        if (is_int($value)) $number = $value;
        elseif (is_string($value) && preg_match('/\A(?:0|[1-9][0-9]{0,11})\z/D', $value)) $number = (int)$value;
        else throw new RuntimeException('Invalid snapshot number');
        if ($number < 0 || $number > $max) throw new RuntimeException('Snapshot number outside range');
        return $number;
    }
}
