package dev.openhusky.examples.support;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.support.SupportModels.TicketTriage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless, deterministic offline {@link LlmProvider} for Demo 2 (Multi-Tenant Support Desk).
 * Executes real {@code load_skill}, {@code read_skill_resource}, {@code lookup_order},
 * {@code remember_customer_fact}, and HITL financial tools, and emits typed {@link TicketTriage} JSON.
 */
public final class ScriptedSupportLlmProvider implements LlmProvider {

    private static final Pattern MEMORY_LINE_PATTERN = Pattern.compile("^- \\[([^\\]]+)] (.+)$", Pattern.MULTILINE);

    private final String tenantId;
    private final ModelSpec model;

    public ScriptedSupportLlmProvider(String tenantId, ModelSpec model) {
        this.tenantId = tenantId;
        this.model = model;
    }

    @Override
    public String id() {
        return "scripted-support-" + tenantId;
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        signal.throwIfAborted();
        if (request.responseFormat() != null) {
            return handleTriage(request, onEvent);
        }

        List<Message> turnMessages = currentTurnMessages(request.messages());
        String prompt = firstUserText(turnMessages).toLowerCase(Locale.ROOT);
        int toolMessageCount = countToolMessages(turnMessages);
        List<String> remembered = extractMemoryFacts(request.systemPrompt());

        if (TenantFixture.TRAIL_PEAK.equals(tenantId)) {
            return handleTrailPeak(prompt, turnMessages, toolMessageCount, remembered, onEvent);
        }
        return handleNimbusCloud(prompt, turnMessages, toolMessageCount, remembered, onEvent);
    }

    private ChatResponse handleTrailPeak(
            String prompt,
            List<Message> turnMessages,
            int toolMessageCount,
            List<String> remembered,
            Consumer<StreamEvent> onEvent
    ) {
        boolean isRefundRequest = prompt.contains("refund") || prompt.contains("zipper")
                || prompt.contains("jacket") || prompt.contains("broke") || prompt.contains("ord-tp-7721");
        boolean isMemoryRecall = prompt.contains("remember") || prompt.contains("update")
                || prompt.contains("prefer") || prompt.contains("contact") || prompt.contains("file");

        if (isRefundRequest) {
            if (toolMessageCount == 0) {
                List<ContentBlock.ToolCallBlock> calls = new ArrayList<>();
                calls.add(toolCall("load_skill", Map.of("name", "return-refund-sop")));
                calls.add(toolCall("lookup_order", Map.of("orderOrInvoiceId", "ORD-TP-7721")));
                if (prompt.contains("email") || prompt.contains("prefer") || prompt.contains("remember")) {
                    calls.add(toolCall("remember_customer_fact", Map.of(
                            "fact", "Prefers email updates for order and refund notifications",
                            "category", "communication_preference"
                    )));
                }
                return toolResponse(calls, 210, 52);
            }
            if (toolMessageCount == 1) {
                return toolResponse(List.of(
                        toolCall("read_skill_resource", Map.of(
                                "skill_name", "return-refund-sop",
                                "path", "references/return-tiers.md"
                        )),
                        toolCall("issue_refund", Map.of(
                                "orderId", "ORD-TP-7721",
                                "amount", 185.00,
                                "reason", "Manufacturing defect: broken main zipper within 30-day warranty [return-refund-sop §Defect-Tier]"
                        ))
                ), 320, 64);
            }
            ContentBlock.ToolResultBlock refundResult = findLastToolResult(turnMessages, "issue_refund");
            if (refundResult != null && !refundResult.isError()) {
                return textResponse(
                        "I've verified **ORD-TP-7721** ($185.00 Alpine StormShell Jacket) under [return-refund-sop §Defect-Tier] and [references/return-tiers.md].\n\n"
                                + "- **Outcome**: Supervisor approved a **100% full refund ($185.00)** with a prepaid return label ($0).\n"
                                + "- **Customer Memory**: Saved your preference for **email updates** across future sessions.",
                        onEvent, 410, 72
                );
            }
            String rejectMsg = refundResult != null ? refundResult.plainText() : "Supervisor rejected the refund";
            return textResponse(
                    "I reviewed **ORD-TP-7721** under [return-refund-sop §Defect-Tier] and [references/return-tiers.md], and noted your email update preference. "
                            + "However, the supervisor did not approve `issue_refund` (" + rejectMsg + ").",
                    onEvent, 390, 62
            );
        }

        if (isMemoryRecall && !remembered.isEmpty()) {
            StringBuilder sb = new StringBuilder("Based on your saved **TrailPeak** customer profile from earlier sessions:\n\n");
            for (String fact : remembered) {
                sb.append("- ").append(fact).append('\n');
            }
            sb.append("\nI'll send all order and return updates via your recorded preference.");
            return textResponse(sb.toString(), onEvent, 175, 48);
        }

        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_kb", Map.of("query", prompt)),
                    toolCall("lookup_order", Map.of("orderOrInvoiceId", "ORD-TP-7721"))
            ), 180, 38);
        }
        String extra = remembered.isEmpty() ? "" : "\n\nRemembered preferences on file: " + String.join("; ", remembered) + ".";
        return textResponse(
                "I checked your TrailPeak account and knowledge base ([KB-TP-201]). Order **ORD-TP-7721** ($185.00) is within the 30-day warranty window." + extra,
                onEvent, 240, 44
        );
    }

    private ChatResponse handleNimbusCloud(
            String prompt,
            List<Message> turnMessages,
            int toolMessageCount,
            List<String> remembered,
            Consumer<StreamEvent> onEvent
    ) {
        boolean isSlaCredit = prompt.contains("sla") || prompt.contains("credit")
                || prompt.contains("outage") || prompt.contains("inv-9042");
        boolean isEscalation = prompt.contains("escalate") || prompt.contains("latency");
        boolean isMemoryRecall = prompt.contains("remember") || prompt.contains("preference")
                || prompt.contains("account") || prompt.contains("file") || prompt.contains("tier");

        if (isSlaCredit) {
            if (toolMessageCount == 0) {
                List<ContentBlock.ToolCallBlock> calls = new ArrayList<>();
                calls.add(toolCall("load_skill", Map.of("name", "billing-credit-sop")));
                calls.add(toolCall("lookup_order", Map.of("orderOrInvoiceId", "INV-9042")));
                if (prompt.contains("enterprise") || prompt.contains("tier") || prompt.contains("note")) {
                    calls.add(toolCall("remember_customer_fact", Map.of(
                            "fact", "Account tier: Enterprise (priority SLA credit handling)",
                            "category", "account_tier"
                    )));
                }
                return toolResponse(calls, 215, 54);
            }
            if (toolMessageCount == 1) {
                return toolResponse(List.of(
                        toolCall("read_skill_resource", Map.of(
                                "skill_name", "billing-credit-sop",
                                "path", "references/sla-credits.md"
                        )),
                        toolCall("grant_account_credit", Map.of(
                                "invoiceId", "INV-9042",
                                "amount", 60.00,
                                "reason", "3-hour EU-West outage INC-441 qualifies for 25% SLA credit on $240.00 [billing-credit-sop §SLA-Tier]"
                        ))
                ), 330, 66);
            }
            ContentBlock.ToolResultBlock creditResult = findLastToolResult(turnMessages, "grant_account_credit");
            if (creditResult != null && !creditResult.isError()) {
                return textResponse(
                        "Verified **INV-9042** ($240.00) against outage **INC-441** (3 hours) per [billing-credit-sop §SLA-Tier] and [references/sla-credits.md].\n\n"
                                + "- **Outcome**: Supervisor approved a **25% SLA credit ($60.00)**.\n"
                                + "- **Customer Memory**: Saved your **Enterprise tier** profile for future sessions.",
                        onEvent, 420, 74
                );
            }
            String rejectMsg = creditResult != null ? creditResult.plainText() : "Supervisor declined the credit";
            return textResponse(
                    "Evaluated **INV-9042** under [billing-credit-sop §SLA-Tier] and [references/sla-credits.md], and recorded your Enterprise tier. "
                            + "Supervisor review did not approve the credit (" + rejectMsg + ").",
                    onEvent, 395, 62
            );
        }

        if (isEscalation) {
            if (toolMessageCount == 0) {
                return toolResponse(List.of(
                        toolCall("load_skill", Map.of("name", "escalation-triage-sop")),
                        toolCall("search_kb", Map.of("query", "latency escalation"))
                ), 190, 42);
            }
            if (toolMessageCount == 1) {
                return toolResponse(List.of(
                        toolCall("read_skill_resource", Map.of(
                                "skill_name", "escalation-triage-sop",
                                "path", "references/severity-matrix.md"
                        )),
                        toolCall("escalate_to_human", Map.of(
                                "ticketSummary", "EU-West API gateway latency spike reported by Enterprise customer",
                                "severity", "P2"
                        ))
                ), 280, 52);
            }
            ContentBlock.ToolResultBlock escResult = findLastToolResult(turnMessages, "escalate_to_human");
            boolean ok = escResult != null && !escResult.isError();
            return textResponse(
                    ok ? "Escalated to Platform On-Call as **P2** per [escalation-triage-sop] and [references/severity-matrix.md]."
                            : "Escalation was held by supervisor (" + (escResult != null ? escResult.plainText() : "rejected") + ").",
                    onEvent, 340, 46
            );
        }

        if (isMemoryRecall && !remembered.isEmpty()) {
            StringBuilder sb = new StringBuilder("Here is what I remember for your **NimbusCloud** account across sessions:\n\n");
            for (String fact : remembered) {
                sb.append("- ").append(fact).append('\n');
            }
            return textResponse(sb.toString(), onEvent, 170, 42);
        }

        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_kb", Map.of("query", prompt)),
                    toolCall("lookup_order", Map.of("orderOrInvoiceId", "INV-9042"))
            ), 185, 40);
        }
        String extra = remembered.isEmpty() ? "" : "\n\nSaved account notes: " + String.join("; ", remembered) + ".";
        return textResponse(
                "Checked **NimbusCloud** invoice **INV-9042** ($240.00) and [KB-NC-101]." + extra,
                onEvent, 240, 42
        );
    }

    private ChatResponse handleTriage(ChatRequest request, Consumer<StreamEvent> onEvent) {
        String prompt = request.messages().isEmpty() ? "" : request.messages().getLast().plainText().toLowerCase(Locale.ROOT);
        TicketTriage triage;
        if (TenantFixture.TRAIL_PEAK.equals(tenantId)) {
            boolean isRefund = prompt.contains("refund") || prompt.contains("zipper") || prompt.contains("jacket");
            triage = new TicketTriage(
                    isRefund ? "DEFECTIVE_RETURN" : "ORDER_SUPPORT",
                    isRefund ? "P2" : "P3",
                    isRefund ? "FRUSTRATED" : "NEUTRAL",
                    0.96,
                    List.of("return-refund-sop §Defect-Tier", "references/return-tiers.md"),
                    isRefund,
                    isRefund
                            ? "Approve $185.00 full refund for ORD-TP-7721 (broken zipper defect) and send prepaid label via email."
                            : "Provide current order status and confirm communication preference."
            );
        } else {
            boolean isOutage = prompt.contains("outage") || prompt.contains("sla") || prompt.contains("inv-9042") || prompt.contains("credit");
            triage = new TicketTriage(
                    isOutage ? "BILLING_SLA_CREDIT" : "TECHNICAL_ESCALATION",
                    "P2",
                    isOutage ? "CONCERNED" : "URGENT",
                    0.95,
                    isOutage
                            ? List.of("billing-credit-sop §SLA-Tier", "references/sla-credits.md")
                            : List.of("escalation-triage-sop", "references/severity-matrix.md"),
                    true,
                    isOutage
                            ? "Approve $60.00 SLA credit (25% on $240.00 INV-9042 for 3h outage INC-441) for Enterprise account."
                            : "Escalate P2 regional latency report to Platform On-Call."
            );
        }
        try {
            return textResponse(HttpJsonSupport.mapper().writeValueAsString(triage), onEvent, 195, 82);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize TicketTriage", ex);
        }
    }

    private ContentBlock.ToolCallBlock toolCall(String name, Map<String, Object> args) {
        try {
            String id = "tc-" + UUID.randomUUID().toString().substring(0, 8);
            return new ContentBlock.ToolCallBlock(id, name, HttpJsonSupport.mapper().writeValueAsString(args));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ChatResponse toolResponse(List<ContentBlock.ToolCallBlock> calls, int inTokens, int outTokens) {
        TokenUsage usage = new TokenUsage(inTokens, outTokens, 0, 0);
        return new ChatResponse(
                new Message.AssistantMessage(List.copyOf(calls), StopReason.TOOL_USE, usage, Map.of()),
                StopReason.TOOL_USE,
                usage,
                model.id()
        );
    }

    private ChatResponse textResponse(String text, Consumer<StreamEvent> onEvent, int inTokens, int outTokens) {
        onEvent.accept(new StreamEvent.TextDelta(text));
        TokenUsage usage = new TokenUsage(inTokens, outTokens, 0, 0);
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)), StopReason.END_TURN, usage, Map.of()),
                StopReason.END_TURN,
                usage,
                model.id()
        );
    }

    private static List<String> extractMemoryFacts(String systemPrompt) {
        if (systemPrompt == null || systemPrompt.isBlank()) {
            return List.of();
        }
        int start = systemPrompt.indexOf("<customer_memory");
        int end = systemPrompt.indexOf("</customer_memory>");
        if (start < 0 || end <= start) {
            return List.of();
        }
        String block = systemPrompt.substring(start, end);
        Matcher m = MEMORY_LINE_PATTERN.matcher(block);
        List<String> facts = new ArrayList<>();
        while (m.find()) {
            facts.add(m.group(2).trim());
        }
        return facts;
    }

    private static List<Message> currentTurnMessages(List<Message> messages) {
        int startIdx = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.UserMessage um && !Boolean.TRUE.equals(um.metadata().get("steering"))) {
                startIdx = i;
                break;
            }
        }
        return messages.subList(startIdx, messages.size());
    }

    private static String firstUserText(List<Message> turnMessages) {
        for (Message m : turnMessages) {
            if (m instanceof Message.UserMessage um) {
                return um.plainText();
            }
        }
        return "";
    }

    private static int countToolMessages(List<Message> turnMessages) {
        int count = 0;
        for (Message m : turnMessages) {
            if (m instanceof Message.ToolMessage) {
                count++;
            }
        }
        return count;
    }

    private static ContentBlock.ToolResultBlock findLastToolResult(List<Message> messages, String toolName) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.ToolMessage tm) {
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    if (toolName.equals(tr.toolName())) {
                        return tr;
                    }
                }
            }
        }
        return null;
    }
}
