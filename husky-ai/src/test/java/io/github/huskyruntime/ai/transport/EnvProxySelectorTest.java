package io.github.huskyruntime.ai.transport;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EnvProxySelectorTest {

    @Test
    void routesHttpsAndHttpAccordingToEnvPriority() {
        EnvProxySelector selector = new EnvProxySelector(Map.of(
                "HTTPS_PROXY", "http://https-proxy.corp:8443",
                "HTTP_PROXY", "http://http-proxy.corp:8080",
                "ALL_PROXY", "http://fallback.corp:9000"
        )::get);

        List<Proxy> httpsProxies = selector.select(URI.create("https://api.openai.com/v1/chat/completions"));
        assertEquals(1, httpsProxies.size());
        assertEquals(Proxy.Type.HTTP, httpsProxies.get(0).type());
        assertEquals(InetSocketAddress.createUnresolved("https-proxy.corp", 8443), httpsProxies.get(0).address());

        List<Proxy> httpProxies = selector.select(URI.create("http://example.com/test"));
        assertEquals(1, httpProxies.size());
        assertEquals(InetSocketAddress.createUnresolved("http-proxy.corp", 8080), httpProxies.get(0).address());
    }

    @Test
    void alwaysDirectsLoopbackHostsEvenWithWildcardOrProxyConfigured() {
        EnvProxySelector selector = new EnvProxySelector(Map.of(
                "HTTP_PROXY", "http://proxy.corp:8080",
                "HTTPS_PROXY", "http://proxy.corp:8443"
        )::get);

        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://localhost:11434/v1/chat/completions")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://127.0.0.1:8080/v1")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://[::1]:8080/v1")));
    }

    @Test
    void respectsNoProxySuffixWildcardAndOptionalPort() {
        EnvProxySelector selector = new EnvProxySelector(Map.of(
                "https_proxy", "http://proxy.corp:8443",
                "NO_PROXY", ".internal.corp, exact.example.com, gated.host:9443"
        )::get);

        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://svc.internal.corp/api")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://exact.example.com/api")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://gated.host:9443/api")));

        // Port mismatch must still use proxy; non-matching suffix must still use proxy
        assertNotEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://gated.host:443/api")));
        assertNotEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("https://notinternal.corp/api")));

        EnvProxySelector wildcardSelector = new EnvProxySelector(Map.of(
                "HTTPS_PROXY", "http://proxy.corp:8443",
                "NO_PROXY", "*"
        )::get);
        assertEquals(List.of(Proxy.NO_PROXY), wildcardSelector.select(URI.create("https://api.openai.com")));
    }

    @Test
    void degradesSafelyToDirectOnMalformedOrUnsupportedProxyUrls() {
        EnvProxySelector badUrl = new EnvProxySelector(Map.of("HTTPS_PROXY", "http://[invalid")::get);
        assertEquals(List.of(Proxy.NO_PROXY), badUrl.select(URI.create("https://api.openai.com")));

        EnvProxySelector socksProxy = new EnvProxySelector(Map.of("HTTPS_PROXY", "socks5://proxy.corp:1080")::get);
        assertEquals(List.of(Proxy.NO_PROXY), socksProxy.select(URI.create("https://api.openai.com")));

        EnvProxySelector missingHost = new EnvProxySelector(Map.of("HTTPS_PROXY", "http://")::get);
        assertEquals(List.of(Proxy.NO_PROXY), missingHost.select(URI.create("https://api.openai.com")));
    }
}
