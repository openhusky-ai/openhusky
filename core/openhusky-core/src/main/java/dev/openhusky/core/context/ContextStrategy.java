package dev.openhusky.core.context;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;

import java.util.List;

/**
 * Top-level SPI for governing the model-visible context before each LLM step and during manual or
 * emergency compaction.
 *
 * <p>{@link ContextPipeline} is the built-in default implementation supporting stage-level hooks
 * ({@link ContextPipeline.MessagePruner}, {@link ContextPipeline.CutPointSelector},
 * {@link ContextPipeline.Compactor}, and {@link TokenEstimator}). Host applications may supply a
 * custom {@code ContextStrategy} for fully bespoke context assembly (e.g., sliding token budgets,
 * retrieval-augmented memory, or deferred artifact offloading).</p>
 */
@FunctionalInterface
public interface ContextStrategy {

    ContextPipeline.PreparedContext prepare(Request request);

    record Request(
            String sessionId,
            Principal principal,
            List<SessionEntry> activeBranch,
            SessionProjection projection,
            ModelSpec modelSpec,
            LlmClient activeClient,
            String systemPrompt,
            List<ToolSpec> tools,
            ContextPipeline.CompactionMode mode,
            Integer maxRecentTurnsOverride,
            AbortSignal signal
    ) {
        public Request {
            activeBranch = activeBranch == null ? List.of() : List.copyOf(activeBranch);
            tools = tools == null ? List.of() : List.copyOf(tools);
            mode = mode == null ? ContextPipeline.CompactionMode.PROACTIVE : mode;
            signal = signal == null ? AbortSignal.none() : signal;
        }
    }
}
