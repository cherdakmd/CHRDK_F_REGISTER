<?php
declare(strict_types=1);

/** Bounded, non-blocking cache. The caller supplies the fixed-host loader and validator. */
final class ChrdkSkinCache {
    private const MAX_ENTRIES = 256;
    private const NEGATIVE_TTL = 60;
    private const FETCH_INTERVAL = 1.0;
    private string $dir;
    private $clock;
    private int $maxEntries;

    public function __construct(string $dir, ?callable $clock = null, int $maxEntries = self::MAX_ENTRIES) {
        $this->dir = $dir;
        $this->clock = $clock ?? static fn(): float => microtime(true);
        $this->maxEntries = max(1, min(self::MAX_ENTRIES, $maxEntries));
    }

    public function cached(string $hash, callable $valid): ?string {
        if (!preg_match('/\A[a-f0-9]{32,64}\z/D', $hash) || !is_dir($this->dir) || is_link($this->dir)) return null;
        return $this->read($this->dir . '/' . $hash . '.png.cache', $valid);
    }

    public function get(string $hash, callable $valid, callable $load, ?string &$status = null): ?string {
        // Retry denotes only short-lived lock/rate contention, not a failed origin.
        $status = 'error';
        if (!preg_match('/\A[a-f0-9]{32,64}\z/D', $hash)) return null;
        if ((!is_dir($this->dir) && !@mkdir($this->dir, 0750)) || is_link($this->dir)) return null;
        $path = $this->dir . '/' . $hash . '.png.cache';
        $cached = $this->read($path, $valid);
        if ($cached !== null) { $status = 'ok'; return $cached; }
        $lockPath = $this->dir . '/fetch.lock.cache';
        if (is_link($lockPath)) return null;
        $lock = @fopen($lockPath, 'c');
        if (!$lock) return null;
        if (!flock($lock, LOCK_EX | LOCK_NB)) { fclose($lock); $status = 'retry'; return null; }
        try {
            $cached = $this->read($path, $valid);
            if ($cached !== null) { $status = 'ok'; return $cached; }
            $now = ($this->clock)();
            $miss = $this->dir . '/' . $hash . '.miss.cache';
            $lastMiss = !is_link($miss) && is_file($miss) ? @file_get_contents($miss) : false;
            if (is_string($lastMiss) && is_numeric($lastMiss) && (float)$lastMiss > $now - self::NEGATIVE_TTL) return null;
            $gate = $this->dir . '/last-fetch.cache';
            if (is_link($gate)) return null;
            $last = is_file($gate) ? @file_get_contents($gate) : false;
            if (is_string($last) && is_numeric($last) && (float)$last > $now - self::FETCH_INTERVAL) { $status = 'retry'; return null; }
            if (@file_put_contents($gate, (string)$now, LOCK_EX) === false) return null;
            $data = $load($hash);
            if (!is_string($data) || !$valid($data)) {
                if ($this->makeRoom('miss')) $this->write($miss, (string)$now);
                return null;
            }
            // Return a validated image even if the optional write fails.
            if ($this->makeRoom('png')) $this->write($path, $data);
            if (!is_link($miss)) @unlink($miss);
            $status = 'ok';
            return $data;
        } finally {
            flock($lock, LOCK_UN); fclose($lock);
        }
    }

    private function read(string $path, callable $valid): ?string {
        if (is_link($path) || !is_file($path)) return null;
        $size = @filesize($path);
        if (!is_int($size) || $size > 131072) return null;
        $data = @file_get_contents($path);
        return is_string($data) && $valid($data) ? $data : null;
    }

    private function makeRoom(string $kind): bool {
        $files = [];
        foreach (glob($this->dir . '/*.' . $kind . '.cache') ?: [] as $file) {
            if (is_link($file) || !is_file($file) || !preg_match('/\A[a-f0-9]{32,64}\.' . $kind . '\.cache\z/D', basename($file))) continue;
            $files[$file] = @filemtime($file) ?: 0;
        }
        asort($files, SORT_NUMERIC);
        while (count($files) >= $this->maxEntries) {
            $file = array_key_first($files);
            if (!@unlink($file)) return false;
            unset($files[$file]);
        }
        return true;
    }

    private function write(string $path, string $data): void {
        if (is_link($path)) return;
        $temp = $this->dir . '/write.tmp.cache';
        if (is_link($temp)) return;
        if (@file_put_contents($temp, $data, LOCK_EX) === strlen($data)) @rename($temp, $path);
        @unlink($temp);
    }
}
