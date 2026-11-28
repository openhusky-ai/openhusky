package io.github.huskyruntime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.gateway.CostTrackerInterceptor;
import io.github.huskyruntime.ai.gateway.RetryInterceptor;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.AnthropicMessagesProvider;
import io.github.huskyruntime.ai.transport.GoogleGeminiProvider;
import io.github.huskyruntime.ai.transport.OpenAiChatCompletionsProvider;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.JsonlSessionStore;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionHeader;
import io.github.huskyruntime.session.SessionProjection;
import io.github.huskyruntime.session.SessionProjector;
import io.github.huskyruntime.session.SessionQuery;
import io.github.huskyruntime.session.SessionSummary;
import io.github.huskyruntime.session.sqlite.SqliteSessionStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-stack live integration test combining:
 * <ul>
 *   <li>{@code husky-core} {@link AgentRuntime} + {@link AgentTool}</li>
 *   <li>{@code husky-session} {@link JsonlSessionStore} &amp; {@code husky-session-sqlite} {@link SqliteSessionStore}</li>
 *   <li>Live mid-session provider switching across Google Gemini ({@code gemini-4-hydrogen}),
 *       LiteLLM OpenAI ({@code deepseek-v4-1-flash-1017}), and LiteLLM Anthropic ({@code /v1/messages})</li>
 *   <li>Branching ({@code fork}), time-travel ({@code rewindTo}), reopen persistence, and FTS5 search</li>
 * </ul>
 */
@Tag("live")
class MultiProviderSessionLiveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MODEL_HYDROGEN = "gemini-4-hydrogen";
    private static final String MODEL_DEEPSEEK = "deepseek-v4-1-flash-1017";

    @Test
    void endToEndThreeProviderSwitchingWithSqlitePersistenceForkRewindAndFts(@TempDir Path tempDir) throws Exception {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        String litellmUrl = System.getenv("LITELLM_BASE_URL");
        String litellmKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");
        Assumptions.assumeTrue(litellmUrl != null && !litellmUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(litellmKey != null && !litellmKey.isBlank(), "LITELLM_API_KEY not set");

        ModelSpec geminiModel = new ModelSpec(
                MODEL_HYDROGEN, "google", ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576, 65_536, new ModelSpec.Capabilities(true, true, true, true),
                new ModelSpec.Pricing(1.00, 4.00, 0.25, 0.0));
        ModelSpec openAiModel = new ModelSpec(
                MODEL_DEEPSEEK, "litellm", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384, new ModelSpec.Capabilities(true, true, false, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0));
        ModelSpec anthropicModel = new ModelSpec(
                MODEL_DEEPSEEK, "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                128_000, 8_192, new ModelSpec.Capabilities(true, false, true, false),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0));

        GoogleGeminiProvider geminiProvider = Providers.gemini(googleKey);
        OpenAiChatCompletionsProvider openAiProvider = Providers.litellm(litellmUrl, litellmKey);
        AnthropicMessagesProvider anthropicProvider = Providers.anthropic(litellmKey, litellmUrl);

        ToolSpec orderSpec = new ToolSpec(
                "lookup_order",
                "Look up an e-commerce order status and total amount.",
                MAPPER.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "order_id": { "type": "string" }
                          },
                          "required": ["order_id"]
                        }
                        """)
        );
        AgentTool orderTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return orderSpec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL_SAFE;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                String oid = String.valueOf(arguments.getOrDefault("order_id", "UNKNOWN"));
                return ToolResult.ok("{\"order_id\":\"" + oid + "\",\"status\":\"SHIPPED\",\"total_usd\":249.99,\"carrier\":\"HuskyExpress\"}");
            }
        };

        Path dbPath = tempDir.resolve("trinity-live.db");
        String rootSessionId = "trinity-main";
        String checkpointEntryId;

        // === PHASE 1: Turn 1 on Google Gemini Hydrogen + SqliteSessionStore ===
        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder(rootSessionId)
                    .tenantId("acme")
                    .principalId("user-42")
                    .agentId("support-agent")
                    .build());

            CostTrackerInterceptor costTracker = new CostTrackerInterceptor(ModelCatalog.defaults(), null);
            AgentRuntime geminiRuntime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(geminiProvider)
                            .withInterceptor(costTracker)
                            .withInterceptor(RetryInterceptor.builder().maxRetries(2).initialBackoff(Duration.ofMillis(200)).build()))
                    .model(geminiModel)
                    .sessionStore(store)
                    .systemPrompt("You are a helpful support agent. Always call lookup_order for order inquiries.")
                    .maxOutputTokens(4096)
                    .tool(orderTool)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build();

            AgentSession session = geminiRuntime.openSession(rootSessionId, Principal.of("user-42"));
            RunResult r1 = session.prompt("Check order ORD-9001 using lookup_order and summarize it.");
            System.out.printf("[LIVE][Core+SQLite T1 Gemini] steps=%d text=%s%n", r1.stepsExecuted(), r1.finalText().trim());

            assertEquals(StopReason.END_TURN, r1.stopReason());
            assertTrue(r1.stepsExecuted() >= 2);
            assertTrue(r1.finalText().contains("249.99") || r1.finalText().contains("HuskyExpress"),
                    "Expected order details in Gemini answer: " + r1.finalText());

            checkpointEntryId = store.currentLeafId(rootSessionId).orElseThrow();
            store.append(rootSessionId, new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(), checkpointEntryId, Instant.now(), "Order ORD-9001 Investigation", Map.of()));
            checkpointEntryId = store.currentLeafId(rootSessionId).orElseThrow();
            store.append(rootSessionId, new SessionEntry.StatePatchEntry(
                    UUID.randomUUID().toString(), checkpointEntryId, Instant.now(), "ticket", Map.of("orderId", "ORD-9001", "tier", "VIP")));
            checkpointEntryId = store.currentLeafId(rootSessionId).orElseThrow();
        }

        // === PHASE 2: Reopen SQLite from disk, Fork into 2 parallel branches, switch models! ===
        try (SqliteSessionStore reopened = SqliteSessionStore.open(dbPath)) {
            String branchOpenAiId = reopened.fork(rootSessionId, checkpointEntryId, "trinity-branch-openai");
            String branchAnthropicId = reopened.fork(rootSessionId, checkpointEntryId, "trinity-branch-anthropic");

            // Record ModelChangeEntry on OpenAI branch and run Turn 2 with LiteLLM OpenAI
            String openAiLeaf = reopened.currentLeafId(branchOpenAiId).orElseThrow();
            reopened.append(branchOpenAiId, new SessionEntry.ModelChangeEntry(
                    UUID.randomUUID().toString(), openAiLeaf, Instant.now(), "litellm", MODEL_DEEPSEEK, "NONE"));

            AgentRuntime openAiRuntime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(openAiProvider))
                    .model(openAiModel)
                    .sessionStore(reopened)
                    .systemPrompt("Answer concisely from the conversation history.")
                    .maxOutputTokens(512)
                    .tool(orderTool)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build();

            AgentSession openAiSession = openAiRuntime.openSession(branchOpenAiId, Principal.of("user-42"));
            RunResult r2OpenAi = openAiSession.prompt("What carrier is shipping order ORD-9001, and what was the exact total?");
            System.out.printf("[LIVE][Core+SQLite ForkA OpenAI] text=%s%n", r2OpenAi.finalText().trim());
            assertTrue(r2OpenAi.finalText().contains("HuskyExpress") && r2OpenAi.finalText().contains("249.99"),
                    "OpenAI branch lost Gemini history: " + r2OpenAi.finalText());

            // Record ModelChangeEntry on Anthropic branch and run Turn 2 with LiteLLM Anthropic
            String anthropicLeaf = reopened.currentLeafId(branchAnthropicId).orElseThrow();
            reopened.append(branchAnthropicId, new SessionEntry.ModelChangeEntry(
                    UUID.randomUUID().toString(), anthropicLeaf, Instant.now(), "anthropic", MODEL_DEEPSEEK, "NONE"));

            AgentRuntime anthropicRuntime = AgentRuntime.builder()
                    .llmClient(LlmClient.of(anthropicProvider))
                    .model(anthropicModel)
                    .sessionStore(reopened)
                    .systemPrompt("Answer concisely from the conversation history.")
                    .maxOutputTokens(512)
                    .tool(orderTool)
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build();

            AgentSession anthropicSession = anthropicRuntime.openSession(branchAnthropicId, Principal.of("user-42"));
            RunResult r2Anthropic = anthropicSession.prompt("Reply ONLY with the carrier name and status of ORD-9001.");
            System.out.printf("[LIVE][Core+SQLite ForkB Anthropic] text=%s%n", r2Anthropic.finalText().trim());
            assertTrue(r2Anthropic.finalText().contains("HuskyExpress")
                            && r2Anthropic.finalText().toUpperCase().contains("SHIPPED"),
                    "Anthropic branch lost Gemini history: " + r2Anthropic.finalText());

            // Verify rewindTo + projectedState + FTS5 full-text search across all 3 sessions
            assertEquals("VIP", openAiSession.projectedState().get("ticket").get("tier"));
            openAiSession.rewindTo(checkpointEntryId);
            assertEquals(checkpointEntryId, reopened.currentLeafId(branchOpenAiId).orElseThrow());

            List<SessionSummary> ftsHits = reopened.list(SessionQuery.builder()
                    .tenantId("acme")
                    .textQuery("HuskyExpress")
                    .includeForkedChildren(true)
                    .build());
            System.out.printf("[LIVE][Core+SQLite FTS5] hits=%s%n",
                    ftsHits.stream().map(SessionSummary::id).toList());
            assertEquals(3, ftsHits.size(), "Expected root + both forked branches in FTS5 search");

            // Also verify lossless mirror into JsonlSessionStore and reopen
            JsonlSessionStore jsonl = JsonlSessionStore.open(tempDir.resolve("jsonl-mirror"));
            jsonl.create(reopened.getHeader(branchAnthropicId).orElseThrow());
            for (SessionEntry entry : reopened.getActiveBranch(branchAnthropicId)) {
                jsonl.append(branchAnthropicId, entry);
            }
            JsonlSessionStore jsonlReopened = JsonlSessionStore.open(tempDir.resolve("jsonl-mirror"));
            SessionProjection projected = SessionProjector.project(jsonlReopened.getActiveBranch(branchAnthropicId));
            assertEquals("Order ORD-9001 Investigation", projected.title());
            assertNotNull(projected.activeModel());
            assertEquals(MODEL_DEEPSEEK, projected.activeModel().modelId());
            assertEquals("VIP", projected.state().get("ticket").get("tier"));
            assertTrue(projected.messages().size() >= 4);
        }
    }
}
