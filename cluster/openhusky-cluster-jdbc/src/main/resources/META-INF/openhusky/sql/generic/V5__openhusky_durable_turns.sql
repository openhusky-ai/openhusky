-- OpenHusky Cluster JDBC Schema (V5 — Durable Turn Runtime, Tool Execution Journal & Unified Approvals)
-- Standard SQL compatible with PostgreSQL 13+ and H2 (PostgreSQL/MySQL modes).
-- For MySQL 8+, see mysql/V5__openhusky_durable_turns.sql.

CREATE TABLE IF NOT EXISTS openhusky_tenant_quotas (
    tenant_id         VARCHAR(255) PRIMARY KEY,
    updated_at        TIMESTAMP NOT NULL
);

-- 1. Per-Session Durable Queue Anchor (reserved logical head, FIFO seq_no, session mode, quarantine)
CREATE TABLE IF NOT EXISTS openhusky_durable_session_queues (
    session_id        VARCHAR(128) PRIMARY KEY,
    owner_tenant_id   VARCHAR(255),
    owner_principal_id VARCHAR(255),
    active_turn_id    VARCHAR(96),
    next_seq_no       BIGINT       NOT NULL DEFAULT 1,
    durable_mode      BOOLEAN      NOT NULL DEFAULT TRUE,
    quarantined       BOOLEAN      NOT NULL DEFAULT FALSE,
    quarantine_reason TEXT,
    updated_at        TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_durable_queues_active
    ON openhusky_durable_session_queues (quarantined, active_turn_id);

-- 2. Durable Turn Queue, Ownership & Continuation Checkpoints
CREATE TABLE IF NOT EXISTS openhusky_turns (
    turn_id                   VARCHAR(96)      PRIMARY KEY,
    execution_incarnation     VARCHAR(64)      NOT NULL,
    session_id                VARCHAR(128)     NOT NULL,
    seq_no                    BIGINT           NOT NULL,
    tenant_id                 VARCHAR(128),
    principal_id              VARCHAR(128),
    idempotency_key           VARCHAR(128),
    payload_digest            VARCHAR(64)      NOT NULL,
    status                    VARCHAR(32)      NOT NULL,
    continuation_phase        VARCHAR(32)      NOT NULL,
    input_json                TEXT             NOT NULL,
    source                    VARCHAR(64)      NOT NULL DEFAULT 'USER_PROMPT',
    model_id                  VARCHAR(128),
    provider_id               VARCHAR(128),
    profile_id                VARCHAR(128),
    metadata_json             TEXT,
    checkpoint_json           TEXT,
    execution_generation      BIGINT           NOT NULL DEFAULT 0,
    recovery_attempts         INT              NOT NULL DEFAULT 0,
    max_attempts              INT              NOT NULL DEFAULT 3,
    yield_count               INT              NOT NULL DEFAULT 0,
    max_yields                INT              NOT NULL DEFAULT 5,
    turn_index                INT              NOT NULL DEFAULT 1,
    total_steps               INT              NOT NULL DEFAULT 0,
    step_in_turn              INT              NOT NULL DEFAULT 0,
    active_step_in_progress   BOOLEAN          NOT NULL DEFAULT FALSE,
    handoff_count             INT              NOT NULL DEFAULT 0,
    active_profile_id         VARCHAR(128),
    last_committed_entry_id   VARCHAR(128),
    active_assistant_entry_id VARCHAR(128),
    active_approval_id        VARCHAR(128),
    unknown_tool_call_id      VARCHAR(128),
    input_tokens              BIGINT           NOT NULL DEFAULT 0,
    output_tokens             BIGINT           NOT NULL DEFAULT 0,
    total_tokens              BIGINT           NOT NULL DEFAULT 0,
    total_cost_usd            DOUBLE PRECISION NOT NULL DEFAULT 0,
    deadline_at               TIMESTAMP,
    owner_instance_id         VARCHAR(128),
    lease_fencing_token       BIGINT           NOT NULL DEFAULT 0,
    lease_heartbeat_at        TIMESTAMP,
    next_attempt_at           TIMESTAMP        NOT NULL,
    cancel_requested          BOOLEAN          NOT NULL DEFAULT FALSE,
    cancel_reason             TEXT,
    termination_reason        VARCHAR(64),
    final_output_text         TEXT,
    error_code                VARCHAR(64),
    error_message             TEXT,
    created_at                TIMESTAMP        NOT NULL,
    updated_at                TIMESTAMP        NOT NULL,
    started_at                TIMESTAMP,
    completed_at              TIMESTAMP,
    CONSTRAINT uq_openhusky_turns_session_seq UNIQUE (session_id, seq_no),
    CONSTRAINT uq_openhusky_turns_idem UNIQUE (session_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_queued_due
    ON openhusky_turns (status, next_attempt_at, session_id, seq_no);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_session_status_seq
    ON openhusky_turns (session_id, status, seq_no);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_running_hb
    ON openhusky_turns (status, lease_heartbeat_at);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_tenant_status
    ON openhusky_turns (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_terminal_cleanup
    ON openhusky_turns (status, completed_at);

-- 3. Per-Tool Write-Ahead Execution Journal
CREATE TABLE IF NOT EXISTS openhusky_turn_tool_executions (
    turn_id                    VARCHAR(96)  NOT NULL,
    assistant_message_entry_id VARCHAR(128) NOT NULL,
    tool_call_id               VARCHAR(128) NOT NULL,
    step_index                 INT          NOT NULL,
    tool_name                  VARCHAR(128) NOT NULL,
    approval_id                VARCHAR(128),
    effective_arguments_json   TEXT,
    effective_args_digest      VARCHAR(64)  NOT NULL,
    durable_idempotency_key    VARCHAR(128) NOT NULL,
    recovery_policy_snapshot   VARCHAR(32)  NOT NULL,
    status                     VARCHAR(32)  NOT NULL,
    execution_generation       BIGINT       NOT NULL,
    lease_fencing_token        BIGINT       NOT NULL,
    state_patch_entry_id       VARCHAR(128),
    state_patch_applied        BOOLEAN      NOT NULL DEFAULT FALSE,
    result_payload_json        TEXT,
    created_at                 TIMESTAMP    NOT NULL,
    updated_at                 TIMESTAMP    NOT NULL,
    PRIMARY KEY (turn_id, assistant_message_entry_id, tool_call_id)
);

-- 4. Unified Durable HITL Approval Decisions (supersedes bare openhusky_approval_claims)
CREATE TABLE IF NOT EXISTS openhusky_approvals (
    approval_id             VARCHAR(128) PRIMARY KEY,
    session_id              VARCHAR(128) NOT NULL,
    turn_id                 VARCHAR(96),
    decision_kind           VARCHAR(16)  NOT NULL,
    reason                  TEXT,
    modified_arguments_json TEXT,
    grant_scope             VARCHAR(32)  NOT NULL DEFAULT 'ONCE',
    actor_principal_id      VARCHAR(128) NOT NULL,
    policy_fingerprint      VARCHAR(128),
    applied_entry_id        VARCHAR(128),
    decided_at              TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_approvals_turn
    ON openhusky_approvals (turn_id, approval_id);

-- 5. Immutable Reconciliation Audit Log
CREATE TABLE IF NOT EXISTS openhusky_turn_reconciliation_audit (
    audit_id                   BIGINT       GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    turn_id                    VARCHAR(96)  NOT NULL,
    assistant_message_entry_id VARCHAR(128) NOT NULL,
    tool_call_id               VARCHAR(128) NOT NULL,
    resolution_type            VARCHAR(32)  NOT NULL,
    operator_principal_id      VARCHAR(128) NOT NULL,
    audit_reason               TEXT         NOT NULL,
    created_at                 TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_turn_recon_audit_turn
    ON openhusky_turn_reconciliation_audit (turn_id, created_at);

-- 6. Single-Sequence V5 Upgrades to V2 Tables
DROP TABLE IF EXISTS openhusky_approval_claims;

ALTER TABLE openhusky_schedules ADD COLUMN occurrence_at TIMESTAMP;

ALTER TABLE openhusky_control_commands ADD COLUMN target_turn_id     VARCHAR(96);
ALTER TABLE openhusky_control_commands ADD COLUMN target_incarnation VARCHAR(64);
ALTER TABLE openhusky_control_commands ADD COLUMN claim_state        VARCHAR(16) NOT NULL DEFAULT 'PENDING';
ALTER TABLE openhusky_control_commands ADD COLUMN claimed_generation BIGINT;
UPDATE openhusky_control_commands SET claim_state = 'COMMITTED' WHERE claimed_at IS NOT NULL;

ALTER TABLE openhusky_run_streams ADD COLUMN incarnation       VARCHAR(64);
ALTER TABLE openhusky_run_streams ADD COLUMN writer_generation BIGINT NOT NULL DEFAULT 0;
ALTER TABLE openhusky_run_streams ADD COLUMN open_spans_json   TEXT;

CREATE INDEX IF NOT EXISTS idx_openhusky_ctrl_turn_state
    ON openhusky_control_commands (session_id, target_turn_id, claim_state, seq_no);

CREATE INDEX IF NOT EXISTS idx_oh_run_streams_stale
    ON openhusky_run_streams (is_terminal, updated_at);
