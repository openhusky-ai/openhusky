package dev.openhusky.a2a.client;

import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolExecutionMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Multi-agent A2A discovery and lifecycle toolkit mirroring {@code McpToolkit} ergonomics.
 *
 * <p>Discovers each remote agent's {@link AgentCard} on startup and exposes every agent as a
 * standard {@link AgentTool} ready for {@code AgentRuntime.Builder.tools(a2a.tools())}.</p>
 */
public final class A2aToolkit implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(A2aToolkit.class);

    private final A2aClient client;
    private final List<AgentTool> tools;
    private final Map<String, AgentCard> agentCards;
    private final Map<String, A2aAgentTool> toolsByAlias;
    private final Map<String, Throwable> startupErrors;

    private A2aToolkit(Builder builder) {
        this.client = builder.client != null
                ? builder.client
                : A2aClient.builder().requestTimeout(builder.requestTimeout).build();

        Map<String, AgentCard> cards = new LinkedHashMap<>();
        Map<String, A2aAgentTool> byAlias = new LinkedHashMap<>();
        List<AgentTool> discovered = new ArrayList<>();
        Map<String, Throwable> errors = new LinkedHashMap<>();

        for (A2aRemoteConfig rawConfig : builder.remotes) {
            A2aRemoteConfig effectiveConfig = applyBuilderDefaults(rawConfig, builder);
            String alias = effectiveConfig.alias();
            try {
                AgentCard card = client.fetchAgentCard(effectiveConfig.baseUri(), effectiveConfig.effectiveHeaders());
                URI rpcUri = resolveRpcUri(effectiveConfig, card);
                A2aAgentTool tool = new A2aAgentTool(client, effectiveConfig, card, rpcUri);
                cards.put(alias, card);
                byAlias.put(alias, tool);
                discovered.add(tool);
            } catch (Throwable ex) {
                if (!builder.resilientStartup) {
                    if (ex instanceof RuntimeException re) {
                        throw re;
                    }
                    if (ex instanceof Error err) {
                        throw err;
                    }
                    throw new A2aException("Failed to initialize remote A2A agent '" + alias + "'", ex);
                }
                log.warn("Remote A2A agent '{}' failed during resilient startup: {}", alias, ex.getMessage());
                errors.put(alias, ex);
            }
        }

        this.agentCards = Collections.unmodifiableMap(cards);
        this.toolsByAlias = Collections.unmodifiableMap(byAlias);
        this.tools = List.copyOf(discovered);
        this.startupErrors = Collections.unmodifiableMap(errors);
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<AgentTool> tools() {
        return tools;
    }

    public Map<String, AgentCard> agentCards() {
        return agentCards;
    }

    public Optional<AgentCard> agentCard(String alias) {
        return Optional.ofNullable(agentCards.get(alias));
    }

    public Optional<A2aAgentTool> tool(String alias) {
        return Optional.ofNullable(toolsByAlias.get(alias));
    }

    public A2aClient client() {
        return client;
    }

    public Map<String, Throwable> startupErrors() {
        return startupErrors;
    }

    @Override
    public void close() {
        // Pure JDK HttpClient requires no explicit shutdown in Java 17.
    }

    private static A2aRemoteConfig applyBuilderDefaults(A2aRemoteConfig config, Builder builder) {
        Map<String, String> mergedHeaders = new LinkedHashMap<>(builder.defaultHeaders);
        mergedHeaders.putAll(config.headers());
        String token = config.bearerToken() != null ? config.bearerToken() : builder.defaultBearerToken;
        Duration timeout = config.requestTimeout();
        if (builder.requestTimeoutExplicit && A2aRemoteConfig.DEFAULT_REQUEST_TIMEOUT.equals(timeout)) {
            timeout = builder.requestTimeout;
        }
        boolean streaming = builder.streamingExplicit ? builder.defaultStreaming : config.streaming();
        return new A2aRemoteConfig(
                config.alias(),
                config.baseUri(),
                config.rpcUri(),
                mergedHeaders,
                token,
                timeout,
                streaming,
                config.toolName(),
                config.executionMode()
        );
    }

    private static URI resolveRpcUri(A2aRemoteConfig config, AgentCard card) {
        if (config.rpcUri() != null) {
            return config.rpcUri();
        }
        String advertised = card.effectiveRpcUrl();
        if (advertised != null && !advertised.isBlank()) {
            URI parsed = URI.create(advertised.trim());
            return parsed.isAbsolute() ? parsed : config.baseUri().resolve(parsed);
        }
        return config.baseUri();
    }

    public static final class Builder {
        private final List<A2aRemoteConfig> remotes = new ArrayList<>();
        private final Map<String, String> defaultHeaders = new LinkedHashMap<>();
        private String defaultBearerToken;
        private boolean defaultStreaming = true;
        private boolean streamingExplicit = false;
        private Duration requestTimeout = A2aRemoteConfig.DEFAULT_REQUEST_TIMEOUT;
        private boolean requestTimeoutExplicit = false;
        private boolean resilientStartup = false;
        private A2aClient client;

        public Builder addAgent(String alias, URI baseUri) {
            return addAgent(A2aRemoteConfig.builder(alias, baseUri).build());
        }

        public Builder addAgent(String alias, String baseUri) {
            return addAgent(A2aRemoteConfig.builder(alias, baseUri).build());
        }

        public Builder addAgent(A2aRemoteConfig config) {
            this.remotes.add(Objects.requireNonNull(config, "config"));
            return this;
        }

        public Builder addAgent(String alias, URI baseUri, ToolExecutionMode executionMode) {
            return addAgent(A2aRemoteConfig.builder(alias, baseUri).executionMode(executionMode).build());
        }

        public Builder bearerToken(String bearerToken) {
            this.defaultBearerToken = bearerToken;
            return this;
        }

        public Builder header(String name, String value) {
            this.defaultHeaders.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                this.defaultHeaders.putAll(headers);
            }
            return this;
        }

        public Builder streaming(boolean streaming) {
            this.defaultStreaming = streaming;
            this.streamingExplicit = true;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
            this.requestTimeoutExplicit = true;
            return this;
        }

        public Builder resilientStartup(boolean resilientStartup) {
            this.resilientStartup = resilientStartup;
            return this;
        }

        public Builder client(A2aClient client) {
            this.client = client;
            return this;
        }

        public A2aToolkit build() {
            return new A2aToolkit(this);
        }
    }
}
