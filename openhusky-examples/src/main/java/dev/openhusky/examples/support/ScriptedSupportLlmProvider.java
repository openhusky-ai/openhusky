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
import dev.openhusky.examples.common.DemoProviderFactory;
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
        boolean zh = isChineseContext(request.messages());
        if (request.responseFormat() != null) {
            return handleTriage(request, zh, onEvent);
        }

        List<Message> turnMessages = currentTurnMessages(request.messages());
        String prompt = firstUserText(turnMessages).toLowerCase(Locale.ROOT);
        int toolMessageCount = countToolMessages(turnMessages);
        List<String> remembered = extractMemoryFacts(request.systemPrompt());

        if (TenantFixture.TRAIL_PEAK.equals(tenantId)) {
            return handleTrailPeak(prompt, turnMessages, toolMessageCount, remembered, zh, onEvent);
        }
        return handleNimbusCloud(prompt, turnMessages, toolMessageCount, remembered, zh, onEvent);
    }

    private ChatResponse handleTrailPeak(
            String prompt,
            List<Message> turnMessages,
            int toolMessageCount,
            List<String> remembered,
            boolean zh,
            Consumer<StreamEvent> onEvent
    ) {
        boolean isRefundRequest = prompt.contains("refund") || prompt.contains("zipper")
                || prompt.contains("jacket") || prompt.contains("broke")
                || prompt.contains("退款") || prompt.contains("退货") || prompt.contains("拉链")
                || prompt.contains("坏了") || prompt.contains("冲锋衣");
        boolean isMemoryRecall = prompt.contains("remember") || prompt.contains("update")
                || prompt.contains("prefer") || prompt.contains("contact") || prompt.contains("file")
                || prompt.contains("记住") || prompt.contains("偏好") || prompt.contains("联系")
                || prompt.contains("通知") || prompt.contains("档案") || prompt.contains("发送");

        if (isRefundRequest) {
            if (toolMessageCount == 0) {
                List<ContentBlock.ToolCallBlock> calls = new ArrayList<>();
                calls.add(toolCall("load_skill", Map.of("name", "return-refund-sop")));
                calls.add(toolCall("lookup_order", Map.of("orderOrInvoiceId", "ORD-TP-7721")));
                if (prompt.contains("email") || prompt.contains("prefer") || prompt.contains("remember")
                        || prompt.contains("邮件") || prompt.contains("邮箱") || prompt.contains("偏好")) {
                    calls.add(toolCall("remember_customer_fact", Map.of(
                            "fact", zh
                                    ? "偏好通过电子邮件（Email）接收订单与退款状态通知"
                                    : "Prefers email updates for order and refund notifications",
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
                                "reason", zh
                                        ? "30 天质保期内主拉链制造缺陷：全额退款 $185.00 [return-refund-sop §Defect-Tier]"
                                        : "Manufacturing defect: broken main zipper within 30-day warranty [return-refund-sop §Defect-Tier]"
                        ))
                ), 320, 64);
            }
            ContentBlock.ToolResultBlock refundResult = findLastToolResult(turnMessages, "issue_refund");
            if (refundResult != null && !refundResult.isError()) {
                String msg = zh
                        ? "已依据 [return-refund-sop §Defect-Tier] 与 [references/return-tiers.md] 核验订单 **ORD-TP-7721**（$185.00 Alpine StormShell Jacket）：\n\n"
                        + "- **处理结果**：主管已批准 **100% 全额退款（$185.00）**，并附赠免运费退货面单（$0）。\n"
                        + "- **跨会话记忆**：已记住您偏好通过 **电子邮件（Email）** 接收后续通知。"
                        : "I've verified **ORD-TP-7721** ($185.00 Alpine StormShell Jacket) under [return-refund-sop §Defect-Tier] and [references/return-tiers.md].\n\n"
                        + "- **Outcome**: Supervisor approved a **100% full refund ($185.00)** with a prepaid return label ($0).\n"
                        + "- **Customer Memory**: Saved your preference for **email updates** across future sessions.";
                return textResponse(msg, onEvent, 410, 72);
            }
            String rejectMsg = refundResult != null ? refundResult.plainText() : (zh ? "主管拒绝了退款" : "Supervisor rejected the refund");
            String msg = zh
                    ? "我已按 [return-refund-sop §Defect-Tier] 和 [references/return-tiers.md] 审核订单 **ORD-TP-7721**，并记录了您的邮件通知偏好。但主管未批准 `issue_refund`（" + rejectMsg + "）。"
                    : "I reviewed **ORD-TP-7721** under [return-refund-sop §Defect-Tier] and [references/return-tiers.md], and noted your email update preference. "
                    + "However, the supervisor did not approve `issue_refund` (" + rejectMsg + ").";
            return textResponse(msg, onEvent, 390, 62);
        }

        if (isMemoryRecall && !remembered.isEmpty()) {
            StringBuilder sb = new StringBuilder(zh
                    ? "根据您在 **TrailPeak** 跨会话保存的客户档案记录：\n\n"
                    : "Based on your saved **TrailPeak** customer profile from earlier sessions:\n\n");
            for (String fact : remembered) {
                sb.append("- ").append(fact).append('\n');
            }
            sb.append(zh
                    ? "\n我会继续按照您记录的偏好发送所有订单和退货通知。"
                    : "\nI'll send all order and return updates via your recorded preference.");
            return textResponse(sb.toString(), onEvent, 175, 48);
        }

        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_kb", Map.of("query", prompt)),
                    toolCall("lookup_order", Map.of("orderOrInvoiceId", "ORD-TP-7721"))
            ), 180, 38);
        }
        String extra = remembered.isEmpty() ? "" : (zh
                ? "\n\n档案中已记住的偏好：" + String.join("；", remembered) + "。"
                : "\n\nRemembered preferences on file: " + String.join("; ", remembered) + ".");
        String msg = zh
                ? "已核查您的 TrailPeak 账户及知识库（[KB-TP-201]）。订单 **ORD-TP-7721**（$185.00）仍在 30 天质保期内。" + extra
                : "I checked your TrailPeak account and knowledge base ([KB-TP-201]). Order **ORD-TP-7721** ($185.00) is within the 30-day warranty window." + extra;
        return textResponse(msg, onEvent, 240, 44);
    }

    private ChatResponse handleNimbusCloud(
            String prompt,
            List<Message> turnMessages,
            int toolMessageCount,
            List<String> remembered,
            boolean zh,
            Consumer<StreamEvent> onEvent
    ) {
        boolean isSlaCredit = prompt.contains("sla") || prompt.contains("credit")
                || prompt.contains("outage")
                || prompt.contains("赔付") || prompt.contains("补偿") || prompt.contains("故障")
                || prompt.contains("中断") || prompt.contains("宕机");
        boolean isEscalation = prompt.contains("escalate") || prompt.contains("latency")
                || prompt.contains("升级") || prompt.contains("延迟") || prompt.contains("工单");
        boolean isMemoryRecall = prompt.contains("remember") || prompt.contains("preference")
                || prompt.contains("account") || prompt.contains("file") || prompt.contains("tier")
                || prompt.contains("记住") || prompt.contains("偏好") || prompt.contains("账号")
                || prompt.contains("账户") || prompt.contains("等级") || prompt.contains("信息");

        if (isSlaCredit) {
            if (toolMessageCount == 0) {
                List<ContentBlock.ToolCallBlock> calls = new ArrayList<>();
                calls.add(toolCall("load_skill", Map.of("name", "billing-credit-sop")));
                calls.add(toolCall("lookup_order", Map.of("orderOrInvoiceId", "INV-9042")));
                if (prompt.contains("enterprise") || prompt.contains("tier") || prompt.contains("note")
                        || prompt.contains("企业") || prompt.contains("等级") || prompt.contains("备注")) {
                    calls.add(toolCall("remember_customer_fact", Map.of(
                            "fact", zh
                                    ? "客户等级：企业级（Enterprise），享有优先 SLA 信用抵扣审批"
                                    : "Account tier: Enterprise (priority SLA credit handling)",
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
                                "reason", zh
                                        ? "EU-West 故障 INC-441 持续 3 小时，对 $240.00 账单符合 25% SLA 赔付标准 [billing-credit-sop §SLA-Tier]"
                                        : "3-hour EU-West outage INC-441 qualifies for 25% SLA credit on $240.00 [billing-credit-sop §SLA-Tier]"
                        ))
                ), 330, 66);
            }
            ContentBlock.ToolResultBlock creditResult = findLastToolResult(turnMessages, "grant_account_credit");
            if (creditResult != null && !creditResult.isError()) {
                String msg = zh
                        ? "已依据 [billing-credit-sop §SLA-Tier] 与 [references/sla-credits.md] 核对账单 **INV-9042**（$240.00）及故障 **INC-441**（3 小时）：\n\n"
                        + "- **处理结果**：主管已批准 **25% SLA 账单抵扣（$60.00）**。\n"
                        + "- **跨会话记忆**：已保存您的 **企业级（Enterprise）** 账户画像，后续新建会话仍将生效。"
                        : "Verified **INV-9042** ($240.00) against outage **INC-441** (3 hours) per [billing-credit-sop §SLA-Tier] and [references/sla-credits.md].\n\n"
                        + "- **Outcome**: Supervisor approved a **25% SLA credit ($60.00)**.\n"
                        + "- **Customer Memory**: Saved your **Enterprise tier** profile for future sessions.";
                return textResponse(msg, onEvent, 420, 74);
            }
            String rejectMsg = creditResult != null ? creditResult.plainText() : (zh ? "主管拒绝了赔付申请" : "Supervisor declined the credit");
            String msg = zh
                    ? "已按 [billing-credit-sop §SLA-Tier] 和 [references/sla-credits.md] 评估账单 **INV-9042**，并记录了您的企业级账户等级。但主管未批准该笔抵扣（" + rejectMsg + "）。"
                    : "Evaluated **INV-9042** under [billing-credit-sop §SLA-Tier] and [references/sla-credits.md], and recorded your Enterprise tier. "
                    + "Supervisor review did not approve the credit (" + rejectMsg + ").";
            return textResponse(msg, onEvent, 395, 62);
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
                                "ticketSummary", zh
                                        ? "企业客户反馈 EU-West API 网关延迟飙升"
                                        : "EU-West API gateway latency spike reported by Enterprise customer",
                                "severity", "P2"
                        ))
                ), 280, 52);
            }
            ContentBlock.ToolResultBlock escResult = findLastToolResult(turnMessages, "escalate_to_human");
            boolean ok = escResult != null && !escResult.isError();
            String msg = ok
                    ? (zh ? "已依据 [escalation-triage-sop] 与 [references/severity-matrix.md] 作为 **P2** 事件升级至平台值班工程师。"
                    : "Escalated to Platform On-Call as **P2** per [escalation-triage-sop] and [references/severity-matrix.md].")
                    : (zh ? "升级请求被主管拦截（" + (escResult != null ? escResult.plainText() : "已拒绝") + "）。"
                    : "Escalation was held by supervisor (" + (escResult != null ? escResult.plainText() : "rejected") + ").");
            return textResponse(msg, onEvent, 340, 46);
        }

        if (isMemoryRecall && !remembered.isEmpty()) {
            StringBuilder sb = new StringBuilder(zh
                    ? "以下是我在跨会话中为您保存的 **NimbusCloud** 账户信息与偏好：\n\n"
                    : "Here is what I remember for your **NimbusCloud** account across sessions:\n\n");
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
        String extra = remembered.isEmpty() ? "" : (zh
                ? "\n\n已保存的账户备注：" + String.join("；", remembered) + "。"
                : "\n\nSaved account notes: " + String.join("; ", remembered) + ".");
        String msg = zh
                ? "已核查 **NimbusCloud** 账单 **INV-9042**（$240.00）及知识库 [KB-NC-101]。" + extra
                : "Checked **NimbusCloud** invoice **INV-9042** ($240.00) and [KB-NC-101]." + extra;
        return textResponse(msg, onEvent, 240, 42);
    }

    private ChatResponse handleTriage(ChatRequest request, boolean zh, Consumer<StreamEvent> onEvent) {
        String prompt = request.messages().isEmpty() ? "" : request.messages().get(request.messages().size() - 1).plainText().toLowerCase(Locale.ROOT);
        TicketTriage triage;
        if (TenantFixture.TRAIL_PEAK.equals(tenantId)) {
            boolean isRefund = prompt.contains("refund") || prompt.contains("zipper") || prompt.contains("jacket")
                    || prompt.contains("退款") || prompt.contains("退货") || prompt.contains("拉链") || prompt.contains("冲锋衣");
            String rec = isRefund
                    ? (zh ? "批准对 ORD-TP-7721（拉链制造缺陷）全额退款 $185.00，并通过邮件发送预付退货面单。"
                    : "Approve $185.00 full refund for ORD-TP-7721 (broken zipper defect) and send prepaid label via email.")
                    : (zh ? "同步当前订单物流状态并确认客户通知偏好。"
                    : "Provide current order status and confirm communication preference.");
            triage = new TicketTriage(
                    isRefund ? "DEFECTIVE_RETURN" : "ORDER_SUPPORT",
                    isRefund ? "P2" : "P3",
                    isRefund ? "FRUSTRATED" : "NEUTRAL",
                    0.96,
                    List.of("return-refund-sop §Defect-Tier", "references/return-tiers.md"),
                    isRefund,
                    rec
            );
        } else {
            boolean isOutage = prompt.contains("outage") || prompt.contains("sla") || prompt.contains("inv-9042") || prompt.contains("credit")
                    || prompt.contains("故障") || prompt.contains("中断") || prompt.contains("赔付") || prompt.contains("补偿");
            String rec = isOutage
                    ? (zh ? "为企业级账户批准 $60.00 SLA 抵扣（对 $240.00 账单 INV-9042 因 3 小时故障 INC-441 赔付 25%）。"
                    : "Approve $60.00 SLA credit (25% on $240.00 INV-9042 for 3h outage INC-441) for Enterprise account.")
                    : (zh ? "将 P2 区域性延迟告警工单升级至平台值班工程师。"
                    : "Escalate P2 regional latency report to Platform On-Call.");
            triage = new TicketTriage(
                    isOutage ? "BILLING_SLA_CREDIT" : "TECHNICAL_ESCALATION",
                    "P2",
                    isOutage ? "CONCERNED" : "URGENT",
                    0.95,
                    isOutage
                            ? List.of("billing-credit-sop §SLA-Tier", "references/sla-credits.md")
                            : List.of("escalation-triage-sop", "references/severity-matrix.md"),
                    true,
                    rec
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

    private static boolean isChineseContext(List<Message> messages) {
        if ("zh".equalsIgnoreCase(DemoProviderFactory.currentLanguage())) {
            return true;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.UserMessage um && containsHan(um.plainText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsHan(String text) {
        return text != null && text.codePoints()
                .anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }
}
