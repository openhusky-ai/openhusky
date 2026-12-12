package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpClient;
import dev.openhusky.mcp.McpResourceToolkit;
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.mcp.McpToolAdapter;
import dev.openhusky.mcp.McpToolNaming;
import dev.openhusky.mcp.McpToolkit;
import dev.openhusky.mcp.StreamableHttpMcpTransport;
import dev.openhusky.mcp.oauth.McpOAuthConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Optional Spring Boot auto-configuration for {@link McpToolkit} when {@code openhusky-mcp}
 * is on the classpath and at least one MCP server, config file, or {@link McpClient} bean is present.
 */
@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)
@ConditionalOnClass({McpToolkit.class, AgentRuntime.class})
@Conditional(OpenHuskyMcpAutoConfiguration.McpEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyMcpAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(McpToolkit.class)
    @Conditional(McpConfiguredCondition.class)
    public McpToolkit openHuskyMcpToolkit(
            OpenHuskyProperties properties,
            ResourceLoader resourceLoader,
            ObjectProvider<McpClient> mcpClients,
            ObjectProvider<McpAuthProvider> mcpAuthProvider
    ) {
        OpenHuskyProperties.Mcp mcp = properties.getMcp();
        Map<String, McpServerConfig> resolvedServers = new LinkedHashMap<>();

        String configFile = mcp.getConfigFile();
        if (configFile != null && !configFile.isBlank()) {
            String json = loadConfigFile(configFile.trim(), resourceLoader);
            for (McpServerConfig parsed : McpServerConfig.parseMcpJson(json)) {
                resolvedServers.put(parsed.name(), parsed);
            }
        }

        for (Map.Entry<String, OpenHuskyProperties.Mcp.Server> entry : mcp.getServers().entrySet()) {
            String serverName = entry.getKey();
            OpenHuskyProperties.Mcp.Server serverProps = entry.getValue();
            if (serverProps == null || !serverProps.isEnabled()) {
                resolvedServers.remove(serverName);
                continue;
            }
            boolean hasTransportDef = (serverProps.getUrl() != null && !serverProps.getUrl().isBlank())
                    || (serverProps.getCommand() != null && !serverProps.getCommand().isEmpty())
                    || serverProps.getTransport() != null;
            if (!hasTransportDef && resolvedServers.containsKey(serverName)) {
                continue;
            }
            resolvedServers.put(serverName, toServerConfig(serverName, serverProps));
        }

        McpToolkit.Builder builder = McpToolkit.builder()
                .naming(mapNaming(mcp.getNaming()))
                .resilientStartup(mcp.isResilientStartup())
                .sessionMode(mapSessionMode(mcp.getSessionMode()))
                .maxScopedSessions(mcp.getMaxScopedSessions())
                .autoRefreshOnToolsChanged(mcp.isAutoRefresh());

        if (mcp.getSessionIdleTtl() != null) {
            builder.sessionIdleTtl(mcp.getSessionIdleTtl());
        }
        if (mcp.getRefreshDebounce() != null) {
            builder.refreshDebounce(mcp.getRefreshDebounce());
        }
        if (mcp.getRefreshTtl() != null) {
            builder.refreshTtl(mcp.getRefreshTtl());
        }
        McpAuthProvider authProvider = SpringBeanResolution.resolveOptionalUnique(
                mcpAuthProvider, McpAuthProvider.class,
                "Mark the intended McpAuthProvider bean @Primary or remove the duplicate bean.");
        if (authProvider != null) {
            builder.authProviderFactory(server -> authProvider);
        }

        builder.servers(resolvedServers.values());
        mcpClients.orderedStream().forEach(builder::client);
        return builder.build();
    }

    @Bean
    @ConditionalOnBean(McpToolkit.class)
    @ConditionalOnProperty(prefix = "openhusky.mcp", name = "auto-register-tools", havingValue = "true", matchIfMissing = true)
    public NamedAgentRuntimeCustomizer openHuskyMcpToolsCustomizer(
            McpToolkit toolkit,
            OpenHuskyProperties properties
    ) {
        Map<String, Set<String>> allowlists = extractServerAgentAllowlists(properties);

        if (allowlists.isEmpty()) {
            return (agentName, builder) -> builder.toolProvider(toolkit);
        }

        return (agentName, builder) -> {
            ToolProvider scoped = ctx -> {
                List<AgentTool> resolved = toolkit.resolve(ctx);
                if (resolved == null || resolved.isEmpty()) {
                    return List.of();
                }
                List<AgentTool> visible = new ArrayList<>(resolved.size());
                for (AgentTool tool : resolved) {
                    if (tool instanceof McpToolAdapter adapter) {
                        if (!isServerAllowedForAgent(adapter.client().serverName(), agentName, allowlists)) {
                            continue;
                        }
                    }
                    visible.add(tool);
                }
                return visible.isEmpty() ? List.of() : List.copyOf(visible);
            };
            builder.toolProvider(scoped);
        };
    }

    @Bean
    @ConditionalOnBean(McpToolkit.class)
    @ConditionalOnProperty(prefix = "openhusky.mcp", name = "register-resource-tools", havingValue = "true")
    public NamedAgentRuntimeCustomizer openHuskyMcpResourceToolsCustomizer(
            McpToolkit toolkit,
            OpenHuskyProperties properties
    ) {
        Map<String, Set<String>> allowlists = extractServerAgentAllowlists(properties);
        OpenHuskyProperties.Mcp mcp = properties.getMcp();
        int maxChars = mcp.getResourceMaxChars() > 0
                ? mcp.getResourceMaxChars()
                : McpResourceToolkit.DEFAULT_MAX_CHARS;
        int maxBytes = mcp.getResourceMaxBytes() > 0
                ? mcp.getResourceMaxBytes()
                : McpResourceToolkit.DEFAULT_MAX_BYTES;

        return (agentName, builder) -> {
            McpResourceToolkit resourceToolkit = toolkit.resourceToolkitBuilder()
                    .maxChars(maxChars)
                    .maxBytes(maxBytes)
                    .serverFilter(serverName -> isServerAllowedForAgent(serverName, agentName, allowlists))
                    .build();
            builder.toolProvider(resourceToolkit);
        };
    }

    @Bean
    @Order(100)
    @ConditionalOnBean(McpToolkit.class)
    @ConditionalOnProperty(prefix = "openhusky.mcp", name = "include-server-instructions", havingValue = "true")
    public SystemPromptDecorator openHuskyMcpSystemPromptDecorator(
            McpToolkit toolkit,
            OpenHuskyProperties properties
    ) {
        Map<String, Set<String>> allowlists = extractServerAgentAllowlists(properties);
        return new SystemPromptDecorator() {
            @Override
            public Function<AgentRuntime.SessionContext, String> decorate(String agentName, String baseSystemPrompt) {
                String instructions = toolkit.serverInstructions(
                        serverName -> isServerAllowedForAgent(serverName, agentName, allowlists));
                if (instructions.isEmpty()) {
                    return null;
                }
                return ctx -> appendInstructions(baseSystemPrompt, instructions);
            }

            @Override
            public Function<AgentRuntime.SessionContext, String> compose(
                    String agentName,
                    Function<AgentRuntime.SessionContext, String> previous
            ) {
                String instructions = toolkit.serverInstructions(
                        serverName -> isServerAllowedForAgent(serverName, agentName, allowlists));
                if (instructions.isEmpty()) {
                    return previous;
                }
                if (previous == null) {
                    return ctx -> instructions;
                }
                return ctx -> appendInstructions(previous.apply(ctx), instructions);
            }
        };
    }

    private static String appendInstructions(String basePrompt, String instructions) {
        if (basePrompt == null || basePrompt.isBlank()) {
            return instructions;
        }
        return basePrompt.stripTrailing() + "\n\n" + instructions;
    }

    private static Map<String, Set<String>> extractServerAgentAllowlists(OpenHuskyProperties properties) {
        Map<String, Set<String>> allowlists = new LinkedHashMap<>();
        for (Map.Entry<String, OpenHuskyProperties.Mcp.Server> entry : properties.getMcp().getServers().entrySet()) {
            OpenHuskyProperties.Mcp.Server server = entry.getValue();
            if (server != null && server.isEnabled() && server.getAgents() != null && !server.getAgents().isEmpty()) {
                Set<String> allowed = new LinkedHashSet<>();
                for (String agent : server.getAgents()) {
                    if (agent != null && !agent.isBlank()) {
                        allowed.add(agent.trim());
                    }
                }
                if (!allowed.isEmpty()) {
                    allowlists.put(entry.getKey(), Collections.unmodifiableSet(allowed));
                }
            }
        }
        return allowlists;
    }

    private static boolean isServerAllowedForAgent(
            String serverName,
            String agentName,
            Map<String, Set<String>> allowlists
    ) {
        Set<String> allowed = allowlists.get(serverName);
        return allowed == null || (agentName != null && allowed.contains(agentName));
    }

    private static McpServerConfig toServerConfig(String serverName, OpenHuskyProperties.Mcp.Server s) {
        OpenHuskyProperties.Mcp.TransportType explicit = s.getTransport();
        boolean hasUrl = s.getUrl() != null && !s.getUrl().isBlank();
        boolean hasCommand = s.getCommand() != null && !s.getCommand().isEmpty();

        if (explicit == OpenHuskyProperties.Mcp.TransportType.HTTP || (explicit == null && hasUrl)) {
            if (!hasUrl) {
                throw new IllegalStateException(
                        "openhusky.mcp.servers." + serverName + ".url is required for HTTP transport");
            }
            return new McpServerConfig.StreamableHttp(
                    serverName,
                    s.getUrl().trim(),
                    s.getHeaders(),
                    s.getTimeout(),
                    s.isTrustReadOnlyHint(),
                    McpOAuthConfig.empty()
            );
        }
        if (explicit == OpenHuskyProperties.Mcp.TransportType.STDIO || (explicit == null && hasCommand)) {
            if (!hasCommand) {
                throw new IllegalStateException(
                        "openhusky.mcp.servers." + serverName + ".command is required for STDIO transport");
            }
            return new McpServerConfig.Stdio(
                    serverName,
                    s.getCommand(),
                    s.getEnv(),
                    null,
                    s.getTimeout(),
                    s.isTrustReadOnlyHint()
            );
        }
        throw new IllegalStateException(
                "openhusky.mcp.servers." + serverName + " must configure url (HTTP) or command (STDIO)");
    }

    private static String loadConfigFile(String location, ResourceLoader resourceLoader) {
        try {
            if (!location.startsWith("classpath:") && !location.startsWith("file:") && !location.startsWith("http")) {
                Path direct = Path.of(location);
                if (Files.exists(direct)) {
                    return Files.readString(direct, StandardCharsets.UTF_8);
                }
            }
            Resource resource = resourceLoader.getResource(location);
            if (!resource.exists()) {
                throw new IllegalStateException("MCP config-file not found: " + location);
            }
            try (InputStream in = resource.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read MCP config-file: " + location, ex);
        }
    }

    private static McpToolNaming mapNaming(OpenHuskyProperties.Mcp.ToolNaming naming) {
        if (naming == null) {
            return McpToolNaming.MCP_PREFIXED;
        }
        return switch (naming) {
            case MCP_PREFIXED -> McpToolNaming.MCP_PREFIXED;
            case SERVER_PREFIXED -> McpToolNaming.SERVER_PREFIXED;
            case RAW -> McpToolNaming.RAW;
        };
    }

    private static StreamableHttpMcpTransport.SessionMode mapSessionMode(OpenHuskyProperties.Mcp.SessionMode mode) {
        if (mode == null) {
            return StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL;
        }
        return switch (mode) {
            case SHARED_STATEFUL -> StreamableHttpMcpTransport.SessionMode.SHARED_STATEFUL;
            case STATELESS -> StreamableHttpMcpTransport.SessionMode.STATELESS;
            case TENANT_SCOPED_STATEFUL -> StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL;
        };
    }

    static final class McpEnabledCondition extends AllNestedConditions {
        McpEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.mcp", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class McpEnabled {}
    }

    static final class McpConfiguredCondition extends AnyNestedCondition {
        McpConfiguredCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnBean(McpClient.class)
        static class HasMcpClientBean {}

        @Conditional(HasConfiguredServersCondition.class)
        static class HasConfiguredServers {}
    }

    static final class HasConfiguredServersCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            OpenHuskyProperties.Mcp bound = Binder.get(context.getEnvironment())
                    .bind("openhusky.mcp", OpenHuskyProperties.Mcp.class)
                    .orElse(null);
            if (bound == null) {
                return ConditionOutcome.noMatch("No openhusky.mcp configuration found");
            }
            if (bound.getConfigFile() != null && !bound.getConfigFile().isBlank()) {
                return ConditionOutcome.match("openhusky.mcp.config-file configured");
            }
            for (OpenHuskyProperties.Mcp.Server server : bound.getServers().values()) {
                if (server != null && server.isEnabled()) {
                    return ConditionOutcome.match("At least one enabled openhusky.mcp.servers entry configured");
                }
            }
            return ConditionOutcome.noMatch("No enabled MCP servers or config-file configured");
        }
    }
}
