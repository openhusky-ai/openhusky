package dev.openhusky.core.handoff;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.ToolProvider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Immutable specialist persona definition for zero-re-narration same-session handoffs (RFC-025).
 *
 * <p>Each registered {@code AgentProfile} defines an isolated tool surface (least-privilege by
 * default via {@link #inheritRuntimeTools()} {@code == false}), optional specialist system prompt,
 * optional {@link PermissionPolicy}, optional {@link ModelSpec}/{@link LlmClient}/{@link ReasoningEffort},
 * explicit {@link #handoffTargets()} allowlist, {@link #sticky()} turn lifetime, and an optional
 * read-only {@link #historyFilter()} view transform.</p>
 */
public final class AgentProfile {

    /** Tool name prefix for auto-generated handoff tools: {@code "transfer_to_<profileId>"}. */
    public static final String TRANSFER_TOOL_PREFIX = "transfer_to_";

    /** Allowed profile ID syntax: 1..48 chars of {@code [a-zA-Z0-9_-]} so {@code "transfer_to_<id>"} <= 60 chars. */
    public static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,48}$");

    private final String id;
    private final String displayName;
    private final String description;
    private final String systemPrompt;
    private final Function<AgentRuntime.SessionContext, String> systemPromptSupplier;
    private final Map<String, AgentTool> tools;
    private final boolean inheritRuntimeTools;
    private final List<ToolProvider> toolProviders;
    private final PermissionPolicy permissionPolicy;
    private final ModelSpec modelSpec;
    private final LlmClient llmClient;
    private final ReasoningEffort reasoningEffort;
    private final List<String> handoffTargets;
    private final boolean sticky;
    private final Function<List<Message>, List<Message>> historyFilter;

    private AgentProfile(Builder builder) {
        this.id = builder.id;
        this.displayName = (builder.displayName == null || builder.displayName.isBlank())
                ? builder.id
                : builder.displayName.trim();
        if (builder.description == null || builder.description.isBlank()) {
            throw new IllegalArgumentException("AgentProfile '" + builder.id + "' requires a non-blank description");
        }
        this.description = builder.description.trim();
        this.systemPrompt = builder.systemPrompt;
        this.systemPromptSupplier = builder.systemPromptSupplier;
        this.tools = builder.tools.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.tools));
        this.inheritRuntimeTools = builder.inheritRuntimeTools;
        this.toolProviders = builder.toolProviders.isEmpty() ? List.of() : List.copyOf(builder.toolProviders);
        this.permissionPolicy = builder.permissionPolicy;
        this.modelSpec = builder.modelSpec;
        this.llmClient = builder.llmClient;
        this.reasoningEffort = builder.reasoningEffort;
        this.handoffTargets = builder.handoffTargets.isEmpty() ? List.of() : List.copyOf(builder.handoffTargets);
        this.sticky = builder.sticky;
        this.historyFilter = builder.historyFilter;
    }

    public static Builder builder(String id) {
        return new Builder(id);
    }

    public String id() { return id; }
    public String displayName() { return displayName; }
    public String description() { return description; }
    public String systemPrompt() { return systemPrompt; }
    public Function<AgentRuntime.SessionContext, String> systemPromptSupplier() { return systemPromptSupplier; }
    public Map<String, AgentTool> tools() { return tools; }
    public boolean inheritRuntimeTools() { return inheritRuntimeTools; }
    public List<ToolProvider> toolProviders() { return toolProviders; }
    public PermissionPolicy permissionPolicy() { return permissionPolicy; }
    public ModelSpec modelSpec() { return modelSpec; }
    public LlmClient llmClient() { return llmClient; }
    public ReasoningEffort reasoningEffort() { return reasoningEffort; }
    public List<String> handoffTargets() { return handoffTargets; }
    public boolean sticky() { return sticky; }
    public Function<List<Message>, List<Message>> historyFilter() { return historyFilter; }

    /** Convenience returning {@code "transfer_to_" + id}. */
    public String transferToolName() {
        return TRANSFER_TOOL_PREFIX + id;
    }

    public Builder toBuilder() {
        Builder b = new Builder(id)
                .displayName(displayName)
                .description(description)
                .systemPrompt(systemPrompt)
                .systemPromptSupplier(systemPromptSupplier)
                .tools(tools.values())
                .inheritRuntimeTools(inheritRuntimeTools)
                .toolProviders(toolProviders)
                .permissionPolicy(permissionPolicy)
                .model(modelSpec, llmClient, reasoningEffort)
                .handoffTargets(handoffTargets)
                .sticky(sticky)
                .historyFilter(historyFilter);
        return b;
    }

    public static final class Builder {
        private final String id;
        private String displayName;
        private String description;
        private String systemPrompt;
        private Function<AgentRuntime.SessionContext, String> systemPromptSupplier;
        private final Map<String, AgentTool> tools = new LinkedHashMap<>();
        private boolean inheritRuntimeTools = false;
        private final List<ToolProvider> toolProviders = new ArrayList<>();
        private PermissionPolicy permissionPolicy;
        private ModelSpec modelSpec;
        private LlmClient llmClient;
        private ReasoningEffort reasoningEffort;
        private final Set<String> handoffTargets = new LinkedHashSet<>();
        private boolean sticky = true;
        private Function<List<Message>, List<Message>> historyFilter;

        private Builder(String id) {
            if (id == null || !VALID_ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException(
                        "Invalid AgentProfile id '" + id + "': must match " + VALID_ID_PATTERN.pattern());
            }
            this.id = id;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder systemPromptSupplier(Function<AgentRuntime.SessionContext, String> systemPromptSupplier) {
            this.systemPromptSupplier = systemPromptSupplier;
            return this;
        }

        public Builder tool(AgentTool tool) {
            Objects.requireNonNull(tool, "tool");
            this.tools.put(tool.spec().name(), tool);
            return this;
        }

        public Builder tools(AgentTool... tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    tool(tool);
                }
            }
            return this;
        }

        public Builder tools(Collection<? extends AgentTool> tools) {
            if (tools != null) {
                for (AgentTool tool : tools) {
                    tool(tool);
                }
            }
            return this;
        }

        public Builder toolsFrom(Object... beans) {
            for (AgentTool tool : AnnotatedToolScanner.scan(beans)) {
                tool(tool);
            }
            return this;
        }

        public Builder inheritRuntimeTools(boolean inheritRuntimeTools) {
            this.inheritRuntimeTools = inheritRuntimeTools;
            return this;
        }

        public Builder toolProvider(ToolProvider provider) {
            this.toolProviders.add(Objects.requireNonNull(provider, "provider"));
            return this;
        }

        public Builder toolProviders(Collection<? extends ToolProvider> providers) {
            if (providers != null) {
                for (ToolProvider provider : providers) {
                    toolProvider(provider);
                }
            }
            return this;
        }

        public Builder permissionPolicy(PermissionPolicy permissionPolicy) {
            this.permissionPolicy = permissionPolicy;
            return this;
        }

        public Builder model(ModelSpec modelSpec) {
            this.modelSpec = modelSpec;
            return this;
        }

        public Builder model(ModelSpec modelSpec, LlmClient llmClient) {
            this.modelSpec = modelSpec;
            this.llmClient = llmClient;
            return this;
        }

        public Builder model(ModelSpec modelSpec, LlmClient llmClient, ReasoningEffort reasoningEffort) {
            this.modelSpec = modelSpec;
            this.llmClient = llmClient;
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public Builder handoffTarget(String targetProfileId) {
            if (targetProfileId == null || !VALID_ID_PATTERN.matcher(targetProfileId).matches()) {
                throw new IllegalArgumentException(
                        "Invalid handoff target profile id '" + targetProfileId
                                + "': must match " + VALID_ID_PATTERN.pattern());
            }
            if (this.id.equals(targetProfileId)) {
                throw new IllegalArgumentException(
                        "AgentProfile '" + this.id + "' cannot declare self-handoff target '" + targetProfileId + "'");
            }
            this.handoffTargets.add(targetProfileId);
            return this;
        }

        public Builder handoffTargets(String... targetProfileIds) {
            if (targetProfileIds != null) {
                for (String target : targetProfileIds) {
                    handoffTarget(target);
                }
            }
            return this;
        }

        public Builder handoffTargets(Collection<String> targetProfileIds) {
            if (targetProfileIds != null) {
                for (String target : targetProfileIds) {
                    handoffTarget(target);
                }
            }
            return this;
        }

        public Builder sticky(boolean sticky) {
            this.sticky = sticky;
            return this;
        }

        public Builder historyFilter(Function<List<Message>, List<Message>> historyFilter) {
            this.historyFilter = historyFilter;
            return this;
        }

        public AgentProfile build() {
            return new AgentProfile(this);
        }
    }
}
