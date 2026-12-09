-- OpenHusky Cluster JDBC Schema (V4 — Multi-Pod Artifacts & Long-Term Memory — MySQL 8.0+)

CREATE TABLE IF NOT EXISTS openhusky_artifacts (
    artifact_id      VARCHAR(128) PRIMARY KEY,
    tenant_id        VARCHAR(128) NOT NULL,
    principal_id     VARCHAR(128) NOT NULL,
    session_id       VARCHAR(128) NOT NULL,
    visibility       VARCHAR(16)  NOT NULL,
    idempotency_key  VARCHAR(191) NULL,
    name             VARCHAR(255) NOT NULL,
    content_type     VARCHAR(128) NOT NULL,
    byte_size        BIGINT       NOT NULL,
    sha256           VARCHAR(64)  NULL,
    attributes_json  LONGTEXT     NULL,
    content_bytes    LONGBLOB     NOT NULL,
    created_at       TIMESTAMP(6) NOT NULL,
    expires_at       TIMESTAMP(6) NULL,
    CONSTRAINT uq_openhusky_artifacts_idem UNIQUE (tenant_id, principal_id, session_id, visibility, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_openhusky_artifacts_scope
    ON openhusky_artifacts (tenant_id, visibility, principal_id, session_id, created_at DESC);

CREATE INDEX idx_openhusky_artifacts_expires
    ON openhusky_artifacts (expires_at);

CREATE TABLE IF NOT EXISTS openhusky_memories (
    memory_id        VARCHAR(128)  PRIMARY KEY,
    tenant_id        VARCHAR(128)  NOT NULL,
    principal_id     VARCHAR(128)  NOT NULL,
    agent_id         VARCHAR(128)  NOT NULL,
    namespace        VARCHAR(64)   NOT NULL,
    memory_key       VARCHAR(128)  NOT NULL,
    content          LONGTEXT      NOT NULL,
    tags_json        LONGTEXT      NULL,
    tags_search      VARCHAR(1024) NOT NULL DEFAULT '',
    metadata_json    LONGTEXT      NULL,
    created_at       TIMESTAMP(6)  NOT NULL,
    updated_at       TIMESTAMP(6)  NOT NULL,
    expires_at       TIMESTAMP(6)  NULL,
    CONSTRAINT uq_openhusky_memories_scope_key UNIQUE (tenant_id, principal_id, agent_id, namespace, memory_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_openhusky_memories_scope_upd
    ON openhusky_memories (tenant_id, principal_id, agent_id, namespace, updated_at DESC);

CREATE INDEX idx_openhusky_memories_principal
    ON openhusky_memories (tenant_id, principal_id);

CREATE INDEX idx_openhusky_memories_expires
    ON openhusky_memories (expires_at);
