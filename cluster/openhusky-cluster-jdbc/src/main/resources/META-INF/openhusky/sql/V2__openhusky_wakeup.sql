-- OpenHusky Cluster JDBC Schema (V2 — Async Background Subagents & Durable Scheduled Wakeup)
-- Standard SQL compatible with PostgreSQL 13+ and H2 (native / PostgreSQL / MySQL modes).
-- For MySQL 8+, replace `TEXT` with `LONGTEXT`, `TIMESTAMP` with `TIMESTAMP(6)`,
-- and omit `IF NOT EXISTS` on `CREATE INDEX`.

-- 1. Durable background subagent task state (RFC-018 §3.2)
CREATE TABLE IF NOT EXISTS openhusky_background_tasks (
    task_id             VARCHAR(128) PRIMARY KEY,
    parent_session_id   VARCHAR(128) NOT NULL,
    child_session_id    VARCHAR(128) NOT NULL,
    subagent_name       VARCHAR(128) NOT NULL,
    tenant_id           VARCHAR(128),
    principal_id        VARCHAR(128),
    prompt              TEXT         NOT NULL,
    status              VARCHAR(32)  NOT NULL,
    delivery_mode       VARCHAR(32)  NOT NULL,
    parent_close_policy VARCHAR(32)  NOT NULL,
    result_text         TEXT,
    error_message       TEXT,
    details_json        TEXT,
    owner_instance_id   VARCHAR(128),
    heartbeat_at        TIMESTAMP    NOT NULL,
    created_at          TIMESTAMP    NOT NULL,
    updated_at          TIMESTAMP    NOT NULL,
    completed_at        TIMESTAMP,
    delegation_depth    INT          NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_openhusky_bg_tasks_parent
    ON openhusky_background_tasks (parent_session_id, created_at);

CREATE INDEX IF NOT EXISTS idx_openhusky_bg_tasks_status_hb
    ON openhusky_background_tasks (status, heartbeat_at);

-- 2. Durable scheduled wakeups with active-only dedupKey uniqueness (RFC-019 §4.4)
CREATE TABLE IF NOT EXISTS openhusky_schedules (
    schedule_id             VARCHAR(128) PRIMARY KEY,
    session_id              VARCHAR(128) NOT NULL,
    tenant_id               VARCHAR(128),
    principal_id            VARCHAR(128),
    kind                    VARCHAR(32)  NOT NULL,
    cron_expression         VARCHAR(128),
    interval_seconds        BIGINT,
    timezone                VARCHAR(64)  NOT NULL DEFAULT 'UTC',
    prompt                  TEXT         NOT NULL,
    delivery_mode           VARCHAR(32)  NOT NULL,
    overlap_policy          VARCHAR(32)  NOT NULL,
    quiet_on_no_action      BOOLEAN      NOT NULL DEFAULT FALSE,
    discard_on_abort        BOOLEAN      NOT NULL DEFAULT FALSE,
    cancel_condition_type   VARCHAR(32)  NOT NULL DEFAULT 'NONE',
    cancel_condition_target VARCHAR(128),
    status                  VARCHAR(32)  NOT NULL,
    next_run_at             TIMESTAMP,
    last_run_at             TIMESTAMP,
    fire_count              INT          NOT NULL DEFAULT 0,
    max_fires               INT          NOT NULL DEFAULT 0,
    expires_at              TIMESTAMP,
    jitter_max_ms           BIGINT       NOT NULL DEFAULT 0,
    consecutive_failures    INT          NOT NULL DEFAULT 0,
    max_failures            INT          NOT NULL DEFAULT 5,
    last_error              TEXT,
    claimed_by              VARCHAR(128),
    claim_expires_at        TIMESTAMP,
    dedup_key               VARCHAR(128),
    active_dedup_key        VARCHAR(128),
    metadata_json           TEXT,
    created_at              TIMESTAMP    NOT NULL,
    updated_at              TIMESTAMP    NOT NULL,
    CONSTRAINT uq_openhusky_schedules_active_dedup UNIQUE (session_id, active_dedup_key)
);

CREATE INDEX IF NOT EXISTS idx_openhusky_schedules_due
    ON openhusky_schedules (status, next_run_at);

CREATE INDEX IF NOT EXISTS idx_openhusky_schedules_session
    ON openhusky_schedules (session_id, status, created_at);

CREATE INDEX IF NOT EXISTS idx_openhusky_schedules_tenant
    ON openhusky_schedules (tenant_id, status);
