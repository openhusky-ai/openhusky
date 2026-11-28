package io.github.huskyruntime.ai.transport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

/**
 * Environment-aware {@link ProxySelector} modeled after {@code pi-ai/src/utils/node-http-proxy.ts}.
 *
 * <p>Resolves {@code HTTPS_PROXY} / {@code https_proxy}, {@code HTTP_PROXY} / {@code http_proxy},
 * {@code ALL_PROXY} / {@code all_proxy}, and {@code NO_PROXY} / {@code no_proxy}, while always
 * bypassing proxies for loopback hosts ({@code localhost}, {@code 127.0.0.1}, {@code ::1}) and
 * degrading safely to direct connection on malformed or unsupported proxy URLs.</p>
 */
public final class EnvProxySelector extends ProxySelector {

    private static final List<Proxy> DIRECT = List.of(Proxy.NO_PROXY);
    private static final EnvProxySelector SYSTEM_DEFAULT = new EnvProxySelector(System::getenv);

    private final Function<String, String> envLookup;

    public EnvProxySelector(Function<String, String> envLookup) {
        this.envLookup = Objects.requireNonNull(envLookup, "envLookup");
    }

    public static EnvProxySelector systemDefault() {
        return SYSTEM_DEFAULT;
    }

    public static EnvProxySelector of(Function<String, String> envLookup) {
        return new EnvProxySelector(envLookup);
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null || uri.getScheme() == null) {
            return DIRECT;
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            return DIRECT;
        }

        String host = stripBrackets(rawHost).toLowerCase(Locale.ROOT);
        if (isLoopbackHost(host)) {
            return DIRECT;
        }

        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() > 0 ? uri.getPort() : defaultPortForScheme(scheme);

        if (isNoProxyMatched(host, port)) {
            return DIRECT;
        }

        String proxyRaw = resolveProxyEnv(scheme);
        if (proxyRaw == null) {
            return DIRECT;
        }

        Proxy parsed = parseHttpProxy(proxyRaw, scheme);
        return parsed != null ? List.of(parsed) : DIRECT;
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        // No-op: HttpClient surfaces connection failures directly.
    }

    private String resolveProxyEnv(String scheme) {
        String specific = switch (scheme) {
            case "https", "wss" -> firstEnv("HTTPS_PROXY", "https_proxy");
            case "http", "ws" -> firstEnv("HTTP_PROXY", "http_proxy");
            default -> null;
        };
        if (specific != null) {
            return specific;
        }
        return firstEnv("ALL_PROXY", "all_proxy");
    }

    private String firstEnv(String upper, String lower) {
        String val = envLookup.apply(upper);
        if (val != null && !val.isBlank()) {
            return val.trim();
        }
        val = envLookup.apply(lower);
        if (val != null && !val.isBlank()) {
            return val.trim();
        }
        return null;
    }

    private boolean isNoProxyMatched(String host, int port) {
        String noProxy = firstEnv("NO_PROXY", "no_proxy");
        if (noProxy == null) {
            return false;
        }
        String trimmedAll = noProxy.trim();
        if ("*".equals(trimmedAll)) {
            return true;
        }
        String[] entries = trimmedAll.split("[,\\s]+");
        for (String rawEntry : entries) {
            if (rawEntry.isBlank()) {
                continue;
            }
            NoProxyRule rule = parseNoProxyEntry(rawEntry.trim().toLowerCase(Locale.ROOT));
            if (rule == null) {
                continue;
            }
            if ("*".equals(rule.domain)) {
                return true;
            }
            if (rule.port > 0 && rule.port != port) {
                continue;
            }
            if (host.equals(rule.domain) || host.endsWith("." + rule.domain)) {
                return true;
            }
        }
        return false;
    }

    private static NoProxyRule parseNoProxyEntry(String entry) {
        if ("*".equals(entry)) {
            return new NoProxyRule("*", 0);
        }
        String hostPart = entry;
        int port = 0;

        if (entry.startsWith("[")) {
            int close = entry.indexOf(']');
            if (close > 0) {
                hostPart = entry.substring(1, close);
                String rest = entry.substring(close + 1);
                if (rest.startsWith(":")) {
                    port = parsePortOrZero(rest.substring(1));
                    if (port < 0) {
                        return null;
                    }
                }
            }
        } else {
            int firstColon = entry.indexOf(':');
            int lastColon = entry.lastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon) {
                int parsedPort = parsePortOrZero(entry.substring(lastColon + 1));
                if (parsedPort > 0) {
                    hostPart = entry.substring(0, lastColon);
                    port = parsedPort;
                } else {
                    return null;
                }
            }
        }

        hostPart = stripBrackets(hostPart);
        if (hostPart.startsWith("*.")) {
            hostPart = hostPart.substring(2);
        } else if (hostPart.startsWith(".") || hostPart.startsWith("*")) {
            hostPart = hostPart.substring(1);
        }
        if (hostPart.isBlank()) {
            return null;
        }
        return new NoProxyRule(hostPart, port);
    }

    private static Proxy parseHttpProxy(String rawProxy, String targetScheme) {
        try {
            String normalized = rawProxy.contains("://") ? rawProxy : ("http://" + rawProxy);
            URI proxyUri = URI.create(normalized);
            String proxyScheme = proxyUri.getScheme();
            if (proxyScheme == null) {
                return null;
            }
            String lowerScheme = proxyScheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
                // HttpClient only supports HTTP proxies; safely degrade unsupported schemes (e.g., socks5/pac) to DIRECT.
                return null;
            }
            String host = proxyUri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            int port = proxyUri.getPort();
            if (port <= 0) {
                port = defaultPortForScheme(lowerScheme);
            }
            if (port <= 0 || port > 65535) {
                return null;
            }
            return new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(stripBrackets(host), port));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static int parsePortOrZero(String s) {
        try {
            int p = Integer.parseInt(s);
            return (p > 0 && p <= 65535) ? p : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static int defaultPortForScheme(String scheme) {
        return switch (scheme) {
            case "https", "wss" -> 443;
            case "http", "ws" -> 80;
            default -> 0;
        };
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equals(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host);
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private record NoProxyRule(String domain, int port) {}
}
