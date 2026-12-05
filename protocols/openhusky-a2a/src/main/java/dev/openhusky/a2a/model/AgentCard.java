package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A2A Agent Card served at {@code /.well-known/agent-card.json} (and legacy alias
 * {@code /.well-known/agent.json}), supporting A2A v0.3 and v1.0 fields cleanly.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentCard(
        String schemaVersion,
        String name,
        String description,
        String version,
        String url,
        List<AgentInterface> supportedInterfaces,
        AgentCapabilities capabilities,
        List<String> defaultInputModes,
        List<String> defaultOutputModes,
        List<AgentSkill> skills,
        AgentProvider provider,
        Map<String, Object> metadata
) {
    public static final String DEFAULT_SCHEMA_VERSION = "1.0";
    public static final List<String> DEFAULT_MODES = List.of("text/plain", "application/json");

    public AgentCard {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? DEFAULT_SCHEMA_VERSION : schemaVersion;
        name = Objects.requireNonNull(name, "name");
        description = description == null ? "" : description;
        version = (version == null || version.isBlank()) ? "1.0.0" : version;
        supportedInterfaces = supportedInterfaces == null ? List.of() : List.copyOf(supportedInterfaces);
        capabilities = capabilities == null ? AgentCapabilities.defaults() : capabilities;
        defaultInputModes = (defaultInputModes == null || defaultInputModes.isEmpty())
                ? DEFAULT_MODES
                : List.copyOf(defaultInputModes);
        defaultOutputModes = (defaultOutputModes == null || defaultOutputModes.isEmpty())
                ? DEFAULT_MODES
                : List.copyOf(defaultOutputModes);
        skills = skills == null ? List.of() : List.copyOf(skills);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /**
     * Resolves the effective JSON-RPC endpoint URL advertised by this card, preferring
     * {@link #url()} and falling back to the first JSON-RPC entry in {@link #supportedInterfaces()}.
     */
    public String effectiveRpcUrl() {
        if (url != null && !url.isBlank()) {
            return url;
        }
        for (AgentInterface iface : supportedInterfaces) {
            if (iface != null && iface.url() != null && !iface.url().isBlank()
                    && AgentInterface.PROTOCOL_JSONRPC.equalsIgnoreCase(iface.protocolBinding())) {
                return iface.url();
            }
        }
        for (AgentInterface iface : supportedInterfaces) {
            if (iface != null && iface.url() != null && !iface.url().isBlank()) {
                return iface.url();
            }
        }
        return null;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public static Builder builder(String name, String url) {
        return new Builder(name).url(url);
    }

    public static final class Builder {
        private String schemaVersion = DEFAULT_SCHEMA_VERSION;
        private final String name;
        private String description = "";
        private String version = "1.0.0";
        private String url;
        private final List<AgentInterface> supportedInterfaces = new ArrayList<>();
        private AgentCapabilities capabilities = AgentCapabilities.defaults();
        private List<String> defaultInputModes = DEFAULT_MODES;
        private List<String> defaultOutputModes = DEFAULT_MODES;
        private final List<AgentSkill> skills = new ArrayList<>();
        private AgentProvider provider;
        private final Map<String, Object> metadata = new LinkedHashMap<>();

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder schemaVersion(String schemaVersion) {
            this.schemaVersion = schemaVersion;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder version(String version) {
            this.version = version;
            return this;
        }

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        public Builder addInterface(AgentInterface agentInterface) {
            if (agentInterface != null) {
                this.supportedInterfaces.add(agentInterface);
            }
            return this;
        }

        public Builder supportedInterfaces(List<AgentInterface> interfaces) {
            this.supportedInterfaces.clear();
            if (interfaces != null) {
                this.supportedInterfaces.addAll(interfaces);
            }
            return this;
        }

        public Builder capabilities(AgentCapabilities capabilities) {
            this.capabilities = capabilities;
            return this;
        }

        public Builder defaultInputModes(List<String> defaultInputModes) {
            this.defaultInputModes = defaultInputModes;
            return this;
        }

        public Builder defaultOutputModes(List<String> defaultOutputModes) {
            this.defaultOutputModes = defaultOutputModes;
            return this;
        }

        public Builder addSkill(AgentSkill skill) {
            if (skill != null) {
                this.skills.add(skill);
            }
            return this;
        }

        public Builder skills(List<AgentSkill> skills) {
            this.skills.clear();
            if (skills != null) {
                this.skills.addAll(skills);
            }
            return this;
        }

        public Builder provider(AgentProvider provider) {
            this.provider = provider;
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            this.metadata.clear();
            if (metadata != null) {
                this.metadata.putAll(metadata);
            }
            return this;
        }

        public Builder putMetadata(String key, Object value) {
            this.metadata.put(Objects.requireNonNull(key, "key"), value);
            return this;
        }

        public AgentCard build() {
            List<AgentInterface> ifaces = new ArrayList<>(supportedInterfaces);
            if (ifaces.isEmpty() && url != null && !url.isBlank()) {
                ifaces.add(AgentInterface.jsonRpc(url));
            }
            return new AgentCard(
                    schemaVersion,
                    name,
                    description,
                    version,
                    url,
                    ifaces,
                    capabilities,
                    defaultInputModes,
                    defaultOutputModes,
                    skills,
                    provider,
                    metadata
            );
        }
    }
}
