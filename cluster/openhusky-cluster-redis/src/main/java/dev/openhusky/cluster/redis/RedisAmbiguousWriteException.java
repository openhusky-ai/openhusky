package dev.openhusky.cluster.redis;

import dev.openhusky.core.durable.DurableInfrastructureException;

/**
 * Thrown when a Redis write or Lua write script fails with an ambiguous outcome
 * (e.g., connection reset or timeout after the command may have already executed server-side).
 *
 * <p>Callers MUST NOT transparently replay the write unless the operation is explicitly
 * idempotent via a server-side deduplication token (RFC-031 §2.2).</p>
 */
public final class RedisAmbiguousWriteException extends DurableInfrastructureException {

    public RedisAmbiguousWriteException(String message, Throwable cause) {
        super(message, cause);
    }
}
