package dev.openhusky.core.knowledge;

import java.util.List;

/**
 * Minimal SPI for tenant-aware enterprise knowledge / RAG retrieval.
 */
@FunctionalInterface
public interface KnowledgeRetriever {

    List<KnowledgeChunk> retrieve(KnowledgeRequest request);
}
