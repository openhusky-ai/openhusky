package dev.openhusky.spring;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration properties for OpenHusky Spring Boot auto-configuration ({@code openhusky.*}).
 */
@ConfigurationProperties(prefix = "openhusky")
public class OpenHuskyProperties {

    /**
     * Master switch to enable or disable OpenHusky auto-configuration.
     */
    private boolean enabled = true;

    /**
     * Default model alias in {@code openhusky.models.<alias>} when multiple models are configured.
     */
    private String defaultModel;

    /**
     * Default agent name in {@code openhusky.agents.<name>} when multiple agents are configured.
     */
    private String defaultAgent;

    private final Provider provider = new Provider();
    private Map<String, Provider> providers = new LinkedHashMap<>();
    private Map<String, ModelProperties> models = new LinkedHashMap<>();
    private Map<String, AgentProperties> agents = new LinkedHashMap<>();
    private final Runtime runtime = new Runtime();
    private final Permissions permissions = new Permissions();
    private final Session session = new Session();
    private final Tools tools = new Tools();
    private final Otel otel = new Otel();
    private final Metrics metrics = new Metrics();
    private final Mcp mcp = new Mcp();
    private final Skills skills = new Skills();
    private final Agui agui = new Agui();
    private final A2a a2a = new A2a();
    private final Cluster cluster = new Cluster();
    private final Durable durable = new Durable();
    private final Wakeup wakeup = new Wakeup();
    private final Artifact artifact = new Artifact();
    private final Memory memory = new Memory();
    private final Knowledge knowledge = new Knowledge();
    private final DevUi devui = new DevUi();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getDefaultModel() {
        return defaultModel;
    }

    public void setDefaultModel(String defaultModel) {
        this.defaultModel = defaultModel;
    }

    public String getDefaultAgent() {
        return defaultAgent;
    }

    public void setDefaultAgent(String defaultAgent) {
        this.defaultAgent = defaultAgent;
    }

    public Provider getProvider() {
        return provider;
    }

    public Map<String, Provider> getProviders() {
        return providers;
    }

    public void setProviders(Map<String, Provider> providers) {
        this.providers = providers == null ? new LinkedHashMap<>() : providers;
    }

    public Map<String, ModelProperties> getModels() {
        return models;
    }

    public void setModels(Map<String, ModelProperties> models) {
        this.models = models == null ? new LinkedHashMap<>() : models;
    }

    public Map<String, AgentProperties> getAgents() {
        return agents;
    }

    public void setAgents(Map<String, AgentProperties> agents) {
        this.agents = agents == null ? new LinkedHashMap<>() : agents;
    }

    public Runtime getRuntime() {
        return runtime;
    }

    public Permissions getPermissions() {
        return permissions;
    }

    public Session getSession() {
        return session;
    }

    public Tools getTools() {
        return tools;
    }

    public Otel getOtel() {
        return otel;
    }

    public Metrics getMetrics() {
        return metrics;
    }

    public Mcp getMcp() {
        return mcp;
    }

    public Skills getSkills() {
        return skills;
    }

    public Agui getAgui() {
        return agui;
    }

    public A2a getA2a() {
        return a2a;
    }

    public Cluster getCluster() {
        return cluster;
    }

    public Durable getDurable() {
        return durable;
    }

    public Wakeup getWakeup() {
        return wakeup;
    }

    public Artifact getArtifact() {
        return artifact;
    }

    public Memory getMemory() {
        return memory;
    }

    public Knowledge getKnowledge() {
        return knowledge;
    }

    public DevUi getDevui() {
        return devui;
    }

    public static class Provider {
        /**
         * Wire provider type: openai | openai-responses | anthropic | gemini | deepseek |
         * qwen | zhipu | mistral | openrouter | ollama | litellm | volcengine-ark |
         * azure-openai | azure-openai-responses | vertex-ai-express | vertex-ai.
         */
        private String type;

        /**
         * Optional Azure OpenAI legacy deployment name (requires apiVersion).
         */
        private String deployment;

        /**
         * Optional Azure OpenAI legacy api-version query parameter (requires deployment).
         */
        private String apiVersion;

        /**
         * GCP project identifier for type=vertex-ai.
         */
        private String project;

        /**
         * GCP region / location (or "global") for type=vertex-ai.
         */
        private String location;

        /**
         * Optional Spring bean name of a RequestAuth bean for dynamic IAM/OAuth auth (Azure Entra ID / GCP ADC).
         */
        private String authBean;

        /**
         * Optional custom default HTTP headers sent with every request to this provider.
         */
        private Map<String, String> headers = new LinkedHashMap<>();

        /**
         * API key for the configured LLM provider.
         */
        private String apiKey = "";

        /**
         * Optional custom base URL overriding the provider default endpoint.
         */
        private String baseUrl;

        /**
         * Model identifier looked up in ModelCatalog.defaults(), or created as custom ModelSpec if unknown.
         */
        private String model = "gpt-4.1";

        /**
         * Optional explicit context window override (defaults to 128000 for unknown custom models).
         */
        private Integer contextWindow;

        /**
         * Optional explicit max output tokens override (defaults to 8192 for unknown custom models).
         */
        private Integer maxOutputTokens;

        /**
         * Whether to wrap LlmProvider in LlmClient with RetryInterceptor.defaults().
         */
        private boolean retryEnabled = true;

        /**
         * TCP/TLS connect timeout for outbound LLM HTTP requests.
         */
        private Duration connectTimeout = ProviderConfig.DEFAULT_CONNECT_TIMEOUT;

        /**
         * Read timeout (time to first response headers / TTFB) for outbound LLM HTTP requests.
         */
        private Duration readTimeout = ProviderConfig.DEFAULT_READ_TIMEOUT;

        /**
         * Maximum idle gap between SSE chunks after HTTP 200 (Duration.ZERO disables).
         */
        private Duration streamIdleTimeout = ProviderConfig.DEFAULT_STREAM_IDLE_TIMEOUT;

        /**
         * Maximum total wall-clock duration for an LLM response stream (Duration.ZERO disables).
         */
        private Duration streamTotalTimeout = ProviderConfig.DEFAULT_STREAM_TOTAL_TIMEOUT;

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public Integer getContextWindow() {
            return contextWindow;
        }

        public void setContextWindow(Integer contextWindow) {
            this.contextWindow = contextWindow;
        }

        public Integer getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        public boolean isRetryEnabled() {
            return retryEnabled;
        }

        public void setRetryEnabled(boolean retryEnabled) {
            this.retryEnabled = retryEnabled;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getReadTimeout() {
            return readTimeout;
        }

        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        public Duration getStreamIdleTimeout() {
            return streamIdleTimeout;
        }

        public void setStreamIdleTimeout(Duration streamIdleTimeout) {
            this.streamIdleTimeout = streamIdleTimeout;
        }

        public Duration getStreamTotalTimeout() {
            return streamTotalTimeout;
        }

        public void setStreamTotalTimeout(Duration streamTotalTimeout) {
            this.streamTotalTimeout = streamTotalTimeout;
        }

        public String getDeployment() {
            return deployment;
        }

        public void setDeployment(String deployment) {
            this.deployment = deployment;
        }

        public String getApiVersion() {
            return apiVersion;
        }

        public void setApiVersion(String apiVersion) {
            this.apiVersion = apiVersion;
        }

        public String getProject() {
            return project;
        }

        public void setProject(String project) {
            this.project = project;
        }

        public String getLocation() {
            return location;
        }

        public void setLocation(String location) {
            this.location = location;
        }

        public String getAuthBean() {
            return authBean;
        }

        public void setAuthBean(String authBean) {
            this.authBean = authBean;
        }

        public Map<String, String> getHeaders() {
            return headers;
        }

        public void setHeaders(Map<String, String> headers) {
            this.headers = headers == null ? new LinkedHashMap<>() : headers;
        }
    }

    public static class Runtime {
        /**
         * Default system prompt applied to sessions unless overridden.
         */
        private String systemPrompt = "";

        /**
         * Optional sampling temperature.
         */
        private Double temperature;

        /**
         * Optional per-step max output tokens.
         */
        private Integer maxOutputTokens;

        /**
         * Maximum agent loop steps per user turn.
         */
        private int maxStepsPerTurn = 32;

        /**
         * Reasoning effort level for thinking-capable models.
         */
        private ReasoningEffort reasoningEffort = ReasoningEffort.NONE;

        /**
         * Prompt cache retention preference.
         */
        private CacheRetention cacheRetention = CacheRetention.SHORT;

        /**
         * Optional prompt cache key.
         */
        private String cacheKey;

        /**
         * Per-tool execution timeout.
         */
        private Duration toolTimeout = Duration.ofMinutes(2);

        /**
         * Optional runtime-level timeout waiting for HITL approvals.
         */
        private Duration approvalTimeout;

        /**
         * Optional total token budget per run (0 disables the limit).
         */
        private int maxTotalTokensPerRun = 0;

        /**
         * Optional maximum wall-clock duration per run.
         */
        private Duration maxRunDuration;

        /**
         * Multi-tenant and principal isolation policy.
         */
        private SessionAccessPolicy sessionAccessPolicy = SessionAccessPolicy.TENANT_ISOLATED;

        /**
         * Enables DoomLoopGuardInterceptor.defaults().
         */
        private boolean doomLoopGuardEnabled = true;

        /**
         * Inline tool output character threshold for OutputOffloadToolInterceptor (<= 0 disables).
         */
        private int outputOffloadMaxBytes = 32_768;

        /**
         * Enables streaming eager execution of PARALLEL_SAFE allowed tools on ToolCallEnd.
         */
        private boolean eagerToolExecution = false;

        /**
         * Buffers outbound text/tool deltas until parallel OutputStreamGuardrails pass.
         */
        private boolean bufferOutputUntilParallelGuardrailsPass = true;

        public String getSystemPrompt() {
            return systemPrompt;
        }

        public void setSystemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
        }

        public Double getTemperature() {
            return temperature;
        }

        public void setTemperature(Double temperature) {
            this.temperature = temperature;
        }

        public Integer getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        public int getMaxStepsPerTurn() {
            return maxStepsPerTurn;
        }

        public void setMaxStepsPerTurn(int maxStepsPerTurn) {
            this.maxStepsPerTurn = maxStepsPerTurn;
        }

        public ReasoningEffort getReasoningEffort() {
            return reasoningEffort;
        }

        public void setReasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
        }

        public CacheRetention getCacheRetention() {
            return cacheRetention;
        }

        public void setCacheRetention(CacheRetention cacheRetention) {
            this.cacheRetention = cacheRetention;
        }

        public String getCacheKey() {
            return cacheKey;
        }

        public void setCacheKey(String cacheKey) {
            this.cacheKey = cacheKey;
        }

        public Duration getToolTimeout() {
            return toolTimeout;
        }

        public void setToolTimeout(Duration toolTimeout) {
            this.toolTimeout = toolTimeout;
        }

        public Duration getApprovalTimeout() {
            return approvalTimeout;
        }

        public void setApprovalTimeout(Duration approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
        }

        public int getMaxTotalTokensPerRun() {
            return maxTotalTokensPerRun;
        }

        public void setMaxTotalTokensPerRun(int maxTotalTokensPerRun) {
            this.maxTotalTokensPerRun = maxTotalTokensPerRun;
        }

        public Duration getMaxRunDuration() {
            return maxRunDuration;
        }

        public void setMaxRunDuration(Duration maxRunDuration) {
            this.maxRunDuration = maxRunDuration;
        }

        public SessionAccessPolicy getSessionAccessPolicy() {
            return sessionAccessPolicy;
        }

        public void setSessionAccessPolicy(SessionAccessPolicy sessionAccessPolicy) {
            this.sessionAccessPolicy = sessionAccessPolicy;
        }

        public boolean isDoomLoopGuardEnabled() {
            return doomLoopGuardEnabled;
        }

        public void setDoomLoopGuardEnabled(boolean doomLoopGuardEnabled) {
            this.doomLoopGuardEnabled = doomLoopGuardEnabled;
        }

        public int getOutputOffloadMaxBytes() {
            return outputOffloadMaxBytes;
        }

        public void setOutputOffloadMaxBytes(int outputOffloadMaxBytes) {
            this.outputOffloadMaxBytes = outputOffloadMaxBytes;
        }

        public boolean isEagerToolExecution() {
            return eagerToolExecution;
        }

        public void setEagerToolExecution(boolean eagerToolExecution) {
            this.eagerToolExecution = eagerToolExecution;
        }

        public boolean isBufferOutputUntilParallelGuardrailsPass() {
            return bufferOutputUntilParallelGuardrailsPass;
        }

        public void setBufferOutputUntilParallelGuardrailsPass(boolean bufferOutputUntilParallelGuardrailsPass) {
            this.bufferOutputUntilParallelGuardrailsPass = bufferOutputUntilParallelGuardrailsPass;
        }
    }

    public static class Permissions {
        public enum Mode {
            FAIL_CLOSED,
            READ_ONLY,
            REQUIRE_APPROVAL_FOR_WRITES,
            ALLOW_ALL
        }

        /**
         * Base tool permission preset (defaults to FAIL_CLOSED).
         */
        private Mode mode = Mode.FAIL_CLOSED;

        /**
         * When mode=FAIL_CLOSED, whether readOnly=true tools are permitted without explicit allow patterns.
         */
        private boolean allowReadOnlyTools = false;

        /**
         * Tool names or prefix wildcards explicitly allowed.
         */
        private List<String> allow = new ArrayList<>();

        /**
         * Tool names or prefix wildcards requiring HITL approval.
         */
        private List<String> requireApproval = new ArrayList<>();

        /**
         * Tool names or prefix wildcards explicitly denied.
         */
        private List<String> deny = new ArrayList<>();

        public Mode getMode() {
            return mode;
        }

        public void setMode(Mode mode) {
            this.mode = mode;
        }

        public boolean isAllowReadOnlyTools() {
            return allowReadOnlyTools;
        }

        public void setAllowReadOnlyTools(boolean allowReadOnlyTools) {
            this.allowReadOnlyTools = allowReadOnlyTools;
        }

        public List<String> getAllow() {
            return allow;
        }

        public void setAllow(List<String> allow) {
            this.allow = allow == null ? new ArrayList<>() : allow;
        }

        public List<String> getRequireApproval() {
            return requireApproval;
        }

        public void setRequireApproval(List<String> requireApproval) {
            this.requireApproval = requireApproval == null ? new ArrayList<>() : requireApproval;
        }

        public List<String> getDeny() {
            return deny;
        }

        public void setDeny(List<String> deny) {
            this.deny = deny == null ? new ArrayList<>() : deny;
        }
    }

    public static class Session {
        public enum StoreType {
            IN_MEMORY,
            JSONL,
            SQLITE,
            JDBC
        }

        /**
         * SessionStore backend type.
         */
        private StoreType store = StoreType.IN_MEMORY;

        /**
         * Directory path (for JSONL) or database file path (for SQLITE).
         */
        private String path;

        private final Jdbc jdbc = new Jdbc();

        public StoreType getStore() {
            return store;
        }

        public void setStore(StoreType store) {
            this.store = store;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public Jdbc getJdbc() {
            return jdbc;
        }

        public static class Jdbc {
            /**
             * Optional override for JDBC session schema auto-init (null inherits cluster.schema-auto-init when cluster.mode=jdbc, else false).
             */
            private Boolean schemaAutoInit;

            /**
             * Optional table name prefix for JDBC session tables (null/blank inherits cluster.table-prefix, else openhusky_).
             */
            private String tablePrefix;

            public Boolean getSchemaAutoInit() {
                return schemaAutoInit;
            }

            public void setSchemaAutoInit(Boolean schemaAutoInit) {
                this.schemaAutoInit = schemaAutoInit;
            }

            public String getTablePrefix() {
                return tablePrefix;
            }

            public void setTablePrefix(String tablePrefix) {
                this.tablePrefix = tablePrefix;
            }
        }
    }

    public static class Tools {
        /**
         * Whether to auto-register @OpenHuskyTools beans and AgentTool beans into AgentRuntime.
         */
        private boolean autoScan = true;

        public boolean isAutoScan() {
            return autoScan;
        }

        public void setAutoScan(boolean autoScan) {
            this.autoScan = autoScan;
        }
    }

    public static class Otel {
        public enum ContentCaptureMode {
            NO_CONTENT,
            SPAN_ONLY,
            EVENT_ONLY,
            SPAN_AND_EVENT
        }

        /**
         * Enables OpenTelemetry GenAI instrumentation when OpenTelemetry and openhusky-otel are present.
         */
        private boolean enabled = true;

        /**
         * Reported gen_ai.agent.name attribute on root spans and metrics.
         */
        private String agentName = "openhusky-agent";

        /**
         * Backward-compatible toggle: true selects SPAN_ONLY when contentCaptureMode is unset.
         */
        private boolean captureContent = false;

        /**
         * Explicit OTel content capture mode (no-content | span-only | event-only | span-and-event).
         */
        private ContentCaptureMode contentCaptureMode;

        /**
         * Maximum character cap per captured OTel content attribute.
         */
        private int maxCapturedChars = 4096;

        /**
         * Whether to record lifecycle span events on invoke_agent / chat spans.
         */
        private boolean recordLifecycleSpanEvents = true;

        /**
         * Whether to emit legacy gen_ai.system alongside gen_ai.provider.name.
         */
        private boolean emitLegacyGenAiSystem = true;

        /**
         * Enables OpenTelemetry GenAI and OpenHusky Meter metrics.
         */
        private boolean metricsEnabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getAgentName() {
            return agentName;
        }

        public void setAgentName(String agentName) {
            this.agentName = agentName;
        }

        public boolean isCaptureContent() {
            return captureContent;
        }

        public void setCaptureContent(boolean captureContent) {
            this.captureContent = captureContent;
        }

        public ContentCaptureMode getContentCaptureMode() {
            return contentCaptureMode;
        }

        public void setContentCaptureMode(ContentCaptureMode contentCaptureMode) {
            this.contentCaptureMode = contentCaptureMode;
        }

        public int getMaxCapturedChars() {
            return maxCapturedChars;
        }

        public void setMaxCapturedChars(int maxCapturedChars) {
            this.maxCapturedChars = maxCapturedChars;
        }

        public boolean isRecordLifecycleSpanEvents() {
            return recordLifecycleSpanEvents;
        }

        public void setRecordLifecycleSpanEvents(boolean recordLifecycleSpanEvents) {
            this.recordLifecycleSpanEvents = recordLifecycleSpanEvents;
        }

        public boolean isEmitLegacyGenAiSystem() {
            return emitLegacyGenAiSystem;
        }

        public void setEmitLegacyGenAiSystem(boolean emitLegacyGenAiSystem) {
            this.emitLegacyGenAiSystem = emitLegacyGenAiSystem;
        }

        public boolean isMetricsEnabled() {
            return metricsEnabled;
        }

        public void setMetricsEnabled(boolean metricsEnabled) {
            this.metricsEnabled = metricsEnabled;
        }
    }

    public static class Agui {
        /**
         * Enables AG-UI runner and approval broker auto-configuration when openhusky-agui is present.
         */
        private boolean enabled = true;

        /**
         * Maximum time AgUiApprovalBroker waits for a human approval callback.
         */
        private Duration approvalTimeout = Duration.ofMinutes(5);

        /**
         * Whether AgUiRunner emits an initial STATE_SNAPSHOT after RUN_STARTED when projected state exists.
         */
        private boolean emitInitialStateSnapshot = true;

        /**
         * Write-side coalescing window for consecutive text and reasoning delta frames in
         * {@code DurableAgUiStreamBridge} ({@code Duration.ZERO} disables coalescing).
         */
        private Duration durableDeltaCoalesceWindow = Duration.ofMillis(30);

        private final Mvc mvc = new Mvc();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getApprovalTimeout() {
            return approvalTimeout;
        }

        public void setApprovalTimeout(Duration approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
        }

        public boolean isEmitInitialStateSnapshot() {
            return emitInitialStateSnapshot;
        }

        public void setEmitInitialStateSnapshot(boolean emitInitialStateSnapshot) {
            this.emitInitialStateSnapshot = emitInitialStateSnapshot;
        }

        public Duration getDurableDeltaCoalesceWindow() {
            return durableDeltaCoalesceWindow;
        }

        public void setDurableDeltaCoalesceWindow(Duration durableDeltaCoalesceWindow) {
            this.durableDeltaCoalesceWindow = durableDeltaCoalesceWindow;
        }

        public Mvc getMvc() {
            return mvc;
        }

        public static class Mvc {
            public enum DisconnectPolicy {
                DETACH,
                ABORT
            }

            /**
             * Enables the Spring MVC AG-UI controller when spring-boot-starter-web is present and auth is configured.
             */
            private boolean enabled = true;

            /**
             * Base request mapping path for the AG-UI endpoints (/run, /steer, /abort, /approve).
             */
            private String basePath = "/agui";

            /**
             * Fail-closed by default: must be explicitly set to true when no SpringAgUiPrincipalResolver bean is present.
             */
            private boolean allowAnonymous = false;

            /**
             * Periodic SSE keepalive comment interval (zero or negative disables heartbeats).
             */
            private Duration heartbeatInterval = Duration.ofSeconds(15);

            /**
             * Behavior when writing to the SSE stream fails due to client disconnect.
             */
            private DisconnectPolicy disconnectPolicy = DisconnectPolicy.DETACH;

            /**
             * Maximum time to wait for initial run startup / SSE handoff before returning HTTP 504.
             */
            private Duration startupTimeout = Duration.ofSeconds(30);

            /**
             * Spring MVC SseEmitter / async request timeout (Duration.ZERO disables timeout -> 0L).
             */
            private Duration sseTimeout = Duration.ofMinutes(30);

            /**
             * Maximum allowed HTTP request body size in bytes (default 4 MiB; excess returns HTTP 413).
             */
            private int maxRequestBodyBytes = 4 * 1024 * 1024;

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public String getBasePath() {
                return basePath;
            }

            public void setBasePath(String basePath) {
                this.basePath = basePath;
            }

            public boolean isAllowAnonymous() {
                return allowAnonymous;
            }

            public void setAllowAnonymous(boolean allowAnonymous) {
                this.allowAnonymous = allowAnonymous;
            }

            public Duration getHeartbeatInterval() {
                return heartbeatInterval;
            }

            public void setHeartbeatInterval(Duration heartbeatInterval) {
                this.heartbeatInterval = heartbeatInterval;
            }

            public DisconnectPolicy getDisconnectPolicy() {
                return disconnectPolicy;
            }

            public void setDisconnectPolicy(DisconnectPolicy disconnectPolicy) {
                this.disconnectPolicy = disconnectPolicy;
            }

            public Duration getStartupTimeout() {
                return startupTimeout;
            }

            public void setStartupTimeout(Duration startupTimeout) {
                this.startupTimeout = startupTimeout;
            }

            public Duration getSseTimeout() {
                return sseTimeout;
            }

            public void setSseTimeout(Duration sseTimeout) {
                this.sseTimeout = sseTimeout;
            }

            public int getMaxRequestBodyBytes() {
                return maxRequestBodyBytes;
            }

            public void setMaxRequestBodyBytes(int maxRequestBodyBytes) {
                this.maxRequestBodyBytes = maxRequestBodyBytes;
            }
        }
    }

    public static class Cluster {
        public enum Mode {
            IN_MEMORY,
            JDBC
        }

        /**
         * Cluster coordination backend mode (in-memory default, or jdbc for stateless multi-pod K8s).
         */
        private Mode mode = Mode.IN_MEMORY;

        /**
         * HITL approval handling mode (blocking or suspend). Null preserves AgentRuntime's default.
         */
        private ApprovalMode approvalMode;

        /**
         * Policy controlling how concurrent runs on the same session are handled (reject, steer, follow-up, interrupt).
         */
        private ConcurrentRunPolicy concurrentRunPolicy = ConcurrentRunPolicy.REJECT;

        /**
         * Policy controlling what happens when a new user prompt arrives while a suspended approval is pending.
         */
        private PendingApprovalPolicy pendingApprovalPolicy = PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;

        /**
         * Exclusive session lease TTL for distributed execution.
         */
        private Duration leaseTtl = Duration.ofSeconds(30);

        /**
         * Maximum time to drain active runs at step boundaries during Spring graceful shutdown (SIGTERM).
         */
        private Duration gracefulShutdownTimeout = Duration.ofSeconds(15);

        /**
         * Whether JDBC cluster beans auto-create tables on startup (false by default for production safety).
         */
        private boolean schemaAutoInit = false;

        /**
         * Optional table name prefix for JDBC session, lease, control, and event stream tables.
         */
        private String tablePrefix;

        /**
         * Polling interval for JdbcRunControlPlane cross-pod nudges.
         */
        private Duration controlPollInterval = Duration.ofMillis(200);

        /**
         * Polling interval for JdbcEventStreamLog cross-pod SSE tailers.
         */
        private Duration eventStreamPollInterval = Duration.ofMillis(100);

        /**
         * Optional PostgreSQL LISTEN/NOTIFY channel uniting control-plane nudges and durable wakeups.
         */
        private String pgNotifyChannel;

        /**
         * Fallback control-plane polling interval while PostgreSQL LISTEN is healthy.
         */
        private Duration pgFallbackPollInterval = Duration.ofSeconds(3);

        /**
         * Optional Redis hybrid cluster overlay settings (RFC-031). Disabled by default.
         */
        private Redis redis = new Redis();

        public Mode getMode() {
            return mode;
        }

        public void setMode(Mode mode) {
            this.mode = mode != null ? mode : Mode.IN_MEMORY;
        }

        public ApprovalMode getApprovalMode() {
            return approvalMode;
        }

        public void setApprovalMode(ApprovalMode approvalMode) {
            this.approvalMode = approvalMode;
        }

        public ConcurrentRunPolicy getConcurrentRunPolicy() {
            return concurrentRunPolicy;
        }

        public void setConcurrentRunPolicy(ConcurrentRunPolicy concurrentRunPolicy) {
            this.concurrentRunPolicy = concurrentRunPolicy != null
                    ? concurrentRunPolicy
                    : ConcurrentRunPolicy.REJECT;
        }

        public PendingApprovalPolicy getPendingApprovalPolicy() {
            return pendingApprovalPolicy;
        }

        public void setPendingApprovalPolicy(PendingApprovalPolicy pendingApprovalPolicy) {
            this.pendingApprovalPolicy = pendingApprovalPolicy != null
                    ? pendingApprovalPolicy
                    : PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE;
        }

        public Duration getLeaseTtl() {
            return leaseTtl;
        }

        public void setLeaseTtl(Duration leaseTtl) {
            this.leaseTtl = leaseTtl;
        }

        public Duration getGracefulShutdownTimeout() {
            return gracefulShutdownTimeout;
        }

        public void setGracefulShutdownTimeout(Duration gracefulShutdownTimeout) {
            this.gracefulShutdownTimeout = gracefulShutdownTimeout;
        }

        public boolean isSchemaAutoInit() {
            return schemaAutoInit;
        }

        public void setSchemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
        }

        public String getTablePrefix() {
            return tablePrefix;
        }

        public void setTablePrefix(String tablePrefix) {
            this.tablePrefix = tablePrefix;
        }

        public Duration getControlPollInterval() {
            return controlPollInterval;
        }

        public void setControlPollInterval(Duration controlPollInterval) {
            this.controlPollInterval = controlPollInterval;
        }

        public Duration getEventStreamPollInterval() {
            return eventStreamPollInterval;
        }

        public void setEventStreamPollInterval(Duration eventStreamPollInterval) {
            this.eventStreamPollInterval = eventStreamPollInterval;
        }

        public String getPgNotifyChannel() {
            return pgNotifyChannel;
        }

        public void setPgNotifyChannel(String pgNotifyChannel) {
            this.pgNotifyChannel = pgNotifyChannel;
        }

        public Duration getPgFallbackPollInterval() {
            return pgFallbackPollInterval;
        }

        public void setPgFallbackPollInterval(Duration pgFallbackPollInterval) {
            this.pgFallbackPollInterval = pgFallbackPollInterval;
        }

        public Redis getRedis() {
            return redis;
        }

        public void setRedis(Redis redis) {
            this.redis = redis != null ? redis : new Redis();
        }

        public static class Redis {
            public enum Mode {
                STANDALONE,
                SENTINEL,
                CLUSTER
            }

            public enum FailureMode {
                FAIL_CLOSED,
                FAIL_OPEN
            }

            public enum StepRateLimitBehavior {
                DENY,
                THROTTLE
            }

            private boolean enabled = false;
            private Mode mode = Mode.STANDALONE;
            private String uri;
            private java.util.List<String> nodes = new java.util.ArrayList<>();
            private String sentinelMaster;
            private String username;
            private String password;
            private String sentinelUsername;
            private String sentinelPassword;
            private boolean ssl = false;
            private String keyPrefix = "openhusky:";
            private Duration connectTimeout = Duration.ofSeconds(2);
            private Duration socketTimeout = Duration.ofSeconds(2);
            private Duration poolWaitTimeout = Duration.ofSeconds(2);
            private int maxPoolSize = 32;
            private int maxIdle = 16;
            private boolean eventStreamEnabled = true;
            private int eventStreamMaxEventsPerRun = 2000;
            private Duration eventStreamRetentionTtl = Duration.ofMinutes(30);
            private Duration staleStreamAge = Duration.ofHours(24);
            private Duration staleStreamScanInterval = Duration.ofMinutes(5);
            private Duration eventStreamCheckInterval = Duration.ofSeconds(5);
            private Duration eventStreamFallbackPollInterval = Duration.ofMillis(500);
            private boolean controlPlaneNudgeEnabled = true;
            private boolean turnWakeupEnabled = true;
            private Duration controlPlaneCheckInterval = Duration.ofSeconds(5);
            private Duration controlPlaneFallbackPollInterval = Duration.ofMillis(500);
            private Quota quota = new Quota();

            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean enabled) { this.enabled = enabled; }
            public Mode getMode() { return mode; }
            public void setMode(Mode mode) { this.mode = mode != null ? mode : Mode.STANDALONE; }
            public String getUri() { return uri; }
            public void setUri(String uri) { this.uri = uri; }
            public java.util.List<String> getNodes() { return nodes; }
            public void setNodes(java.util.List<String> nodes) {
                this.nodes = nodes != null ? new java.util.ArrayList<>(nodes) : new java.util.ArrayList<>();
            }
            public String getSentinelMaster() { return sentinelMaster; }
            public void setSentinelMaster(String sentinelMaster) { this.sentinelMaster = sentinelMaster; }
            public String getUsername() { return username; }
            public void setUsername(String username) { this.username = username; }
            public String getPassword() { return password; }
            public void setPassword(String password) { this.password = password; }
            public String getSentinelUsername() { return sentinelUsername; }
            public void setSentinelUsername(String sentinelUsername) { this.sentinelUsername = sentinelUsername; }
            public String getSentinelPassword() { return sentinelPassword; }
            public void setSentinelPassword(String sentinelPassword) { this.sentinelPassword = sentinelPassword; }
            public boolean isSsl() { return ssl; }
            public void setSsl(boolean ssl) { this.ssl = ssl; }
            public String getKeyPrefix() { return keyPrefix; }
            public void setKeyPrefix(String keyPrefix) { this.keyPrefix = keyPrefix; }
            public Duration getConnectTimeout() { return connectTimeout; }
            public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
            public Duration getSocketTimeout() { return socketTimeout; }
            public void setSocketTimeout(Duration socketTimeout) { this.socketTimeout = socketTimeout; }
            public Duration getPoolWaitTimeout() { return poolWaitTimeout; }
            public void setPoolWaitTimeout(Duration poolWaitTimeout) { this.poolWaitTimeout = poolWaitTimeout; }
            public int getMaxPoolSize() { return maxPoolSize; }
            public void setMaxPoolSize(int maxPoolSize) { this.maxPoolSize = maxPoolSize; }
            public int getMaxIdle() { return maxIdle; }
            public void setMaxIdle(int maxIdle) { this.maxIdle = maxIdle; }
            public boolean isEventStreamEnabled() { return eventStreamEnabled; }
            public void setEventStreamEnabled(boolean eventStreamEnabled) { this.eventStreamEnabled = eventStreamEnabled; }
            public int getEventStreamMaxEventsPerRun() { return eventStreamMaxEventsPerRun; }
            public void setEventStreamMaxEventsPerRun(int v) { this.eventStreamMaxEventsPerRun = v; }
            public Duration getEventStreamRetentionTtl() { return eventStreamRetentionTtl; }
            public void setEventStreamRetentionTtl(Duration d) { this.eventStreamRetentionTtl = d; }
            public Duration getStaleStreamAge() { return staleStreamAge; }
            public void setStaleStreamAge(Duration d) { this.staleStreamAge = d; }
            public Duration getStaleStreamScanInterval() { return staleStreamScanInterval; }
            public void setStaleStreamScanInterval(Duration d) { this.staleStreamScanInterval = d; }
            public Duration getEventStreamCheckInterval() { return eventStreamCheckInterval; }
            public void setEventStreamCheckInterval(Duration d) { this.eventStreamCheckInterval = d; }
            public Duration getEventStreamFallbackPollInterval() { return eventStreamFallbackPollInterval; }
            public void setEventStreamFallbackPollInterval(Duration d) { this.eventStreamFallbackPollInterval = d; }
            public boolean isControlPlaneNudgeEnabled() { return controlPlaneNudgeEnabled; }
            public void setControlPlaneNudgeEnabled(boolean v) { this.controlPlaneNudgeEnabled = v; }
            public boolean isTurnWakeupEnabled() { return turnWakeupEnabled; }
            public void setTurnWakeupEnabled(boolean v) { this.turnWakeupEnabled = v; }
            public Duration getControlPlaneCheckInterval() { return controlPlaneCheckInterval; }
            public void setControlPlaneCheckInterval(Duration d) { this.controlPlaneCheckInterval = d; }
            public Duration getControlPlaneFallbackPollInterval() { return controlPlaneFallbackPollInterval; }
            public void setControlPlaneFallbackPollInterval(Duration d) { this.controlPlaneFallbackPollInterval = d; }
            public Quota getQuota() { return quota; }
            public void setQuota(Quota quota) { this.quota = quota != null ? quota : new Quota(); }

            public static class Quota {
                private boolean enabled = false;
                private FailureMode failureMode = FailureMode.FAIL_CLOSED;
                private Duration leaseTtl = Duration.ofMinutes(5);
                private String resetZone = "UTC";
                private int maxConcurrentRuns = 0;
                private int maxConcurrentSubagentRuns = 0;
                private int requestsPerMinute = 0;
                private long tokensPerMinute = 0L;
                private double maxDailyCostUsd = 0.0;
                private boolean countSubagentsTowardConcurrency = false;
                private StepRateLimitBehavior stepRateLimitBehavior = StepRateLimitBehavior.DENY;

                public boolean isEnabled() { return enabled; }
                public void setEnabled(boolean enabled) { this.enabled = enabled; }
                public FailureMode getFailureMode() { return failureMode; }
                public void setFailureMode(FailureMode failureMode) {
                    this.failureMode = failureMode != null ? failureMode : FailureMode.FAIL_CLOSED;
                }
                public Duration getLeaseTtl() { return leaseTtl; }
                public void setLeaseTtl(Duration leaseTtl) { this.leaseTtl = leaseTtl; }
                public String getResetZone() { return resetZone; }
                public void setResetZone(String resetZone) { this.resetZone = resetZone; }
                public int getMaxConcurrentRuns() { return maxConcurrentRuns; }
                public void setMaxConcurrentRuns(int v) { this.maxConcurrentRuns = v; }
                public int getMaxConcurrentSubagentRuns() { return maxConcurrentSubagentRuns; }
                public void setMaxConcurrentSubagentRuns(int v) { this.maxConcurrentSubagentRuns = v; }
                public int getRequestsPerMinute() { return requestsPerMinute; }
                public void setRequestsPerMinute(int v) { this.requestsPerMinute = v; }
                public long getTokensPerMinute() { return tokensPerMinute; }
                public void setTokensPerMinute(long v) { this.tokensPerMinute = v; }
                public double getMaxDailyCostUsd() { return maxDailyCostUsd; }
                public void setMaxDailyCostUsd(double v) { this.maxDailyCostUsd = v; }
                public boolean isCountSubagentsTowardConcurrency() { return countSubagentsTowardConcurrency; }
                public void setCountSubagentsTowardConcurrency(boolean v) { this.countSubagentsTowardConcurrency = v; }
                public StepRateLimitBehavior getStepRateLimitBehavior() { return stepRateLimitBehavior; }
                public void setStepRateLimitBehavior(StepRateLimitBehavior b) {
                    this.stepRateLimitBehavior = b != null ? b : StepRateLimitBehavior.DENY;
                }
            }
        }
    }

    public static class A2a {
        /**
         * Enables A2A AgentCard, A2aTaskStore, and A2aTaskRunner auto-configuration when openhusky-a2a is present.
         */
        private boolean enabled = true;

        /**
         * Enables the Spring MVC A2A JSON-RPC + SSE controller when spring-boot-starter-web is present and auth is configured.
         */
        private boolean mvcEnabled = true;

        /**
         * JSON-RPC 2.0 endpoint path for A2A requests.
         */
        private String rpcPath = "/a2a";

        /**
         * Agent name advertised in the auto-configured AgentCard.
         */
        private String agentName = "openhusky-agent";

        /**
         * Agent description advertised in the auto-configured AgentCard.
         */
        private String agentDescription = "OpenHusky AI Agent";

        /**
         * Agent version advertised in the auto-configured AgentCard.
         */
        private String agentVersion = "1.0.0";

        /**
         * Public RPC endpoint URL advertised in the AgentCard; when blank, falls back to rpcPath / request base URL.
         */
        private String publicUrl = "";

        /**
         * Advertises and enables A2A message/stream SSE support.
         */
        private boolean streamingEnabled = true;

        /**
         * Whether /.well-known/agent-card.json and /.well-known/agent.json are publicly readable without authentication.
         */
        private boolean publicAgentCard = true;

        /**
         * Fail-closed by default: must be explicitly set to true when no SpringA2aPrincipalResolver bean is present.
         */
        private boolean allowAnonymous = false;

        /**
         * Opt-in RFC-033 §6.3 durable A2A task binding. Disabled by default so legacy Direct tasks
         * and V2 schemas remain untouched.
         */
        private boolean durableEnabled = false;

        /**
         * Periodic SSE keepalive comment interval (zero or negative disables heartbeats).
         */
        private Duration heartbeatInterval = Duration.ofSeconds(15);

        /**
         * Maximum time to wait for initial stream startup / SSE handoff before returning HTTP 504.
         */
        private Duration startupTimeout = Duration.ofSeconds(30);

        /**
         * Spring MVC SseEmitter / async request timeout (default 30m; Duration.ZERO disables timeout -> 0L).
         */
        private Duration sseTimeout = Duration.ofMinutes(30);

        /**
         * Maximum allowed HTTP request body size in bytes (default 4 MiB; excess returns HTTP 413).
         */
        private int maxRequestBodyBytes = 4 * 1024 * 1024;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isMvcEnabled() {
            return mvcEnabled;
        }

        public void setMvcEnabled(boolean mvcEnabled) {
            this.mvcEnabled = mvcEnabled;
        }

        public String getRpcPath() {
            return rpcPath;
        }

        public void setRpcPath(String rpcPath) {
            this.rpcPath = rpcPath;
        }

        public String getAgentName() {
            return agentName;
        }

        public void setAgentName(String agentName) {
            this.agentName = agentName;
        }

        public String getAgentDescription() {
            return agentDescription;
        }

        public void setAgentDescription(String agentDescription) {
            this.agentDescription = agentDescription;
        }

        public String getAgentVersion() {
            return agentVersion;
        }

        public void setAgentVersion(String agentVersion) {
            this.agentVersion = agentVersion;
        }

        public String getPublicUrl() {
            return publicUrl;
        }

        public void setPublicUrl(String publicUrl) {
            this.publicUrl = publicUrl;
        }

        public boolean isStreamingEnabled() {
            return streamingEnabled;
        }

        public void setStreamingEnabled(boolean streamingEnabled) {
            this.streamingEnabled = streamingEnabled;
        }

        public boolean isPublicAgentCard() {
            return publicAgentCard;
        }

        public void setPublicAgentCard(boolean publicAgentCard) {
            this.publicAgentCard = publicAgentCard;
        }

        public boolean isDurableEnabled() {
            return durableEnabled;
        }

        public void setDurableEnabled(boolean durableEnabled) {
            this.durableEnabled = durableEnabled;
        }

        public boolean isAllowAnonymous() {
            return allowAnonymous;
        }

        public void setAllowAnonymous(boolean allowAnonymous) {
            this.allowAnonymous = allowAnonymous;
        }

        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        public Duration getStartupTimeout() {
            return startupTimeout;
        }

        public void setStartupTimeout(Duration startupTimeout) {
            this.startupTimeout = startupTimeout;
        }

        public Duration getSseTimeout() {
            return sseTimeout;
        }

        public void setSseTimeout(Duration sseTimeout) {
            this.sseTimeout = sseTimeout;
        }

        public int getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(int maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }
    }

    public static class Wakeup {
        /**
         * Explicit opt-in switch to enable durable scheduled wakeup and background subagent beans.
         */
        private boolean enabled = false;

        /**
         * Polling interval for ScheduleDispatcher due-schedule scans.
         */
        private Duration schedulePollInterval = Duration.ofMillis(500);

        /**
         * Maximum dynamic sleep interval for ScheduleDispatcher when no earlier schedule is due.
         * Defaults to {@code max(schedulePollInterval, 5s)} when unset.
         */
        private Duration scheduleMaxPollInterval;

        /**
         * Enables automatic cross-node schedule change notifications (host > Redis > PG).
         */
        private boolean scheduleNotifyEnabled = true;

        /**
         * Maximum dynamic sleep interval while schedule notification subscription is confirmed healthy.
         * Defaults to {@code max(60s, scheduleMaxPollInterval)} when unset.
         */
        private Duration scheduleNotifiedMaxPollInterval;

        /**
         * Claim lease duration for distributed ScheduleDispatcher firing.
         */
        private Duration scheduleClaimLease = Duration.ofSeconds(30);

        /**
         * Minimum allowed interval or delay for LLM-created schedules (safe production default: 60s).
         */
        private Duration minInterval = Duration.ofSeconds(60);

        /**
         * Default expiration TTL for schedules and maximum future horizon for one-shot wakeups.
         */
        private Duration defaultTtl = Duration.ofDays(7);

        /**
         * Default maximum number of firings for recurring schedules.
         */
        private int defaultMaxFires = 100;

        /**
         * Maximum random jitter in milliseconds added to recurring schedule next-run timestamps.
         */
        private long defaultJitterMaxMs = 5_000L;

        /**
         * Maximum consecutive transient delivery failures before transitioning a schedule to DEAD_LETTER.
         */
        private int maxFailures = 5;

        /**
         * Maximum number of active schedules allowed per session.
         */
        private int maxActivePerSession = 10;

        /**
         * Maximum number of active schedules allowed per tenant.
         */
        private int maxActivePerTenant = 200;

        /**
         * Maximum autonomous scheduled wakeups allowed per session without intervening human input.
         */
        private int maxAutonomousWakeupsWithoutHumanInput = 50;

        /**
         * Whether to auto-register ScheduleToolkit tools into the auto-configured AgentRuntime when wakeup is enabled.
         */
        private boolean registerScheduleTools = true;

        /**
         * Maximum concurrent running background subagents per parent session.
         */
        private int maxConcurrentSubagentsPerSession = 5;

        /**
         * Maximum total background subagents launched per parent session.
         */
        private int maxSubagentsPerSession = 20;

        /**
         * Global maximum concurrent running background subagents across all sessions.
         */
        private int globalMaxConcurrentSubagents = 32;

        /**
         * Maximum execution duration for an individual background subagent run.
         */
        private Duration subagentTimeout = Duration.ofMinutes(15);

        /**
         * Debounce window coalescing parallel sibling subagent completions into a single Command.Inject.
         */
        private Duration subagentCollectWindow = Duration.ofMillis(200);

        /**
         * Whether completed background subagents may wake an idle parent session.
         */
        private boolean allowCompletionWakeups = true;

        /**
         * Whether to auto-register SubagentControlToolkit tools into the auto-configured AgentRuntime when wakeup is enabled.
         */
        private boolean registerSubagentControlTools = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getSchedulePollInterval() {
            return schedulePollInterval;
        }

        public void setSchedulePollInterval(Duration schedulePollInterval) {
            this.schedulePollInterval = schedulePollInterval;
        }

        public Duration getScheduleMaxPollInterval() {
            return scheduleMaxPollInterval;
        }

        public void setScheduleMaxPollInterval(Duration scheduleMaxPollInterval) {
            this.scheduleMaxPollInterval = scheduleMaxPollInterval;
        }

        public boolean isScheduleNotifyEnabled() {
            return scheduleNotifyEnabled;
        }

        public void setScheduleNotifyEnabled(boolean scheduleNotifyEnabled) {
            this.scheduleNotifyEnabled = scheduleNotifyEnabled;
        }

        public Duration getScheduleNotifiedMaxPollInterval() {
            return scheduleNotifiedMaxPollInterval;
        }

        public void setScheduleNotifiedMaxPollInterval(Duration scheduleNotifiedMaxPollInterval) {
            this.scheduleNotifiedMaxPollInterval = scheduleNotifiedMaxPollInterval;
        }

        public Duration getScheduleClaimLease() {
            return scheduleClaimLease;
        }

        public void setScheduleClaimLease(Duration scheduleClaimLease) {
            this.scheduleClaimLease = scheduleClaimLease;
        }

        public Duration getMinInterval() {
            return minInterval;
        }

        public void setMinInterval(Duration minInterval) {
            this.minInterval = minInterval;
        }

        public Duration getDefaultTtl() {
            return defaultTtl;
        }

        public void setDefaultTtl(Duration defaultTtl) {
            this.defaultTtl = defaultTtl;
        }

        public int getDefaultMaxFires() {
            return defaultMaxFires;
        }

        public void setDefaultMaxFires(int defaultMaxFires) {
            this.defaultMaxFires = defaultMaxFires;
        }

        public long getDefaultJitterMaxMs() {
            return defaultJitterMaxMs;
        }

        public void setDefaultJitterMaxMs(long defaultJitterMaxMs) {
            this.defaultJitterMaxMs = defaultJitterMaxMs;
        }

        public int getMaxFailures() {
            return maxFailures;
        }

        public void setMaxFailures(int maxFailures) {
            this.maxFailures = maxFailures;
        }

        public int getMaxActivePerSession() {
            return maxActivePerSession;
        }

        public void setMaxActivePerSession(int maxActivePerSession) {
            this.maxActivePerSession = maxActivePerSession;
        }

        public int getMaxActivePerTenant() {
            return maxActivePerTenant;
        }

        public void setMaxActivePerTenant(int maxActivePerTenant) {
            this.maxActivePerTenant = maxActivePerTenant;
        }

        public int getMaxAutonomousWakeupsWithoutHumanInput() {
            return maxAutonomousWakeupsWithoutHumanInput;
        }

        public void setMaxAutonomousWakeupsWithoutHumanInput(int maxAutonomousWakeupsWithoutHumanInput) {
            this.maxAutonomousWakeupsWithoutHumanInput = maxAutonomousWakeupsWithoutHumanInput;
        }

        public boolean isRegisterScheduleTools() {
            return registerScheduleTools;
        }

        public void setRegisterScheduleTools(boolean registerScheduleTools) {
            this.registerScheduleTools = registerScheduleTools;
        }

        public int getMaxConcurrentSubagentsPerSession() {
            return maxConcurrentSubagentsPerSession;
        }

        public void setMaxConcurrentSubagentsPerSession(int maxConcurrentSubagentsPerSession) {
            this.maxConcurrentSubagentsPerSession = maxConcurrentSubagentsPerSession;
        }

        public int getMaxSubagentsPerSession() {
            return maxSubagentsPerSession;
        }

        public void setMaxSubagentsPerSession(int maxSubagentsPerSession) {
            this.maxSubagentsPerSession = maxSubagentsPerSession;
        }

        public int getGlobalMaxConcurrentSubagents() {
            return globalMaxConcurrentSubagents;
        }

        public void setGlobalMaxConcurrentSubagents(int globalMaxConcurrentSubagents) {
            this.globalMaxConcurrentSubagents = globalMaxConcurrentSubagents;
        }

        public Duration getSubagentTimeout() {
            return subagentTimeout;
        }

        public void setSubagentTimeout(Duration subagentTimeout) {
            this.subagentTimeout = subagentTimeout;
        }

        public Duration getSubagentCollectWindow() {
            return subagentCollectWindow;
        }

        public void setSubagentCollectWindow(Duration subagentCollectWindow) {
            this.subagentCollectWindow = subagentCollectWindow;
        }

        public boolean isAllowCompletionWakeups() {
            return allowCompletionWakeups;
        }

        public void setAllowCompletionWakeups(boolean allowCompletionWakeups) {
            this.allowCompletionWakeups = allowCompletionWakeups;
        }

        public boolean isRegisterSubagentControlTools() {
            return registerSubagentControlTools;
        }

        public void setRegisterSubagentControlTools(boolean registerSubagentControlTools) {
            this.registerSubagentControlTools = registerSubagentControlTools;
        }
    }

    public static class ModelProperties {
        private String provider;
        private String model;
        private Integer contextWindow;
        private Integer maxOutputTokens;
        private ReasoningEffort reasoningEffort;
        private Boolean retryEnabled;
        private boolean primary = false;
        private final Fallback fallback = new Fallback();

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public Integer getContextWindow() {
            return contextWindow;
        }

        public void setContextWindow(Integer contextWindow) {
            this.contextWindow = contextWindow;
        }

        public Integer getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        public ReasoningEffort getReasoningEffort() {
            return reasoningEffort;
        }

        public void setReasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
        }

        public Boolean getRetryEnabled() {
            return retryEnabled;
        }

        public void setRetryEnabled(Boolean retryEnabled) {
            this.retryEnabled = retryEnabled;
        }

        public boolean isPrimary() {
            return primary;
        }

        public void setPrimary(boolean primary) {
            this.primary = primary;
        }

        public Fallback getFallback() {
            return fallback;
        }

        public static class Fallback {
            private Duration cooldown = Duration.ofSeconds(60);
            private List<FallbackRoute> routes = new ArrayList<>();

            public Duration getCooldown() {
                return cooldown;
            }

            public void setCooldown(Duration cooldown) {
                this.cooldown = cooldown;
            }

            public List<FallbackRoute> getRoutes() {
                return routes;
            }

            public void setRoutes(List<FallbackRoute> routes) {
                this.routes = routes == null ? new ArrayList<>() : routes;
            }
        }

        public static class FallbackRoute {
            private String provider;
            private String model;
            private Integer contextWindow;
            private Integer maxOutputTokens;

            public String getProvider() {
                return provider;
            }

            public void setProvider(String provider) {
                this.provider = provider;
            }

            public String getModel() {
                return model;
            }

            public void setModel(String model) {
                this.model = model;
            }

            public Integer getContextWindow() {
                return contextWindow;
            }

            public void setContextWindow(Integer contextWindow) {
                this.contextWindow = contextWindow;
            }

            public Integer getMaxOutputTokens() {
                return maxOutputTokens;
            }

            public void setMaxOutputTokens(Integer maxOutputTokens) {
                this.maxOutputTokens = maxOutputTokens;
            }
        }
    }

    public static class AgentProperties {
        private String model;
        private boolean primary = false;
        private String systemPrompt;
        private Double temperature;
        private Integer maxOutputTokens;
        private Integer maxStepsPerTurn;
        private ReasoningEffort reasoningEffort;
        private CacheRetention cacheRetention;
        private String cacheKey;
        private Duration toolTimeout;
        private Duration approvalTimeout;
        private Integer maxTotalTokensPerRun;
        private Duration maxRunDuration;
        private SessionAccessPolicy sessionAccessPolicy;
        private Boolean eagerToolExecution;
        private Boolean bufferOutputUntilParallelGuardrailsPass;
        private Boolean doomLoopGuardEnabled;
        private Integer outputOffloadMaxBytes;
        private String otelAgentName;
        private List<String> tools = new ArrayList<>();
        private Permissions permissions;
        private final AgentA2a a2a = new AgentA2a();

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public boolean isPrimary() {
            return primary;
        }

        public void setPrimary(boolean primary) {
            this.primary = primary;
        }

        public String getSystemPrompt() {
            return systemPrompt;
        }

        public void setSystemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
        }

        public Double getTemperature() {
            return temperature;
        }

        public void setTemperature(Double temperature) {
            this.temperature = temperature;
        }

        public Integer getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        public Integer getMaxStepsPerTurn() {
            return maxStepsPerTurn;
        }

        public void setMaxStepsPerTurn(Integer maxStepsPerTurn) {
            this.maxStepsPerTurn = maxStepsPerTurn;
        }

        public ReasoningEffort getReasoningEffort() {
            return reasoningEffort;
        }

        public void setReasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
        }

        public CacheRetention getCacheRetention() {
            return cacheRetention;
        }

        public void setCacheRetention(CacheRetention cacheRetention) {
            this.cacheRetention = cacheRetention;
        }

        public String getCacheKey() {
            return cacheKey;
        }

        public void setCacheKey(String cacheKey) {
            this.cacheKey = cacheKey;
        }

        public Duration getToolTimeout() {
            return toolTimeout;
        }

        public void setToolTimeout(Duration toolTimeout) {
            this.toolTimeout = toolTimeout;
        }

        public Duration getApprovalTimeout() {
            return approvalTimeout;
        }

        public void setApprovalTimeout(Duration approvalTimeout) {
            this.approvalTimeout = approvalTimeout;
        }

        public Integer getMaxTotalTokensPerRun() {
            return maxTotalTokensPerRun;
        }

        public void setMaxTotalTokensPerRun(Integer maxTotalTokensPerRun) {
            this.maxTotalTokensPerRun = maxTotalTokensPerRun;
        }

        public Duration getMaxRunDuration() {
            return maxRunDuration;
        }

        public void setMaxRunDuration(Duration maxRunDuration) {
            this.maxRunDuration = maxRunDuration;
        }

        public SessionAccessPolicy getSessionAccessPolicy() {
            return sessionAccessPolicy;
        }

        public void setSessionAccessPolicy(SessionAccessPolicy sessionAccessPolicy) {
            this.sessionAccessPolicy = sessionAccessPolicy;
        }

        public Boolean getEagerToolExecution() {
            return eagerToolExecution;
        }

        public void setEagerToolExecution(Boolean eagerToolExecution) {
            this.eagerToolExecution = eagerToolExecution;
        }

        public Boolean getBufferOutputUntilParallelGuardrailsPass() {
            return bufferOutputUntilParallelGuardrailsPass;
        }

        public void setBufferOutputUntilParallelGuardrailsPass(Boolean bufferOutputUntilParallelGuardrailsPass) {
            this.bufferOutputUntilParallelGuardrailsPass = bufferOutputUntilParallelGuardrailsPass;
        }

        public Boolean getDoomLoopGuardEnabled() {
            return doomLoopGuardEnabled;
        }

        public void setDoomLoopGuardEnabled(Boolean doomLoopGuardEnabled) {
            this.doomLoopGuardEnabled = doomLoopGuardEnabled;
        }

        public Integer getOutputOffloadMaxBytes() {
            return outputOffloadMaxBytes;
        }

        public void setOutputOffloadMaxBytes(Integer outputOffloadMaxBytes) {
            this.outputOffloadMaxBytes = outputOffloadMaxBytes;
        }

        public String getOtelAgentName() {
            return otelAgentName;
        }

        public void setOtelAgentName(String otelAgentName) {
            this.otelAgentName = otelAgentName;
        }

        public List<String> getTools() {
            return tools;
        }

        public void setTools(List<String> tools) {
            this.tools = tools == null ? new ArrayList<>() : tools;
        }

        public Permissions getPermissions() {
            return permissions;
        }

        public void setPermissions(Permissions permissions) {
            this.permissions = permissions;
        }

        public AgentA2a getA2a() {
            return a2a;
        }

        public static class AgentA2a {
            private String description;
            private String version;
            private String publicUrl;

            public String getDescription() {
                return description;
            }

            public void setDescription(String description) {
                this.description = description;
            }

            public String getVersion() {
                return version;
            }

            public void setVersion(String version) {
                this.version = version;
            }

            public String getPublicUrl() {
                return publicUrl;
            }

            public void setPublicUrl(String publicUrl) {
                this.publicUrl = publicUrl;
            }
        }
    }

    public static class Metrics {
        private final Micrometer micrometer = new Micrometer();

        public Micrometer getMicrometer() {
            return micrometer;
        }

        public static class Micrometer {
            /**
             * Enables Micrometer metrics bridge (null = auto: enabled iff MeterRegistry exists and OTel metrics are inactive).
             */
            private Boolean enabled;

            public Boolean getEnabled() {
                return enabled;
            }

            public void setEnabled(Boolean enabled) {
                this.enabled = enabled;
            }
        }
    }

    public static class Mcp {
        public enum ToolNaming {
            MCP_PREFIXED,
            SERVER_PREFIXED,
            RAW
        }

        public enum SessionMode {
            SHARED_STATEFUL,
            STATELESS,
            TENANT_SCOPED_STATEFUL
        }

        public enum TransportType {
            HTTP,
            STDIO
        }

        private boolean enabled = true;
        private boolean resilientStartup = false;
        private ToolNaming naming = ToolNaming.MCP_PREFIXED;
        private SessionMode sessionMode = SessionMode.TENANT_SCOPED_STATEFUL;
        private int maxScopedSessions = 1024;
        private Duration sessionIdleTtl = Duration.ofMinutes(30);
        private boolean autoRefresh = true;
        private Duration refreshDebounce = Duration.ofMillis(200);
        private Duration refreshTtl = Duration.ofMinutes(5);
        private boolean autoRegisterTools = true;
        private boolean registerResourceTools = false;
        private int resourceMaxChars = 32_000;
        private int resourceMaxBytes = 65_536;
        private boolean includeServerInstructions = false;
        private String configFile;
        private Map<String, Server> servers = new LinkedHashMap<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isResilientStartup() {
            return resilientStartup;
        }

        public void setResilientStartup(boolean resilientStartup) {
            this.resilientStartup = resilientStartup;
        }

        public ToolNaming getNaming() {
            return naming;
        }

        public void setNaming(ToolNaming naming) {
            this.naming = naming != null ? naming : ToolNaming.MCP_PREFIXED;
        }

        public SessionMode getSessionMode() {
            return sessionMode;
        }

        public void setSessionMode(SessionMode sessionMode) {
            this.sessionMode = sessionMode != null ? sessionMode : SessionMode.TENANT_SCOPED_STATEFUL;
        }

        public int getMaxScopedSessions() {
            return maxScopedSessions;
        }

        public void setMaxScopedSessions(int maxScopedSessions) {
            this.maxScopedSessions = maxScopedSessions;
        }

        public Duration getSessionIdleTtl() {
            return sessionIdleTtl;
        }

        public void setSessionIdleTtl(Duration sessionIdleTtl) {
            this.sessionIdleTtl = sessionIdleTtl;
        }

        public boolean isAutoRefresh() {
            return autoRefresh;
        }

        public void setAutoRefresh(boolean autoRefresh) {
            this.autoRefresh = autoRefresh;
        }

        public Duration getRefreshDebounce() {
            return refreshDebounce;
        }

        public void setRefreshDebounce(Duration refreshDebounce) {
            this.refreshDebounce = refreshDebounce;
        }

        public Duration getRefreshTtl() {
            return refreshTtl;
        }

        public void setRefreshTtl(Duration refreshTtl) {
            this.refreshTtl = refreshTtl;
        }

        public boolean isAutoRegisterTools() {
            return autoRegisterTools;
        }

        public void setAutoRegisterTools(boolean autoRegisterTools) {
            this.autoRegisterTools = autoRegisterTools;
        }

        public boolean isRegisterResourceTools() {
            return registerResourceTools;
        }

        public void setRegisterResourceTools(boolean registerResourceTools) {
            this.registerResourceTools = registerResourceTools;
        }

        public int getResourceMaxChars() {
            return resourceMaxChars;
        }

        public void setResourceMaxChars(int resourceMaxChars) {
            this.resourceMaxChars = resourceMaxChars;
        }

        public int getResourceMaxBytes() {
            return resourceMaxBytes;
        }

        public void setResourceMaxBytes(int resourceMaxBytes) {
            this.resourceMaxBytes = resourceMaxBytes;
        }

        public boolean isIncludeServerInstructions() {
            return includeServerInstructions;
        }

        public void setIncludeServerInstructions(boolean includeServerInstructions) {
            this.includeServerInstructions = includeServerInstructions;
        }

        public String getConfigFile() {
            return configFile;
        }

        public void setConfigFile(String configFile) {
            this.configFile = configFile;
        }

        public Map<String, Server> getServers() {
            return servers;
        }

        public void setServers(Map<String, Server> servers) {
            this.servers = servers == null ? new LinkedHashMap<>() : servers;
        }

        public static class Server {
            private boolean enabled = true;
            private TransportType transport;
            private String url;
            private Map<String, String> headers = new LinkedHashMap<>();
            private List<String> command = new ArrayList<>();
            private Map<String, String> env = new LinkedHashMap<>();
            private Duration timeout = Duration.ofSeconds(30);
            private boolean trustReadOnlyHint = false;
            private List<String> agents = new ArrayList<>();

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public TransportType getTransport() {
                return transport;
            }

            public void setTransport(TransportType transport) {
                this.transport = transport;
            }

            public String getUrl() {
                return url;
            }

            public void setUrl(String url) {
                this.url = url;
            }

            public Map<String, String> getHeaders() {
                return headers;
            }

            public void setHeaders(Map<String, String> headers) {
                this.headers = headers == null ? new LinkedHashMap<>() : headers;
            }

            public List<String> getCommand() {
                return command;
            }

            public void setCommand(List<String> command) {
                this.command = command == null ? new ArrayList<>() : command;
            }

            public Map<String, String> getEnv() {
                return env;
            }

            public void setEnv(Map<String, String> env) {
                this.env = env == null ? new LinkedHashMap<>() : env;
            }

            public Duration getTimeout() {
                return timeout;
            }

            public void setTimeout(Duration timeout) {
                this.timeout = timeout;
            }

            public boolean isTrustReadOnlyHint() {
                return trustReadOnlyHint;
            }

            public void setTrustReadOnlyHint(boolean trustReadOnlyHint) {
                this.trustReadOnlyHint = trustReadOnlyHint;
            }

            public List<String> getAgents() {
                return agents;
            }

            public void setAgents(List<String> agents) {
                this.agents = agents == null ? new ArrayList<>() : agents;
            }
        }
    }

    public static class Skills {
        private boolean enabled = true;
        private List<String> locations = new ArrayList<>();
        private boolean strict = false;
        private int maxResourceBytes = 65_536;
        private boolean autoRegisterTools = true;
        private boolean appendToSystemPrompt = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getLocations() {
            return locations;
        }

        public void setLocations(List<String> locations) {
            this.locations = locations == null ? new ArrayList<>() : locations;
        }

        public boolean isStrict() {
            return strict;
        }

        public void setStrict(boolean strict) {
            this.strict = strict;
        }

        public int getMaxResourceBytes() {
            return maxResourceBytes;
        }

        public void setMaxResourceBytes(int maxResourceBytes) {
            this.maxResourceBytes = maxResourceBytes;
        }

        public boolean isAutoRegisterTools() {
            return autoRegisterTools;
        }

        public void setAutoRegisterTools(boolean autoRegisterTools) {
            this.autoRegisterTools = autoRegisterTools;
        }

        public boolean isAppendToSystemPrompt() {
            return appendToSystemPrompt;
        }

        public void setAppendToSystemPrompt(boolean appendToSystemPrompt) {
            this.appendToSystemPrompt = appendToSystemPrompt;
        }
    }

    public static class Artifact {
        public enum Store {
            NONE,
            MEMORY,
            LOCAL,
            JDBC
        }

        private Store store = Store.NONE;
        private String localDir;
        private Integer maxInlineChars;
        private long maxObjectBytes = 10L * 1024L * 1024L;
        private long maxTotalBytes = 64L * 1024L * 1024L;
        private int maxEntries = 1024;
        private Duration ttl = Duration.ofHours(24);
        private boolean registerToolkit = true;
        private boolean allowUserScope = true;
        private boolean allowTenantScope = false;
        private final Jdbc jdbc = new Jdbc();

        public Store getStore() {
            return store;
        }

        public void setStore(Store store) {
            this.store = store != null ? store : Store.NONE;
        }

        public String getLocalDir() {
            return localDir;
        }

        public void setLocalDir(String localDir) {
            this.localDir = localDir;
        }

        public Integer getMaxInlineChars() {
            return maxInlineChars;
        }

        public void setMaxInlineChars(Integer maxInlineChars) {
            this.maxInlineChars = maxInlineChars;
        }

        public long getMaxObjectBytes() {
            return maxObjectBytes;
        }

        public void setMaxObjectBytes(long maxObjectBytes) {
            this.maxObjectBytes = maxObjectBytes;
        }

        public long getMaxTotalBytes() {
            return maxTotalBytes;
        }

        public void setMaxTotalBytes(long maxTotalBytes) {
            this.maxTotalBytes = maxTotalBytes;
        }

        public int getMaxEntries() {
            return maxEntries;
        }

        public void setMaxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
        }

        public Duration getTtl() {
            return ttl;
        }

        public void setTtl(Duration ttl) {
            this.ttl = ttl;
        }

        public boolean isRegisterToolkit() {
            return registerToolkit;
        }

        public void setRegisterToolkit(boolean registerToolkit) {
            this.registerToolkit = registerToolkit;
        }

        public boolean isAllowUserScope() {
            return allowUserScope;
        }

        public void setAllowUserScope(boolean allowUserScope) {
            this.allowUserScope = allowUserScope;
        }

        public boolean isAllowTenantScope() {
            return allowTenantScope;
        }

        public void setAllowTenantScope(boolean allowTenantScope) {
            this.allowTenantScope = allowTenantScope;
        }

        public Jdbc getJdbc() {
            return jdbc;
        }

        public static class Jdbc {
            private Boolean schemaAutoInit;
            private String tablePrefix;

            public Boolean getSchemaAutoInit() {
                return schemaAutoInit;
            }

            public void setSchemaAutoInit(Boolean schemaAutoInit) {
                this.schemaAutoInit = schemaAutoInit;
            }

            public String getTablePrefix() {
                return tablePrefix;
            }

            public void setTablePrefix(String tablePrefix) {
                this.tablePrefix = tablePrefix;
            }
        }
    }

    public static class Memory {
        public enum Store {
            NONE,
            MEMORY,
            JDBC
        }

        private Store store = Store.NONE;
        private String namespace = "default";
        private boolean shareAcrossAgents = false;
        private int maxEntries = 10_000;
        private int defaultRecallLimit = 10;
        private int maxContentChars = 4_096;
        private Duration defaultTtl;
        private boolean registerToolkit = true;
        private boolean asyncIngestionEnabled = true;
        private final Jdbc jdbc = new Jdbc();

        public Store getStore() {
            return store;
        }

        public void setStore(Store store) {
            this.store = store != null ? store : Store.NONE;
        }

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = (namespace == null || namespace.isBlank()) ? "default" : namespace.trim();
        }

        public boolean isShareAcrossAgents() {
            return shareAcrossAgents;
        }

        public void setShareAcrossAgents(boolean shareAcrossAgents) {
            this.shareAcrossAgents = shareAcrossAgents;
        }

        public int getMaxEntries() {
            return maxEntries;
        }

        public void setMaxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
        }

        public int getDefaultRecallLimit() {
            return defaultRecallLimit;
        }

        public void setDefaultRecallLimit(int defaultRecallLimit) {
            this.defaultRecallLimit = defaultRecallLimit;
        }

        public int getMaxContentChars() {
            return maxContentChars;
        }

        public void setMaxContentChars(int maxContentChars) {
            this.maxContentChars = maxContentChars;
        }

        public Duration getDefaultTtl() {
            return defaultTtl;
        }

        public void setDefaultTtl(Duration defaultTtl) {
            this.defaultTtl = defaultTtl;
        }

        public boolean isRegisterToolkit() {
            return registerToolkit;
        }

        public void setRegisterToolkit(boolean registerToolkit) {
            this.registerToolkit = registerToolkit;
        }

        public boolean isAsyncIngestionEnabled() {
            return asyncIngestionEnabled;
        }

        public void setAsyncIngestionEnabled(boolean asyncIngestionEnabled) {
            this.asyncIngestionEnabled = asyncIngestionEnabled;
        }

        public Jdbc getJdbc() {
            return jdbc;
        }

        public static class Jdbc {
            private Boolean schemaAutoInit;
            private String tablePrefix;

            public Boolean getSchemaAutoInit() {
                return schemaAutoInit;
            }

            public void setSchemaAutoInit(Boolean schemaAutoInit) {
                this.schemaAutoInit = schemaAutoInit;
            }

            public String getTablePrefix() {
                return tablePrefix;
            }

            public void setTablePrefix(String tablePrefix) {
                this.tablePrefix = tablePrefix;
            }
        }
    }

    public static class Knowledge {
        private boolean registerToolkit = true;
        private String toolName = "search_knowledge";
        private String toolDescription;
        private int defaultTopK = 5;
        private int maxTopK = 20;
        private int maxSnippetChars = 300;
        private int maxChunkChars = 2_000;
        private List<String> allowedFilterKeys = new ArrayList<>();

        public boolean isRegisterToolkit() {
            return registerToolkit;
        }

        public void setRegisterToolkit(boolean registerToolkit) {
            this.registerToolkit = registerToolkit;
        }

        public String getToolName() {
            return toolName;
        }

        public void setToolName(String toolName) {
            this.toolName = (toolName == null || toolName.isBlank()) ? "search_knowledge" : toolName.trim();
        }

        public String getToolDescription() {
            return toolDescription;
        }

        public void setToolDescription(String toolDescription) {
            this.toolDescription = toolDescription;
        }

        public int getDefaultTopK() {
            return defaultTopK;
        }

        public void setDefaultTopK(int defaultTopK) {
            this.defaultTopK = defaultTopK;
        }

        public int getMaxTopK() {
            return maxTopK;
        }

        public void setMaxTopK(int maxTopK) {
            this.maxTopK = maxTopK;
        }

        public int getMaxSnippetChars() {
            return maxSnippetChars;
        }

        public void setMaxSnippetChars(int maxSnippetChars) {
            this.maxSnippetChars = maxSnippetChars;
        }

        public int getMaxChunkChars() {
            return maxChunkChars;
        }

        public void setMaxChunkChars(int maxChunkChars) {
            this.maxChunkChars = maxChunkChars;
        }

        public List<String> getAllowedFilterKeys() {
            return allowedFilterKeys;
        }

        public void setAllowedFilterKeys(List<String> allowedFilterKeys) {
            this.allowedFilterKeys = allowedFilterKeys == null ? new ArrayList<>() : allowedFilterKeys;
        }
    }

    public static class DevUi {
        /**
         * Fail-closed by default: DevUI auto-configuration NEVER activates unless explicitly set to true.
         */
        private boolean enabled = false;

        /**
         * Mount path under Spring MVC DispatcherServlet (normalized with leading '/' and no trailing '/').
         */
        private String path = "/openhusky-ui";

        /**
         * Fail-closed by default: rejects non-loopback peers and proxy-forwarded requests with HTTP 403.
         */
        private boolean allowRemote = false;

        /**
         * Fail-closed by default: when allowRemote=true and no principal resolver is registered, startup fails
         * unless allowAnonymousRemote=true is explicitly set.
         */
        private boolean allowAnonymousRemote = false;

        /**
         * When true, disables all mutating DevUI routes (runs, steer, follow-up, abort, approvals, rewind, fork, compact, create/delete) with HTTP 403.
         */
        private boolean readOnly = false;

        /**
         * Periodic SSE keepalive comment interval for DevUI AG-UI runs.
         */
        private Duration heartbeatInterval = Duration.ofSeconds(15);

        /**
         * Startup handshake timeout before returning HTTP 504.
         */
        private Duration startupTimeout = Duration.ofSeconds(30);

        /**
         * Spring MVC SseEmitter timeout (Duration.ZERO disables timeout).
         */
        private Duration sseTimeout = Duration.ofMinutes(30);

        /**
         * Maximum allowed HTTP request body size in bytes (default 4 MiB; excess returns HTTP 413).
         */
        private int maxRequestBodyBytes = 4 * 1024 * 1024;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public boolean isAllowRemote() {
            return allowRemote;
        }

        public void setAllowRemote(boolean allowRemote) {
            this.allowRemote = allowRemote;
        }

        public boolean isAllowAnonymousRemote() {
            return allowAnonymousRemote;
        }

        public void setAllowAnonymousRemote(boolean allowAnonymousRemote) {
            this.allowAnonymousRemote = allowAnonymousRemote;
        }

        public boolean isReadOnly() {
            return readOnly;
        }

        public void setReadOnly(boolean readOnly) {
            this.readOnly = readOnly;
        }

        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        public Duration getStartupTimeout() {
            return startupTimeout;
        }

        public void setStartupTimeout(Duration startupTimeout) {
            this.startupTimeout = startupTimeout;
        }

        public Duration getSseTimeout() {
            return sseTimeout;
        }

        public void setSseTimeout(Duration sseTimeout) {
            this.sseTimeout = sseTimeout;
        }

        public int getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(int maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }
    }

    /**
     * Durable Turn Runtime properties ({@code openhusky.durable.*} — RFC-028 §7.2).
     */
    public static class Durable {

        /**
         * Opt-in switch to enable {@link DurableTurnRuntime} auto-configuration. Disabled by default.
         */
        private boolean enabled = false;

        /**
         * Whether this pod runs background durable turn workers. Set {@code false} on API-only ingress pods.
         */
        private boolean workerEnabled = true;

        /**
         * Maximum concurrent durable turns executed simultaneously on this worker pod.
         */
        private int maxConcurrentTurns = DurableTurnRuntime.DEFAULT_MAX_CONCURRENT_TURNS;

        /**
         * Worker polling interval for runnable turns.
         */
        private Duration pollInterval = DurableTurnRuntime.DEFAULT_POLL_INTERVAL;

        /**
         * Maximum worker idle backoff polling interval for runnable turns.
         * Defaults to {@code max(pollInterval, 1s)} when unset.
         */
        private Duration maxPollInterval;

        /**
         * Unified lease+turn heartbeat renewal interval. Defaults to {@code leaseTtl / 3} when unset.
         */
        private Duration heartbeatInterval;

        /**
         * Default maximum crash/transient recovery attempts per turn.
         */
        private int defaultMaxAttempts = TurnSubmission.DEFAULT_MAX_ATTEMPTS;

        /**
         * Default maximum cooperative graceful-shutdown yields per turn before charging recovery budget.
         */
        private Integer defaultMaxYields;

        private int maxYields = TurnSubmission.DEFAULT_MAX_YIELDS;

        /**
         * Base backoff delay for transient retries and crash reclamation.
         */
        private Duration baseRetryBackoff = DurableTurnRuntime.DEFAULT_BASE_RETRY_BACKOFF;

        /**
         * Maximum exponential retry backoff ceiling.
         */
        private Duration maxRetryBackoff = DurableTurnRuntime.DEFAULT_MAX_RETRY_BACKOFF;

        /**
         * Maximum queued/active turns per session ({@code <= 0} means unlimited).
         */
        private int maxQueuedPerSession = 0;

        /**
         * Maximum queued/active turns per tenant ({@code <= 0} means unlimited).
         */
        private int maxQueuedPerTenant = 0;

        /**
         * Retention period for terminal turns ({@code COMPLETED}, {@code FAILED}, {@code CANCELLED}).
         */
        private Duration turnRetention = DurableTurnRuntime.DEFAULT_TURN_RETENTION;

        /**
         * Stale-running crash reaper interval.
         */
        private Duration reaperInterval = DurableTurnRuntime.DEFAULT_REAPER_INTERVAL;

        /**
         * Terminal-turn retention cleanup interval.
         */
        private Duration cleanupInterval = DurableTurnRuntime.DEFAULT_CLEANUP_INTERVAL;

        /**
         * Cooperative graceful-shutdown drain timeout on Spring context shutdown.
         */
        private Duration gracefulShutdownTimeout = Duration.ofSeconds(15);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isWorkerEnabled() {
            return workerEnabled;
        }

        public void setWorkerEnabled(boolean workerEnabled) {
            this.workerEnabled = workerEnabled;
        }

        public int getMaxConcurrentTurns() {
            return maxConcurrentTurns;
        }

        public void setMaxConcurrentTurns(int maxConcurrentTurns) {
            this.maxConcurrentTurns = maxConcurrentTurns;
        }

        public Duration getPollInterval() {
            return pollInterval;
        }

        public void setPollInterval(Duration pollInterval) {
            this.pollInterval = pollInterval;
        }

        public Duration getMaxPollInterval() {
            return maxPollInterval;
        }

        public void setMaxPollInterval(Duration maxPollInterval) {
            this.maxPollInterval = maxPollInterval;
        }

        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        public int getDefaultMaxAttempts() {
            return defaultMaxAttempts;
        }

        public void setDefaultMaxAttempts(int defaultMaxAttempts) {
            this.defaultMaxAttempts = defaultMaxAttempts;
        }

        public int getDefaultMaxYields() {
            return defaultMaxYields != null ? defaultMaxYields : maxYields;
        }

        public void setDefaultMaxYields(int defaultMaxYields) {
            this.defaultMaxYields = defaultMaxYields;
        }

        public int getMaxYields() {
            return maxYields;
        }

        public void setMaxYields(int maxYields) {
            this.maxYields = maxYields;
        }

        public Duration getBaseRetryBackoff() {
            return baseRetryBackoff;
        }

        public void setBaseRetryBackoff(Duration baseRetryBackoff) {
            this.baseRetryBackoff = baseRetryBackoff;
        }

        public Duration getMaxRetryBackoff() {
            return maxRetryBackoff;
        }

        public void setMaxRetryBackoff(Duration maxRetryBackoff) {
            this.maxRetryBackoff = maxRetryBackoff;
        }

        public int getMaxQueuedPerSession() {
            return maxQueuedPerSession;
        }

        public void setMaxQueuedPerSession(int maxQueuedPerSession) {
            this.maxQueuedPerSession = maxQueuedPerSession;
        }

        public int getMaxQueuedPerTenant() {
            return maxQueuedPerTenant;
        }

        public void setMaxQueuedPerTenant(int maxQueuedPerTenant) {
            this.maxQueuedPerTenant = maxQueuedPerTenant;
        }

        public Duration getTurnRetention() {
            return turnRetention;
        }

        public void setTurnRetention(Duration turnRetention) {
            this.turnRetention = turnRetention;
        }

        public Duration getReaperInterval() {
            return reaperInterval;
        }

        public void setReaperInterval(Duration reaperInterval) {
            this.reaperInterval = reaperInterval;
        }

        public Duration getCleanupInterval() {
            return cleanupInterval;
        }

        public void setCleanupInterval(Duration cleanupInterval) {
            this.cleanupInterval = cleanupInterval;
        }

        public Duration getGracefulShutdownTimeout() {
            return gracefulShutdownTimeout;
        }

        public void setGracefulShutdownTimeout(Duration gracefulShutdownTimeout) {
            this.gracefulShutdownTimeout = gracefulShutdownTimeout;
        }

        private final Interactions interactions = new Interactions();

        public Interactions getInteractions() {
            return interactions;
        }

        public static class Interactions {
            /**
             * Opt-in switch enabling RFC-033 V6 resumable interactions and async external tools.
             * Disabled by default so V5 databases never touch V6 tables.
             */
            private boolean enabled = false;

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }
        }
    }
}
