package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HarnessServerIntegrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    @TempDir
    Path tempDir;

    private HarnessServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    private HarnessServer startTestServer(Path skillsDir) throws Exception {
        return startTestServer(skillsDir, DeepSeekWebTools.fromEnvironment(Map.of()));
    }

    private HarnessServer startTestServer(Path skillsDir, DeepSeekWebTools webTools) throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path dbPath = tempDir.resolve("studio.db");
        HarnessConfig.Builder cfgBuilder = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .dbPath(dbPath);
        if (skillsDir != null) {
            cfgBuilder.addSkillsDir(skillsDir);
        }
        HarnessModelRegistry offlineRegistry = HarnessModelRegistry.fromEnvironment(Map.of());
        server = HarnessServer.start(cfgBuilder.build(), offlineRegistry, webTools);
        return server;
    }

    @Test
    void modelRegistryDiscoversProvidersWithoutExposingSecrets() {
        String fakeSecret = "super-secret-api-key-99999";
        HarnessModelRegistry registry = HarnessModelRegistry.fromEnvironment(Map.of(
                "GOOGLE_AI_STUDIO_API_KEY", fakeSecret,
                "LITELLM_BASE_URL", "http://127.0.0.1:4000",
                "LITELLM_API_KEY", fakeSecret,
                "LITELLM_MODELS", "deepseek-v4-1-flash-1017,zai-glm-5-3-flash",
                "LITELLM_CONTEXT_WINDOW", "100000",
                "OPENAI_API_KEY", fakeSecret,
                "ANTHROPIC_API_KEY", fakeSecret
        ));
        assertEquals("gemini-4-hydrogen", registry.defaultModelId());
        assertTrue(registry.find("gemini-4-hydrogen").isPresent());
        assertTrue(registry.find("gemini-3.8-flash").isPresent());
        assertTrue(registry.find("gemini-4-argon").isPresent());
        assertTrue(registry.find("deepseek-v4-1-flash-1017").isPresent());
        assertEquals(100_000, registry.find("deepseek-v4-1-flash-1017").orElseThrow().spec().contextWindow());
        assertTrue(registry.find("gpt-4o-mini").isPresent());
        assertTrue(registry.find("claude-sonnet-4-5").isPresent());
        assertTrue(registry.find("demo-mock").isPresent());

        for (HarnessModelRegistry.RegisteredModel rm : registry.list()) {
            assertFalse(rm.displayName().contains(fakeSecret));
            assertFalse(rm.source().contains(fakeSecret));
        }

        // Blank LITELLM_MODELS must not register hardcoded private LiteLLM models
        HarnessModelRegistry litellmNoModels = HarnessModelRegistry.fromEnvironment(Map.of(
                "LITELLM_BASE_URL", "http://127.0.0.1:4000",
                "LITELLM_API_KEY", fakeSecret
        ));
        assertEquals(HarnessModelRegistry.DEMO_MODEL_ID, litellmNoModels.defaultModelId());
        assertTrue(litellmNoModels.envModels().isEmpty());
        assertFalse(litellmNoModels.find("deepseek-v4-1-flash-1017").isPresent());
    }

    @Test
    void fullWorkbenchApiCodingHitlDiffWorkspaceSkillsForkRewindAndStaticServing() throws Exception {
        Path customSkills = tempDir.resolve("custom-skills");
        Files.createDirectories(customSkills);
        startTestServer(customSkills);
        URI base = URI.create(server.baseUrl());

        // 1. Static SPA index serving
        HttpResponse<String> indexResp = get(base.resolve("/"));
        assertEquals(200, indexResp.statusCode());
        assertTrue(indexResp.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(indexResp.body().contains("<div id=\"root\">"));

        // 2. GET /api/meta (coding-only mode)
        JsonNode meta = getJson(base.resolve("/api/meta"));
        assertEquals("openhusky-harness", meta.get("name").asText());
        assertEquals("demo-mock", meta.get("defaultModelId").asText());
        assertEquals("coding-ops", meta.get("defaultProfileId").asText());
        assertTrue(meta.get("models").size() >= 1);
        assertEquals(1, meta.get("profiles").size());
        assertEquals("coding-ops", meta.get("profiles").get(0).get("id").asText());
        assertEquals(4, meta.get("permissionModes").size());
        assertTrue(meta.get("skills").has("coding-ops"));
        assertFalse(meta.get("skills").has("business-support"));

        // 3. Create coding-ops session
        JsonNode created = postJson(base.resolve("/api/sessions"),
                "{\"title\":\"Coding Demo\",\"profileId\":\"coding-ops\"}", 201);
        String sessionId = created.get("id").asText();
        assertEquals("coding-ops", created.get("profileId").asText());
        assertEquals("approval-required", created.get("permissionMode").asText());
        assertEquals("IDLE", created.get("status").asText());

        // 4. Coding run with HITL approval (write_file -> approve -> complete)
        List<JsonNode> run1Events = new CopyOnWriteArrayList<>();
        CountDownLatch approvalRequested = new CountDownLatch(1);
        StringBuilder approvalId = new StringBuilder();

        Thread sseClient = HuskyExecutors.startThread(() -> {
            try {
                streamSse(base.resolve("/ag-ui"), """
                        {"threadId":"%s","messages":[{"role":"user","content":"Create demo/hello.txt"}]}
                        """.formatted(sessionId), node -> {
                    run1Events.add(node);
                    if ("CUSTOM".equals(node.get("type").asText())
                            && "openhusky:approval_requested".equals(node.get("name").asText())) {
                        approvalId.append(node.get("value").get("approvalId").asText());
                        approvalRequested.countDown();
                    }
                });
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(approvalRequested.await(5, TimeUnit.SECONDS), "Timed out waiting for HITL approval");

        // While blocked on HITL, /api/sessions/{id} should report WAITING_APPROVAL
        JsonNode waitingDetail = getJson(base.resolve("/api/sessions/" + sessionId));
        assertEquals("WAITING_APPROVAL", waitingDetail.get("status").asText());
        assertEquals(1, waitingDetail.get("pendingApprovals").size());

        JsonNode approveResp = postJson(base.resolve("/ag-ui/approve"),
                "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}", 200);
        assertTrue(approveResp.get("resolved").asBoolean());

        sseClient.join(5000);
        assertFalse(sseClient.isAlive());
        assertEquals("RUN_FINISHED", run1Events.get(run1Events.size() - 1).get("type").asText());
        assertTrue(run1Events.stream().anyMatch(n -> "REASONING_MESSAGE_CONTENT".equals(n.get("type").asText())));
        assertTrue(run1Events.stream().anyMatch(n ->
                "CUSTOM".equals(n.get("type").asText())
                        && "openhusky:approval_resolved".equals(n.get("name").asText())
                        && n.get("value").get("approved").asBoolean()));

        // 5. Switch permission to auto-accept-edits and run an edit to verify diff + workspace file
        JsonNode permUpdated = postJson(base.resolve("/api/sessions/" + sessionId + "/permission"),
                "{\"mode\":\"auto-accept-edits\"}", 200);
        assertEquals("auto-accept-edits", permUpdated.get("permissionMode").asText());

        List<JsonNode> editEvents = new CopyOnWriteArrayList<>();
        streamSse(base.resolve("/ag-ui"), """
                {"threadId":"%s","messages":[{"role":"user","content":"Edit demo/hello.txt and show diff"}]}
                """.formatted(sessionId), editEvents::add);
        assertEquals("RUN_FINISHED", editEvents.get(editEvents.size() - 1).get("type").asText());
        JsonNode editResult = editEvents.stream()
                .filter(n -> "TOOL_CALL_RESULT".equals(n.get("type").asText()))
                .findFirst()
                .orElseThrow();
        assertTrue(editResult.get("metadata").get("details").has("diff"));
        assertTrue(editResult.get("metadata").get("details").get("diff").asText().contains("Status: verified"));

        // 6. Workspace file list, preview, and traversal rejection
        JsonNode wsFiles = getJson(base.resolve("/api/workspace/files?path=."));
        assertTrue(wsFiles.get("files").toString().contains("demo/hello.txt"));

        JsonNode filePreview = getJson(base.resolve("/api/workspace/file?path=demo/hello.txt"));
        assertTrue(filePreview.get("content").asText().contains("Status: verified"));

        HttpResponse<String> traversalResp = get(base.resolve("/api/workspace/file?path=../etc/passwd"));
        assertEquals(400, traversalResp.statusCode());

        // 7. Live model switch
        JsonNode modelSwitched = postJson(base.resolve("/api/sessions/" + sessionId + "/model"),
                "{\"modelId\":\"demo-mock\",\"reasoningEffort\":\"HIGH\"}", 200);
        assertEquals("HIGH", modelSwitched.get("reasoningEffort").asText());

        // 8. FTS5 search
        JsonNode searchResp = getJson(base.resolve("/api/sessions?q=verified"));
        assertEquals(1, searchResp.get("sessions").size());
        assertEquals(sessionId, searchResp.get("sessions").get(0).get("id").asText());

        // 9. Fork and Rewind
        JsonNode detailBeforeRewind = getJson(base.resolve("/api/sessions/" + sessionId));
        JsonNode entries = detailBeforeRewind.get("entries");
        assertTrue(entries.size() >= 4);
        String firstAssistantEntryId = null;
        for (JsonNode entry : entries) {
            if ("message".equals(entry.get("entryType").asText())
                    && "assistant".equals(entry.get("role").asText())) {
                firstAssistantEntryId = entry.get("id").asText();
                break;
            }
        }
        assertNotNull(firstAssistantEntryId);

        JsonNode forked = postJson(base.resolve("/api/sessions/" + sessionId + "/fork"),
                "{\"fromEntryId\":\"" + firstAssistantEntryId + "\",\"title\":\"Forked Branch\"}", 201);
        assertEquals(sessionId, forked.get("parentSessionId").asText());
        assertEquals("Forked Branch", forked.get("title").asText());

        JsonNode rewound = postJson(base.resolve("/api/sessions/" + sessionId + "/rewind"),
                "{\"entryId\":\"" + firstAssistantEntryId + "\"}", 200);
        assertEquals(firstAssistantEntryId, rewound.get("leafEntryId").asText());
        assertTrue(rewound.get("entries").size() < entries.size());

        // 10. Skills detail & reload
        JsonNode skillDetail = getJson(base.resolve("/api/skills/coding-ops/quote-calculator"));
        assertEquals("quote-calculator", skillDetail.get("name").asText());
        assertTrue(skillDetail.get("body").asText().contains("Quote Calculator SOP"));

        Path newSkillDir = customSkills.resolve("hello-skill");
        Files.createDirectories(newSkillDir);
        Files.writeString(newSkillDir.resolve("SKILL.md"), """
                ---
                name: hello-skill
                description: Custom reloaded skill for testing.
                ---

                # Hello Skill
                """, StandardCharsets.UTF_8);

        JsonNode reloaded = postJson(base.resolve("/api/skills/reload"), "{}", 200);
        assertTrue(reloaded.get("reloaded").asBoolean());
        assertTrue(reloaded.get("skills").get("coding-ops").toString().contains("hello-skill"));
        assertTrue(Files.isRegularFile(tempDir.resolve("workspace/.skills/hello-skill/SKILL.md")));

        // 11. Delete forked session
        HttpResponse<String> delResp = http.send(
                HttpRequest.newBuilder(base.resolve("/api/sessions/" + forked.get("id").asText()))
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, delResp.statusCode());
        assertEquals(404, get(base.resolve("/api/sessions/" + forked.get("id").asText())).statusCode());
    }

    @Test
    void legacyBusinessSupportSessionsLoadGracefullyAsCodingOps() throws Exception {
        Path workspace = tempDir.resolve("legacy-ws");
        Path dbPath = workspace.resolve(".openhusky/studio.db");
        String legacySessionId = UUID.randomUUID().toString();

        // Seed an existing SQLite DB with a legacy business-support session
        try (SqliteSessionStore legacyStore = SqliteSessionStore.open(dbPath)) {
            SessionHeader header = SessionHeader.builder(legacySessionId)
                    .agentId("business-support")
                    .metadata(Map.of("profileId", "business-support"))
                    .build();
            legacyStore.create(header);
            String infoId = UUID.randomUUID().toString();
            legacyStore.append(legacySessionId, new SessionEntry.SessionInfoEntry(
                    infoId, null, Instant.now(), "Legacy Shop Session", Map.of()));
            String permId = UUID.randomUUID().toString();
            legacyStore.append(legacySessionId, new SessionEntry.CustomEntry(
                    permId, infoId, Instant.now(), "studio:permission_mode", Map.of("mode", "full-access"), false));
            String userId = UUID.randomUUID().toString();
            legacyStore.append(legacySessionId, new SessionEntry.MessageEntry(
                    userId, permId, Instant.now(), Message.UserMessage.of("Check order ORD-1001")));
            String assistantId = UUID.randomUUID().toString();
            legacyStore.append(legacySessionId, new SessionEntry.MessageEntry(
                    assistantId, userId, Instant.now(), Message.AssistantMessage.text("Legacy assistant reply")));
        }

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .build();
        assertEquals(dbPath.toAbsolutePath().normalize(), cfg.dbPath());

        server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()));
        URI base = URI.create(server.baseUrl());

        // 1. Listing sessions maps legacy business-support gracefully to coding-ops
        JsonNode listResp = getJson(base.resolve("/api/sessions"));
        assertEquals(1, listResp.get("sessions").size());
        assertEquals(legacySessionId, listResp.get("sessions").get(0).get("id").asText());
        assertEquals("coding-ops", listResp.get("sessions").get(0).get("profileId").asText());
        assertEquals("full-access", listResp.get("sessions").get(0).get("permissionMode").asText());

        // 2. Reading session detail returns 200 OK with preserved entries
        JsonNode detail = getJson(base.resolve("/api/sessions/" + legacySessionId));
        assertEquals("coding-ops", detail.get("profileId").asText());
        assertEquals("Legacy Shop Session", detail.get("title").asText());
        assertEquals(4, detail.get("entries").size());

        // 3. Creating a session with legacy profileId maps to coding-ops without 400
        JsonNode createdLegacy = postJson(base.resolve("/api/sessions"),
                "{\"title\":\"Mapped Session\",\"profileId\":\"business-support\"}", 201);
        assertEquals("coding-ops", createdLegacy.get("profileId").asText());

        // 4. Continuing the legacy session over AG-UI succeeds cleanly
        List<JsonNode> events = new CopyOnWriteArrayList<>();
        streamSse(base.resolve("/ag-ui"), """
                {"threadId":"%s","messages":[{"role":"user","content":"Create demo/hello.txt"}]}
                """.formatted(legacySessionId), events::add);
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).get("type").asText());
    }

    @Test
    void subagentChildSessionsAreHiddenFromSidebarWhileUserForksRemainVisible() throws Exception {
        Path workspace = tempDir.resolve("subagent-filter-ws");
        Files.createDirectories(workspace.resolve(".openhusky"));
        Path dbPath = workspace.resolve(".openhusky/studio.db");

        String rootId = "root-session-001";
        String forkId = "user-fork-001";
        String legacySubId = rootId + "-sub-deadbeef";
        String metaSubId = "custom-subagent-child-001";

        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder(rootId).agentId("coding-ops").build());
            store.create(SessionHeader.builder(forkId).agentId("coding-ops").parentSessionId(rootId).build());
            store.create(SessionHeader.builder(legacySubId).parentSessionId(rootId).build());
            store.create(SessionHeader.builder(metaSubId)
                    .parentSessionId(rootId)
                    .metadata(Map.of(
                            dev.openhusky.core.subagent.SubagentTool.META_SESSION_KIND,
                            dev.openhusky.core.subagent.SubagentTool.SESSION_KIND_SUBAGENT,
                            dev.openhusky.core.subagent.SubagentTool.META_SUBAGENT_TOOL,
                            "research_subagent"
                    ))
                    .build());
        }

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .build();
        server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()));
        URI base = URI.create(server.baseUrl());

        JsonNode listResp = getJson(base.resolve("/api/sessions"));
        List<String> ids = new java.util.ArrayList<>();
        for (JsonNode s : listResp.get("sessions")) {
            ids.add(s.get("id").asText());
        }
        assertTrue(ids.contains(rootId), "Root user session must remain visible");
        assertTrue(ids.contains(forkId), "User-forked session must remain visible");
        assertFalse(ids.contains(legacySubId), "Legacy -sub- subagent session must be hidden from sidebar");
        assertFalse(ids.contains(metaSubId), "Metadata-tagged subagent session must be hidden from sidebar");
        assertEquals(2, ids.size());

        // Direct detail lookup by ID still succeeds for inspection/audit
        JsonNode subDetail = getJson(base.resolve("/api/sessions/" + metaSubId));
        assertEquals(metaSubId, subDetail.get("id").asText());
    }

    @Test
    void coldOpeningPersistedHighEffortSessionDoesNotAppendPhantomModelChangeEntries() throws Exception {
        Path workspace = tempDir.resolve("cold-open-ws");
        Files.createDirectories(workspace.resolve(".openhusky"));
        Path dbPath = workspace.resolve(".openhusky/studio.db");
        String sid = "persisted-high-effort";

        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder(sid).agentId("coding-ops").build());
            String e1 = UUID.randomUUID().toString();
            store.append(sid, new SessionEntry.ModelChangeEntry(
                    e1, null, Instant.now(), "demo", "demo-mock", "HIGH"));
            String e2 = UUID.randomUUID().toString();
            store.append(sid, new SessionEntry.MessageEntry(
                    e2, e1, Instant.now(), Message.UserMessage.of("hello")));
        }

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .build();
        server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()));
        URI base = URI.create(server.baseUrl());

        JsonNode detail1 = getJson(base.resolve("/api/sessions/" + sid));
        assertEquals("HIGH", detail1.get("reasoningEffort").asText());
        assertEquals(2, detail1.get("entries").size(), "Cold GET must not append phantom ModelChangeEntry");

        JsonNode detail2 = getJson(base.resolve("/api/sessions/" + sid));
        assertEquals(2, detail2.get("entries").size(), "Repeated GET must not append phantom ModelChangeEntry");
    }

    @Test
    void deepSeekWebToolsMetaBalanceAndMultimodalImagePersistenceWorkEndToEnd() throws Exception {
        String fakeKey = "sk-deepseek-secret-do-not-leak";
        com.sun.net.httpserver.HttpServer mockDeepSeek =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        mockDeepSeek.createContext("/user/balance", exchange -> {
            byte[] resp = """
                    {"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"90.37","granted_balance":"0.00","topped_up_balance":"90.37"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var os = exchange.getResponseBody()) {
                os.write(resp);
            }
            exchange.close();
        });
        mockDeepSeek.start();
        try {
            String dsBaseUrl = "http://127.0.0.1:" + mockDeepSeek.getAddress().getPort() + "/v1/tools";
            startTestServer(null, new DeepSeekWebTools(fakeKey, dsBaseUrl));
            URI base = URI.create(server.baseUrl());

            // 1. /api/meta reports webToolsEnabled=true and registers web_search + web_fetch on coding-ops
            JsonNode meta = getJson(base.resolve("/api/meta"));
            assertTrue(meta.get("webToolsEnabled").asBoolean());
            assertFalse(meta.toString().contains(fakeKey));

            boolean codingHasWebSearch = false;
            boolean codingHasWebFetch = false;
            for (JsonNode p : meta.get("profiles")) {
                String pid = p.get("id").asText();
                for (JsonNode tool : p.get("tools")) {
                    String tName = tool.get("name").asText();
                    if ("coding-ops".equals(pid) && "web_search".equals(tName)) codingHasWebSearch = true;
                    if ("coding-ops".equals(pid) && "web_fetch".equals(tName)) codingHasWebFetch = true;
                }
            }
            assertTrue(codingHasWebSearch);
            assertTrue(codingHasWebFetch);

            // 2. /api/deepseek/balance returns safe balance DTO with zero secret leakage
            JsonNode balance = getJson(base.resolve("/api/deepseek/balance"));
            assertTrue(balance.get("configured").asBoolean());
            assertTrue(balance.get("available").asBoolean());
            assertEquals("CNY", balance.get("balances").get(0).get("currency").asText());
            assertEquals("90.37", balance.get("balances").get(0).get("totalBalance").asText());
            assertFalse(balance.toString().contains(fakeKey));

            // 3. Multimodal base64 image (including image-only prompt) persists and returns data: URL on reload
            JsonNode created = postJson(base.resolve("/api/sessions"),
                    "{\"profileId\":\"coding-ops\",\"permissionMode\":\"read-only\"}", 201);
            String sessionId = created.get("id").asText();
            String tinyPngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

            List<JsonNode> events = new CopyOnWriteArrayList<>();
            streamSse(base.resolve("/ag-ui"), """
                    {
                      "threadId": "%s",
                      "messages": [
                        {
                          "role": "user",
                          "content": [
                            {"type": "image", "mimeType": "image/png", "data": "%s"}
                          ]
                        }
                      ]
                    }
                    """.formatted(sessionId, tinyPngBase64), events::add);
            assertEquals("RUN_FINISHED", events.get(events.size() - 1).get("type").asText());

            JsonNode detail = getJson(base.resolve("/api/sessions/" + sessionId));
            assertEquals("[Image]", detail.get("title").asText());

            boolean foundPersistedDataUrl = false;
            for (JsonNode entry : detail.get("entries")) {
                if ("message".equals(entry.path("entryType").asText()) && "user".equals(entry.path("role").asText())) {
                    for (JsonNode block : entry.path("blocks")) {
                        if ("image".equals(block.path("type").asText())) {
                            assertEquals("image/png", block.path("mediaType").asText());
                            assertEquals("data:image/png;base64," + tinyPngBase64, block.path("url").asText());
                            foundPersistedDataUrl = true;
                        }
                    }
                }
            }
            assertTrue(foundPersistedDataUrl, "Persisted user message must expose base64 image as data: URL");
        } finally {
            mockDeepSeek.stop(0);
        }
    }

    @Test
    void unconfiguredDeepSeekWebToolsAreHiddenFromMetaAndBalance() throws Exception {
        startTestServer(null, DeepSeekWebTools.fromEnvironment(Map.of()));
        URI base = URI.create(server.baseUrl());

        JsonNode meta = getJson(base.resolve("/api/meta"));
        assertFalse(meta.get("webToolsEnabled").asBoolean());
        assertFalse(meta.toString().contains("\"web_search\""));
        assertFalse(meta.toString().contains("\"web_fetch\""));

        JsonNode balance = getJson(base.resolve("/api/deepseek/balance"));
        assertFalse(balance.get("configured").asBoolean());
        assertFalse(balance.get("available").asBoolean());
        assertEquals(0, balance.get("balances").size());
    }

    @Test
    void rejectsOversizedApiRequestBodyWith413() throws Exception {
        com.sun.net.httpserver.HttpServer limitServer =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        limitServer.createContext("/required", exchange -> {
            JsonNode body = HarnessHttp.readRequiredJsonBody(exchange, 128);
            if (body != null) {
                HarnessHttp.sendJson(exchange, 200, Map.of("ok", true));
            }
        });
        limitServer.createContext("/optional", exchange -> {
            JsonNode body = HarnessHttp.readOptionalJsonBody(exchange, 128);
            if (body != null) {
                HarnessHttp.sendJson(exchange, 200, Map.of("ok", true));
            }
        });
        limitServer.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + limitServer.getAddress().getPort());
            String oversized = "{\"title\":\"" + "a".repeat(200) + "\"}";

            JsonNode requiredErr = postJson(base.resolve("/required"), oversized, 413);
            assertTrue(requiredErr.get("error").asText().contains("128"));

            // Chunked transfer encoding (no Content-Length) must also be rejected with 413
            byte[] oversizedBytes = oversized.getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> chunkedResp = http.send(
                    HttpRequest.newBuilder(base.resolve("/optional"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofInputStream(
                                    () -> new java.io.ByteArrayInputStream(oversizedBytes)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(413, chunkedResp.statusCode());
            assertTrue(chunkedResp.body().contains("128"));

            JsonNode ok = postJson(base.resolve("/required"), "{\"title\":\"ok\"}", 200);
            assertTrue(ok.get("ok").asBoolean());
        } finally {
            limitServer.stop(0);
        }
    }

    private HttpResponse<String> get(URI uri) throws Exception {
        return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode getJson(URI uri) throws Exception {
        HttpResponse<String> resp = get(uri);
        assertEquals(200, resp.statusCode(), "GET " + uri + " failed: " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private JsonNode postJson(URI uri, String body, int expectedStatus) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, resp.statusCode(), "POST " + uri + " body=" + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private void streamSse(URI uri, String body, java.util.function.Consumer<JsonNode> onEvent) throws Exception {
        HttpResponse<InputStream> resp = http.send(
                HttpRequest.newBuilder(uri)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStream(is, AbortSignal.none(), onEvent);
        }
    }
}
