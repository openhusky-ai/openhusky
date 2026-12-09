package dev.openhusky.core;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.StructuredCompactor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DocumentBlockAndServerToolCoreTest {

    @Test
    void heuristicTokenEstimatorHandlesDocumentBlockInO1AndPreservesOneArgConstructor() {
        HeuristicTokenEstimator legacy = new HeuristicTokenEstimator(1_000);
        assertEquals(1_000, legacy.tokensPerImage());
        assertEquals(HeuristicTokenEstimator.DEFAULT_DOCUMENT_TOKENS, legacy.tokensPerDocument());

        HeuristicTokenEstimator custom = new HeuristicTokenEstimator(500, 1_500);
        assertEquals(1_500, custom.tokensPerDocument());

        // URL / fileId -> tokensPerDocument + message overhead (4)
        Message urlMsg = new Message.UserMessage(
                List.of(ContentBlock.DocumentBlock.fromUrl("application/pdf", "a.pdf", "https://example.com/a.pdf")),
                Map.of());
        assertEquals(HeuristicTokenEstimator.MESSAGE_OVERHEAD_TOKENS + 1_500, custom.estimateMessage(urlMsg));

        // text/* base64 -> decodedBytes / 4 (~400 bytes -> ~100 tokens)
        String text400 = "a".repeat(400);
        String textB64 = Base64.getEncoder().encodeToString(text400.getBytes(StandardCharsets.UTF_8));
        Message textDocMsg = new Message.UserMessage(
                List.of(ContentBlock.DocumentBlock.fromBase64("text/plain", "notes.txt", textB64)),
                Map.of());
        int textEst = custom.estimateMessage(textDocMsg);
        assertTrue(textEst >= 95 && textEst <= 115, "Expected ~104 tokens, got " + textEst);

        // Large PDF base64 -> capped at 100_000 tokens
        String hugeB64 = "A".repeat(8_000_000);
        Message pdfMsg = new Message.UserMessage(
                List.of(ContentBlock.DocumentBlock.fromBase64("application/pdf", "huge.pdf", hugeB64)),
                Map.of());
        assertEquals(HeuristicTokenEstimator.MESSAGE_OVERHEAD_TOKENS + 100_000, custom.estimateMessage(pdfMsg));
    }

    @Test
    void structuredCompactorFormatsDocumentBlockWithoutDumpingBase64() {
        AtomicReference<String> compactionPrompt = new AtomicReference<>();
        LlmProvider mockProvider = (req, sig, onEvent) -> {
            compactionPrompt.set(req.messages().get(0).plainText());
            return new ChatResponse(
                    Message.AssistantMessage.text("## Summary\nReviewed contract.pdf"),
                    StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        ModelSpec model = ModelSpec.custom("test-model", 128_000, 4_096);
        Message user = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Summarize this PDF"),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "contract.pdf", "UNIQUE_BASE64_DO_NOT_DUMP")
        ), Map.of());

        StructuredCompactor compactor = StructuredCompactor.usingActiveClient();
        ContextPipeline.CompactionOutcome res = compactor.compact(new ContextPipeline.CompactionRequest(
                List.of(user, Message.AssistantMessage.text("Done")),
                model,
                LlmClient.of(mockProvider),
                1000,
                null,
                AbortSignal.none()));

        assertNotNull(res);
        assertNotNull(compactionPrompt.get());
        assertTrue(compactionPrompt.get().contains("[document: contract.pdf (application/pdf)]"));
        assertFalse(compactionPrompt.get().contains("UNIQUE_BASE64_DO_NOT_DUMP"));
    }

    @Test
    void agentRuntimeAndRunOptionsPassThroughServerToolsAndRespectOverridesAndForceNoTools() {
        List<ChatRequest> captured = new CopyOnWriteArrayList<>();
        LlmProvider capturingProvider = (req, sig, onEvent) -> {
            captured.add(req);
            return new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        ModelSpec model = ModelSpec.custom("gpt-4.1", 128_000, 4_096);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(capturingProvider)
                .model(model)
                .serverTool(ServerTool.webSearch())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            assertEquals(List.of(ServerTool.webSearch()), runtime.serverTools());
            assertEquals(List.of(ServerTool.webSearch()), runtime.toBuilder().build().serverTools());

            // 1. Default run inherits runtime's serverTools
            runtime.openSession("s1", Principal.anonymous()).prompt("default run");
            assertEquals(List.of(ServerTool.webSearch()), captured.get(0).serverTools());

            // 2. RunOptions overrides with different serverTools
            RunOptions overrideOpts = RunOptions.builder()
                    .serverTools(ServerTool.codeExecution(), ServerTool.urlContext())
                    .build();
            assertEquals(List.of(ServerTool.codeExecution(), ServerTool.urlContext()),
                    overrideOpts.toBuilder().build().serverTools());
            runtime.openSession("s2", Principal.anonymous()).prompt("override run", overrideOpts, null);
            assertEquals(List.of(ServerTool.codeExecution(), ServerTool.urlContext()),
                    captured.get(1).serverTools());

            // 3. RunOptions overrides with empty list -> disables serverTools for this run
            RunOptions emptyOpts = RunOptions.builder().serverTools(List.of()).build();
            runtime.openSession("s3", Principal.anonymous()).prompt("no server tools", emptyOpts, null);
            assertTrue(captured.get(2).serverTools().isEmpty());

            // 4. Structured output validation retry (forceNoTools == true) clears serverTools too
            AtomicInteger structuredStep = new AtomicInteger();
            LlmProvider jsonProvider = (req, sig, onEvent) -> {
                captured.add(req);
                String reply = structuredStep.incrementAndGet() == 1 ? "not-json" : "{\"answer\":\"yes\"}";
                return new ChatResponse(
                        Message.AssistantMessage.text(reply),
                        StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
            };
            RunOptions jsonRun = RunOptions.builder().llmClient(LlmClient.of(jsonProvider)).build();
            runtime.openSession("s4", Principal.anonymous()).promptStructured(
                    "structured retry",
                    SimpleAnswer.class,
                    jsonRun,
                    StructuredOutputOptions.defaults(),
                    null);
            assertEquals(List.of(ServerTool.webSearch()), captured.get(3).serverTools());
            assertTrue(captured.get(4).serverTools().isEmpty());
        }
    }

    record SimpleAnswer(String answer) {}
}
