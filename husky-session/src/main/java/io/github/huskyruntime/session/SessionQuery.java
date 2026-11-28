package io.github.huskyruntime.session;

/**
 * Filter and pagination criteria for {@link SessionStore#list(SessionQuery)}.
 */
public record SessionQuery(
        String tenantId,
        String principalId,
        String agentId,
        String sessionKey,
        String textQuery,
        boolean includeForkedChildren,
        int limit,
        int offset
) {
    public static final int DEFAULT_LIMIT = 50;

    public SessionQuery {
        tenantId = normalizeBlank(tenantId);
        principalId = normalizeBlank(principalId);
        agentId = normalizeBlank(agentId);
        sessionKey = normalizeBlank(sessionKey);
        textQuery = normalizeBlank(textQuery);
        if (limit <= 0) {
            limit = DEFAULT_LIMIT;
        }
        if (offset < 0) {
            offset = 0;
        }
    }

    public static SessionQuery all() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    public static final class Builder {
        private String tenantId;
        private String principalId;
        private String agentId;
        private String sessionKey;
        private String textQuery;
        private boolean includeForkedChildren = true;
        private int limit = DEFAULT_LIMIT;
        private int offset = 0;

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder principalId(String principalId) {
            this.principalId = principalId;
            return this;
        }

        public Builder agentId(String agentId) {
            this.agentId = agentId;
            return this;
        }

        public Builder sessionKey(String sessionKey) {
            this.sessionKey = sessionKey;
            return this;
        }

        public Builder textQuery(String textQuery) {
            this.textQuery = textQuery;
            return this;
        }

        public Builder includeForkedChildren(boolean includeForkedChildren) {
            this.includeForkedChildren = includeForkedChildren;
            return this;
        }

        public Builder limit(int limit) {
            this.limit = limit;
            return this;
        }

        public Builder offset(int offset) {
            this.offset = offset;
            return this;
        }

        public SessionQuery build() {
            return new SessionQuery(
                    tenantId,
                    principalId,
                    agentId,
                    sessionKey,
                    textQuery,
                    includeForkedChildren,
                    limit,
                    offset
            );
        }
    }
}
