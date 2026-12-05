<?php
declare(strict_types=1);

/**
 * Experimental offline comparison of caller-supplied snapshots. No DB access,
 * locking, bank calls, state transitions, or authorization to pay. COMPLETE,
 * mutually consistent snapshots and exclusive ownership of the journal AND
 * dedicated bank source throughout comparison and any future use are external
 * preconditions. Null means unavailable, never an empty snapshot.
 *
 * Proposed bank receipt key: claim_id hex formatted as a lowercase UUID string.
 * The dedicated source/lineage is not registered or verified by this class.
 */
final class ChrdkSiteRewardCoinReconciliation {
    public const CLEAN = 'clean';
    public const REVIEW = 'review';
    public const CONFLICT = 'conflict';
    public const UNAVAILABLE = 'unavailable';
    private const MAX_MINOR = 100000000000;

    /**
     * Normalized list rows (all identifiers lowercase):
     * claims: claim_id and game_uuid as 32 hex chars; currency_epoch, int
     * amount_minor and nullable artifact_id. tasks: claim_id, component, state.
     * receipts: game_uuid as 32 hex chars, key as hyphenated UUID, int amount_minor.
     *
     * CLEAN only means supplied rows agree; even CLEAN cannot authorize payment.
     * EXECUTING/REVIEW coin tasks always require manual review, whether or not
     * a matching receipt exists. Artifact states are not delivery evidence and
     * are not reconciled against the bank.
     */
    public static function inspect(mixed $claims, mixed $tasks, mixed $receipts): string {
        if ($claims === null || $tasks === null || $receipts === null) return self::UNAVAILABLE;
        if (PHP_INT_SIZE < 8 || !is_array($claims) || !array_is_list($claims)
            || !is_array($tasks) || !array_is_list($tasks) || !is_array($receipts) || !array_is_list($receipts)) return self::CONFLICT;
        $byId = []; $states = [];
        foreach ($claims as $claim) {
            if (!self::fields($claim, ['claim_id','game_uuid','currency_epoch','amount_minor','artifact_id'])
                || !self::hexId($claim['claim_id']) || !self::hexId($claim['game_uuid'])
                || $claim['currency_epoch'] !== 'coins-v1' || !self::amount($claim['amount_minor'])
                || ($claim['artifact_id'] !== null && (!is_string($claim['artifact_id'])
                    || !preg_match('/\A[a-z0-9][a-z0-9_-]{0,63}\z/D', $claim['artifact_id'])))) return self::CONFLICT;
            $id = 'c' . $claim['claim_id'];
            if (isset($byId[$id])) return self::CONFLICT;
            $byId[$id] = $claim;
        }
        foreach ($tasks as $task) {
            if (!self::fields($task, ['claim_id','component','state']) || !self::hexId($task['claim_id'])
                || !in_array($task['component'], ['coin','artifact'], true)
                || !in_array($task['state'], ['PENDING','EXECUTING','REVIEW'], true)) return self::CONFLICT;
            $id = 'c' . $task['claim_id']; $component = $task['component'];
            if (!isset($byId[$id]) || isset($states[$id][$component])
                || ($component === 'artifact' && $byId[$id]['artifact_id'] === null)) return self::CONFLICT;
            $states[$id][$component] = $task['state'];
        }
        $review = false;
        foreach ($byId as $id => $claim) {
            if (!isset($states[$id]['coin']) || ($claim['artifact_id'] !== null && !isset($states[$id]['artifact']))) return self::CONFLICT;
            if ($states[$id]['coin'] !== 'PENDING') $review = true;
        }
        $seen = [];
        foreach ($receipts as $receipt) {
            if (!self::fields($receipt, ['game_uuid','key','amount_minor']) || !self::hexId($receipt['game_uuid'])
                || !is_string($receipt['key']) || !preg_match('/\A[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\z/D', $receipt['key'])
                || !self::amount($receipt['amount_minor'])) return self::CONFLICT;
            $id = 'c' . str_replace('-', '', $receipt['key']);
            if (isset($seen[$id]) || !isset($byId[$id]) || $states[$id]['coin'] === 'PENDING'
                || $receipt['game_uuid'] !== $byId[$id]['game_uuid']
                || $receipt['amount_minor'] !== $byId[$id]['amount_minor']) return self::CONFLICT;
            $seen[$id] = true;
        }
        return $review ? self::REVIEW : self::CLEAN;
    }
    private static function fields(mixed $row, array $fields): bool {
        if (!is_array($row) || count($row) !== count($fields)) return false;
        foreach ($fields as $field) if (!array_key_exists($field, $row)) return false;
        return true;
    }
    private static function hexId(mixed $id): bool {
        return is_string($id) && preg_match('/\A[0-9a-f]{32}\z/D', $id) === 1;
    }
    private static function amount(mixed $amount): bool {
        return is_int($amount) && $amount > 0 && $amount <= self::MAX_MINOR;
    }
}
