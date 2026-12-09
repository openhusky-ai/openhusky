package dev.openhusky.spring;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Configuration properties for OpenHusky Spring Boot auto-configuration ({@code openhusky.*}).
 */
@ConfigurationProperties(prefix = "openhusky")
public class OpenHuskyProperties {

    /**
     * Master switch to enable or disable OpenHusky auto-configuration.
     */
    private boolean enabled = true;

    private final Provider provider = new Provider();
    private final Runtime runtime = new Runtime();
    private final Permissions permissions = new Permissions();
    private final Session session = new Session();
    private final Tools tools = new Tools();
    private final Otel otel = new Otel();
    private final Agui agui = new Agui();
    private final A2a a2a = new A2a();
    private final Cluster cluster = new Cluster();
    private final Wakeup wakeup = new Wakeup();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Provider getProvider() {
        return provider;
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

    public Agui getAgui() {
        return agui;
    }

    public A2a getA2a() {
        return a2a;
    }

    public Cluster getCluster() {
        return cluster;
    }

    public Wakeup getWakeup() {
        return wakeup;
    }

    public static class Provider {
        /**
         * Wire provider type: openai | openai-responses | anthropic | gemini | deepseek |
         * qwen | zhipu | mistral | openrouter | ollama | litellm.
         */
        private String type;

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
            SQLITE
        }

        /**
         * SessionStore backend type.
         */
        private StoreType store = StoreType.IN_MEMORY;

        /**
         * Directory path (for JSONL) or database file path (for SQLITE).
         */
        private String path;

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
        /**
         * Enables OpenTelemetry GenAI instrumentation when OpenTelemetry and openhusky-otel are present.
         */
        private boolean enabled = true;

        /**
         * Reported gen_ai.agent.name attribute on root spans.
         */
        private String agentName = "openhusky-agent";

        /**
         * Whether to capture prompt/tool argument/result text in span attributes.
         */
        private boolean captureContent = false;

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
}
