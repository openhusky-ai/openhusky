package dev.openhusky.flow;

/**
 * Package-private SPI for nodes that declare an explicit blackboard {@code outputKey}
 * so {@link ParallelFlowNode} can detect colliding sibling keys fail-fast at construction time.
 */
interface DeclaredOutputKey {
    String declaredOutputKey();
}
