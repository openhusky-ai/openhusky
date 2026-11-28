package io.github.huskyruntime.core.context;

import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * LLM-driven structured context compactor producing Goal / Constraints / Progress / Artifacts / Next Steps
 * summaries with incremental merging and deterministic fallback on non-abort LLM failures.
 */
public final class StructuredCompactor implements ContextPipeline.Compactor {

    private static final int DEFAULT_MAX_SUMMARY_TOKENS = 1500;
    private static final int MAX_BLOCK_TRANSCRIPT_CHARS = 2000;

    private final LlmClient llmClient;
    private final ModelSpec modelSpec;
    private final String customInstructions;
    private final int maxSummaryTokens;

    private StructuredCompactor(Builder builder) {
        this.llmClient = Objects.requireNonNull(builder.llmClient, "llmClient");
        this.modelSpec = Objects.requireNonNull(builder.modelSpec, "modelSpec");
        this.customInstructions = builder.customInstructions;
        this.maxSummaryTokens = builder.maxSummaryTokens;
    }

    public StructuredCompactor(LlmClient llmClient, ModelSpec modelSpec) {
        this(builder(llmClient, modelSpec));
    }

    public static Builder builder(LlmClient llmClient, ModelSpec modelSpec) {
        return new Builder(llmClient, modelSpec);
    }

    @Override
    public ContextPipeline.CompactionOutcome compact(List<Message> messages,
                                                     ModelSpec activeModel,
                                                     int estimatedTokens) {
        return compact(messages, activeModel, estimatedTokens, null);
    }

    @Override
    public ContextPipeline.CompactionOutcome compact(List<Message> messages,
                                                     ModelSpec activeModel,
                                                     int estimatedTokens,
                                                     String previousSummary) {
        List<Message> safeMessages = messages == null ? List.of() : messages;
        String transcript = formatTranscript(safeMessages);
        String prompt = buildCompactionPrompt(transcript, previousSummary);

        ChatRequest request = ChatRequest.builder(modelSpec)
                .systemPrompt("You are a precise conversation-state summarizer. Preserve all concrete facts, file paths, decisions, constraints, and pending tasks.")
                .messages(List.of(Message.UserMessage.of(prompt)))
                .maxOutputTokens(maxSummaryTokens)
                .temperature(0.0)
                .build();

        String summary;
        try {
            ChatResponse response = llmClient.complete(request, AbortSignal.none());
            String text = response != null && response.message() != null ? response.message().plainText().trim() : "";
            summary = text.isBlank() ? deterministicFallback(safeMessages, previousSummary) : text;
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (Exception ex) {
            summary = deterministicFallback(safeMessages, previousSummary);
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
            String role = switch (message) {
                case Message.SystemMessage ignored -> "SYSTEM";
                case Message.UserMessage ignored -> "USER";
                case Message.AssistantMessage ignored -> "ASSISTANT";
                case Message.ToolMessage ignored -> "TOOL";
            };
            sb.append('[').append(role).append("] ");
            boolean first = true;
            for (ContentBlock block : message.content()) {
                if (!first) {
                    sb.append(" | ");
                }
                first = false;
                switch (block) {
                    case ContentBlock.TextBlock tb -> sb.append(truncateBlock(tb.text()));
                    case ContentBlock.ThinkingBlock th -> sb.append("[thinking: ").append(truncateBlock(th.thinking())).append(']');
                    case ContentBlock.ImageBlock ignored -> sb.append("[image]");
                    case ContentBlock.ToolCallBlock tc -> sb.append("call ").append(tc.name())
                            .append('(').append(truncateBlock(tc.argumentsJson())).append(')');
                    case ContentBlock.ToolResultBlock tr -> sb.append("result ").append(tr.toolName())
                            .append(tr.isError() ? " [ERROR]: " : ": ")
                            .append(truncateBlock(tr.plainText()));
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
            switch (m) {
                case Message.UserMessage um -> {
                    String text = um.plainText().trim();
                    if (!text.isEmpty() && !text.startsWith("<compacted_history>")) {
                        userRequests.add(truncateBlock(text));
                    }
                }
                case Message.AssistantMessage am -> {
                    toolCalls += am.toolCalls().size();
                    String text = am.plainText().trim();
                    if (!text.isEmpty()) {
                        latestAssistant = truncateBlock(text);
                    }
                }
                case Message.SystemMessage ignored -> {}
                case Message.ToolMessage ignored -> {}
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
        private final LlmClient llmClient;
        private final ModelSpec modelSpec;
        private String customInstructions;
        private int maxSummaryTokens = DEFAULT_MAX_SUMMARY_TOKENS;

        private Builder(LlmClient llmClient, ModelSpec modelSpec) {
            this.llmClient = Objects.requireNonNull(llmClient, "llmClient");
            this.modelSpec = Objects.requireNonNull(modelSpec, "modelSpec");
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
