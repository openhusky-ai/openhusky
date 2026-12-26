-- OpenHusky Cluster JDBC Schema (V6 — Resumable Interactions & Optional A2A Durable Binding)
-- Standard SQL compatible with PostgreSQL 13+ and H2 (PostgreSQL/MySQL modes).
-- For MySQL 8+, see mysql/V6__openhusky_turn_interactions.sql.

CREATE TABLE IF NOT EXISTS openhusky_turn_interactions (
    interaction_id             VARCHAR(96)  PRIMARY KEY,
    turn_id                    VARCHAR(96)  NOT NULL,
    execution_incarnation      VARCHAR(64)  NOT NULL,
    assistant_message_entry_id VARCHAR(128) NOT NULL,
    tool_call_id               VARCHAR(128) NOT NULL,
    kind                       VARCHAR(16)  NOT NULL,
    version                    INT          NOT NULL DEFAULT 1,
    plan_json                  TEXT         NOT NULL,
    adapter_id                 VARCHAR(128),
    policy_fingerprint         VARCHAR(128),
    active_profile_id          VARCHAR(128),
    state                      VARCHAR(16)  NOT NULL,
    dispatch_state             VARCHAR(16)  NOT NULL,
    next_dispatch_at           TIMESTAMP,
    attempts                   INT          NOT NULL DEFAULT 0,
    claim_token                VARCHAR(96),
    claim_until                TIMESTAMP,
    actor_id                   VARCHAR(255),
    request_id                 VARCHAR(128),
    payload_digest             VARCHAR(64),
    result_json                TEXT,
    reason_code                VARCHAR(64),
    created_at                 TIMESTAMP    NOT NULL,
    expires_at                 TIMESTAMP    NOT NULL,
    resolved_at                TIMESTAMP,
    CONSTRAINT uq_openhusky_turn_interactions_inv
        UNIQUE (turn_id, execution_incarnation, assistant_message_entry_id, tool_call_id),
    CONSTRAINT fk_openhusky_turn_interactions_turn
        FOREIGN KEY (turn_id) REFERENCES openhusky_turns (turn_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_openhusky_turn_interactions_turn_state
    ON openhusky_turn_interactions (turn_id, execution_incarnation, state);

CREATE INDEX IF NOT EXISTS idx_openhusky_turn_interactions_expires
    ON openhusky_turn_interactions (state, expires_at);

CREATE INDEX IF NOT EXISTS idx_openhusky_turn_interactions_dispatch
    ON openhusky_turn_interactions (state, dispatch_state, next_dispatch_at);

-- Optional A2A durable task binding (RFC-033 §6.3); NULL indicates a legacy Direct task.
ALTER TABLE openhusky_a2a_tasks ADD COLUMN durable_incarnation VARCHAR(64);
