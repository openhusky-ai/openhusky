-- OpenHusky Cluster JDBC Schema (V3 — Cross-Pod Autonomous Wakeup Counters — PostgreSQL 13+)

CREATE TABLE IF NOT EXISTS openhusky_session_wakeup_counters (
    session_id       VARCHAR(128) PRIMARY KEY,
    autonomous_count INT          NOT NULL DEFAULT 0,
    updated_at       TIMESTAMP    NOT NULL
);
