package dev.openhusky.studio;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.StructuredCompactor;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.mcp.McpToolkit;
import dev.openhusky.sandbox.AgentSandbox;
import dev.openhusky.sandbox.LocalHostSandbox;
import dev.openhusky.sandbox.LocalOsSandbox;
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.session.SessionStore;
import dev.openhusky.skills.InstructionLoader;
import dev.openhusky.skills.SkillContextComposer;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillToolkit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Defines, builds, and hot-reloads the two orthogonal OpenHusky Studio agent profiles:
 * <ul>
 *   <li>{@code coding-ops}: Execution Plane sandbox + skills mounted to {@code .skills/} + {@code AGENTS.md} + read-only subagent + optional MCP &amp; web tools</li>
 *   <li>{@code business-support}: Zero shell/filesystem tools + {@code return-policy} SOP + pure Java {@code @Tool} commerce actions</li>
 * </ul>
 */
public final class StudioProfiles implements AutoCloseable {

    public static final String CODING_OPS = "coding-ops";
    public static final String BUSINESS_SUPPORT = "business-support";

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
    private final ExecutorService sharedToolExecutor;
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
            ExecutorService sharedToolExecutor,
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

        StudioBuiltInSkills.seedWorkspaceIfEmpty(config.workspaceDir());

        SkillRegistry codingSkills = StudioBuiltInSkills.buildCodingSkills(config);
        codingSandbox.mountBundles(".skills", codingSkills.exportAllFiles());

        ExecutorService sharedToolExecutor = Executors.newVirtualThreadPerTaskExecutor();
        SubagentTool researchSubagent = buildResearchSubagent(
                modelRegistry, sessionStore, codingSandbox, codingSkills, sharedToolExecutor, effectiveMaxSteps);

        InstructionLoader instructionLoader = InstructionLoader.builder()
                .rootDir(config.workspaceDir())
                .workingDir(config.workspaceDir())
                .build();

        SkillRegistry businessSkills = StudioBuiltInSkills.buildBusinessSkills();

        List<McpServerConfig> fileMcpConfigs = StudioMcpSupport.parseMcpConfigFile(config.mcpConfigPath());
        McpToolkit mcpToolkit = StudioMcpSupport.buildMcpToolkit(fileMcpConfigs, null);
        Map<String, McpServerRuntimeStatus> initialStatuses = StudioMcpSupport.buildMcpStatuses(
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

            StudioMcpSupport.MergedMcpConfigs merged = StudioMcpSupport.mergeMcpConfigs(
                    fileMcpConfigs, uiMcpConfigs, safeUiMeta);

            McpToolkit previousToolkit = this.mcpToolkit;
            List<McpServerConfig> activeConfigs = merged.activeConfigs();
            McpToolkit nextToolkit = StudioMcpSupport.buildMcpToolkit(activeConfigs, authProviderFactory);

            Map<String, McpServerRuntimeStatus> nextStatuses = StudioMcpSupport.buildMcpStatuses(
                    activeConfigs, safeUiMeta, merged.sourceByName(), nextToolkit, oauthManager);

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
        return StudioMcpSupport.toMcpServerConfig(entry);
    }

    private static SubagentTool buildResearchSubagent(
            StudioModelRegistry modelRegistry,
            SessionStore sessionStore,
            AgentSandbox codingSandbox,
            SkillRegistry codingSkills,
            ExecutorService sharedToolExecutor,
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
                .tools(SandboxToolkit.readOnlyTools(codingSandbox))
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
            ExecutorService sharedToolExecutor,
            McpToolkit mcpToolkit,
            DeepSeekWebTools webTools,
            int effectiveMaxSteps
    ) {
        StudioModelRegistry.RegisteredModel defaultModel = modelRegistry.defaultModel();

        List<AgentTool> codingTools = new ArrayList<>();
        codingTools.addAll(SandboxToolkit.tools(codingSandbox));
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
                        config.workspaceDir().resolve(StudioConfig.DATA_DIR_NAME + "/offload"),
                        OutputOffloadToolInterceptor.DEFAULT_MAX_INLINE_CHARS))
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .build();

        List<AgentTool> businessTools = new ArrayList<>();
        businessTools.addAll(AnnotatedToolScanner.scan(new StudioBusinessTools()));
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
}
