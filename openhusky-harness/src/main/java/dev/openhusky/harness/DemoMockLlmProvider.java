package dev.openhusky.harness;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Deterministic offline {@link LlmProvider} streaming realistic thinking deltas, tool calls,
 * edits/diffs, and skills so OpenHusky Harness works cleanly with zero API keys.
 */
final class DemoMockLlmProvider implements LlmProvider {

    private record TurnContext(String userPrompt, boolean isSteering, List<ContentBlock.ToolResultBlock> toolResults) {}

    private final ModelSpec model;

    DemoMockLlmProvider(ModelSpec model) {
        this.model = model;
    }

    @Override
    public String id() {
        return "demo";
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        signal.throwIfAborted();
        Set<String> availableTools = request.tools().stream()
                .map(ToolSpec::name)
                .collect(Collectors.toSet());

        TurnContext ctx = analyzeLatestTurn(request.messages());
        String promptLower = ctx.userPrompt().toLowerCase(Locale.ROOT);

        // Handle steering messages mid-run immediately
        if (ctx.isSteering()) {
            return respondText(
                    signal,
                    onEvent,
                    "Applying the mid-run steering instruction before finalizing.",
                    "Acknowledged steering instruction: `" + ctx.userPrompt() + "`. Adjusted execution cleanly.",
                    new TokenUsage(160, 42, 48, 0)
            );
        }

        // Optional cooperative slow mode for abort/steer testing
        if (promptLower.contains("[slow-demo]") && ctx.toolResults().isEmpty()) {
            streamThinking(signal, onEvent, "Starting a multi-stage operation; checking abort signal cooperatively.");
            for (int i = 0; i < 40; i++) {
                signal.throwIfAborted();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    signal.throwIfAborted();
                }
            }
            return respondText(
                    signal,
                    onEvent,
                    null,
                    "Completed slow demo step cleanly.",
                    new TokenUsage(140, 28, 0, 0)
            );
        }

        return handleCodingTurn(ctx, promptLower, availableTools, signal, onEvent);
    }

    private ChatResponse handleCodingTurn(
            TurnContext ctx,
            String promptLower,
            Set<String> availableTools,
            AbortSignal signal,
            Consumer<StreamEvent> onEvent
    ) {
        int step = ctx.toolResults().size();
        if (step == 0) {
            if ((promptLower.contains("quote") || promptLower.contains("skill"))
                    && availableTools.contains("load_skill")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "Let me load the `quote-calculator` skill instructions first so I follow the standard pricing SOP.",
                        "load_skill",
                        "{\"name\":\"quote-calculator\"}",
                        new TokenUsage(210, 36, 96, 0)
                );
            }
            if ((promptLower.contains("shell") || promptLower.contains("command") || promptLower.contains("uname"))
                    && availableTools.contains("shell_exec")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "I will inspect the workspace environment using `shell_exec`.",
                        "shell_exec",
                        "{\"command\":\"echo 'OpenHusky Harness Sandbox Ready' && ls -la\"}",
                        new TokenUsage(220, 38, 80, 0)
                );
            }
            if ((promptLower.contains("research") || promptLower.contains("subagent"))
                    && availableTools.contains("research_subagent")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "Delegating workspace exploration to the read-only `research_subagent`.",
                        "research_subagent",
                        "{\"task\":\"List files in the workspace and summarize what is present.\"}",
                        new TokenUsage(230, 42, 64, 0)
                );
            }
            if ((promptLower.contains("edit") || promptLower.contains("diff") || promptLower.contains("update"))
                    && availableTools.contains("edit_file")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "I will apply a surgical edit to `demo/hello.txt` and generate a unified diff.",
                        "edit_file",
                        "{\"path\":\"demo/hello.txt\",\"old_text\":\"Status: draft\",\"new_text\":\"Status: verified\\nUpdated-By: openhusky-harness\"}",
                        new TokenUsage(240, 48, 80, 0)
                );
            }
            if (availableTools.contains("write_file")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "Planning the file change: I will write `demo/hello.txt` in the workspace sandbox.",
                        "write_file",
                        "{\"path\":\"demo/hello.txt\",\"content\":\"Hello OpenHusky Harness!\\nProfile: coding-ops\\nStatus: draft\\n\"}",
                        new TokenUsage(240, 52, 80, 0)
                );
            }
            if (availableTools.contains("read_file")) {
                return emitSingleToolCall(
                        signal,
                        onEvent,
                        "Read-only mode is active, so I will inspect `README.md` without modifying files.",
                        "read_file",
                        "{\"path\":\"README.md\"}",
                        new TokenUsage(190, 32, 64, 0)
                );
            }
            return respondText(
                    signal,
                    onEvent,
                    "No tools are enabled under the current policy; responding directly.",
                    "Hello from **OpenHusky Harness** (`demo-mock`). Switch permission modes or ask me to inspect or edit workspace files.",
                    new TokenUsage(150, 35, 0, 0)
            );
        }

        ContentBlock.ToolResultBlock lastResult = ctx.toolResults().get(ctx.toolResults().size() - 1);
        if ("edit_file".equals(lastResult.toolName()) && lastResult.isError() && availableTools.contains("write_file")) {
            return emitSingleToolCall(
                    signal,
                    onEvent,
                    "`demo/hello.txt` does not exist yet; creating it first before editing.",
                    "write_file",
                    "{\"path\":\"demo/hello.txt\",\"content\":\"Hello OpenHusky Harness!\\nProfile: coding-ops\\nStatus: draft\\n\"}",
                    new TokenUsage(260, 54, 110, 0)
            );
        }
        if ("write_file".equals(lastResult.toolName())
                && !lastResult.isError()
                && (promptLower.contains("edit") || promptLower.contains("diff"))
                && availableTools.contains("edit_file")) {
            return emitSingleToolCall(
                    signal,
                    onEvent,
                    "Now that `demo/hello.txt` exists, applying the follow-up edit so the line diff is visible.",
                    "edit_file",
                    "{\"path\":\"demo/hello.txt\",\"old_text\":\"Status: draft\",\"new_text\":\"Status: verified\\nUpdated-By: openhusky-harness\"}",
                    new TokenUsage(290, 56, 128, 0)
            );
        }

        String summary;
        if (lastResult.isError()) {
            summary = "The tool `" + lastResult.toolName() + "` did not complete: " + lastResult.plainText();
        } else {
            summary = switch (lastResult.toolName()) {
                case "write_file" -> "Created `demo/hello.txt` in the workspace sandbox.\n\n- You can inspect it in the **Workspace** tab on the right.\n- Try asking me to **edit** `demo/hello.txt` to preview a color-coded diff.";
                case "edit_file" -> "Updated `demo/hello.txt` cleanly. Expand the `edit_file` card above to inspect the line-numbered diff.";
                case "shell_exec" -> "Executed the sandbox shell check:\n\n```text\n" + lastResult.plainText() + "\n```";
                case "load_skill" -> "Loaded the `quote-calculator` skill SOP. Ready to compute quotes using `.skills/quote-calculator/scripts/calc_quote.sh`.";
                case "research_subagent" -> "Research subagent completed:\n\n" + lastResult.plainText();
                default -> "Completed `" + lastResult.toolName() + "`:\n\n" + lastResult.plainText();
            };
        }
        return respondText(
                signal,
                onEvent,
                "Tool execution finished; summarizing the result clearly for the user.",
                summary,
                new TokenUsage(310, 68, 160, 0)
        );
    }

    private ChatResponse emitSingleToolCall(
            AbortSignal signal,
            Consumer<StreamEvent> onEvent,
            String thinking,
            String toolName,
            String argsJson,
            TokenUsage usage
    ) {
        return emitToolCalls(
                signal,
                onEvent,
                thinking,
                List.of(new ContentBlock.ToolCallBlock("tc-" + shortId(), toolName, argsJson)),
                usage
        );
    }

    private ChatResponse emitToolCalls(
            AbortSignal signal,
            Consumer<StreamEvent> onEvent,
            String thinking,
            List<ContentBlock.ToolCallBlock> calls,
            TokenUsage usage
    ) {
        streamThinking(signal, onEvent, thinking);
        List<ContentBlock> blocks = new ArrayList<>();
        if (thinking != null && !thinking.isBlank()) {
            blocks.add(ContentBlock.ThinkingBlock.of(thinking));
        }
        for (int i = 0; i < calls.size(); i++) {
            signal.throwIfAborted();
            ContentBlock.ToolCallBlock call = calls.get(i);
            onEvent.accept(new StreamEvent.ToolCallStart(i, call.id(), call.name()));
            onEvent.accept(new StreamEvent.ToolCallDelta(i, call.id(), call.argumentsJson()));
            onEvent.accept(new StreamEvent.ToolCallEnd(i, call));
            blocks.add(call);
        }
        Message.AssistantMessage assistant = new Message.AssistantMessage(blocks, StopReason.TOOL_USE, usage, Map.of());
        return new ChatResponse(assistant, StopReason.TOOL_USE, usage, model.id());
    }

    private ChatResponse respondText(
            AbortSignal signal,
            Consumer<StreamEvent> onEvent,
            String thinking,
            String text,
            TokenUsage usage
    ) {
        streamThinking(signal, onEvent, thinking);
        List<ContentBlock> blocks = new ArrayList<>();
        if (thinking != null && !thinking.isBlank()) {
            blocks.add(ContentBlock.ThinkingBlock.of(thinking));
        }
        int chunkSize = 24;
        for (int i = 0; i < text.length(); i += chunkSize) {
            signal.throwIfAborted();
            String chunk = text.substring(i, Math.min(text.length(), i + chunkSize));
            onEvent.accept(new StreamEvent.TextDelta(chunk));
        }
        blocks.add(new ContentBlock.TextBlock(text));
        Message.AssistantMessage assistant = new Message.AssistantMessage(blocks, StopReason.END_TURN, usage, Map.of());
        return new ChatResponse(assistant, StopReason.END_TURN, usage, model.id());
    }

    private static void streamThinking(AbortSignal signal, Consumer<StreamEvent> onEvent, String thinking) {
        if (thinking == null || thinking.isBlank()) {
            return;
        }
        int chunkSize = 28;
        for (int i = 0; i < thinking.length(); i += chunkSize) {
            signal.throwIfAborted();
            onEvent.accept(new StreamEvent.ThinkingDelta(
                    thinking.substring(i, Math.min(thinking.length(), i + chunkSize))));
        }
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static TurnContext analyzeLatestTurn(List<Message> messages) {
        int lastUserIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.UserMessage) {
                lastUserIdx = i;
                break;
            }
        }
        if (lastUserIdx < 0) {
            return new TurnContext("", false, List.of());
        }
        Message.UserMessage user = (Message.UserMessage) messages.get(lastUserIdx);
        boolean isSteering = Boolean.TRUE.equals(user.metadata().get("steering"));
        List<ContentBlock.ToolResultBlock> results = new ArrayList<>();
        for (int i = lastUserIdx + 1; i < messages.size(); i++) {
            if (messages.get(i) instanceof Message.ToolMessage tm) {
                results.addAll(tm.toolResults());
            }
        }
        return new TurnContext(user.plainText(), isSteering, results);
    }
}
