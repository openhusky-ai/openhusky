-- OpenHusky Cluster JDBC Schema (V3 — Async Background Subagents, Durable Scheduled Wakeup, Counters & Quota Locks — MySQL 8.0+)

-- 1. Durable background subagent task state (RFC-018 §3.2)
CREATE TABLE IF NOT EXISTS openhusky_background_tasks (
    task_id             VARCHAR(128) PRIMARY KEY,
    parent_session_id   VARCHAR(128) NOT NULL,
    child_session_id    VARCHAR(128) NOT NULL,
    subagent_name       VARCHAR(128) NOT NULL,
    tenant_id           VARCHAR(128) NULL,
    principal_id        VARCHAR(128) NULL,
    prompt              LONGTEXT     NOT NULL,
    status              VARCHAR(32)  NOT NULL,
    delivery_mode       VARCHAR(32)  NOT NULL,
    parent_close_policy VARCHAR(32)  NOT NULL,
    result_text         LONGTEXT     NULL,
    error_message       LONGTEXT     NULL,
    details_json        LONGTEXT     NULL,
    owner_instance_id   VARCHAR(128) NULL,
    heartbeat_at        TIMESTAMP(6) NOT NULL,
    created_at          TIMESTAMP(6) NOT NULL,
    updated_at          TIMESTAMP(6) NOT NULL,
    completed_at        TIMESTAMP(6) NULL,
    delegation_depth    INT          NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX idx_openhusky_bg_tasks_parent
    ON openhusky_background_tasks (parent_session_id, created_at);

CREATE INDEX idx_openhusky_bg_tasks_status_hb
    ON openhusky_background_tasks (status, heartbeat_at);

-- 2. Durable scheduled wakeups with active-only dedupKey uniqueness (RFC-019 §4.4)
CREATE TABLE IF NOT EXISTS openhusky_schedules (
    schedule_id             VARCHAR(128) PRIMARY KEY,
    session_id              VARCHAR(128) NOT NULL,
    tenant_id               VARCHAR(128) NULL,
    principal_id            VARCHAR(128) NULL,
    kind                    VARCHAR(32)  NOT NULL,
    cron_expression         VARCHAR(128) NULL,
    interval_seconds        BIGINT       NULL,
    timezone                VARCHAR(64)  NOT NULL DEFAULT 'UTC',
    prompt                  LONGTEXT     NOT NULL,
    delivery_mode           VARCHAR(32)  NOT NULL,
    overlap_policy          VARCHAR(32)  NOT NULL,
    quiet_on_no_action      BOOLEAN      NOT NULL DEFAULT FALSE,
    discard_on_abort        BOOLEAN      NOT NULL DEFAULT FALSE,
    cancel_condition_type   VARCHAR(32)  NOT NULL DEFAULT 'NONE',
    cancel_condition_target VARCHAR(128) NULL,
    status                  VARCHAR(32)  NOT NULL,
    next_run_at             TIMESTAMP(6) NULL,
    last_run_at             TIMESTAMP(6) NULL,
    fire_count              INT          NOT NULL DEFAULT 0,
    max_fires               INT          NOT NULL DEFAULT 0,
    expires_at              TIMESTAMP(6) NULL,
    jitter_max_ms           BIGINT       NOT NULL DEFAULT 0,
    consecutive_failures    INT          NOT NULL DEFAULT 0,
    max_failures            INT          NOT NULL DEFAULT 5,
    last_error              LONGTEXT     NULL,
    claimed_by              VARCHAR(128) NULL,
    claim_expires_at        TIMESTAMP(6) NULL,
    dedup_key               VARCHAR(128) NULL,
    active_dedup_key        VARCHAR(128) NULL,
    metadata_json           LONGTEXT     NULL,
    created_at              TIMESTAMP(6) NOT NULL,
    updated_at              TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_openhusky_schedules_active_dedup UNIQUE (session_id, active_dedup_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE INDEX idx_openhusky_schedules_due
    ON openhusky_schedules (status, next_run_at);

CREATE INDEX idx_openhusky_schedules_session
    ON openhusky_schedules (session_id, status, created_at);

CREATE INDEX idx_openhusky_schedules_tenant
    ON openhusky_schedules (tenant_id, status);

-- 3. Cross-pod autonomous wakeup circuit-breaker counters
CREATE TABLE IF NOT EXISTS openhusky_session_wakeup_counters (
    session_id       VARCHAR(128) PRIMARY KEY,
    autonomous_count INT          NOT NULL DEFAULT 0,
    updated_at       TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 4. Per-tenant / per-session schedule quota serialization locks
CREATE TABLE IF NOT EXISTS openhusky_schedule_quota_locks (
    scope_type VARCHAR(16)  NOT NULL,
    scope_key  VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (scope_type, scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
