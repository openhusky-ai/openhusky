package io.github.huskyruntime.studio;

import io.github.huskyruntime.agui.AgUiApprovalBroker;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.context.StructuredCompactor;
import io.github.huskyruntime.core.interceptor.DoomLoopGuardInterceptor;
import io.github.huskyruntime.core.interceptor.OutputOffloadToolInterceptor;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.subagent.SubagentTool;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.mcp.McpAuthProvider;
import io.github.huskyruntime.mcp.McpClient;
import io.github.huskyruntime.mcp.McpException;
import io.github.huskyruntime.mcp.McpServerConfig;
import io.github.huskyruntime.mcp.McpToolkit;
import io.github.huskyruntime.mcp.oauth.McpOAuthConfig;
import io.github.huskyruntime.sandbox.AgentSandbox;
import io.github.huskyruntime.sandbox.LocalHostSandbox;
import io.github.huskyruntime.sandbox.LocalOsSandbox;
import io.github.huskyruntime.session.SessionStore;
import io.github.huskyruntime.skills.InstructionLoader;
import io.github.huskyruntime.skills.SkillContextComposer;
import io.github.huskyruntime.skills.SkillRegistry;
import io.github.huskyruntime.skills.SkillToolkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Defines, builds, and hot-reloads the two orthogonal Husky Studio agent profiles:
 * <ul>
 *   <li>{@code coding-ops}: Execution Plane sandbox + skills mounted to {@code .skills/} + {@code AGENTS.md} + read-only subagent + optional MCP &amp; web tools</li>
 *   <li>{@code business-support}: Zero shell/filesystem tools + {@code return-policy} SOP + pure Java {@code @Tool} commerce actions</li>
 * </ul>
 */
public final class StudioProfiles implements AutoCloseable {

    public static final String CODING_OPS = "coding-ops";
    public static final String BUSINESS_SUPPORT = "business-support";

    private static final String QUOTE_CALCULATOR_SKILL = """
            ---
            name: quote-calculator
            description: Computes tiered software/cloud licensing quotes and discounts using a bundled shell script. Use when asked to calculate a quote or pricing estimate.
            license: Apache-2.0
            metadata:
              domain: ops
              version: "1.0"
            ---

            # Quote Calculator SOP

            1. Inspect the bundled script at `.skills/quote-calculator/scripts/calc_quote.sh`.
            2. Run it with `shell_exec`: `sh .skills/quote-calculator/scripts/calc_quote.sh <seats> <months>`.
            3. Present the itemized breakdown clearly.
            """;

    private static final String QUOTE_CALCULATOR_SCRIPT = """
            #!/bin/sh
            SEATS="${1:-10}"
            MONTHS="${2:-12}"
            UNIT=25
            GROSS=$((SEATS * MONTHS * UNIT))
            if [ "$SEATS" -ge 50 ]; then
              DISCOUNT=$((GROSS * 15 / 100))
            else
              DISCOUNT=0
            fi
            NET=$((GROSS - DISCOUNT))
            echo "seats=$SEATS months=$MONTHS unit_usd=$UNIT gross_usd=$GROSS discount_usd=$DISCOUNT net_usd=$NET"
            """;

    private static final String CODE_REVIEW_SKILL = """
            ---
            name: code-review
            description: Structured code review checklist covering correctness, concurrency, security, and test coverage. Use when reviewing code changes or diffs.
            license: Apache-2.0
            metadata:
              domain: engineering
              version: "1.0"
            ---

            # Code Review Checklist

            1. **Correctness & Edge Cases**: Check nullability, boundary inputs, and error propagation.
            2. **Concurrency**: Ensure virtual-thread safety (no `synchronized` across I/O; prefer `ReentrantLock`).
            3. **Security**: Validate relative paths and avoid leaking secrets in logs or responses.
            4. **Tests**: Verify offline deterministic coverage for both happy paths and failure paths.
            """;

    private static final String RETURN_POLICY_SKILL = """
            ---
            name: return-policy
            description: Handles e-commerce return and refund eligibility rules. Use when customers ask about returns, exchanges, or refunds.
            license: Apache-2.0
            metadata:
              domain: ecommerce
              version: "1.0"
            ---

            # Return & Refund SOP

            1. Check order age and item category in `references/refund-matrix.md` using `read_skill_resource`.
            2. Look up the customer order via `lookup_order` to confirm order status and purchase amount.
            3. Obtain user confirmation (`issue_refund`) before issuing any monetary refund.
            """;

    private static final String REFUND_MATRIX_MD = """
            | Category | Window | Restocking Fee | Notes |
            | --- | --- | --- | --- |
            | Footwear | 30 days | 0% | Unworn or gently tried indoors |
            | Apparel | 30 days | 0% | Original tags attached |
            | Electronics | 14 days | 10% | Original packaging required |
            """;

    public record ProfileDescriptor(
            String id,
            String name,
            String description,
            StudioPermissionMode defaultPermissionMode,
            AgentRuntime runtime,
            SkillRegistry skillRegistry,
            List<String> starterPrompts
    ) {}

    public record McpServerRuntimeStatus(
            String name,
            String transport,
            boolean enabled,
            String state,
            List<String> tools,
            String error,
            String wwwAuthenticate,
            String oauthStatus,
            String oauthExpiresAt,
            String oauthScope,
            String source
    ) {
        public McpServerRuntimeStatus {
            tools = tools == null ? List.of() : List.copyOf(tools);
        }
    }

    private final StudioConfig config;
    private final StudioModelRegistry modelRegistry;
    private final SessionStore sessionStore;
    private final AgUiApprovalBroker approvalBroker;
    private final AgentSandbox codingSandbox;
    private final LocalOsSandbox.Capability osSandboxCapability;
    private final SkillRegistry codingSkills;
    private final SkillRegistry businessSkills;
    private final InstructionLoader instructionLoader;
    private final List<McpServerConfig> fileMcpConfigs;
    private final java.util.concurrent.ExecutorService sharedToolExecutor;
    private final ReentrantLock reloadLock = new ReentrantLock();

    private volatile int maxStepsPerTurn;
    private volatile SubagentTool researchSubagent;
    private volatile McpToolkit mcpToolkit;
    private volatile DeepSeekWebTools deepSeekWebTools;
    private volatile Map<String, McpServerRuntimeStatus> mcpStatuses = Map.of();
    private volatile Map<String, ProfileDescriptor> profiles;

    private StudioProfiles(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            AgentSandbox codingSandbox,
            LocalOsSandbox.Capability osSandboxCapability,
            SkillRegistry codingSkills,
            SkillRegistry businessSkills,
            int maxStepsPerTurn,
            SubagentTool researchSubagent,
            InstructionLoader instructionLoader,
            List<McpServerConfig> fileMcpConfigs,
            java.util.concurrent.ExecutorService sharedToolExecutor,
            McpToolkit mcpToolkit,
            DeepSeekWebTools deepSeekWebTools,
            Map<String, McpServerRuntimeStatus> mcpStatuses,
            Map<String, ProfileDescriptor> profiles
    ) {
        this.config = config;
        this.modelRegistry = modelRegistry;
        this.sessionStore = sessionStore;
        this.approvalBroker = approvalBroker;
        this.codingSandbox = codingSandbox;
        this.osSandboxCapability = osSandboxCapability;
        this.codingSkills = codingSkills;
        this.businessSkills = businessSkills;
        this.maxStepsPerTurn = StudioSettingsStore.normalizeMaxStepsPerTurn(maxStepsPerTurn);
        this.researchSubagent = researchSubagent;
        this.instructionLoader = instructionLoader;
        this.fileMcpConfigs = List.copyOf(fileMcpConfigs);
        this.sharedToolExecutor = Objects.requireNonNull(sharedToolExecutor, "sharedToolExecutor");
        this.mcpToolkit = mcpToolkit;
        this.deepSeekWebTools = Objects.requireNonNull(deepSeekWebTools, "deepSeekWebTools");
        this.mcpStatuses = Collections.unmodifiableMap(new LinkedHashMap<>(mcpStatuses));
        this.profiles = Collections.unmodifiableMap(new LinkedHashMap<>(profiles));
    }

    public static StudioProfiles create(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker
    ) {
        return create(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                DeepSeekWebTools.fromEnvironment(),
                StudioSettingsStore.DEFAULT_MAX_STEPS_PER_TURN
        );
    }

    public static StudioProfiles create(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            DeepSeekWebTools deepSeekWebTools
    ) {
        return create(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                deepSeekWebTools,
                StudioSettingsStore.DEFAULT_MAX_STEPS_PER_TURN
        );
    }

    public static StudioProfiles create(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            DeepSeekWebTools deepSeekWebTools,
            int maxStepsPerTurn
    ) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(modelRegistry, "modelRegistry");
        Objects.requireNonNull(sessionStore, "sessionStore");
        Objects.requireNonNull(approvalBroker, "approvalBroker");
        DeepSeekWebTools webTools = deepSeekWebTools != null ? deepSeekWebTools : DeepSeekWebTools.fromEnvironment();
        int effectiveMaxSteps = StudioSettingsStore.normalizeMaxStepsPerTurn(maxStepsPerTurn);

        LocalOsSandbox.Capability osCap = LocalOsSandbox.detectCapability();
        AgentSandbox codingSandbox = config.osSandbox()
                ? LocalOsSandbox.builder(config.workspaceDir())
                        .fallbackPolicy(LocalOsSandbox.FallbackPolicy.ALLOW_HOST_FALLBACK)
                        .build()
                : LocalHostSandbox.of(config.workspaceDir());

        seedWorkspaceIfEmpty(config.workspaceDir());

        SkillRegistry.Builder codingSkillsBuilder = SkillRegistry.builder()
                .addSkill(QUOTE_CALCULATOR_SKILL, Map.of("scripts/calc_quote.sh", QUOTE_CALCULATOR_SCRIPT))
                .addSkill(CODE_REVIEW_SKILL);
        for (Path dir : config.skillsDirs()) {
            if (Files.isDirectory(dir)) {
                codingSkillsBuilder.addDirectory(dir);
            }
        }
        SkillRegistry codingSkills = codingSkillsBuilder.build();
        codingSandbox.mountBundles(".skills", codingSkills.exportAllFiles());

        java.util.concurrent.ExecutorService sharedToolExecutor =
                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        SubagentTool researchSubagent = buildResearchSubagent(
                modelRegistry, sessionStore, codingSandbox, codingSkills, sharedToolExecutor, effectiveMaxSteps);

        InstructionLoader instructionLoader = InstructionLoader.builder()
                .rootDir(config.workspaceDir())
                .workingDir(config.workspaceDir())
                .build();

        SkillRegistry businessSkills = SkillRegistry.builder()
                .addSkill(RETURN_POLICY_SKILL, Map.of("references/refund-matrix.md", REFUND_MATRIX_MD))
                .build();

        List<McpServerConfig> fileMcpConfigs = parseMcpConfigFile(config.mcpConfigPath());
        McpToolkit mcpToolkit = buildMcpToolkit(fileMcpConfigs, null);
        Map<String, McpServerRuntimeStatus> initialStatuses = buildMcpStatuses(
                fileMcpConfigs, Map.of(), Map.of(), mcpToolkit, null);

        Map<String, ProfileDescriptor> map = buildProfilesMap(
                config, modelRegistry, sessionStore, approvalBroker,
                codingSandbox, codingSkills, businessSkills, researchSubagent,
                instructionLoader, sharedToolExecutor, mcpToolkit, webTools, effectiveMaxSteps);

        return new StudioProfiles(
                config,
                modelRegistry,
                sessionStore,
                approvalBroker,
                codingSandbox,
                osCap,
                codingSkills,
                businessSkills,
                effectiveMaxSteps,
                researchSubagent,
                instructionLoader,
                fileMcpConfigs,
                sharedToolExecutor,
                mcpToolkit,
                webTools,
                initialStatuses,
                map
        );
    }

    public void reloadDynamicConfig(
            DeepSeekWebTools updatedWebTools,
            List<McpServerConfig> uiMcpConfigs,
            Map<String, StudioSettingsStore.McpServerEntry> uiMeta,
            StudioMcpOAuthManager oauthManager,
            Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory,
            Runnable onAfterReload
    ) {
        reloadDynamicConfig(
                updatedWebTools,
                uiMcpConfigs,
                uiMeta,
                oauthManager,
                authProviderFactory,
                null,
                onAfterReload
        );
    }

    public void reloadDynamicConfig(
            DeepSeekWebTools updatedWebTools,
            List<McpServerConfig> uiMcpConfigs,
            Map<String, StudioSettingsStore.McpServerEntry> uiMeta,
            StudioMcpOAuthManager oauthManager,
            Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory,
            Integer updatedMaxStepsPerTurn,
            Runnable onAfterReload
    ) {
        reloadLock.lock();
        try {
            DeepSeekWebTools nextWebTools = updatedWebTools != null ? updatedWebTools : this.deepSeekWebTools;
            Map<String, StudioSettingsStore.McpServerEntry> safeUiMeta = uiMeta == null ? Map.of() : uiMeta;
            int nextMaxSteps = updatedMaxStepsPerTurn != null
                    ? StudioSettingsStore.normalizeMaxStepsPerTurn(updatedMaxStepsPerTurn)
                    : this.maxStepsPerTurn;

            // Merge file-based MCP servers with UI-configured servers (UI overrides same name)
            Map<String, McpServerConfig> mergedConfigs = new LinkedHashMap<>();
            Map<String, String> sourceByName = new LinkedHashMap<>();
            for (McpServerConfig cfg : fileMcpConfigs) {
                mergedConfigs.put(cfg.name(), cfg);
                sourceByName.put(cfg.name(), "file");
            }
            if (uiMcpConfigs != null) {
                for (McpServerConfig cfg : uiMcpConfigs) {
                    mergedConfigs.put(cfg.name(), cfg);
                    sourceByName.put(cfg.name(), "ui");
                }
            }
            for (StudioSettingsStore.McpServerEntry disabledEntry : safeUiMeta.values()) {
                if (disabledEntry != null && !disabledEntry.enabled() && disabledEntry.name() != null) {
                    mergedConfigs.remove(disabledEntry.name());
                    sourceByName.put(disabledEntry.name(), "ui");
                }
            }

            McpToolkit previousToolkit = this.mcpToolkit;
            List<McpServerConfig> activeConfigs = List.copyOf(mergedConfigs.values());
            McpToolkit nextToolkit = buildMcpToolkit(activeConfigs, authProviderFactory);

            Map<String, McpServerRuntimeStatus> nextStatuses = buildMcpStatuses(
                    activeConfigs, safeUiMeta, sourceByName, nextToolkit, oauthManager);

            SubagentTool nextResearchSubagent = buildResearchSubagent(
                    modelRegistry, sessionStore, codingSandbox, codingSkills, sharedToolExecutor, nextMaxSteps);

            Map<String, ProfileDescriptor> nextProfiles = buildProfilesMap(
                    config, modelRegistry, sessionStore, approvalBroker,
                    codingSandbox, codingSkills, businessSkills, nextResearchSubagent,
                    instructionLoader, sharedToolExecutor, nextToolkit, nextWebTools, nextMaxSteps);

            this.maxStepsPerTurn = nextMaxSteps;
            this.researchSubagent = nextResearchSubagent;
            this.mcpToolkit = nextToolkit;
            this.deepSeekWebTools = nextWebTools;
            this.mcpStatuses = Collections.unmodifiableMap(new LinkedHashMap<>(nextStatuses));
            this.profiles = Collections.unmodifiableMap(new LinkedHashMap<>(nextProfiles));

            if (previousToolkit != null) {
                try {
                    previousToolkit.close();
                } catch (Exception ignored) {
                    // Best-effort close of replaced MCP clients
                }
            }
            if (onAfterReload != null) {
                onAfterReload.run();
            }
        } finally {
            reloadLock.unlock();
        }
    }

    public int maxStepsPerTurn() {
        return maxStepsPerTurn;
    }

    public List<McpServerConfig> fileMcpConfigs() {
        return fileMcpConfigs;
    }

    public List<McpServerRuntimeStatus> mcpServerStatuses() {
        return List.copyOf(mcpStatuses.values());
    }

    public Optional<McpServerRuntimeStatus> mcpServerStatus(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mcpStatuses.get(name.trim()));
    }

    public DeepSeekWebTools deepSeekWebTools() {
        return deepSeekWebTools;
    }

    public List<ProfileDescriptor> list() {
        return List.copyOf(profiles.values());
    }

    public Optional<ProfileDescriptor> find(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(profiles.get(profileId.trim()));
    }

    public ProfileDescriptor require(String profileId) {
        return find(profileId).orElseThrow(() -> new IllegalArgumentException("Unknown profile: " + profileId));
    }

    public AgentSandbox codingSandbox() {
        return codingSandbox;
    }

    public LocalOsSandbox.Capability osSandboxCapability() {
        return osSandboxCapability;
    }

    public List<AgentTool> mcpTools() {
        McpToolkit tk = this.mcpToolkit;
        return tk != null ? tk.tools() : List.of();
    }

    public void reloadSkills() {
        for (ProfileDescriptor profile : profiles.values()) {
            profile.skillRegistry().reload();
        }
        ProfileDescriptor coding = profiles.get(CODING_OPS);
        if (coding != null) {
            codingSandbox.mountBundles(".skills", coding.skillRegistry().exportAllFiles());
        }
    }

    @Override
    public void close() {
        McpToolkit tk = this.mcpToolkit;
        if (tk != null) {
            tk.close();
        }
        sharedToolExecutor.shutdownNow();
        codingSandbox.close();
    }

    public static McpServerConfig toMcpServerConfig(StudioSettingsStore.McpServerEntry entry) {
        if (entry == null || entry.name() == null) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        Duration timeout = entry.timeoutSeconds() != null && entry.timeoutSeconds() > 0
                ? Duration.ofSeconds(entry.timeoutSeconds())
                : Duration.ofSeconds(30);
        boolean trustReadOnly = Boolean.TRUE.equals(entry.trustReadOnlyHint());
        if ("stdio".equalsIgnoreCase(entry.transport())) {
            if (entry.command() == null || entry.command().isBlank()) {
                throw new IllegalArgumentException("Stdio MCP server '" + entry.name() + "' requires a command");
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(entry.command().trim());
            if (entry.args() != null) {
                cmd.addAll(entry.args());
            }
            Path cwd = (entry.workingDirectory() != null && !entry.workingDirectory().isBlank())
                    ? Path.of(entry.workingDirectory().trim())
                    : null;
            return new McpServerConfig.Stdio(entry.name(), cmd, entry.env(), cwd, timeout, trustReadOnly);
        }
        if (entry.url() == null || entry.url().isBlank()) {
            throw new IllegalArgumentException("Streamable HTTP MCP server '" + entry.name() + "' requires a url");
        }
        StudioSettingsStore.McpOAuthEntry o = entry.oauth() != null
                ? entry.oauth()
                : StudioSettingsStore.McpOAuthEntry.empty();
        McpOAuthConfig oauthCfg = new McpOAuthConfig(
                o.clientId(), o.clientSecret(), o.scopes(), o.authorizationServerUrl(), null);
        return new McpServerConfig.StreamableHttp(
                entry.name(), entry.url().trim(), entry.headers(), timeout, trustReadOnly, oauthCfg);
    }

    private static SubagentTool buildResearchSubagent(
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgentSandbox codingSandbox,
            SkillRegistry codingSkills,
            java.util.concurrent.ExecutorService sharedToolExecutor,
            int effectiveMaxSteps
    ) {
        ContextPipeline sharedContextPipeline = ContextPipeline.builder()
                .compactor(StructuredCompactor.usingActiveClient())
                .protectedTailMessages(2)
                .build();
        StudioModelRegistry.RegisteredModel defaultModel = modelRegistry.defaultModel();
        AgentRuntime researchChildRuntime = AgentRuntime.builder()
                .llmClient(defaultModel.client())
                .model(defaultModel.spec())
                .sessionStore(sessionStore)
                .contextPipeline(sharedContextPipeline)
                .toolExecutor(sharedToolExecutor)
                .maxStepsPerTurn(Math.max(16, Math.min(effectiveMaxSteps, 64)))
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPrompt(StudioPromptComposer.researchSubagentPrompt())
                        .skillRegistry(codingSkills)
                        .build())
                .tools(io.github.huskyruntime.sandbox.SandboxToolkit.readOnlyTools(codingSandbox))
                .tools(SkillToolkit.builder(codingSkills)
                        .workspacePathResolver(meta -> ".skills/" + meta.name())
                        .build())
                .permissionPolicy(PermissionPolicy.readOnly())
                .build();

        return SubagentTool.builder(
                        "research_subagent",
                        "Delegate focused, read-only workspace or skill exploration to an isolated subagent context. Returns a synthesized finding rather than intermediate steps; pass session_id from a prior call to resume the same research thread.",
                        researchChildRuntime)
                .readOnly(true)
                .build();
    }

    private static Map<String, ProfileDescriptor> buildProfilesMap(
            StudioConfig config,
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            AgentSandbox codingSandbox,
            SkillRegistry codingSkills,
            SkillRegistry businessSkills,
            SubagentTool researchSubagent,
            InstructionLoader instructionLoader,
            java.util.concurrent.ExecutorService sharedToolExecutor,
            McpToolkit mcpToolkit,
            DeepSeekWebTools webTools,
            int effectiveMaxSteps
    ) {
        StudioModelRegistry.RegisteredModel defaultModel = modelRegistry.defaultModel();

        List<AgentTool> codingTools = new ArrayList<>();
        codingTools.addAll(io.github.huskyruntime.sandbox.SandboxToolkit.tools(codingSandbox));
        codingTools.addAll(SkillToolkit.builder(codingSkills)
                .workspacePathResolver(meta -> ".skills/" + meta.name())
                .build());
        if (mcpToolkit != null) {
            codingTools.addAll(mcpToolkit.tools());
        }
        if (webTools.isConfigured()) {
            codingTools.addAll(webTools.tools());
        }
        codingTools.add(researchSubagent);

        ContextPipeline sharedContextPipeline = ContextPipeline.builder()
                .compactor(StructuredCompactor.usingActiveClient())
                .protectedTailMessages(2)
                .build();

        AgentRuntime codingRuntime = AgentRuntime.builder()
                .llmClient(defaultModel.client())
                .model(defaultModel.spec())
                .sessionStore(sessionStore)
                .contextPipeline(sharedContextPipeline)
                .toolExecutor(sharedToolExecutor)
                .maxStepsPerTurn(effectiveMaxSteps)
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPromptSupplier(StudioPromptComposer.codingOpsPromptSupplier(codingTools, codingSandbox))
                        .instructionLoader(instructionLoader)
                        .skillRegistry(codingSkills)
                        .build())
                .tools(codingTools)
                .permissionPolicy(StudioPermissionMode.APPROVAL_REQUIRED.policy())
                .approvalHandler(approvalBroker)
                .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(
                        config.workspaceDir().resolve(".husky/offload"),
                        OutputOffloadToolInterceptor.DEFAULT_MAX_INLINE_CHARS))
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .build();

        List<AgentTool> businessTools = new ArrayList<>();
        businessTools.addAll(io.github.huskyruntime.core.tool.AnnotatedToolScanner.scan(new BusinessSupportTools()));
        businessTools.addAll(SkillToolkit.tools(businessSkills));

        AgentRuntime businessRuntime = AgentRuntime.builder()
                .llmClient(defaultModel.client())
                .model(defaultModel.spec())
                .sessionStore(sessionStore)
                .contextPipeline(sharedContextPipeline)
                .toolExecutor(sharedToolExecutor)
                .maxStepsPerTurn(effectiveMaxSteps)
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPromptSupplier(StudioPromptComposer.businessSupportPromptSupplier())
                        .skillRegistry(businessSkills)
                        .build())
                .tools(businessTools)
                .permissionPolicy(StudioPermissionMode.APPROVAL_REQUIRED.policy())
                .approvalHandler(approvalBroker)
                .toolInterceptor(OutputOffloadToolInterceptor.inMemory(OutputOffloadToolInterceptor.DEFAULT_MAX_INLINE_CHARS))
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .build();

        Map<String, ProfileDescriptor> map = new LinkedHashMap<>();
        map.put(CODING_OPS, new ProfileDescriptor(
                CODING_OPS,
                "Coding & Ops",
                "Sandboxed workspace tools, skills mounted to .skills/, AGENTS.md instructions, read-only subagent, and optional MCP.",
                StudioPermissionMode.APPROVAL_REQUIRED,
                codingRuntime,
                codingSkills,
                List.of(
                        "Create demo/hello.txt with a greeting",
                        "Edit demo/hello.txt and show the diff",
                        "Load the quote-calculator skill",
                        "Run a quick shell check in the workspace"
                )
        ));
        map.put(BUSINESS_SUPPORT, new ProfileDescriptor(
                BUSINESS_SUPPORT,
                "Business Support",
                "Zero-shell e-commerce support agent with return-policy SOP, catalog lookup, live cart state, and HITL refunds.",
                StudioPermissionMode.APPROVAL_REQUIRED,
                businessRuntime,
                businessSkills,
                List.of(
                        "Recommend running shoes and add to cart",
                        "Check return policy and issue refund for ORD-1001"
                )
        ));
        return map;
    }

    private static List<McpServerConfig> parseMcpConfigFile(Path mcpConfigPath) {
        if (mcpConfigPath == null || !Files.isRegularFile(mcpConfigPath)) {
            return List.of();
        }
        try {
            String json = Files.readString(mcpConfigPath, StandardCharsets.UTF_8);
            return McpServerConfig.parseMcpJson(json);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read MCP config: " + mcpConfigPath, e);
        }
    }

    private static McpToolkit buildMcpToolkit(
            List<McpServerConfig> configs,
            Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory
    ) {
        if (configs == null || configs.isEmpty()) {
            return null;
        }
        McpToolkit.Builder builder = McpToolkit.builder()
                .servers(configs)
                .resilientStartup(true);
        if (authProviderFactory != null) {
            builder.authProviderFactory(authProviderFactory);
        }
        return builder.build();
    }

    private static Map<String, McpServerRuntimeStatus> buildMcpStatuses(
            List<McpServerConfig> activeConfigs,
            Map<String, StudioSettingsStore.McpServerEntry> uiMeta,
            Map<String, String> sourceByName,
            McpToolkit toolkit,
            StudioMcpOAuthManager oauthManager
    ) {
        Map<String, McpServerRuntimeStatus> statuses = new LinkedHashMap<>();
        for (McpServerConfig cfg : activeConfigs) {
            String name = cfg.name();
            String transport = (cfg instanceof McpServerConfig.Stdio) ? "stdio" : "streamable-http";
            String source = sourceByName.getOrDefault(name, "file");
            StudioSettingsStore.McpServerEntry entry = uiMeta.get(name);
            McpClient client = toolkit != null ? toolkit.client(name).orElse(null) : null;
            Throwable startupError = toolkit != null ? toolkit.startupErrors().get(name) : null;

            boolean is401 = false;
            String wwwAuth = null;
            String errorMsg = null;
            if (startupError != null) {
                errorMsg = startupError.getMessage();
                McpException mcpEx = findMcpException(startupError);
                if (mcpEx != null && Integer.valueOf(401).equals(mcpEx.httpStatus())) {
                    is401 = true;
                    wwwAuth = mcpEx.wwwAuthenticate();
                }
            }

            List<String> toolNames = List.of();
            if (client != null && toolkit != null) {
                String prefix = "mcp__" + sanitizeServerName(name) + "__";
                toolNames = toolkit.tools().stream()
                        .map(t -> t.spec().name())
                        .filter(tName -> tName.startsWith(prefix))
                        .toList();
            }

            String state = client != null
                    ? "CONNECTED"
                    : (is401 ? "AUTH_REQUIRED" : "ERROR");
            StudioMcpOAuthManager.OAuthStatus oStatus = oauthManager != null
                    ? oauthManager.statusFor(entry, is401)
                    : new StudioMcpOAuthManager.OAuthStatus(is401 ? "needs_auth" : "none", null, null);

            statuses.put(name, new McpServerRuntimeStatus(
                    name,
                    transport,
                    true,
                    state,
                    toolNames,
                    errorMsg,
                    wwwAuth,
                    oStatus.status(),
                    oStatus.expiresAt(),
                    oStatus.scope(),
                    source
            ));
        }

        for (StudioSettingsStore.McpServerEntry entry : uiMeta.values()) {
            if (entry != null && entry.name() != null && !entry.enabled() && !statuses.containsKey(entry.name())) {
                StudioMcpOAuthManager.OAuthStatus oStatus = oauthManager != null
                        ? oauthManager.statusFor(entry, false)
                        : new StudioMcpOAuthManager.OAuthStatus("none", null, null);
                statuses.put(entry.name(), new McpServerRuntimeStatus(
                        entry.name(),
                        entry.transport(),
                        false,
                        "DISABLED",
                        List.of(),
                        null,
                        null,
                        oStatus.status(),
                        oStatus.expiresAt(),
                        oStatus.scope(),
                        "ui"
                ));
            }
        }
        return statuses;
    }

    private static McpException findMcpException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof McpException mcpEx) {
                return mcpEx;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static String sanitizeServerName(String name) {
        return name.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private static void seedWorkspaceIfEmpty(Path workspaceDir) {
        try (var stream = Files.list(workspaceDir)) {
            boolean hasUserFiles = stream.anyMatch(p -> !".husky".equals(p.getFileName().toString()));
            if (!hasUserFiles) {
                Files.writeString(
                        workspaceDir.resolve("README.md"),
                        "# Husky Studio Workspace\n\nThis sandboxed workspace is managed by Husky Studio (`coding-ops`).\n",
                        StandardCharsets.UTF_8
                );
            }
        } catch (IOException ignored) {
            // Best-effort workspace seeding
        }
    }

    /**
     * Pure Java {@code @Tool} business service for the {@code business-support} profile.
     * Zero shell or filesystem access.
     */
    public static final class BusinessSupportTools {

        private record Product(String sku, String title, String category, double price, double rating, int stock) {}

        private static final List<Product> CATALOG = List.of(
                new Product("HUSKY-RUN-01", "AeroStride Pro Running Shoes", "Footwear", 129.00, 4.9, 24),
                new Product("HUSKY-RUN-02", "TrailGrip X Carbon Runners", "Footwear", 169.00, 4.8, 12),
                new Product("HUSKY-AUDIO-01", "QuietWave ANC Headphones", "Electronics", 249.00, 4.7, 15),
                new Product("HUSKY-JACKET-01", "AlpineShell Windbreaker", "Apparel", 145.00, 4.8, 30)
        );

        @io.github.huskyruntime.core.tool.Tool(
                name = "lookup_product",
                description = "Searches the e-commerce product catalog by keyword or SKU.",
                mode = io.github.huskyruntime.core.tool.ToolExecutionMode.PARALLEL_SAFE,
                readOnly = true
        )
        public io.github.huskyruntime.core.tool.ToolResult lookupProduct(
                @io.github.huskyruntime.core.tool.ToolParam(name = "query", description = "Search keyword or SKU") String query
        ) {
            String q = query == null ? "" : query.trim().toLowerCase();
            List<Map<String, Object>> matches = new ArrayList<>();
            for (Product p : CATALOG) {
                if (q.isEmpty()
                        || p.title().toLowerCase().contains(q)
                        || p.category().toLowerCase().contains(q)
                        || p.sku().toLowerCase().contains(q)
                        || (q.contains("shoe") && p.category().equalsIgnoreCase("Footwear"))) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sku", p.sku());
                    row.put("title", p.title());
                    row.put("category", p.category());
                    row.put("price", p.price());
                    row.put("rating", p.rating());
                    row.put("stock", p.stock());
                    matches.add(row);
                }
            }
            if (matches.isEmpty()) {
                for (Product p : CATALOG) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sku", p.sku());
                    row.put("title", p.title());
                    row.put("category", p.category());
                    row.put("price", p.price());
                    matches.add(row);
                }
            }
            return io.github.huskyruntime.core.tool.ToolResult.ok("Found " + matches.size() + " matching product(s): " + matches);
        }

        @io.github.huskyruntime.core.tool.Tool(
                name = "lookup_order",
                description = "Looks up customer order details, category, age in days, and total paid.",
                mode = io.github.huskyruntime.core.tool.ToolExecutionMode.PARALLEL_SAFE,
                readOnly = true
        )
        public io.github.huskyruntime.core.tool.ToolResult lookupOrder(
                @io.github.huskyruntime.core.tool.ToolParam(name = "orderId", description = "Order identifier such as ORD-1001") String orderId
        ) {
            String id = (orderId == null || orderId.isBlank()) ? "ORD-1001" : orderId.trim();
            if ("ORD-1002".equalsIgnoreCase(id)) {
                return io.github.huskyruntime.core.tool.ToolResult.ok("{\"orderId\":\"ORD-1002\",\"sku\":\"HUSKY-AUDIO-01\",\"category\":\"Electronics\",\"amount\":249.00,\"ageDays\":22,\"status\":\"DELIVERED\"}");
            }
            return io.github.huskyruntime.core.tool.ToolResult.ok("{\"orderId\":\"" + id + "\",\"sku\":\"HUSKY-RUN-01\",\"category\":\"Footwear\",\"amount\":469.00,\"ageDays\":12,\"tagsIntact\":true,\"status\":\"DELIVERED\"}");
        }

        @io.github.huskyruntime.core.tool.Tool(
                name = "add_to_cart",
                description = "Adds a product SKU to the customer's live shopping cart and emits a STATE_DELTA update.",
                mode = io.github.huskyruntime.core.tool.ToolExecutionMode.SEQUENTIAL,
                readOnly = false
        )
        public io.github.huskyruntime.core.tool.ToolResult addToCart(
                io.github.huskyruntime.core.tool.ToolContext context,
                @io.github.huskyruntime.core.tool.ToolParam(name = "sku", description = "Product SKU") String sku,
                @io.github.huskyruntime.core.tool.ToolParam(name = "quantity", description = "Quantity to add", required = false) Integer quantity
        ) {
            String effectiveSku = (sku == null || sku.isBlank()) ? "HUSKY-RUN-01" : sku.trim();
            int qty = (quantity != null && quantity > 0) ? quantity : 1;
            Product product = CATALOG.stream()
                    .filter(p -> p.sku().equalsIgnoreCase(effectiveSku))
                    .findFirst()
                    .orElse(CATALOG.getFirst());

            Map<String, Object> existingCart = readNamespaceState(context, "cart");
            int prevCount = existingCart.get("itemCount") instanceof Number n ? n.intValue() : 0;
            double prevTotal = existingCart.get("subtotal") instanceof Number n ? n.doubleValue() : 0.0;

            List<Map<String, Object>> items = new ArrayList<>();
            if (existingCart.get("items") instanceof List<?> prevItems) {
                for (Object item : prevItems) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        items.add(copy);
                    }
                }
            }
            Map<String, Object> newItem = new LinkedHashMap<>();
            newItem.put("sku", product.sku());
            newItem.put("title", product.title());
            newItem.put("quantity", qty);
            newItem.put("unitPrice", product.price());
            items.add(newItem);

            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("items", items);
            patch.put("lastAddedSku", product.sku());
            patch.put("itemCount", prevCount + qty);
            patch.put("subtotal", Math.round((prevTotal + product.price() * qty) * 100.0) / 100.0);
            patch.put("currency", "USD");

            return io.github.huskyruntime.core.tool.ToolResult.okWithState(
                    "Added " + qty + "x " + product.title() + " (" + product.sku() + ") to cart.",
                    "cart",
                    patch
            );
        }

        @io.github.huskyruntime.core.tool.Tool(
                name = "issue_refund",
                description = "Issues a monetary refund for an eligible order and records it in the refunds state namespace.",
                mode = io.github.huskyruntime.core.tool.ToolExecutionMode.SEQUENTIAL,
                readOnly = false
        )
        public io.github.huskyruntime.core.tool.ToolResult issueRefund(
                io.github.huskyruntime.core.tool.ToolContext context,
                @io.github.huskyruntime.core.tool.ToolParam(name = "orderId", description = "Order identifier") String orderId,
                @io.github.huskyruntime.core.tool.ToolParam(name = "amount", description = "Refund amount in USD") Double amount,
                @io.github.huskyruntime.core.tool.ToolParam(name = "reason", description = "Refund justification") String reason
        ) {
            String effectiveOrderId = (orderId == null || orderId.isBlank()) ? "ORD-1001" : orderId.trim();
            double effectiveAmount = (amount != null && amount > 0) ? amount : 129.00;
            String effectiveReason = (reason == null || reason.isBlank()) ? "Customer return" : reason.trim();
            String refundId = "REF-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

            Map<String, Object> existing = readNamespaceState(context, "refunds");
            List<Map<String, Object>> records = new ArrayList<>();
            if (existing.get("records") instanceof List<?> prev) {
                for (Object obj : prev) {
                    if (obj instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        records.add(copy);
                    }
                }
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("refundId", refundId);
            entry.put("orderId", effectiveOrderId);
            entry.put("amount", effectiveAmount);
            entry.put("reason", effectiveReason);
            entry.put("status", "ISSUED");
            records.add(entry);

            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("lastRefundId", refundId);
            patch.put("lastOrderId", effectiveOrderId);
            patch.put("lastAmount", effectiveAmount);
            patch.put("records", records);

            return io.github.huskyruntime.core.tool.ToolResult.okWithState(
                    "Issued refund " + refundId + " for order " + effectiveOrderId + " ($" + effectiveAmount + ").",
                    "refunds",
                    patch
            );
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> readNamespaceState(io.github.huskyruntime.core.tool.ToolContext context, String namespace) {
            if (context == null || context.attributes() == null) {
                return Map.of();
            }
            Object projectedObj = context.attributes().get("projectedState");
            if (projectedObj instanceof Map<?, ?> projected) {
                Object nsObj = projected.get(namespace);
                if (nsObj instanceof Map<?, ?> nsMap) {
                    return (Map<String, Object>) nsMap;
                }
            }
            return Map.of();
        }
    }
}
