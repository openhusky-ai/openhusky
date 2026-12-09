-- OpenHusky Session JDBC Schema (V1 — MySQL 8.0+)

CREATE TABLE IF NOT EXISTS openhusky_sessions (
    session_id            VARCHAR(128) PRIMARY KEY,
    version               INT          NOT NULL DEFAULT 1,
    tenant_id             VARCHAR(128) NOT NULL DEFAULT 'default',
    principal_id          VARCHAR(128) NOT NULL DEFAULT 'anonymous',
    agent_id              VARCHAR(128) NULL,
    session_key           VARCHAR(256) NULL,
    parent_session_id     VARCHAR(128) NULL,
    parent_entry_id       VARCHAR(128) NULL,
    title                 VARCHAR(512) NULL,
    active_leaf_id        VARCHAR(128) NULL,
    active_leaf_seq       BIGINT       NOT NULL DEFAULT 0,
    window_start_entry_id VARCHAR(128) NULL,
    window_start_seq      BIGINT       NOT NULL DEFAULT 0,
    head_snapshot_json    LONGTEXT     NOT NULL,
    entry_count           INT          NOT NULL DEFAULT 0,
    fencing_epoch         BIGINT       NOT NULL DEFAULT 0,
    metadata_json         LONGTEXT     NULL,
    created_at            TIMESTAMP(6) NOT NULL,
    updated_at            TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_sessions_tenant_updated
    ON openhusky_sessions (tenant_id, updated_at DESC);

CREATE INDEX idx_oh_sessions_key
    ON openhusky_sessions (session_key);

CREATE INDEX idx_oh_sessions_parent
    ON openhusky_sessions (parent_session_id);

CREATE TABLE IF NOT EXISTS openhusky_session_entries (
    seq_no          BIGINT       AUTO_INCREMENT PRIMARY KEY,
    entry_id        VARCHAR(128) NOT NULL,
    session_id      VARCHAR(128) NOT NULL,
    parent_id       VARCHAR(128) NULL,
    entry_type      VARCHAR(64)  NOT NULL,
    approval_id     VARCHAR(128) NULL,
    payload_json    LONGTEXT     NOT NULL,
    searchable_text LONGTEXT     NULL,
    created_at      TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_oh_session_entries_sid_eid UNIQUE (session_id, entry_id),
    FOREIGN KEY (session_id) REFERENCES openhusky_sessions (session_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_oh_entries_session_seq
    ON openhusky_session_entries (session_id, seq_no);

CREATE INDEX idx_oh_entries_approval
    ON openhusky_session_entries (approval_id);
