-- OpenHusky Cluster JDBC Schema (V1 — MySQL 8.0+)

-- 1. Distributed active-run leases with strictly monotonic fencing token
CREATE TABLE IF NOT EXISTS openhusky_session_leases (
    session_id    VARCHAR(128) PRIMARY KEY,
    owner_id      VARCHAR(128) NOT NULL,
    operation     VARCHAR(64)  NOT NULL,
    fencing_token BIGINT       NOT NULL,
    expires_at    TIMESTAMP(6) NOT NULL,
    updated_at    TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_leases_owner
    ON openhusky_session_leases (owner_id);

-- 2. Durable cross-pod control inbox (ABORT / STEER / FOLLOW_UP / INJECT)
CREATE TABLE IF NOT EXISTS openhusky_control_commands (
    seq_no       BIGINT       AUTO_INCREMENT PRIMARY KEY,
    command_id   VARCHAR(128) NOT NULL UNIQUE,
    session_id   VARCHAR(128) NOT NULL,
    run_id       VARCHAR(128) NULL,
    command_type VARCHAR(32)  NOT NULL,
    actor_id     VARCHAR(128) NULL,
    payload_json LONGTEXT     NULL,
    claimed_at   TIMESTAMP(6) NULL,
    created_at   TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_ctrl_session_unclaimed
    ON openhusky_control_commands (session_id, command_type, seq_no);

-- 3. Exactly-once approval claim guard (prevents double-click replay across pods)
CREATE TABLE IF NOT EXISTS openhusky_approval_claims (
    approval_id VARCHAR(128) PRIMARY KEY,
    session_id  VARCHAR(128) NOT NULL,
    claimed_by  VARCHAR(128) NOT NULL,
    claimed_at  TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. Run stream metadata (sequence counter, trimming watermark, terminal state, thread mapping)
CREATE TABLE IF NOT EXISTS openhusky_run_streams (
    run_id              VARCHAR(128) PRIMARY KEY,
    thread_id           VARCHAR(128) NULL,
    last_seq            BIGINT       NOT NULL DEFAULT 0,
    trimmed_through_seq BIGINT       NOT NULL DEFAULT 0,
    is_terminal         BOOLEAN      NOT NULL DEFAULT FALSE,
    terminal_at         TIMESTAMP(6) NULL,
    created_at          TIMESTAMP(6) NOT NULL,
    updated_at          TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_run_streams_thread
    ON openhusky_run_streams (thread_id, is_terminal, updated_at DESC);

CREATE INDEX idx_oh_run_streams_terminal
    ON openhusky_run_streams (is_terminal, terminal_at);

-- 5. Resumable AG-UI SSE event log (short-TTL retention, pruned periodically)
CREATE TABLE IF NOT EXISTS openhusky_run_events (
    run_id       VARCHAR(128) NOT NULL,
    seq_id       BIGINT       NOT NULL,
    event_type   VARCHAR(64)  NOT NULL,
    payload_json LONGTEXT     NOT NULL,
    is_terminal  BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (run_id, seq_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_run_events_created
    ON openhusky_run_events (created_at);

-- 6. Distributed A2A task store (optional, used by JdbcA2aTaskStore for stateless multi-pod A2A servers)
CREATE TABLE IF NOT EXISTS openhusky_a2a_tasks (
    task_id              VARCHAR(128) PRIMARY KEY,
    context_id           VARCHAR(128) NOT NULL,
    state                VARCHAR(32)  NOT NULL,
    owner_principal_json LONGTEXT     NULL,
    task_json            LONGTEXT     NOT NULL,
    created_at           TIMESTAMP(6) NOT NULL,
    updated_at           TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_a2a_tasks_context
    ON openhusky_a2a_tasks (context_id, updated_at DESC);
