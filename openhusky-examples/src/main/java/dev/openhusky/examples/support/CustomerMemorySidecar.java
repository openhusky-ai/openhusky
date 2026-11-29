package dev.openhusky.examples.support;

import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.examples.support.SupportModels.MemoryFact;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

/**
 * Lightweight cross-session customer memory sidecar (~55 lines) wired via
 * {@code eventListener}, {@code systemPromptSupplier}, and {@code @Tool}.
 */
public final class CustomerMemorySidecar {

    private record MemoryKey(String tenantId, String customerId) {}

    private final ConcurrentHashMap<MemoryKey, CopyOnWriteArrayList<MemoryFact>> store = new ConcurrentHashMap<>();

    @Tool(name = "remember_customer_fact", description = "Persist a durable customer preference, tier, or fact across sessions.", mode = ToolExecutionMode.SEQUENTIAL, readOnly = false)
    public ToolResult rememberCustomerFact(
            ToolContext ctx,
            @ToolParam(name = "fact", description = "Fact or preference to remember") String fact,
            @ToolParam(name = "category", description = "Optional category", required = false) Optional<String> category
    ) {
        MemoryKey key = new MemoryKey(ctx.principal().tenantId(), ctx.principal().id());
        MemoryFact entry = new MemoryFact(fact.trim(), category.orElse("preference"), Instant.now().toString(), ctx.sessionId());
        store.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>()).add(entry);
        return ToolResult.ok("Saved customer memory [" + entry.category() + "]: " + entry.fact());
    }

    public String formatPromptBlock(Principal principal) {
        List<MemoryFact> facts = facts(principal.tenantId(), principal.id());
        if (facts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("<customer_memory customerId=\"").append(principal.id()).append("\">\n");
        for (MemoryFact fact : facts) {
            sb.append("- [").append(fact.category()).append("] ").append(fact.fact()).append('\n');
        }
        return sb.append("</customer_memory>").toString();
    }

    public List<MemoryFact> facts(String tenantId, String customerId) {
        return List.copyOf(store.getOrDefault(new MemoryKey(tenantId, customerId), new CopyOnWriteArrayList<>()));
    }

    public BiConsumer<EventContext, AgentEvent> eventListener() {
        return (ctx, event) -> {
            if (event instanceof AgentEvent.ApprovalResolved resolved && resolved.approved()) {
                MemoryKey key = new MemoryKey(ctx.principal().tenantId(), ctx.principal().id());
                store.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>())
                        .add(new MemoryFact("Supervisor approved " + resolved.toolName(), "audit", Instant.now().toString(), resolved.sessionId()));
            }
        };
    }
}
