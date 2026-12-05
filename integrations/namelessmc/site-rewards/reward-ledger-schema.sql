-- EXPERIMENTAL schema 3: fresh disposable test databases only. No production migration yet.
-- Claim amounts are hundredths of coins and always carry their currency epoch.
CREATE TABLE nl2_chrdk_sr_metadata (
    id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    schema_version SMALLINT UNSIGNED NOT NULL,
    currency_epoch VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CHECK (id = 1)
) ENGINE=InnoDB;
INSERT INTO nl2_chrdk_sr_metadata (id, schema_version, currency_epoch) VALUES (1, 3, 'coins-v1');
CREATE TABLE nl2_chrdk_sr_accounts (
    site_user_id INT UNSIGNED NOT NULL PRIMARY KEY,
    game_uuid BINARY(16) NOT NULL UNIQUE,
    registration_claimed TINYINT UNSIGNED NOT NULL DEFAULT 0,
    last_claim BIGINT UNSIGNED NULL,
    last_day TINYINT UNSIGNED NOT NULL DEFAULT 0,
    cycle_no INT UNSIGNED NOT NULL DEFAULT 1
) ENGINE=InnoDB;
CREATE TABLE nl2_chrdk_sr_claims (
    claim_id BINARY(16) NOT NULL PRIMARY KEY,
    site_user_id INT UNSIGNED NOT NULL,
    game_uuid BINARY(16) NOT NULL,
    claim_kind VARCHAR(16) CHARACTER SET ascii NOT NULL,
    cycle_no INT UNSIGNED NOT NULL,
    day_no TINYINT UNSIGNED NOT NULL,
    currency_epoch VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount_minor BIGINT UNSIGNED NOT NULL,
    artifact_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    claimed_at BIGINT UNSIGNED NOT NULL,
    KEY owner_claims (site_user_id, claimed_at)
) ENGINE=InnoDB;
-- A task is a durable intent, not proof of payout. No automatic DONE transition.
CREATE TABLE nl2_chrdk_sr_delivery (
    claim_id BINARY(16) NOT NULL,
    component VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (claim_id, component),
    CHECK (component IN ('coin', 'artifact')),
    CHECK (state IN ('PENDING', 'EXECUTING', 'REVIEW'))
) ENGINE=InnoDB;
CREATE TABLE nl2_chrdk_sr_milestones (
    game_uuid BINARY(16) NOT NULL,
    cycle_no INT UNSIGNED NOT NULL,
    day_no TINYINT UNSIGNED NOT NULL,
    claim_id BINARY(16) NOT NULL UNIQUE,
    PRIMARY KEY (game_uuid, cycle_no, day_no)
) ENGINE=InnoDB;
