package dev.openhusky.examples.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiHttpPrincipalResolver;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.examples.common.DemoProviderFactory;
import dev.openhusky.examples.common.DemoProviderFactory.ProviderSelection;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.support.SupportModels.PendingApprovalView;
import dev.openhusky.examples.support.SupportModels.TicketTriage;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.skills.SkillContextComposer;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillToolkit;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wires Demo 2 (Multi-Tenant Enterprise Support Desk): per-tenant {@link AgentRuntime}s sharing
 * a single {@link InMemorySessionStore} with {@link SessionAccessPolicy#TENANT_ISOLATED},
 * {@link AgUiHttpPrincipalResolver}, {@link SkillRegistry}, {@link CustomerMemorySidecar},
 * and {@link OpenHuskyOtel}.
 */
public final class SupportBackend implements AutoCloseable {

    private final TenantFixture fixture = new TenantFixture();
    private final InMemorySessionStore sharedSessionStore = new InMemorySessionStore();
    private final AgUiApprovalBroker sharedApprovalBroker = new AgUiApprovalBroker(Duration.ofMinutes(5));
    private final CustomerMemorySidecar memorySidecar = new CustomerMemorySidecar();
    private final InMemoryOtelCollector otelCollector = new InMemoryOtelCollector();
    private final Map<String, SkillRegistry> skillRegistries = new LinkedHashMap<>();
    private final Map<String, AgentRuntime> runtimes = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, PendingApprovalView> pendingApprovals = new ConcurrentHashMap<>();
    private final AgUiHttpPrincipalResolver principalResolver;
    private final AgUiRunner runner;
    private final HttpHandler aguiHandler;
    private final ProviderSelection selection;

    public SupportBackend(boolean forceMock) {
        this.principalResolver = createPrincipalResolver();

        ModelSpec nimbusModel = ModelSpec.custom("husky-support-nimbus", 128_000, 4_096);
        this.selection = DemoProviderFactory.select(
                forceMock,
                () -> new ScriptedSupportLlmProvider(TenantFixture.NIMBUS_CLOUD, nimbusModel),
                nimbusModel
        );

        buildTenantRuntime(TenantFixture.NIMBUS_CLOUD, forceMock);
        buildTenantRuntime(TenantFixture.TRAIL_PEAK, forceMock);

        this.runner = AgUiRunner.builder(runtimes.get(TenantFixture.NIMBUS_CLOUD))
                .approvalBroker(sharedApprovalBroker)
                .sessionResolver((input, principal) -> {
                    AgentRuntime tenantRuntime = requireRuntime(principal.tenantId());
                    AgentSession session = tenantRuntime.openSession(input.effectiveThreadId(), principal);
                    ProviderSelection override = DemoProviderFactory.currentProviderOverride();
                    if (override != null) {
                        session.restoreModelBinding(
                                override.model(), LlmClient.of(override.provider()), ReasoningEffort.NONE);
                    } else {
                        session.restoreModelBinding(
                                tenantRuntime.modelSpec(), tenantRuntime.llmClient(), ReasoningEffort.NONE);
                    }
                    return session;
                })
                .build();

        AgUiJdkHttpHandler delegate = AgUiJdkHttpHandler.builder(runner)
                .principalResolver(principalResolver)
                .corsAllowHeaders(HttpJsonSupport.CORS_ALLOW_HEADERS)
                .heartbeatInterval(Duration.ofSeconds(15))
                .build();
        this.aguiHandler = wrapAgUiHandler(delegate);
    }

    private static HttpHandler wrapAgUiHandler(AgUiJdkHttpHandler delegate) {
        return exchange -> {
            if (HttpJsonSupport.handlePreflight(exchange)) {
                return;
            }
            String lang = DemoProviderFactory.langFromHeaders(exchange.getRequestHeaders());
            String rawApiKey = exchange.getRequestHeaders().getFirst(DemoProviderFactory.HEADER_API_KEY);
            ProviderSelection byok;
            try {
                byok = DemoProviderFactory.fromHttpHeaders(exchange.getRequestHeaders()).orElse(null);
            } catch (IllegalArgumentException ex) {
                HttpJsonSupport.sendError(exchange, 400, DemoProviderFactory.redactSecret(ex.getMessage(), rawApiKey));
                return;
            }
            try (AutoCloseable ignored = DemoProviderFactory.bindRequestContext(byok, lang)) {
                delegate.handle(exchange);
            } catch (Exception ex) {
                throw ex instanceof IOException ioe ? ioe : new IOException(
                        DemoProviderFactory.redactSecret(ex.getMessage(), rawApiKey), ex);
            }
        };
    }

    private void buildTenantRuntime(String tenantId, boolean forceMock) {
        SkillRegistry skills = SupportSkillsFactory.createForTenant(tenantId);
        skillRegistries.put(tenantId, skills);

        ModelSpec scriptedModel = ModelSpec.custom("husky-support-" + tenantId, 128_000, 4_096);
        ProviderSelection tenantSelection = DemoProviderFactory.select(
                forceMock,
                () -> new ScriptedSupportLlmProvider(tenantId, scriptedModel),
                scriptedModel
        );

        String basePrompt = """
                You are an Enterprise Support AI Agent for tenant '%s'.
                Always load the matching skill via `load_skill` and inspect its `references/*.md` before citing policy clauses.
                Use `lookup_order` for factual order/invoice verification and `remember_customer_fact` to persist preferences.
                Financial mutations (`issue_refund`, `grant_account_credit`) and `escalate_to_human` require supervisor HITL approval.
                """.formatted(tenantId);

        SkillContextComposer composer = SkillContextComposer.builder()
                .baseSystemPromptSupplier(ctx -> {
                    String memoryBlock = memorySidecar.formatPromptBlock(ctx.principal());
                    String prompt = memoryBlock.isEmpty() ? basePrompt : basePrompt + "\n" + memoryBlock;
                    return DemoProviderFactory.appendLanguageHint(prompt, DemoProviderFactory.currentLanguage());
                })
                .skillRegistry(skills)
                .build();

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(tenantSelection.provider())
                .model(tenantSelection.model())
                .systemPromptSupplier(composer)
                .sessionStore(sharedSessionStore)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .toolsFrom(new SupportTools(tenantId, fixture), memorySidecar)
                .tools(SkillToolkit.tools(skills))
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allowReadOnlyTools()
                        .allow("remember_customer_fact")
                        .requireApproval("issue_refund", "grant_account_credit", "escalate_to_human")
                        .build())
                .approvalHandler(sharedApprovalBroker)
                .eventListener(memorySidecar.eventListener())
                .eventListener(this::trackApprovalLifecycle);

        // CRITICAL: install OpenHuskyOtel ONLY (never attach OtelLlmInterceptor directly to LlmClient).
        OpenHuskyOtel.install(builder, otelCollector.openTelemetry(), OpenHuskyOtelConfig.builder()
                .agentName("support-desk-" + tenantId)
                .captureContent(true)
                .recordLifecycleSpanEvents(true)
                .build());

        runtimes.put(tenantId, builder.build());
    }

    private AgUiHttpPrincipalResolver createPrincipalResolver() {
        return exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || auth.isBlank()) {
                throw AgUiAuthException.unauthorized("Missing Authorization header (expected Bearer <tenantId>:<userId>)");
            }
            String trimmed = auth.trim();
            if (trimmed.length() <= 7 || !trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw AgUiAuthException.unauthorized("Authorization header must use Bearer <tenantId>:<userId>");
            }
            String token = trimmed.substring(7).trim();
            int colon = token.indexOf(':');
            if (colon <= 0 || colon >= token.length() - 1) {
                throw AgUiAuthException.unauthorized("Malformed Bearer token; expected <tenantId>:<userId>");
            }
            String tenantId = token.substring(0, colon).trim();
            String userId = token.substring(colon + 1).trim();
            if (tenantId.isEmpty() || userId.isEmpty()) {
                throw AgUiAuthException.unauthorized("Bearer token tenantId and userId must be non-blank");
            }
            if (!fixture.isKnownTenant(tenantId)) {
                throw AgUiAuthException.forbidden("Unknown tenant: " + tenantId);
            }
            return Principal.of(userId, tenantId);
        };
    }

    private void trackApprovalLifecycle(EventContext ctx, AgentEvent event) {
        if (event instanceof AgentEvent.ApprovalRequested req) {
            pendingApprovals.put(
                    req.approvalId(),
                    new PendingApprovalView(
                            req.approvalId(),
                            req.sessionId(),
                            ctx.principal().tenantId(),
                            ctx.principal().id(),
                            req.toolCallId(),
                            req.toolName(),
                            req.argumentsJson(),
                            req.reason(),
                            req.timestamp()
                    )
            );
        } else if (event instanceof AgentEvent.ApprovalResolved res) {
            pendingApprovals.remove(res.approvalId());
        }
    }

    public HttpHandler aguiHandler() {
        return aguiHandler;
    }

    public HttpHandler apiHandler() {
        return this::handleApi;
    }

    public ProviderSelection providerSelection() {
        return selection;
    }

    private void handleApi(HttpExchange exchange) throws IOException {
        if (HttpJsonSupport.handlePreflight(exchange)) {
            return;
        }
        String method = exchange.getRequestMethod().toUpperCase();
        String relPath = HttpJsonSupport.relativePath(exchange);

        try {
            if ("/tenants".equals(relPath)) {
                if (!"GET".equals(method)) {
                    HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                    return;
                }
                handleTenants(exchange);
                return;
            }

            Principal principal = principalResolver.resolve(exchange);
            if (principal == null) {
                HttpJsonSupport.sendError(exchange, 401, "Unauthorized");
                return;
            }

            switch (relPath) {
                case "/approvals" -> {
                    if (!"GET".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    List<PendingApprovalView> list = pendingApprovals.values().stream()
                            .filter(v -> principal.tenantId().equals(v.tenantId()))
                            .sorted(Comparator.comparing(PendingApprovalView::requestedAt))
                            .toList();
                    HttpJsonSupport.sendJson(exchange, 200, Map.of(
                            "tenantId", principal.tenantId(),
                            "approvals", list,
                            "actions", fixture.actionsForTenant(principal.tenantId()),
                            "orders", fixture.ordersForTenant(principal.tenantId())
                    ));
                }
                case "/memory" -> {
                    if (!"GET".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    String qCustomer = HttpJsonSupport.queryParam(exchange, "customerId");
                    String customerId = (qCustomer == null || qCustomer.isBlank()) ? principal.id() : qCustomer.trim();
                    HttpJsonSupport.sendJson(exchange, 200, Map.of(
                            "tenantId", principal.tenantId(),
                            "customerId", customerId,
                            "facts", memorySidecar.facts(principal.tenantId(), customerId)
                    ));
                }
                case "/traces" -> {
                    if (!"GET".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    HttpJsonSupport.sendJson(exchange, 200, Map.of(
                            "tenantId", principal.tenantId(),
                            "spans", otelCollector.spansForTenant(principal.tenantId())
                    ));
                }
                case "/triage" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    handleTriage(exchange, principal);
                }
                default -> HttpJsonSupport.sendError(exchange, 404, "Not Found: " + relPath);
            }
        } catch (AgUiAuthException ex) {
            HttpJsonSupport.sendError(exchange, ex.statusCode(), ex.getMessage());
        } catch (SessionAccessDeniedException ex) {
            HttpJsonSupport.sendError(exchange, 403, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            String rawApiKey = exchange.getRequestHeaders().getFirst(DemoProviderFactory.HEADER_API_KEY);
            HttpJsonSupport.sendError(exchange, 400, DemoProviderFactory.redactSecret(ex.getMessage(), rawApiKey));
        } catch (Exception ex) {
            String rawApiKey = exchange.getRequestHeaders().getFirst(DemoProviderFactory.HEADER_API_KEY);
            HttpJsonSupport.sendError(exchange, 500, DemoProviderFactory.redactSecret(ex.getMessage(), rawApiKey));
        }
    }

    private void handleTenants(HttpExchange exchange) throws IOException {
        List<Map<String, Object>> tenantPayloads = new ArrayList<>();
        for (TenantFixture.TenantBrand brand : fixture.listBrands()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tenantId", brand.tenantId());
            item.put("displayName", brand.displayName());
            item.put("industry", brand.industry());
            item.put("accentColor", brand.accentColor());
            item.put("domain", brand.domain());
            item.put("supportEmail", brand.supportEmail());
            item.put("customers", brand.customers());
            item.put("quickPrompts", brand.quickPrompts());
            item.put("kbArticles", brand.kbArticles());
            item.put("tickets", brand.tickets());
            item.put("orders", fixture.ordersForTenant(brand.tenantId()));
            item.put("skills", SupportSkillsFactory.exportViews(skillRegistries.get(brand.tenantId())));
            tenantPayloads.add(item);
        }
        HttpJsonSupport.sendJson(exchange, 200, Map.of("tenants", tenantPayloads));
    }

    private void handleTriage(HttpExchange exchange, Principal principal) throws IOException {
        JsonNode body = HttpJsonSupport.readJsonObject(exchange);
        String threadId = text(body, "threadId");
        String summaryPrompt = text(body, "summary");
        StringBuilder transcript = new StringBuilder();

        if (threadId != null && !threadId.isBlank()) {
            Optional<SessionHeader> header = sharedSessionStore.getHeader(threadId.trim());
            if (header.isPresent() && !SessionAccessPolicy.TENANT_ISOLATED.permits(header.get(), principal)) {
                throw new SessionAccessDeniedException(threadId, SessionAccessPolicy.TENANT_ISOLATED);
            }
            if (header.isPresent()) {
                for (SessionEntry entry : sharedSessionStore.getActiveBranch(threadId.trim())) {
                    if (entry instanceof SessionEntry.MessageEntry me) {
                        transcript.append(me.message().getClass().getSimpleName())
                                .append(": ").append(me.message().plainText()).append('\n');
                    }
                }
            }
        }
        if (summaryPrompt != null && !summaryPrompt.isBlank()) {
            transcript.append("Ticket context: ").append(summaryPrompt).append('\n');
        }
        if (transcript.isEmpty()) {
            transcript.append("General customer support inquiry for tenant ").append(principal.tenantId());
        }

        String lang = DemoProviderFactory.langFromHeaders(exchange.getRequestHeaders());
        ProviderSelection override = DemoProviderFactory.fromHttpHeaders(exchange.getRequestHeaders()).orElse(null);
        String langInstruction = "zh".equals(lang)
                ? "\nWrite recommendedAction in Simplified Chinese (简体中文) while keeping category/severity/sentiment codes and citedPolicies identifiers exact."
                : "";

        try (AutoCloseable ignored = DemoProviderFactory.bindRequestContext(override, lang)) {
            AgentRuntime runtime = requireRuntime(principal.tenantId());
            AgentSession triageSession = runtime.openSession("triage-" + UUID.randomUUID(), principal);
            if (override != null) {
                triageSession.restoreModelBinding(
                        override.model(), LlmClient.of(override.provider()), ReasoningEffort.NONE);
            }
            StructuredRunResult<TicketTriage> result = triageSession.promptStructured(
                    "Classify this support ticket and recommend the next action:\n" + transcript + langInstruction,
                    TicketTriage.class
            );
            HttpJsonSupport.sendJson(exchange, 200, Map.of(
                    "tenantId", principal.tenantId(),
                    "triage", result.value(),
                    "stepsExecuted", result.stepsExecuted(),
                    "totalTokens", result.totalUsage().totalTokens()
            ));
        } catch (IOException ioe) {
            throw ioe;
        } catch (RuntimeException rex) {
            throw rex;
        } catch (Exception ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    private AgentRuntime requireRuntime(String tenantId) {
        AgentRuntime runtime = runtimes.get(tenantId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown tenant: " + tenantId);
        }
        return runtime;
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    @Override
    public void close() {
        runner.abortAll("Server shutting down");
        runtimes.values().forEach(AgentRuntime::close);
        otelCollector.close();
    }
}
