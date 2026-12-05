package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Objects;

/**
 * Transport binding endpoint advertised on an {@link AgentCard} (A2A v0.3 / v1.0).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentInterface(
        String url,
        String protocolBinding,
        String protocolVersion
) {
    public static final String PROTOCOL_JSONRPC = "JSONRPC";
    public static final String DEFAULT_PROTOCOL_VERSION = "0.3.0";

    public AgentInterface {
        url = Objects.requireNonNull(url, "url");
        protocolBinding = (protocolBinding == null || protocolBinding.isBlank())
                ? PROTOCOL_JSONRPC
                : protocolBinding;
        protocolVersion = (protocolVersion == null || protocolVersion.isBlank())
                ? DEFAULT_PROTOCOL_VERSION
                : protocolVersion;
    }

    public static AgentInterface jsonRpc(String url) {
        return new AgentInterface(url, PROTOCOL_JSONRPC, DEFAULT_PROTOCOL_VERSION);
    }
}
