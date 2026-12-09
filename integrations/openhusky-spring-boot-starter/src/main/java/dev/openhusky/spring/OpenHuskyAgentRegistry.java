package dev.openhusky.spring;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.runtime.AgentRuntime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Registry of auto-configured {@link AgentRuntime} instances supporting single-agent
 * backward compatibility and multi-agent isolation.
 */
public final class OpenHuskyAgentRegistry implements AutoCloseable {

    static final Pattern AGENT_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$");
    private static final Set<String> RESERVED_AGENT_NAMES = Set.of(
            "run", "steer", "follow-up", "abort", "approve", "runs", "threads", ".well-known"
    );

    private final Map<String, AgentRuntime> agents;
    private final String defaultAgentName;
    private final boolean multiAgent;
    private final boolean ownsRuntimes;

    OpenHuskyAgentRegistry(
            Map<String, AgentRuntime> agents,
            String defaultAgentName,
            boolean multiAgent,
            boolean ownsRuntimes
    ) {
        this.agents = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(agents, "agents")));
        this.defaultAgentName = defaultAgentName;
        this.multiAgent = multiAgent;
        this.ownsRuntimes = ownsRuntimes;
    }

    static OpenHuskyAgentRegistry single(String name, AgentRuntime runtime) {
        return new OpenHuskyAgentRegistry(Map.of(name, runtime), name, false, false);
    }

    public Optional<AgentRuntime> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(agents.get(name.trim()));
    }

    public AgentRuntime require(String name) {
        return find(name).orElseThrow(() -> new IllegalStateException(
                "Unknown OpenHusky agent '" + name + "' (configured: " + agents.keySet() + ")"));
    }

    public Optional<AgentRuntime> defaultAgent() {
        return defaultAgentName != null ? Optional.ofNullable(agents.get(defaultAgentName)) : Optional.empty();
    }

    public String defaultAgentName() {
        return defaultAgentName;
    }

    public Map<String, AgentRuntime> all() {
        return agents;
    }

    public Set<String> names() {
        return agents.keySet();
    }

    public boolean isMultiAgent() {
        return multiAgent;
    }

    void shutdownGracefully(Duration timeout) {
        Duration effective = timeout != null ? timeout : Duration.ofSeconds(15);
        if (agents.isEmpty()) {
            return;
        }
        if (agents.size() == 1) {
            agents.values().iterator().next().shutdownGracefully(effective);
            return;
        }
        long deadlineNanos = System.nanoTime() + Math.max(1L, effective.toNanos());
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-graceful-shutdown-");
        try {
            List<Future<?>> futures = new ArrayList<>(agents.size());
            for (AgentRuntime runtime : agents.values()) {
                futures.add(exec.submit(() -> {
                    long remainingNanos = Math.max(1_000_000L, deadlineNanos - System.nanoTime());
                    runtime.shutdownGracefully(Duration.ofNanos(remainingNanos));
                }));
            }
            for (Future<?> future : futures) {
                long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
                try {
                    future.get(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException | ExecutionException ignored) {
                    // Best-effort parallel drain within shared deadline
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Override
    public void close() {
        if (!ownsRuntimes) {
            return;
        }
        for (AgentRuntime runtime : agents.values()) {
            try {
                runtime.close();
            } catch (RuntimeException ignored) {
                // Best-effort close across all runtimes
            }
        }
    }

    static void validateAgentName(String name) {
        if (name == null || !AGENT_NAME_PATTERN.matcher(name).matches() || RESERVED_AGENT_NAMES.contains(name)) {
            throw new IllegalStateException(
                    "Invalid OpenHusky agent name '" + name
                            + "': must match ^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$ and not be reserved "
                            + RESERVED_AGENT_NAMES);
        }
    }

    static boolean isValidAgentNameFormat(String name) {
        return name != null
                && AGENT_NAME_PATTERN.matcher(name).matches()
                && !RESERVED_AGENT_NAMES.contains(name);
    }

    static String resolveDefaultAgentName(OpenHuskyProperties properties) {
        Map<String, OpenHuskyProperties.AgentProperties> agents = properties.getAgents();
        if (agents.isEmpty()) {
            return "default";
        }
        if (properties.getDefaultAgent() != null && !properties.getDefaultAgent().isBlank()) {
            String explicit = properties.getDefaultAgent().trim();
            if (!agents.containsKey(explicit)) {
                throw new IllegalStateException(
                        "openhusky.default-agent '" + explicit + "' does not exist in openhusky.agents: "
                                + agents.keySet());
            }
            return explicit;
        }
        String primaryName = null;
        for (Map.Entry<String, OpenHuskyProperties.AgentProperties> entry : agents.entrySet()) {
            if (entry.getValue() != null && entry.getValue().isPrimary()) {
                if (primaryName != null) {
                    throw new IllegalStateException("Multiple openhusky.agents.* entries have primary=true");
                }
                primaryName = entry.getKey();
            }
        }
        if (primaryName != null) {
            return primaryName;
        }
        if (agents.size() == 1) {
            return agents.keySet().iterator().next();
        }
        return null;
    }

    static boolean matchesAnyToolPattern(String toolName, List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) {
            return true;
        }
        if (toolName == null) {
            return false;
        }
        for (String pattern : patterns) {
            if (pattern != null && !pattern.isBlank() && matchesWildcard(toolName, pattern.trim())) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesWildcard(String value, String pattern) {
        if ("*".equals(pattern)) {
            return true;
        }
        if (!pattern.contains("*")) {
            return value.equals(pattern);
        }
        int starCount = 0;
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.charAt(i) == '*') {
                starCount++;
            }
        }
        if (starCount == 1 && pattern.endsWith("*")) {
            return value.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        StringBuilder regex = new StringBuilder("^");
        int start = 0;
        int star;
        while ((star = pattern.indexOf('*', start)) >= 0) {
            if (star > start) {
                regex.append(Pattern.quote(pattern.substring(start, star)));
            }
            regex.append(".*");
            start = star + 1;
        }
        if (start < pattern.length()) {
            regex.append(Pattern.quote(pattern.substring(start)));
        }
        regex.append('$');
        return Pattern.matches(regex.toString(), value);
    }
}
