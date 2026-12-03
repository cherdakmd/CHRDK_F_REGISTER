-- Install only by an authorised administrator. Requires NamelessMC 2.2.5 and InnoDB.
-- This state is durable: do not clear it when clearing the NamelessMC cache.
CREATE TABLE IF NOT EXISTS nl2_chrdk_news_state (
    id TINYINT NOT NULL PRIMARY KEY,
    cutoff BIGINT NULL,
    forum_id INT NULL,
    user_id INT NULL,
    username VARCHAR(20) NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS nl2_chrdk_news_items (
    release_id BIGINT NOT NULL PRIMARY KEY,
    topic_id INT NULL
) ENGINE=InnoDB;
