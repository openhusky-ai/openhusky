package dev.openhusky.cluster.jdbc.live;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.OpenAiChatCompletionsProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.*;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Repeatable {@code @Tag("live")} end-to-end test against a configured LiteLLM gateway
 * (RFC-033 §7): query orders -> ask_user -> user answer -> approval -> async pickup -> callback -> summary.
 *
 * <p>Uses synthetic business data only and never modifies gateway configuration.</p>
 *
 * <p>Env vars: {@code LITELLM_BASE_URL}, {@code LITELLM_API_KEY}, optional {@code LITELLM_MODEL}.</p>
 */
@Tag("live")
class InteractionLiteLlmLiveTest {

    @Test
    void realLiteLlmEndToEndRefundFlowWithZeroWaitingInference() {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "LITELLM_API_KEY not set");
        String modelId = System.getenv().getOrDefault("LITELLM_MODEL", "gpt-4o-mini");

        ModelSpec spec = new ModelSpec(
                modelId, "litellm", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
        ProviderConfig cfg = ProviderConfig.builder("litellm", baseUrl.replaceFirst("/v1/?$", "")).apiKey(apiKey).build();
        LlmProvider rawProvider = new OpenAiChatCompletionsProvider(cfg);
        AtomicInteger llmCalls = new AtomicInteger();
        LlmClient countingClient = LlmClient.of((LlmProvider) (req, sig, onEvent) -> {
            llmCalls.incrementAndGet();
            return rawProvider.stream(req, sig, onEvent);
        });

        Principal user = Principal.of("demo-user", "demo-tenant");
        Principal pickupSvc = Principal.of("pickup-svc", "demo-tenant");

        AtomicInteger orders = new AtomicInteger();
        var sent = new java.util.concurrent.CompletableFuture<ExternalJobAdapter.DispatchRequest>();
        AgentTool queryOrders = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("query_orders", "Return recent synthetic orders for the user",
                        JsonNodeFactory.instance.objectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return true; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                orders.incrementAndGet();
                return ToolResult.ok("[{\"id\":\"o1\",\"item\":\"Headset\"},{\"id\":\"o2\",\"item\":\"Cable\"}]");
            }
        };
        InteractionTool bookPickup = new InteractionTool() {
            @Override public ToolSpec spec() {
                ObjectNode s = JsonNodeFactory.instance.objectNode().put("type", "object");
                s.putObject("properties").putObject("orderId").put("type", "string");
                s.putArray("required").add("orderId");
                return new ToolSpec("book_pickup", "Schedule async logistics pickup for an order", s);
            }
            @Override public InteractionKind kind() { return InteractionKind.EXTERNAL; }
            @Override public String adapterId() { return "pickup"; }
            @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) {
                return new InteractionPlan.ExternalJob("pickup",
                        JsonNodeFactory.instance.objectNode().put("orderId", String.valueOf(args.get("orderId"))),
                        Duration.ofMinutes(30));
            }
        };

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager();
        InMemoryApprovalStore as = new InMemoryApprovalStore();
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, ss);

        AgentRuntime runtime = AgentRuntime.builder()
                .model(spec).llmClient(countingClient)
                .systemPrompt("Help user return an order: call query_orders, then ask_user with single-choice field 'order' and text field 'reason', then call book_pickup after user responds, and finally summarize the confirmation number.")
                .sessionStore(ss).leaseManager(lm).approvalStore(as).turnStore(ts).toolExecutionJournal(journal)
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("query_orders").allow("ask_user").requireApproval("book_pickup").build())
                .interactionConfig(InteractionConfig.builder()
                        .enabled(true)
                        .adapter("pickup", (req, sig) -> {
                            sent.complete(req);
                            return ExternalJobAdapter.DispatchOutcome.accepted();
                        })
                        .callbackPolicy((svc, req) -> pickupSvc.id().equals(svc.id()) && "pickup".equals(req.adapterId()))
                        .build())
                .tool(queryOrders).tool(new AskUserTool()).tool(bookPickup)
                .build();

        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as)
                .workerEnabled(false).build()) {
            TurnRecord turn = dtr.submit(user, TurnSubmission.builder("litellm-refund-1", "I want to return an order").build());
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord afterFirst = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_INTERACTION, afterFirst.status());

            int callsWhileWaiting = llmCalls.get();
            PendingInteraction q = dtr.pendingInteraction(user, turn.turnId()).orElseThrow();
            assertEquals(InteractionKind.USER, q.kind());
            assertTrue(orders.get() > 0);
            assertFalse(dtr.processNextTurnOnce());
            assertEquals(callsWhileWaiting, llmCalls.get(), "Zero inference calls allowed while waiting for user");

            ObjectNode ans = JsonNodeFactory.instance.objectNode();
            for (InteractionPlan.Field f : q.question().fields()) {
                if (f.type() == InteractionPlan.FieldType.TEXT) ans.put(f.id(), "Wrong model");
                else if (f.type() == InteractionPlan.FieldType.SINGLE) ans.put(f.id(), f.options().get(0).value());
                else ans.putArray(f.id()).add(f.options().get(0).value());
            }
            dtr.answer(user, turn.turnId(), q.interactionId(), "user-ans-1", ans);
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord waitApproval = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, waitApproval.status());

            dtr.resumeApproval(user, turn.turnId(), waitApproval.checkpoint().activeApprovalId(), ApprovalDecision.approveOnce());
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord waitExt = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_INTERACTION, waitExt.status());

            InteractionRecord extRow = ts.findOpenInteraction(turn.turnId(), turn.executionIncarnation()).orElseThrow();
            dtr.runInteractionMaintenanceOnce();
            int calls = llmCalls.get();
            var request = sent.orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
            assertEquals(extRow.interactionId(), request.interactionId());
            assertFalse(dtr.processNextTurnOnce());
            assertEquals(calls, llmCalls.get());
            String confirmation = "V" + java.util.UUID.randomUUID().toString().substring(0, 8);
            dtr.completeExternal(pickupSvc, turn.turnId(), extRow.interactionId(), "pickup-cb-1",
                    ExternalJobResult.ok("Reservation " + confirmation));
            assertTrue(dtr.processNextTurnOnce());

            TurnRecord done = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertTrue(done.finalOutputText().contains(confirmation));
            System.out.println("LiteLLM calls=" + llmCalls.get() + ", orders=" + orders.get());
        }
    }
}
