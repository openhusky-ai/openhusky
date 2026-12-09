package dev.openhusky.core.context;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * LLM-driven structured context compactor producing Goal / Constraints / Progress / Artifacts / Next Steps
 * summaries with incremental merging, {@link AbortSignal} cancellation, and deterministic fallback on
 * non-abort LLM failures.
 *
 * <p>Can either dynamically follow the session's active {@code (LlmClient, ModelSpec)} via
 * {@link #usingActiveClient()}, or pin a dedicated summarization client/model via
 * {@link #builder(LlmClient, ModelSpec)}.</p>
 */
public final class StructuredCompactor implements ContextPipeline.Compactor {

    private static final int DEFAULT_MAX_SUMMARY_TOKENS = 1500;
    private static final int MAX_BLOCK_TRANSCRIPT_CHARS = 2000;

    private final LlmClient pinnedClient;
    private final ModelSpec pinnedModel;
    private final String customInstructions;
    private final int maxSummaryTokens;

    private StructuredCompactor(Builder builder) {
        this.pinnedClient = builder.pinnedClient;
        this.pinnedModel = builder.pinnedModel;
        this.customInstructions = builder.customInstructions;
        this.maxSummaryTokens = builder.maxSummaryTokens;
    }

    public StructuredCompactor(LlmClient llmClient, ModelSpec modelSpec) {
        this(builder(llmClient, modelSpec));
    }

    /**
     * Creates a compactor that dynamically uses whichever {@link LlmClient} and {@link ModelSpec}
     * is currently active on the session (safe across model hot-switches).
     */
    public static StructuredCompactor usingActiveClient() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder(null, null);
    }

    public static Builder builder(LlmClient llmClient, ModelSpec modelSpec) {
        return new Builder(
                Objects.requireNonNull(llmClient, "llmClient"),
                Objects.requireNonNull(modelSpec, "modelSpec"));
    }

    @Override
    public ContextPipeline.CompactionOutcome compact(ContextPipeline.CompactionRequest request) {
        Objects.requireNonNull(request, "request");
        AbortSignal signal = request.signal();
        signal.throwIfAborted();

        List<Message> safeMessages = request.messages();
        String previousSummary = request.previousSummary();
        LlmClient effectiveClient = pinnedClient != null ? pinnedClient : request.activeClient();
        ModelSpec effectiveModel = pinnedModel != null ? pinnedModel : request.modelSpec();

        String summary;
        if (effectiveClient == null || effectiveModel == null) {
            summary = deterministicFallback(safeMessages, previousSummary);
        } else {
            String transcript = formatTranscript(safeMessages);
            String prompt = buildCompactionPrompt(transcript, previousSummary);

            ChatRequest chatRequest = ChatRequest.builder(effectiveModel)
                    .systemPrompt("You are a precise conversation-state summarizer. Preserve all concrete facts, file paths, decisions, constraints, and pending tasks.")
                    .messages(List.of(Message.UserMessage.of(prompt)))
                    .maxOutputTokens(maxSummaryTokens)
                    .temperature(0.0)
                    .build();

            try {
                ChatResponse response = effectiveClient.complete(chatRequest, signal);
                signal.throwIfAborted();
                String text = response != null && response.message() != null ? response.message().plainText().trim() : "";
                summary = text.isBlank() ? deterministicFallback(safeMessages, previousSummary) : text;
            } catch (AbortSignal.AbortedException aborted) {
                throw aborted;
            } catch (Exception ex) {
                signal.throwIfAborted();
                summary = deterministicFallback(safeMessages, previousSummary);
            }
        }

        return new ContextPipeline.CompactionOutcome(
                summary,
                List.of(Message.UserMessage.of("<compacted_history>\n" + summary + "\n</compacted_history>"))
        );
    }

    private String buildCompactionPrompt(String transcript, String previousSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("Summarize the conversation history below into concise, high-signal Markdown using EXACTLY these sections:\n")
          .append("## Goal\n")
          .append("## Constraints & Preferences\n")
          .append("## Progress\n")
          .append("## Key Findings & Artifacts\n")
          .append("## Next Steps\n\n");
        if (customInstructions != null && !customInstructions.isBlank()) {
            sb.append("Additional instructions: ").append(customInstructions.trim()).append("\n\n");
        }
        if (previousSummary != null && !previousSummary.isBlank()) {
            sb.append("Merge and incrementally update this previous summary with the new transcript below:\n")
              .append("<previous_summary>\n")
              .append(previousSummary.trim())
              .append("\n</previous_summary>\n\n");
        }
        sb.append("<transcript>\n").append(transcript).append("\n</transcript>");
        return sb.toString();
    }

    private static String formatTranscript(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message message : messages) {
            String role;
            if (message instanceof Message.SystemMessage) {
                role = "SYSTEM";
            } else if (message instanceof Message.UserMessage) {
                role = "USER";
            } else if (message instanceof Message.AssistantMessage) {
                role = "ASSISTANT";
            } else if (message instanceof Message.ToolMessage) {
                role = "TOOL";
            } else {
                throw new IllegalStateException("Unhandled Message: " + message);
            }
            sb.append('[').append(role).append("] ");
            boolean first = true;
            for (ContentBlock block : message.content()) {
                if (!first) {
                    sb.append(" | ");
                }
                first = false;
                if (block instanceof ContentBlock.TextBlock tb) {
                    sb.append(truncateBlock(tb.text()));
                } else if (block instanceof ContentBlock.ThinkingBlock th) {
                    sb.append("[thinking: ").append(truncateBlock(th.thinking())).append(']');
                } else if (block instanceof ContentBlock.ImageBlock) {
                    sb.append("[image]");
                } else if (block instanceof ContentBlock.DocumentBlock doc) {
                    String label = doc.filename() != null ? doc.filename()
                            : (doc.url() != null ? doc.url()
                            : (doc.fileId() != null ? doc.fileId() : "document"));
                    sb.append("[document: ").append(truncateBlock(label));
                    if (doc.mediaType() != null) {
                        sb.append(" (").append(doc.mediaType()).append(')');
                    }
                    sb.append(']');
                } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                    sb.append("call ").append(tc.name())
                            .append('(').append(truncateBlock(tc.argumentsJson())).append(')');
                } else if (block instanceof ContentBlock.ToolResultBlock tr) {
                    sb.append("result ").append(tr.toolName())
                            .append(tr.isError() ? " [ERROR]: " : ": ")
                            .append(truncateBlock(tr.plainText()));
                } else {
                    throw new IllegalStateException("Unhandled ContentBlock: " + block);
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String deterministicFallback(List<Message> messages, String previousSummary) {
        List<String> userRequests = new ArrayList<>();
        String latestAssistant = null;
        int toolCalls = 0;

        for (Message m : messages) {
            if (m instanceof Message.UserMessage um) {
                String text = um.plainText().trim();
                if (!text.isEmpty() && !text.startsWith("<compacted_history>")) {
                    userRequests.add(truncateBlock(text));
                }
            } else if (m instanceof Message.AssistantMessage am) {
                toolCalls += am.toolCalls().size();
                String text = am.plainText().trim();
                if (!text.isEmpty()) {
                    latestAssistant = truncateBlock(text);
                }
            } else if (m instanceof Message.SystemMessage || m instanceof Message.ToolMessage) {
                // Excluded from deterministic fallback summary.
            } else {
                throw new IllegalStateException("Unhandled Message: " + m);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## Goal\n");
        if (!userRequests.isEmpty()) {
            sb.append("- Primary request: ").append(userRequests.get(0)).append('\n');
        } else {
            sb.append("- Continue ongoing session.\n");
        }
        sb.append("\n## Constraints & Preferences\n");
        if (previousSummary != null && !previousSummary.isBlank()) {
            sb.append("- Prior summary carried forward:\n").append(truncateBlock(previousSummary.trim())).append('\n');
        } else {
            sb.append("- None explicitly extracted (fallback summary).\n");
        }
        sb.append("\n## Progress\n");
        sb.append("- Compacted ").append(messages.size()).append(" messages (").append(toolCalls).append(" tool calls).\n");
        if (userRequests.size() > 1) {
            sb.append("- Latest user input: ").append(userRequests.get(userRequests.size() - 1)).append('\n');
        }
        sb.append("\n## Key Findings & Artifacts\n");
        if (latestAssistant != null) {
            sb.append("- Latest assistant context: ").append(latestAssistant).append('\n');
        } else {
            sb.append("- See prior tool/user records.\n");
        }
        sb.append("\n## Next Steps\n");
        sb.append("- Continue from the kept recent messages.");
        return sb.toString();
    }

    private static String truncateBlock(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_BLOCK_TRANSCRIPT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_BLOCK_TRANSCRIPT_CHARS)
                + "... [truncated " + (text.length() - MAX_BLOCK_TRANSCRIPT_CHARS) + " chars]";
    }

    public static final class Builder {
        private final LlmClient pinnedClient;
        private final ModelSpec pinnedModel;
        private String customInstructions;
        private int maxSummaryTokens = DEFAULT_MAX_SUMMARY_TOKENS;

        private Builder(LlmClient pinnedClient, ModelSpec pinnedModel) {
            this.pinnedClient = pinnedClient;
            this.pinnedModel = pinnedModel;
        }

        public Builder customInstructions(String customInstructions) {
            this.customInstructions = customInstructions;
            return this;
        }

        public Builder maxSummaryTokens(int maxSummaryTokens) {
            if (maxSummaryTokens <= 0) {
                throw new IllegalArgumentException("maxSummaryTokens must be positive");
            }
            this.maxSummaryTokens = maxSummaryTokens;
            return this;
        }

        public StructuredCompactor build() {
            return new StructuredCompactor(this);
        }
    }
}
