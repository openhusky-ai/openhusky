package dev.openhusky.examples.mcp;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.mcp.McpClient;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpPromptMapper;
import dev.openhusky.mcp.McpResourceToolkit;
import dev.openhusky.mcp.McpToolNaming;
import dev.openhusky.mcp.McpToolkit;
import dev.openhusky.mcp.StreamableHttpMcpTransport;
import dev.openhusky.mcp.server.McpHttpServer;
import dev.openhusky.mcp.server.McpServer;
import dev.openhusky.mcp.server.McpServerPrompt;
import dev.openhusky.mcp.server.McpServerResource;
import dev.openhusky.mcp.server.McpServerResourceTemplate;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runnable reference example: Bidirectional Pure-JDK MCP Server &amp; Client Integration (RFC-027).
 *
 * <p>Demonstrates in pure Java 17+ (zero Spring, zero Reactor, 100% offline):</p>
 * <ul>
 *   <li><strong>MCP Server side</strong>: Stateless {@link McpServer} hosted on {@link McpHttpServer}
 *       ({@code 127.0.0.1:0}) exposing {@code @Tool} beans ({@code toolsFrom}), an embedded
 *       {@link AgentRuntime} ({@code agentTool}), a static {@link McpServerResource}, an RFC 6570
 *       {@link McpServerResourceTemplate}, and an {@link McpServerPrompt}, guarded by
 *       {@link PermissionPolicy#allowAll()}.</li>
 *   <li><strong>MCP Client side</strong>: {@link McpClient} over {@link StreamableHttpMcpTransport}
 *       ({@code STATELESS} mode), {@link McpToolkit} ({@code serverInstructions()}),
 *       {@code tools/call} with live {@link McpModels.ProgressNotification}s,
 *       {@link McpResourceToolkit} ({@code mcp__list_resources}, {@code mcp__read_resource}), and
 *       {@link McpPromptMapper#toMessages(McpModels.PromptResult)} driving an OpenHusky agent turn.</li>
 * </ul>
 */
public final class McpBidirectionalExample {

    public static final String SERVER_NAME = "catalog";

    public record DemoSummary(
            String endpointUrl,
            String serverInstructions,
            McpModels.CallToolResult directToolResult,
            List<McpModels.ProgressNotification> progressNotifications,
            List<Message> mappedPromptMessages,
            RunResult clientAgentRunResult,
            List<AgentEvent> clientAgentEvents
    ) {}

    public static void main(String[] args) throws IOException {
        DemoSummary summary = runDemo(event -> {
            if (event instanceof AgentEvent.ToolCallStarted ts) {
                System.out.printf("[AGENT TOOL START] %s(%s)%n", ts.toolName(), ts.argumentsJson());
            } else if (event instanceof AgentEvent.ToolCallFinished tf) {
                System.out.printf("[AGENT TOOL DONE] %s -> %s%n", tf.toolName(),
                        abbreviate(tf.outputPreview(), 100));
            } else if (event instanceof AgentEvent.TextDelta td) {
                System.out.print(td.delta());
            }
        });

        System.out.printf("%n%nEndpoint: %s%n", summary.endpointUrl());
        System.out.printf("Server Instructions: %s%n", summary.serverInstructions().replace('\n', ' '));
        System.out.printf("Progress Notifications: %d | Mapped Prompt Messages: %d | Agent Status: %s%n",
                summary.progressNotifications().size(),
                summary.mappedPromptMessages().size(),
                summary.clientAgentRunResult().terminationReason());
    }

    public static DemoSummary runDemo(Consumer<AgentEvent> listener) throws IOException {
        ModelSpec model = ModelSpec.custom("demo-mcp-model", 128_000, 4_096);

        // Embedded specialist AgentRuntime exposed as an MCP tool via McpServer.Builder#agentTool
        try (AgentRuntime advisorRuntime = AgentRuntime.builder()
                .provider(new ScriptedAdvisorProvider(model))
                .model(model)
                .systemPrompt("You are an enterprise pricing advisor.")
                .toolsFrom(new AdvisorTools())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            McpServer mcpServer = McpServer.builder()
                    .serverInfo("husky-catalog-mcp", "0.7.0")
                    .instructions("Use catalog tools for SKU pricing and read runbook:// resources for SLA policies.")
                    .toolsFrom(new CatalogMcpTools())
                    .agentTool(
                            "pricing_advisor",
                            "Consult the embedded OpenHusky pricing advisor agent.",
                            advisorRuntime
                    )
                    .resource(McpServerResource.text(
                            "runbook://sla/tier1",
                            "Tier-1 SLA Policy",
                            "Authoritative Tier-1 uptime & escalation policy",
                            "text/markdown",
                            () -> "# Tier-1 SLA\n- Uptime target: 99.99%\n- P1 response: <= 15 minutes\n"
                    ))
                    .resourceTemplate(McpServerResourceTemplate.of(
                            "runbook://services/{serviceId}",
                            "Service Runbook",
                            "Per-service operational runbook",
                            "text/plain",
                            (vars, ctx) -> new McpModels.ResourceContent(
                                    null,
                                    "text/plain",
                                    "Runbook for service=" + vars.get("serviceId")
                                            + " | primaryOwner=platform-sre | failover=active-active",
                                    null
                            )
                    ))
                    .prompt(McpServerPrompt.of(
                            "incident_triage",
                            "Structured incident triage starter prompt",
                            List.of(new McpModels.PromptArgument("service", "Impacted service ID", true)),
                            (args, ctx) -> {
                                String service = args.getOrDefault("service", "checkout-api");
                                return new McpModels.PromptResult(
                                        "Incident triage template for " + service,
                                        List.of(
                                                new McpModels.PromptMessage(
                                                        "user",
                                                        new McpModels.TextItem(
                                                                "Inspect SKU-ENTERPRISE pricing, list MCP resources, "
                                                                        + "read runbook://sla/tier1 and runbook://services/"
                                                                        + service + ", and summarize findings."
                                                        )
                                                )
                                        )
                                );
                            }
                    ))
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .stateless(true)
                    .build();

            try (McpHttpServer httpServer = McpHttpServer.builder(mcpServer)
                    .host("127.0.0.1")
                    .port(0)
                    .start()) {

                String endpointUrl = httpServer.endpointUrl();
                StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(endpointUrl)
                        .sessionMode(StreamableHttpMcpTransport.SessionMode.STATELESS)
                        .build();
                McpClient mcpClient = McpClient.builder(SERVER_NAME, transport).build();

                try (McpToolkit toolkit = McpToolkit.builder()
                        .client(mcpClient)
                        .naming(McpToolNaming.MCP_PREFIXED)
                        .build()) {

                    // 1. Server instructions from initialize handshake
                    String serverInstructions = toolkit.serverInstructions();

                    // 2. Direct tools/call with live ProgressNotification streaming (invoking @Tool + agentTool)
                    List<McpModels.ProgressNotification> progressNotifications = new CopyOnWriteArrayList<>();
                    McpModels.CallToolResult directToolResult = mcpClient.callTool(
                            "pricing_advisor",
                            Map.of("prompt", "Calculate volume discount for SKU-ENTERPRISE"),
                            Duration.ofSeconds(10),
                            AbortSignal.none(),
                            progressNotifications::add
                    );

                    // 3. Fetch MCP Prompt and map losslessly to openhusky-ai Messages
                    McpModels.PromptResult promptResult = toolkit.getPrompt(
                            SERVER_NAME,
                            "incident_triage",
                            Map.of("service", "checkout-api")
                    );
                    List<Message> mappedMessages = McpPromptMapper.toMessages(promptResult);
                    Message.UserMessage userPrompt = McpPromptMapper.toSingleUserMessage(promptResult);

                    // 4. Wire McpToolkit + McpResourceToolkit into a client AgentRuntime
                    McpResourceToolkit resourceToolkit = toolkit.resourceToolkit();
                    PermissionPolicy clientPolicy = PermissionPolicy.failClosed()
                            .allow(
                                    "mcp__catalog__lookup_sku",
                                    "mcp__catalog__pricing_advisor",
                                    McpResourceToolkit.TOOL_LIST_RESOURCES,
                                    McpResourceToolkit.TOOL_READ_RESOURCE
                            )
                            .build();

                    List<AgentEvent> agentEvents = new ArrayList<>();
                    try (AgentRuntime clientRuntime = AgentRuntime.builder()
                            .provider(new ScriptedClientAgentProvider(model))
                            .model(model)
                            .systemPrompt(toolkit.appendServerInstructions(
                                    "You are an SRE & procurement copilot."))
                            .toolProvider(toolkit.asToolProvider())
                            .toolProvider(resourceToolkit)
                            .permissionPolicy(clientPolicy)
                            .build()) {

                        AgentSession session = clientRuntime.openSession(
                                "mcp-client-1", Principal.of("sre-bob", "acme-corp"));
                        RunResult runResult = session.prompt(userPrompt, event -> {
                            agentEvents.add(event);
                            if (listener != null) {
                                listener.accept(event);
                            }
                        });

                        return new DemoSummary(
                                endpointUrl,
                                serverInstructions,
                                directToolResult,
                                List.copyOf(progressNotifications),
                                mappedMessages,
                                runResult,
                                List.copyOf(agentEvents)
                        );
                    }
                }
            }
        }
    }

    /** Annotated @Tool bean exposed by McpServer via toolsFrom(...). */
    public static final class CatalogMcpTools {

        @Tool(
                name = "lookup_sku",
                description = "Lookup SKU pricing and SLA tier in the enterprise catalog.",
                mode = ToolExecutionMode.PARALLEL_SAFE,
                readOnly = true
        )
        public String lookupSku(
                ToolContext ctx,
                @ToolParam(name = "sku", description = "Catalog SKU code", notBlank = true) String sku
        ) {
            ctx.emitProgress("Querying catalog pricing for " + sku);
            return "{\"sku\":\"" + sku + "\",\"annualPriceUsd\":12000,\"tier\":\"TIER_1\"}";
        }
    }

    /** Internal tool used by the MCP-exposed pricing_advisor AgentRuntime. */
    public static final class AdvisorTools {

        @Tool(
                name = "compute_discount",
                description = "Compute enterprise volume discount rate.",
                mode = ToolExecutionMode.PARALLEL_SAFE,
                readOnly = true
        )
        public String computeDiscount(
                ToolContext ctx,
                @ToolParam(name = "sku", description = "Target SKU") String sku
        ) {
            ctx.emitProgress("Evaluating enterprise discount tiers for " + sku);
            return "{\"sku\":\"" + sku + "\",\"discountPercent\":15}";
        }
    }

    private static final class ScriptedAdvisorProvider implements LlmProvider {
        private final ModelSpec model;

        private ScriptedAdvisorProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "scripted-mcp-advisor";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            boolean hasToolResult = request.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
            if (!hasToolResult) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(
                                "adv-tc-1", "compute_discount", "{\"sku\":\"SKU-ENTERPRISE\"}")),
                        StopReason.TOOL_USE,
                        new TokenUsage(90, 20, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            String reply = "Enterprise pricing advisor recommends 15% volume discount on SKU-ENTERPRISE ($10,200/yr).";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN,
                    new TokenUsage(140, 25, 0, 0), model.id());
        }
    }

    private static final class ScriptedClientAgentProvider implements LlmProvider {
        private final ModelSpec model;
        private final AtomicInteger step = new AtomicInteger();

        private ScriptedClientAgentProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "scripted-mcp-client";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            int n = step.incrementAndGet();
            if (n == 1) {
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c-1", "mcp__catalog__lookup_sku",
                                        "{\"sku\":\"SKU-ENTERPRISE\"}"),
                                new ContentBlock.ToolCallBlock("c-2", McpResourceToolkit.TOOL_LIST_RESOURCES,
                                        "{\"server\":\"catalog\",\"include_templates\":true}")
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(210, 42, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            if (n == 2) {
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c-3", McpResourceToolkit.TOOL_READ_RESOURCE,
                                        "{\"server\":\"catalog\",\"uri\":\"runbook://sla/tier1\"}"),
                                new ContentBlock.ToolCallBlock("c-4", McpResourceToolkit.TOOL_READ_RESOURCE,
                                        "{\"server\":\"catalog\",\"uri\":\"runbook://services/checkout-api\"}")
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(340, 48, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }

            String reply = "Verified SKU-ENTERPRISE ($12,000/yr, Tier-1 99.99% SLA <= 15m) and "
                    + "checkout-api runbook (primaryOwner=platform-sre, active-active failover).";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN,
                    new TokenUsage(420, 38, 0, 0), model.id());
        }
    }

    private static String abbreviate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen - 3) + "...";
    }
}
