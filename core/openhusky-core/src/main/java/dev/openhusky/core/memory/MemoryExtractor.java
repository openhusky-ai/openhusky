package dev.openhusky.core.memory;

import dev.openhusky.ai.model.Message;
import dev.openhusky.core.tool.Principal;

import java.util.List;
import java.util.Objects;

/**
 * Application-supplied extractor invoked asynchronously by {@link AsyncMemoryIngestionListener}
 * after turns complete or context compaction occurs.
 */
@FunctionalInterface
public interface MemoryExtractor {

    List<MemoryPutRequest> extract(ExtractionContext context);

    enum Trigger {
        RUN_FINISHED,
        COMPACTION_APPLIED
    }

    record ExtractionContext(
            String sessionId,
            String runId,
            Principal principal,
            String agentId,
            String namespace,
            Trigger trigger,
            List<Message> recentMessages,
            MemoryStore memoryStore,
            MemoryScope targetScope
    ) {
        public ExtractionContext {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            principal = principal == null ? Principal.anonymous() : principal;
            agentId = agentId == null ? MemoryScope.DEFAULT_AGENT_ID : agentId;
            namespace = namespace == null ? MemoryScope.DEFAULT_NAMESPACE : namespace;
            trigger = Objects.requireNonNull(trigger, "trigger");
            recentMessages = recentMessages == null ? List.of() : List.copyOf(recentMessages);
            memoryStore = Objects.requireNonNull(memoryStore, "memoryStore");
            targetScope = Objects.requireNonNull(targetScope, "targetScope");
        }
    }
}
