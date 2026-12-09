-- OpenHusky Cluster JDBC Schema (V3 — Cross-Pod Autonomous Wakeup Counters — MySQL 8.0+)

CREATE TABLE IF NOT EXISTS openhusky_session_wakeup_counters (
    session_id       VARCHAR(128) PRIMARY KEY,
    autonomous_count INT          NOT NULL DEFAULT 0,
    updated_at       TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
