package dev.openhusky.core.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolSearchRequest;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit and integration tests for RFC-032 progressive tool discovery.
 */
class ToolDiscoveryTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-a");
    private static final Principal TENANT_B_ALICE = Principal.of("alice", "tenant-b");

    private static ObjectNode simpleSchema(String fieldName) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject(fieldName).put("type", "string");
        return schema;
    }

    private static AgentTool tool(String name, String description, boolean readOnly,
                                  ToolExecutionMode mode, AtomicInteger callCounter) {
        ToolSpec spec = new ToolSpec(name, description, simpleSchema("input"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return readOnly;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return mode;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                if (callCounter != null) {
                    callCounter.incrementAndGet();
                }
                return ToolResult.ok("ran:" + name);
            }
        };
    }

    private static AgentTool roTool(String name, String description) {
        return tool(name, description, true, ToolExecutionMode.PARALLEL_SAFE, null);
    }

    private static AgentTool rwTool(String name, String description, AtomicInteger counter) {
        return tool(name, description, false, ToolExecutionMode.SEQUENTIAL, counter);
    }

    private static ChatResponse toolCallResponse(String callId, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(callId, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse toolCallsResponse(List<ContentBlock.ToolCallBlock> calls) {
        return new ChatResponse(
                new Message.AssistantMessage(List.copyOf(calls), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }

    private static List<String> toolNames(ChatRequest req) {
        return req.tools().stream().map(ToolSpec::name).toList();
    }

    // ---- Default compatibility & config validation ----

    @Test
    void disabledByDefaultPreservesExistingBehaviorAndUserSearchToolsName() {
        AtomicInteger userSearchCalls = new AtomicInteger();
        AgentTool userSearchTools = rwTool("search_tools", "Custom user search tool", userSearchCalls);
        AgentTool alpha = roTool("alpha", "Alpha tool");
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, signal, sink) -> {
            requests.add(req);
            if (requests.size() == 1) {
                return toolCallResponse("c1", "search_tools", "{\"input\":\"x\"}");
            }
            return textResponse("done");
        };

        // Under readOnly(), a non-readOnly user tool named search_tools must still be DENIED when discovery is OFF.
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider(provider)
                .systemPrompt("Base prompt")
                .tool(alpha)
                .tool(userSearchTools)
                .permissionPolicy(PermissionPolicy.readOnly())
                .build()) {
            assertNull(rt.toolDiscovery());
            AgentSession session = rt.openSession("s-off", ALICE);
            session.prompt("go");

            assertEquals(List.of("alpha"), toolNames(requests.get(0)));
            assertEquals("Base prompt", requests.get(0).systemPrompt());
            assertEquals(0, userSearchCalls.get());
            assertTrue(session.projectedState().isEmpty());
        }
    }

    @Test
    void configValidatesPositiveBudgetsAndMinCatalogBytes() {
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().maxCatalogBytes(255));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().maxActiveTools(0));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().maxActiveBytes(0));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().defaultLimit(0));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().maxLimit(0));
        assertThrows(IllegalArgumentException.class, () -> ToolDiscoveryConfig.builder().maxLimit(33));
        assertThrows(IllegalArgumentException.class,
                () -> ToolDiscoveryConfig.builder().defaultLimit(10).maxLimit(8).build());
        assertThrows(NullPointerException.class, () -> ToolDiscoveryConfig.builder().classifier(null));
        assertDoesNotThrow(() -> ToolDiscoveryConfig.builder().maxCatalogBytes(256).build());
    }

    @Test
    void definitionPropagatesToolDiscoveryThroughSnapshotCopyToBuilderAndRuntimes() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().startsWith("gh_") ? Exposure.deferred("github") : Exposure.direct())
                .maxCatalogBytes(1024)
                .maxActiveTools(4)
                .maxActiveBytes(4096)
                .build();

        AgentDefinition def = AgentDefinition.builder("agent-a")
                .model(MODEL)
                .tool(roTool("local_ping", "Ping"))
                .tool(roTool("gh_issue", "Create GitHub issue"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build();
        assertSame(cfg, def.toolDiscovery());
        assertSame(cfg, def.toBuilder().build().toolDiscovery());

        try (AgentRuntime rt = AgentRuntime.builder(def).provider((req, s, k) -> textResponse("ok")).build()) {
            assertSame(cfg, rt.toolDiscovery());
            assertSame(cfg, rt.toBuilder().build().toolDiscovery());
        }
    }

    // ---- Three modes, catalog appendix, escaping, prefix stability & ordering ----

    @Test
    void threeModesOrderingEscapingSummaryTruncationAndStablePrefix() {
        String longDescFirstLine = "😀".repeat(170) + "\nSECOND LINE MUST NOT APPEAR";
        AgentTool d1 = roTool("local_a", "Direct A");
        AgentTool d2 = roTool("local_b", "Direct B");
        AgentTool s1 = roTool("order_lookup", longDescFirstLine);
        AgentTool s2 = roTool("order_cancel", "Cancel order\twith\u0007control");
        AgentTool g1 = roTool("gh_create_pr", "Create GitHub PR");
        AgentTool g2 = roTool("gh_list_prs", "List GitHub PRs");
        AgentTool sl1 = roTool("slack_post", "Post Slack message");
        AgentTool u1 = roTool("misc_tool", "Ungrouped deferred");

        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> switch (t.spec().name()) {
                    case "local_a", "local_b" -> null; // null treated as DIRECT
                    case "order_lookup", "order_cancel" -> Exposure.summary("secret_summary_group");
                    case "gh_create_pr", "gh_list_prs" -> Exposure.deferred("github\nline2");
                    case "slack_post" -> Exposure.deferred("slack");
                    default -> Exposure.deferred();
                })
                .build();

        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, signal, sink) -> {
            requests.add(req);
            if (requests.size() == 1) {
                // Activate sl1 then s1 (reverse of catalog order) to verify activated tools keep original catalog order
                return toolCallResponse("c1", "search_tools", "{\"names\":[\"slack_post\",\"order_lookup\"]}");
            }
            return textResponse("done");
        };

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider(provider)
                .systemPrompt("SYS")
                .tools(d1, s1, g1, g2, s2, sl1, u1, d2)
                .permissionPolicy(PermissionPolicy.readOnly())
                .toolDiscovery(cfg)
                .build()) {
            AgentSession session = rt.openSession("s-modes", ALICE);
            session.prompt("find tools");

            assertEquals(2, requests.size());
            // Round 1: DIRECT in original order, then search_tools
            assertEquals(List.of("local_a", "local_b", "search_tools"), toolNames(requests.get(0)));
            // Round 2: DIRECT, search_tools, activated in ORIGINAL catalog order (order_lookup before slack_post)
            assertEquals(List.of("local_a", "local_b", "search_tools", "order_lookup", "slack_post"),
                    toolNames(requests.get(1)));

            // Appendix is identical across rounds (stable prefix!)
            String sys1 = requests.get(0).systemPrompt();
            String sys2 = requests.get(1).systemPrompt();
            assertEquals(sys1, sys2);

            // Header + truncation notice budget invariant
            assertTrue(ToolDiscoveryView.HEADER_AND_NOTICE_BYTES <= 256,
                    "Header + truncation notice must be <= 256 bytes, was " + ToolDiscoveryView.HEADER_AND_NOTICE_BYTES);

            // DEFERRED group names appear first, deduplicated, escaped; ungrouped hint once; then SUMMARY
            assertTrue(sys1.contains("- group: github\\nline2"));
            assertEquals(1, countOccurrences(sys1, "- group: github\\nline2"));
            assertTrue(sys1.contains("- group: slack"));
            assertTrue(sys1.indexOf("- group: github\\nline2") < sys1.indexOf("- group: slack"));
            assertTrue(sys1.indexOf("- group: slack") < sys1.indexOf(ToolDiscoveryView.UNGROUPED_DEFERRED_LINE.trim()));
            assertTrue(sys1.indexOf("- group: slack") < sys1.indexOf("- order_lookup:"));
            assertFalse(sys1.contains("secret_summary_group"), "SUMMARY group name must not appear in appendix");
            assertFalse(sys1.contains("SECOND LINE MUST NOT APPEAR"));
            assertFalse(sys1.contains("\u0007"));
            assertTrue(sys1.contains("\\t"));
            assertTrue(sys1.contains("\\u0007"));
            // 160 emojis (640 UTF-8 bytes), not 170
            assertEquals(160, countOccurrences(sys1, "😀"));
        }
    }

    @Test
    void catalogAppendixTruncatesFirstOverLimitLineAndAllSubsequentWithinMaxBytes() {
        List<AgentTool> tools = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tools.add(roTool("t_" + i, "Description " + "x".repeat(40) + " #" + i));
        }
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.summary())
                .maxCatalogBytes(280)
                .build();
        AtomicReference<ChatRequest> captured = new AtomicReference<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    captured.set(req);
                    return textResponse("ok");
                })
                .tools(tools)
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-trunc", ALICE).prompt("hi");
            String appendix = captured.get().systemPrompt();
            int bytes = appendix.getBytes(StandardCharsets.UTF_8).length;
            assertTrue(bytes <= 280, "Catalog appendix exceeded 280 bytes: " + bytes);
            assertTrue(appendix.endsWith(ToolDiscoveryView.TRUNCATION_NOTICE));
            assertFalse(appendix.contains("t_19"));
        }
    }

    @Test
    void classifierExceptionPropagatesAndHandoffBypassesClassifier() {
        ToolDiscoveryConfig throwingCfg = ToolDiscoveryConfig.builder()
                .classifier(t -> {
                    throw new IllegalStateException("classifier boom");
                })
                .build();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> textResponse("ok"))
                .tool(roTool("a", "A"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(throwingCfg)
                .build()) {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> rt.openSession("s-boom", ALICE).prompt("hi"));
            assertTrue(ex.getMessage().contains("classifier boom"));
        }

        AtomicBoolean handoffClassified = new AtomicBoolean(false);
        ToolDiscoveryConfig handoffCfg = ToolDiscoveryConfig.builder()
                .classifier(t -> {
                    if (t.spec().name().startsWith("transfer_to_")) {
                        handoffClassified.set(true);
                        return Exposure.deferred("should_be_ignored");
                    }
                    return Exposure.deferred("work");
                })
                .build();
        AgentProfile sales = AgentProfile.builder("sales")
                .description("Sales")
                .inheritRuntimeTools(true)
                .handoffTarget("billing")
                .build();
        AgentProfile billing = AgentProfile.builder("billing").description("Billing").tool(roTool("invoice", "Invoice")).build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    return textResponse("ok");
                })
                .profile(sales)
                .profile(billing)
                .defaultProfileId("sales")
                .tool(roTool("sales_extra", "Extra"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(handoffCfg)
                .build()) {
            rt.openSession("s-ho", ALICE).prompt("hi");
            assertFalse(handoffClassified.get(), "HandoffTool must bypass classifier");
            assertEquals(List.of("transfer_to_billing", "search_tools"), toolNames(reqs.get(0)));
        }
    }

    // ---- Conflicts, toolFilter & permissions ----

    @Test
    void reservedSearchToolsNameConflictsRejectedAtBuildOrResolve() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.defaults();
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .model(MODEL)
                .provider((r, s, k) -> textResponse("ok"))
                .tool(roTool("search_tools", "conflict"))
                .toolDiscovery(cfg)
                .build());

        AgentDefinition defNoDiscovery = AgentDefinition.builder("d")
                .model(MODEL)
                .tool(roTool("search_tools", "conflict"))
                .build();
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder(defNoDiscovery)
                .provider((r, s, k) -> textResponse("ok"))
                .toolDiscovery(cfg)
                .build());

        AgentProfile profWithConflict = AgentProfile.builder("p")
                .description("P")
                .tool(roTool("search_tools", "conflict"))
                .build();
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .model(MODEL)
                .provider((r, s, k) -> textResponse("ok"))
                .profile(profWithConflict)
                .toolDiscovery(cfg)
                .build());

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((r, s, k) -> textResponse("ok"))
                .toolProvider(ctx -> List.of(roTool("search_tools", "dyn conflict")))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            assertThrows(IllegalStateException.class, () -> rt.openSession("s-dyn", ALICE).prompt("hi"));
        }
    }

    @Test
    void permissionsAllowSearchUnderReadOnlyAndWriteApprovalPresetsAndMapExplicitRequireApprovalToDeny() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().equals("local") ? Exposure.direct() : Exposure.deferred("grp"))
                .build();

        // readOnly() allows search_tools, finds read-only tool, never sees denied write tool
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        AtomicInteger approvalCalls = new AtomicInteger();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallResponse("c1", "search_tools", "{\"names\":[\"secret_write\",\"ro_hidden\"]}");
                    }
                    return textResponse("ok");
                })
                .tools(roTool("local", "Local"), roTool("ro_hidden", "RO hidden"), rwTool("secret_write", "Write", null))
                .permissionPolicy(PermissionPolicy.readOnly())
                .approvalHandler((req, signal) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-ro", ALICE).prompt("go");
            assertEquals(List.of("local", "search_tools"), toolNames(reqs.get(0)));
            assertEquals(List.of("local", "search_tools", "ro_hidden"), toolNames(reqs.get(1)));
            assertEquals(0, approvalCalls.get());
        }

        // requireApprovalForWrites() also allows search_tools without entering approval
        reqs.clear();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallResponse("c1", "search_tools", "{\"query\":\"hidden\"}");
                    }
                    return textResponse("ok");
                })
                .tools(roTool("local", "Local"), rwTool("hidden_write", "Hidden write", null))
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalHandler((req, signal) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-rw", ALICE).prompt("go");
            assertEquals(List.of("local", "search_tools", "hidden_write"), toolNames(reqs.get(1)));
            assertEquals(0, approvalCalls.get());
        }

        // Explicit requireApproval("search_tools") maps to DENY (never enters approval, hides entry & appendix)
        reqs.clear();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    return textResponse("ok");
                })
                .systemPrompt("Base")
                .tools(roTool("local", "Local"), roTool("hidden", "Hidden"))
                .permissionPolicy(PermissionPolicy.failClosed().allow("*").requireApproval("search_tools").build())
                .approvalHandler((req, signal) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-deny-appr", ALICE).prompt("go");
            assertEquals(List.of("local"), toolNames(reqs.get(0)));
            assertEquals("Base", reqs.get(0).systemPrompt());
            assertEquals(0, approvalCalls.get());
        }

        // toolFilter rejecting search_tools hides entry and appendix
        reqs.clear();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    return textResponse("ok");
                })
                .systemPrompt("Base")
                .tools(roTool("local", "Local"), roTool("hidden", "Hidden"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-filter", ALICE).prompt("go",
                    RunOptions.builder().toolFilter(t -> !"search_tools".equals(t.spec().name())).build(),
                    e -> {});
            assertEquals(List.of("local"), toolNames(reqs.get(0)));
            assertEquals("Base", reqs.get(0).systemPrompt());
        }
    }

    @Test
    void guessedUndisclosedAllowedToolStillExecutesThroughNormalLookupAndAuth() {
        AtomicInteger calls = new AtomicInteger();
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .build();
        AtomicInteger step = new AtomicInteger();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    if (step.getAndIncrement() == 0) {
                        assertEquals(List.of("search_tools"), toolNames(req));
                        return toolCallResponse("c1", "hidden_ok", "{\"input\":\"hi\"}");
                    }
                    return textResponse("done");
                })
                .tool(rwTool("hidden_ok", "Allowed hidden tool", calls))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-guess", ALICE).prompt("go");
            assertEquals(1, calls.get());
        }
    }

    // ---- Strict parameter validation ----

    @Test
    void searchToolsValidatesArgumentsStrictlyAndDoesNotMutateState() {
        List<String> invalidPayloads = List.of(
                "{}",
                "{\"query\":\"foo\",\"names\":[\"a\"]}",
                "{\"query\":\"foo\",\"extra\":1}",
                "{\"query\":null}",
                "{\"query\":\"   \"}",
                "{\"query\":\"" + "a".repeat(257) + "\"}",
                "{\"query\":\"foo\",\"limit\":1.0}",
                "{\"query\":\"foo\",\"limit\":1.5}",
                "{\"query\":\"foo\",\"limit\":\"2\"}",
                "{\"query\":\"foo\",\"limit\":0}",
                "{\"query\":\"foo\",\"limit\":33}",
                "{\"query\":\"foo\",\"limit\":null}",
                "{\"names\":[]}",
                "{\"names\":[\"a\"],\"limit\":1}",
                "{\"names\":[\"  \"]}",
                "{\"names\":[123]}",
                "{\"names\":null}"
        );
        ToolSearchTool search = new ToolSearchTool(
                ToolDiscoveryConfig.defaults(),
                List.of(new ToolDiscoveryIndex.Candidate(roTool("a", "Tool A"), Exposure.deferred(), 0)),
                "fp",
                () -> new AgentSession.PolicyState(0L, PermissionPolicy.allowAll(), false));

        for (String json : invalidPayloads) {
            Map<String, Object> args = assertDoesNotThrow(() -> ToolInvocationRunner.parseArgsStrict(json), json);
            ToolResult result = search.execute(null, args);
            assertTrue(result.isError(), "Expected error for payload: " + json);
            assertFalse(result.hasStateDelta(), "Invalid payload must not emit stateDelta: " + json);
        }

        List<String> thirtyThree = new ArrayList<>();
        for (int i = 0; i < 33; i++) {
            thirtyThree.add("n" + i);
        }
        ToolResult tooMany = search.execute(null, Map.of("names", thirtyThree));
        assertTrue(tooMany.isError());
        assertFalse(tooMany.hasStateDelta());
    }

    @Test
    void exactNamesLookupDedupesInInputOrderAndDoesNotLeakMissingOrDenied() {
        ToolSearchTool search = new ToolSearchTool(
                ToolDiscoveryConfig.defaults(),
                List.of(
                        new ToolDiscoveryIndex.Candidate(roTool("b", "Tool B"), Exposure.deferred(), 0),
                        new ToolDiscoveryIndex.Candidate(roTool("a", "Tool A"), Exposure.deferred(), 1)
                ),
                "fp",
                () -> new AgentSession.PolicyState(0L, PermissionPolicy.failClosed().allow("a", "b").deny("secret").build(), false));

        ToolResult none = search.execute(null, Map.of("names", List.of("missing", "secret")));
        assertFalse(none.isError());
        assertFalse(none.hasStateDelta());
        assertEquals(0, none.details().get("matchedCount"));

        ToolResult found = search.execute(null, Map.of("names", List.of("a", "missing", "b", "a", "secret")));
        assertFalse(found.isError());
        assertEquals(2, found.details().get("matchedCount"));
        assertEquals(2, found.details().get("activatedCount"));
        var slot = assertInstanceOf(Map.class, found.stateDelta().get("slot"));
        assertEquals(List.of("a", "b"), slot.get("names"));
    }

    // ---- BM25 English & Chinese recall & ranking ----

    @Test
    void bm25HandlesEnglishChineseTokenizationExactNameNameWeightingAndAllGroupTermRecall() {
        List<ToolDiscoveryIndex.Candidate> corpus = List.of(
                new ToolDiscoveryIndex.Candidate(roTool("getHTTPResponse", "Fetch HTTP response"), Exposure.deferred("net"), 0),
                new ToolDiscoveryIndex.Candidate(roTool("create_order", "Create a new customer order"), Exposure.deferred("orders"), 1),
                new ToolDiscoveryIndex.Candidate(roTool("order_lookup", "Query order status by id"), Exposure.deferred("orders"), 2),
                new ToolDiscoveryIndex.Candidate(roTool("查询订单详情", "根据订单号查询订单详情信息"), Exposure.deferred("orders"), 3),
                new ToolDiscoveryIndex.Candidate(roTool("取消订单", "取消待支付订单"), Exposure.deferred("orders"), 4),
                new ToolDiscoveryIndex.Candidate(roTool("common_a", "Shared group keyword"), Exposure.deferred("shared"), 5),
                new ToolDiscoveryIndex.Candidate(roTool("common_b", "Shared group keyword"), Exposure.deferred("shared"), 6)
        );

        var bm25 = ToolDiscoveryConfig.defaults().searchStrategy();
        var candidates = ToolDiscoveryIndex.toSearchCandidates(corpus, Map.of());
        java.util.function.Function<String, List<String>> search = query ->
                bm25.search(new ToolSearchRequest(query, 8, candidates, ALICE, "test", null));

        // Exact name placed first
        assertEquals("order_lookup", search.apply("order_lookup").get(0));
        // camelCase / acronym splitting
        assertEquals(List.of("getHTTPResponse"), search.apply("http response"));
        // snake_case splitting + name tf counted 2x ranks create_order ahead of order_lookup for "create order"
        assertEquals("create_order", search.apply("create order").get(0));
        // Chinese bigram query
        assertEquals("查询订单详情", search.apply("查询订单").get(0));
        // Chinese single-char query
        assertEquals("取消订单", search.apply("取").get(0));
        // Term present in ALL documents still has positive IDF (all recalled, ties broken by tool name)
        List<String> shared = search.apply("shared");
        assertEquals(List.of("common_a", "common_b"), shared);
        // Zero-score query returns empty
        assertTrue(search.apply("nonexistenttermxyz").isEmpty());
    }

    // ---- Budget, lazy serialization, eviction, priority refresh & metrics ----

    @Test
    void budgetSkipsOversizedContinuesTryingSmallerRefreshesPriorityAndSerializesLazily() {
        AgentTool small1 = roTool("s1", "small one");
        AgentTool medium = roTool("m1", "medium " + "d".repeat(60));
        AgentTool small2 = roTool("s2", "small two");
        AgentTool huge = roTool("huge", "huge " + "h".repeat(500));
        AgentTool untouched = new AgentTool() {
            final ToolSpec spec = new ToolSpec("untouched_xyz", "completely unrelated", new ObjectNode(MAPPER.getNodeFactory()) {
                @Override
                public void serialize(com.fasterxml.jackson.core.JsonGenerator g,
                                      com.fasterxml.jackson.databind.SerializerProvider provider) {
                    throw new AssertionError("Unselected tool must never be serialized for budget accounting");
                }
            });

            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("u");
            }
        };

        int s1Bytes = ToolSearchTool.measureCompactJsonUtf8Bytes(small1.spec());
        int mBytes = ToolSearchTool.measureCompactJsonUtf8Bytes(medium.spec());
        int s2Bytes = ToolSearchTool.measureCompactJsonUtf8Bytes(small2.spec());
        int maxBytes = s1Bytes + s2Bytes + 10; // fits s1+s2, cannot fit m1+s1

        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .maxActiveTools(4)
                .maxActiveBytes(maxBytes)
                .build();

        List<ToolDiscoveryIndex.Candidate> cands = List.of(
                new ToolDiscoveryIndex.Candidate(small1, Exposure.deferred("grp"), 0),
                new ToolDiscoveryIndex.Candidate(medium, Exposure.deferred("grp"), 1),
                new ToolDiscoveryIndex.Candidate(small2, Exposure.deferred("grp"), 2),
                new ToolDiscoveryIndex.Candidate(huge, Exposure.deferred("grp"), 3),
                new ToolDiscoveryIndex.Candidate(untouched, Exposure.deferred("grp"), 4)
        );
        ToolSearchTool search = new ToolSearchTool(cfg, cands, "fp",
                () -> new AgentSession.PolicyState(0L, PermissionPolicy.allowAll(), false));

        // 1. Activate s1 and s2
        ToolResult r1 = search.execute(ctxWithState(Map.of()), Map.of("names", List.of("s1", "s2")));
        assertEquals(2, r1.details().get("activatedCount"));
        assertEquals(0, r1.details().get("evictedCount"));
        assertEquals(s1Bytes + s2Bytes, r1.details().get("activeBytes"));
        assertFalse(r1.details().containsKey("query"));
        assertFalse(r1.details().containsKey("names"));

        // 2. Refresh s2 -> priority moved to front, activatedCount == 0
        Map<String, Map<String, Object>> state1 = Map.of(ToolDiscoveryConfig.STATE_NAMESPACE, r1.stateDelta());
        ToolResult r2 = search.execute(ctxWithState(state1), Map.of("names", List.of("s2")));
        assertEquals(0, r2.details().get("activatedCount"));
        assertEquals(0, r2.details().get("evictedCount"));
        var afterRefresh = assertInstanceOf(Map.class, r2.stateDelta().get("slot"));
        assertEquals(List.of("s2", "s1"), afterRefresh.get("names"));

        // 3. Request huge tool alone -> explicit notice, NOT activated, no stateDelta
        Map<String, Map<String, Object>> state2 = Map.of(ToolDiscoveryConfig.STATE_NAMESPACE, r2.stateDelta());
        ToolResult rHuge = search.execute(ctxWithState(state2), Map.of("names", List.of("huge")));
        assertFalse(rHuge.hasStateDelta());
        assertTrue(rHuge.plainText().contains("NOT activated"));
        assertEquals(0, rHuge.details().get("activatedCount"));

        // 4. Request medium (fits alone, evicts s2 and s1 because maxBytes < mBytes + s1Bytes)
        assertTrue(mBytes <= maxBytes);
        ToolResult rMed = search.execute(ctxWithState(state2), Map.of("names", List.of("m1")));
        assertEquals(1, rMed.details().get("activatedCount"));
        assertEquals(2, rMed.details().get("evictedCount"));
        assertEquals(mBytes, rMed.details().get("activeBytes"));
    }

    @Test
    void multipleSequentialSearchesInSameBatchMergeInOrder() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .maxActiveTools(2)
                .build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallsResponse(List.of(
                                new ContentBlock.ToolCallBlock("c1", "search_tools", "{\"names\":[\"t1\"]}"),
                                new ContentBlock.ToolCallBlock("c2", "search_tools", "{\"names\":[\"t2\"]}"),
                                new ContentBlock.ToolCallBlock("c3", "search_tools", "{\"names\":[\"t3\"]}")
                        ));
                    }
                    return textResponse("done");
                })
                .tools(roTool("t1", "One"), roTool("t2", "Two"), roTool("t3", "Three"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-multi", ALICE).prompt("go");
            // maxActiveTools=2, last two admitted in original catalog order: t2, t3
            assertEquals(List.of("search_tools", "t2", "t3"), toolNames(reqs.get(1)));
        }
    }

    // ---- Scope isolation, reopen, forceNoTools, dynamic refresh, disable-after-patch ----

    @Test
    void scopeFingerprintDistinguishesNoProfileFromNamedRootProfileAndIsolatesTenants() {
        String noProf = ToolDiscoveryState.computeScopeFingerprint(ALICE, null);
        String namedRoot = ToolDiscoveryState.computeScopeFingerprint(ALICE, "root");
        String otherUser = ToolDiscoveryState.computeScopeFingerprint(BOB, null);
        String otherTenant = ToolDiscoveryState.computeScopeFingerprint(TENANT_B_ALICE, null);

        assertNotEquals(noProf, namedRoot);
        assertNotEquals(noProf, otherUser);
        assertNotEquals(noProf, otherTenant);
        assertNotEquals(otherUser, otherTenant);

        // Corrupt / unknown version / mismatched fingerprint ignored safely
        Map<String, Map<String, Object>> badVersion = Map.of(
                ToolDiscoveryConfig.STATE_NAMESPACE,
                Map.of("slot", Map.of("version", 99, "scopeFingerprint", noProf, "names", List.of("a"))));
        assertTrue(ToolDiscoveryState.readSlotState(badVersion, noProf).names().isEmpty());
        Map<String, Map<String, Object>> wrongFp = Map.of(
                ToolDiscoveryConfig.STATE_NAMESPACE,
                Map.of("slot", Map.of("version", 1, "scopeFingerprint", namedRoot, "names", List.of("a"))));
        assertTrue(ToolDiscoveryState.readSlotState(wrongFp, noProf).names().isEmpty());
        Map<String, Map<String, Object>> floatVer = Map.of(
                ToolDiscoveryConfig.STATE_NAMESPACE,
                Map.of("slot", Map.of("version", 1.0, "scopeFingerprint", noProf, "names", List.of("a"))));
        assertTrue(ToolDiscoveryState.readSlotState(floatVer, noProf).names().isEmpty());
    }

    @Test
    void reopenRestoresActivatedToolsAndDisablingFeatureIgnoresOldPatchSafely() {
        InMemorySessionStore store = new InMemorySessionStore();
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .build();
        AtomicInteger call = new AtomicInteger();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .sessionStore(store)
                .provider((req, s, k) -> {
                    if (call.getAndIncrement() == 0) {
                        return toolCallResponse("c1", "search_tools", "{\"names\":[\"t2\"]}");
                    }
                    return textResponse("ok");
                })
                .tools(roTool("t1", "One"), roTool("t2", "Two"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-reopen", ALICE).prompt("activate");
        }

        // Reopen WITH discovery enabled -> t2 still active
        AtomicReference<ChatRequest> reqEnabled = new AtomicReference<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .sessionStore(store)
                .provider((req, s, k) -> {
                    reqEnabled.set(req);
                    return textResponse("ok");
                })
                .tools(roTool("t1", "One"), roTool("t2", "Two"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-reopen", ALICE).prompt("next");
            assertEquals(List.of("search_tools", "t2"), toolNames(reqEnabled.get()));
        }

        // Reopen WITH discovery disabled -> old patch ignored, full tool list restored
        AtomicReference<ChatRequest> reqDisabled = new AtomicReference<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .sessionStore(store)
                .provider((req, s, k) -> {
                    reqDisabled.set(req);
                    return textResponse("ok");
                })
                .tools(roTool("t1", "One"), roTool("t2", "Two"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            rt.openSession("s-reopen", ALICE).prompt("after disable");
            assertEquals(List.of("t1", "t2"), toolNames(reqDisabled.get()));
            assertFalse(reqDisabled.get().systemPrompt().contains("search_tools"));
        }
    }

    @Test
    void forceNoToolsSuppressesSearchToolsAndCatalogAppendix() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .build();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> textResponse("ok"))
                .systemPrompt("Base")
                .tool(roTool("hidden", "Hidden"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            ModelStepExecutor executor = new ModelStepExecutor(
                    rt, "s-notools", ALICE, null);
            EffectiveRunConfig runConfig = EffectiveRunConfig.resolve(
                    rt, RunOptions.empty(),
                    () -> new AgentSession.ModelBinding(MODEL, null, ReasoningEffort.NONE),
                    () -> new AgentSession.PolicyState(0L, PermissionPolicy.allowAll(), false));
            ChatRequest req = executor.buildChatRequest(
                    MODEL, ReasoningEffort.NONE, runConfig, Map.of(), List.of(), true, null);
            assertTrue(req.tools().isEmpty());
            assertEquals("Base", req.systemPrompt());
        }
    }

    // ---- Compaction, overflow retry & manual compactNow ----

    @Test
    void configuredLimitsAreAdvertisedToTheModel() {
        ToolDiscoveryConfig config = ToolDiscoveryConfig.builder().defaultLimit(2).maxLimit(4).build();
        var search = new ToolSearchTool(config, List.of(), "scope", null);
        String description = search.spec().inputSchema().at("/properties/limit/description").asText();
        assertTrue(description.contains("default 2, max 4"), description);
    }

    @Test
    void overflowRetryAppendsCatalogAppendixExactlyOnce() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("orders"))
                .build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        AtomicInteger attempt = new AtomicInteger();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 2 && attempt.getAndIncrement() == 0) {
                        throw new ContextOverflowException("context length exceeded");
                    }
                    return textResponse("recovered");
                })
                .contextStrategy(request -> {
                    var messages = request.projection().messages();
                    boolean compact = messages.size() > 1 || request.mode() == ContextPipeline.CompactionMode.EMERGENCY;
                    if (!compact) {
                        return new ContextPipeline.PreparedContext(messages, false, null, null, 1, 1, 10);
                    }
                    var branch = request.activeBranch();
                    String anchor = branch.get(branch.size() - 1).id();
                    return new ContextPipeline.PreparedContext(List.of(messages.get(messages.size() - 1)),
                            true, "summary", anchor, messages.size(), 1, 10);
                })
                .systemPrompt("Base")
                .tool(roTool("order_get", "Get order"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            AgentSession session = rt.openSession("s-overflow", ALICE);
            session.prompt("msg1 " + "x".repeat(600));
            session.prompt("msg2 " + "y".repeat(600));
            assertEquals(3, reqs.size(), "Expected exactly one overflow retry");
            String retrySys = reqs.get(reqs.size() - 1).systemPrompt();
            assertEquals(1, countOccurrences(retrySys, ToolDiscoveryView.CATALOG_HEADER));
        }
    }

    @Test
    void manualCompactNowRethrowsProviderFailureWhenDiscoveryEnabled() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("grp"))
                .build();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> textResponse("ok"))
                .tool(roTool("local", "Local"))
                .toolProvider(ctx -> {
                    throw new IllegalStateException("provider down");
                })
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            AgentSession session = rt.openSession("s-compact-fail", ALICE);
            IllegalStateException ex = assertThrows(IllegalStateException.class, session::compactNow);
            assertTrue(ex.getMessage().contains("provider down"));
        }
    }

    // ---- Approval resume (Direct & Durable), mid-batch policy revocation, handoff & eager ----

    @Test
    void directApprovalResumeExecutesRemainingSearchToolsInSameBatch() {
        AtomicInteger writeCalls = new AtomicInteger();
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().equals("write_op") ? Exposure.direct() : Exposure.deferred("grp"))
                .build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallsResponse(List.of(
                                new ContentBlock.ToolCallBlock("c1", "write_op", "{\"input\":\"x\"}"),
                                new ContentBlock.ToolCallBlock("c2", "search_tools", "{\"names\":[\"hidden_ro\"]}")
                        ));
                    }
                    return textResponse("done");
                })
                .tools(rwTool("write_op", "Write", writeCalls), roTool("hidden_ro", "Hidden RO"))
                .permissionPolicy(PermissionPolicy.failClosed().allow("hidden_ro").requireApproval("write_op").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .toolDiscovery(cfg)
                .build()) {
            AgentSession session = rt.openSession("s-dir-appr", ALICE);
            RunResult suspended = session.prompt("run");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            assertEquals(0, writeCalls.get());

            RunResult resumed = session.resumeApproval(
                    suspended.pendingApproval().orElseThrow().approvalId(), ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
            assertEquals(1, writeCalls.get());
            assertEquals(List.of("write_op", "search_tools", "hidden_ro"), toolNames(reqs.get(1)));
        }
    }

    @Test
    void durableFirstSearchCommittedResumesSecondSearchWithoutRerunningFirst() {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turns = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(),
                sessions,
                approvals,
                java.time.Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turns, sessions);
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().equals("write_op") ? Exposure.direct() : Exposure.deferred("grp"))
                .build();
        AtomicInteger writeCalls = new AtomicInteger();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();

        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .sessionStore(sessions)
                .turnStore(turns)
                .leaseManager(turns.leaseManager())
                .toolExecutionJournal(journal)
                .approvalStore(approvals)
                .approvalMode(ApprovalMode.SUSPEND)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallsResponse(List.of(
                                new ContentBlock.ToolCallBlock("c1", "search_tools", "{\"names\":[\"t1\"]}"),
                                new ContentBlock.ToolCallBlock("c2", "write_op", "{\"input\":\"x\"}"),
                                new ContentBlock.ToolCallBlock("c3", "search_tools", "{\"names\":[\"t2\"]}")
                        ));
                    }
                    return textResponse("done");
                })
                .tools(rwTool("write_op", "Write", writeCalls), roTool("t1", "T1"), roTool("t2", "T2"))
                .permissionPolicy(PermissionPolicy.failClosed().allow("t1", "t2").requireApproval("write_op").build())
                .toolDiscovery(cfg)
                .build();
             DurableTurnRuntime worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            worker.submit(ALICE, TurnSubmission.builder("s-dur", "go").turnId("t-dur").build());
            assertTrue(worker.processNextTurnOnce());
            var pending = worker.getTurn(ALICE, "t-dur").orElseThrow();
            String approvalId = pending.checkpoint().activeApprovalId();
            assertNotNull(approvalId);
            assertEquals(0, writeCalls.get());

            worker.resumeApproval(ALICE, "t-dur", approvalId, ApprovalDecision.approveOnce());
            assertTrue(worker.processNextTurnOnce());
            assertEquals(1, writeCalls.get());
            assertEquals(List.of("write_op", "search_tools", "t1", "t2"), toolNames(reqs.get(1)));
            // Verify journal recorded c1, c2, c3 as COMPLETED exactly once
            var journalEntries = journal.listByTurn("t-dur");
            assertEquals(3, journalEntries.size());
            assertTrue(journalEntries.stream().allMatch(e -> e.status() == JournalEntryStatus.COMPLETED));
        }
    }

    @Test
    void policyChangeWhileModelRunsCannotSuspendSearchOrPublishAStatePatch() {
        var session = new AtomicReference<AgentSession>();
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        var config = ToolDiscoveryConfig.builder().classifier(t -> Exposure.deferred("billing")).build();
        try (var runtime = AgentRuntime.builder().model(MODEL).toolDiscovery(config)
                .tool(roTool("balance", "Balance")).permissionPolicy(PermissionPolicy.allowAll())
                .approvalMode(ApprovalMode.SUSPEND)
                .provider((req, signal, sink) -> {
                    requests.add(req);
                    if (requests.size() == 1) {
                        session.get().setPermissionPolicy(PermissionPolicy.failClosed()
                                .allow("balance").requireApproval("search_tools").build());
                        return toolCallResponse("s1", "search_tools", "{\"query\":\"balance\"}");
                    }
                    return textResponse("done");
                }).build()) {
            session.set(runtime.openSession("policy-change", ALICE));
            session.get().prompt("go", events::add);
            assertEquals(2, requests.size());
            assertEquals(List.of("search_tools"), toolNames(requests.get(0)));
            assertTrue(requests.get(1).tools().isEmpty());
            assertFalse(requests.get(1).systemPrompt().contains("billing"));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolCallFinished f && f.isError()));
            assertFalse(events.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalRequested
                    || e instanceof AgentEvent.StateDelta));
        }
    }

    @Test
    void midBatchPolicyRevocationRemovesNewlyDeniedCandidatesFromSearch() {
        AtomicReference<PermissionPolicy> livePolicy = new AtomicReference<>(
                PermissionPolicy.failClosed().allow("a", "b").build());
        ToolSearchTool search = new ToolSearchTool(
                ToolDiscoveryConfig.defaults(),
                List.of(
                        new ToolDiscoveryIndex.Candidate(roTool("a", "Alpha"), Exposure.deferred("grp"), 0),
                        new ToolDiscoveryIndex.Candidate(roTool("b", "Beta"), Exposure.deferred("grp"), 1)
                ),
                "fp",
                () -> new AgentSession.PolicyState(1L, livePolicy.get(), false));

        // Revoke "b" before search executes
        livePolicy.set(PermissionPolicy.failClosed().allow("a").deny("b").build());
        ToolResult r1 = search.execute(ctxWithState(Map.of()), Map.of("names", List.of("a", "b")));
        assertFalse(r1.isError());
        assertEquals(1, r1.details().get("matchedCount"));

        // Now revoke search_tools itself
        livePolicy.set(PermissionPolicy.failClosed().allow("a").deny("search_tools").build());
        ToolResult r2 = search.execute(ctxWithState(Map.of()), Map.of("names", List.of("a")));
        assertTrue(r2.isError());
        assertFalse(r2.hasStateDelta());
    }

    @Test
    void handoffTruncatesTrailingSearchToolsAndEagerNeverDispatchesSearchTools() {
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> t.spec().name().startsWith("hidden_") ? Exposure.deferred("grp") : Exposure.direct())
                .build();
        AgentProfile a = AgentProfile.builder("a").description("A").handoffTarget("b").build();
        AgentProfile b = AgentProfile.builder("b").description("B").tool(roTool("b_tool", "B tool")).build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallsResponse(List.of(
                                new ContentBlock.ToolCallBlock("c1", "search_tools", "{\"names\":[\"hidden_1\"]}"),
                                new ContentBlock.ToolCallBlock("c2", "transfer_to_b", "{}"),
                                new ContentBlock.ToolCallBlock("c3", "search_tools", "{\"names\":[\"hidden_2\"]}")
                        ));
                    }
                    return textResponse("done");
                })
                .profile(a)
                .profile(b)
                .defaultProfileId("a")
                .tools(roTool("hidden_1", "H1"), roTool("hidden_2", "H2"))
                .permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true)
                .toolDiscovery(cfg)
                .build()) {
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            AgentSession session = rt.openSession("s-ho-trunc", ALICE);
            session.subscribe(events::add);
            session.prompt("go");

            // c1 executed, c3 skipped because of handoff
            long searchFinishedCount = events.stream()
                    .filter(e -> e instanceof AgentEvent.ToolCallFinished f && "search_tools".equals(f.toolName()))
                    .count();
            assertEquals(1, searchFinishedCount);
            assertTrue(events.stream()
                    .filter(e -> e instanceof AgentEvent.ToolCallFinished f && "search_tools".equals(f.toolName()))
                    .map(e -> (AgentEvent.ToolCallFinished) e)
                    .allMatch(f -> !f.eagerlyExecuted()));
            // After handoff to profile b, profile a's scope fingerprint slot is NOT reused
            assertFalse(toolNames(reqs.get(1)).contains("hidden_1"));
            assertFalse(toolNames(reqs.get(1)).contains("hidden_2"));
        }
    }

    @Test
    void dynamicToolProviderRefreshesBetweenStepsWithoutCaching() {
        AtomicInteger step = new AtomicInteger();
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> Exposure.deferred("dyn"))
                .build();
        List<ChatRequest> reqs = new CopyOnWriteArrayList<>();
        try (AgentRuntime rt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    reqs.add(req);
                    if (reqs.size() == 1) {
                        return toolCallResponse("c1", "search_tools", "{\"names\":[\"v1_tool\"]}");
                    }
                    return textResponse("done");
                })
                .toolProvider(ctx -> {
                    int s = step.incrementAndGet();
                    return s <= 1
                            ? List.of(roTool("v1_tool", "V1"))
                            : List.of(roTool("v2_tool", "V2"));
                })
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            rt.openSession("s-dyn-refresh", ALICE).prompt("go");
            // Step 1 activated v1_tool, step 2 refreshed to only v2_tool -> v1_tool ignored!
            assertEquals(List.of("search_tools"), toolNames(reqs.get(1)));
            assertTrue(reqs.get(0).systemPrompt().contains("dyn"));
        }
    }

    private static ToolContext ctxWithState(Map<String, Map<String, Object>> state) {
        return new ToolContext("s", "r", "c", ALICE, null, null, Map.of(), state);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
