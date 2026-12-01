package dev.openhusky.examples.shop;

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
import dev.openhusky.examples.shop.ShopDomain.ComparisonRow;
import dev.openhusky.examples.shop.ShopDomain.Product;
import dev.openhusky.examples.shop.ShopDomain.ProductComparison;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless, deterministic offline {@link LlmProvider} for Demo 1 (HuskyGear Shop Copilot).
 * Supports parallel tool discovery, mid-run steering pivots, HITL checkout flows, and structured comparisons.
 */
public final class ScriptedShopLlmProvider implements LlmProvider {

    private static final Pattern SKU_PATTERN = Pattern.compile("HG-[A-Z]+-[A-Z0-9]+");

    private final ModelSpec model;
    private final ShopStoreService store;

    public ScriptedShopLlmProvider(ModelSpec model, ShopStoreService store) {
        this.model = model;
        this.store = store;
    }

    @Override
    public String id() {
        return "scripted-shop";
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        signal.throwIfAborted();
        boolean zh = isChineseContext(request.messages());
        if (request.responseFormat() != null) {
            return handleStructuredComparison(request, zh, onEvent);
        }

        List<Message> turnMessages = currentTurnMessages(request.messages());
        String userPrompt = firstUserText(turnMessages).toLowerCase(Locale.ROOT);
        List<Message.UserMessage> steeringMsgs = steeringMessages(turnMessages);
        int toolMessageCount = countToolMessages(turnMessages);

        if (!steeringMsgs.isEmpty()) {
            return handleSteeredFlow(turnMessages, steeringMsgs, zh, onEvent);
        }
        if (isCheckoutPrompt(userPrompt)) {
            return handleCheckoutFlow(turnMessages, toolMessageCount, zh, onEvent);
        }
        if (isComparePrompt(userPrompt)) {
            return handleCompareChatFlow(toolMessageCount, zh, onEvent);
        }
        return handleDiscoveryFlow(userPrompt, toolMessageCount, zh, onEvent);
    }

    private ChatResponse handleStructuredComparison(ChatRequest request, boolean zh, Consumer<StreamEvent> onEvent) {
        String prompt = request.messages().isEmpty() ? "" : request.messages().get(request.messages().size() - 1).plainText();
        List<String> skus = new ArrayList<>();
        Matcher matcher = SKU_PATTERN.matcher(prompt.toUpperCase(Locale.ROOT));
        while (matcher.find()) {
            String sku = matcher.group();
            if (!skus.contains(sku)) {
                skus.add(sku);
            }
        }
        if (skus.size() < 2) {
            skus = List.of("HG-AUD-PULSE", "HG-AUD-STUDIO");
        }
        List<ComparisonRow> rows = new ArrayList<>();
        Product winner = null;
        for (String sku : skus) {
            Product p = store.findProduct(sku).orElse(null);
            if (p == null) {
                continue;
            }
            if (winner == null || p.rating() > winner.rating()
                    || (p.rating() == winner.rating() && p.price() < winner.price())) {
                winner = p;
            }
            String tradeoff = zh
                    ? (p.price() >= 200 ? "前期预算相对较高" : "轻量便携套装取向")
                    : (p.price() >= 200 ? "Higher upfront cost" : "Compact accessory bundle");
            rows.add(new ComparisonRow(
                    p.sku(),
                    p.title(),
                    p.price(),
                    p.rating(),
                    p.specs(),
                    tradeoff,
                    p.badge() + " · " + p.category()
            ));
        }
        String winnerSku = winner != null ? winner.sku() : skus.get(0);
        String winnerReason;
        if (winner != null) {
            winnerReason = zh
                    ? winner.title() + " 以 $" + String.format("%.2f", winner.price())
                    + " 的价格与 " + winner.rating() + "★ 评分（" + winner.reviewCount() + " 条已验证评价）综合领先。"
                    : winner.title() + " leads at $" + String.format("%.2f", winner.price())
                    + " with a " + winner.rating() + "★ rating across " + winner.reviewCount() + " verified reviews.";
        } else {
            winnerReason = zh ? "综合评分与性价比领先。" : "Top overall rating and value.";
        }
        String summary = zh
                ? "针对 " + rows.size() + " 款 HuskyGear 严选商品的规格与性价比结构化对比。"
                : "Side-by-side specification and value breakdown across " + rows.size() + " HuskyGear picks.";
        ProductComparison comparison = new ProductComparison(
                summary,
                rows.stream().map(ComparisonRow::sku).toList(),
                rows,
                winnerSku,
                winnerReason
        );
        try {
            String json = HttpJsonSupport.mapper().writeValueAsString(comparison);
            return textResponse(json, onEvent, 210, 95);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize ProductComparison", ex);
        }
    }

    private ChatResponse handleSteeredFlow(
            List<Message> turnMessages,
            List<Message.UserMessage> steeringMsgs,
            boolean zh,
            Consumer<StreamEvent> onEvent
    ) {
        String steeredText = steeringMsgs.get(steeringMsgs.size() - 1).plainText();
        boolean alreadyResearchedUnder200 = hasToolCallNamed(turnMessages, "highlight_products")
                && hasToolArgContaining(turnMessages, "200");
        if (!alreadyResearchedUnder200) {
            return toolResponse(List.of(
                    toolCall("search_catalog", Map.of("category", "Running", "maxPrice", 200)),
                    toolCall("highlight_products", Map.of(
                            "skus", List.of("HG-RUN-PACE", "HG-RUN-TRAIL"),
                            "reason", zh
                                    ? "已按您的纠偏缩小至 $200 以内 — Strider Pace Pro ($189) 性价比最佳"
                                    : "Steered budget under $200 — Strider Pace Pro ($189) is top value"
                    ))
            ), 240, 48);
        }
        String reply = zh
                ? "收到 — 已根据您的实时纠偏（“" + steeredText + "”）立即调整推荐：\n\n"
                + "- **Strider Pace Pro (`HG-RUN-PACE`)** — **$189.00** · 4.8★（312 条评价）· 库存 14 件。"
                + "PEBAX 氮气中底，$200 以内综合性价比 #1。\n"
                + "- **TerraGrip Trail X (`HG-RUN-TRAIL`)** — **$165.00** · 4.6★（176 条评价）· 库存 19 件。"
                + "如需兼顾湿滑越野路面，这款防滑表现出色。\n\n"
                + "两款均已在商城高亮标出。需要我把 **Strider Pace Pro** 加入购物车吗？"
                : "Got it — pivoting immediately on your steering (\"" + steeredText + "\"):\n\n"
                + "- **Strider Pace Pro (`HG-RUN-PACE`)** — **$189.00** · 4.8★ (312 reviews) · 14 in stock. "
                + "Our #1 pick under $200 with PEBAX midsole foam.\n"
                + "- **TerraGrip Trail X (`HG-RUN-TRAIL`)** — **$165.00** · 4.6★ (176 reviews) · 19 in stock. "
                + "Great if you also hit wet trails.\n\n"
                + "Both are now highlighted on the storefront. Want me to add **Strider Pace Pro** to your cart?";
        return textResponse(reply, onEvent, 290, 74);
    }

    private ChatResponse handleCheckoutFlow(
            List<Message> turnMessages,
            int toolMessageCount,
            boolean zh,
            Consumer<StreamEvent> onEvent
    ) {
        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_catalog", Map.of("category", "Running", "maxPrice", 250)),
                    toolCall("get_product_reviews", Map.of("sku", "HG-RUN-PACE")),
                    toolCall("check_inventory", Map.of("sku", "HG-RUN-PACE"))
            ), 190, 44);
        }
        if (toolMessageCount == 1) {
            return toolResponse(List.of(
                    toolCall("highlight_products", Map.of(
                            "skus", List.of("HG-RUN-PACE"),
                            "reason", zh
                                    ? "$250 以内高性价比首选 ($189.00 · 4.8★)"
                                    : "Best value pick under $250 ($189.00 · 4.8★)"
                    )),
                    toolCall("add_to_cart", Map.of("sku", "HG-RUN-PACE", "quantity", 1)),
                    toolCall("place_order", Map.of(
                            "shippingAddress", "742 Evergreen Way, Seattle, WA 98101",
                            "note", zh ? "导购助手极速下单" : "Copilot express checkout"
                    ))
            ), 270, 56);
        }
        ContentBlock.ToolResultBlock orderResult = findLastToolResult(turnMessages, "place_order");
        if (orderResult != null && !orderResult.isError()) {
            String msg = zh
                    ? "下单已获人工审批并完成！" + orderResult.plainText()
                    + "。您的 **Strider Pace Pro (`HG-RUN-PACE`)** 已确认，可在 **订单 (Orders)** 中查看。"
                    : "Checkout approved and complete! " + orderResult.plainText()
                    + ". Your **Strider Pace Pro (`HG-RUN-PACE`)** is confirmed and tracked under **Orders**.";
            return textResponse(msg, onEvent, 330, 46);
        }
        String reason = orderResult != null ? orderResult.plainText() : (zh ? "订单未获批准" : "Order was not approved");
        String msg = zh
                ? "结账已暂停 / 取消（" + reason + "）。您的 **Strider Pace Pro (`HG-RUN-PACE`)** 已安全保留在购物车中，随时可继续下单。"
                : "Checkout paused / cancelled (" + reason + "). Your **Strider Pace Pro (`HG-RUN-PACE`)** "
                + "remains safely in your cart whenever you're ready.";
        return textResponse(msg, onEvent, 320, 44);
    }

    private ChatResponse handleCompareChatFlow(int toolMessageCount, boolean zh, Consumer<StreamEvent> onEvent) {
        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_catalog", Map.of("category", "Audio")),
                    toolCall("get_product_reviews", Map.of("sku", "HG-AUD-PULSE")),
                    toolCall("get_product_reviews", Map.of("sku", "HG-AUD-STUDIO"))
            ), 185, 42);
        }
        if (toolMessageCount == 1) {
            return toolResponse(List.of(
                    toolCall("highlight_products", Map.of(
                            "skus", List.of("HG-AUD-PULSE", "HG-AUD-STUDIO"),
                            "reason", zh
                                    ? "已高亮两款热门影音耳机，方便横向对比"
                                    : "Top 2 Audio picks highlighted for side-by-side comparison"
                    ))
            ), 240, 36);
        }
        String reply = zh
                ? "已调取两款热门音频耳机的真实评价并在商城高亮：\n\n"
                + "1. **HuskyAudio Pulse ANC (`HG-AUD-PULSE`)** — **$199.00** · 4.8★（48 小时续航、-45dB 自适应降噪）\n"
                + "2. **AcousticPro Studio Buds (`HG-AUD-STUDIO`)** — **$149.00** · 4.7★（IPX5 运动防汗、6 麦通话降噪）\n\n"
                + "点击左侧的 **对比 (Compare)** 按钮即可生成结构化对比矩阵，也可勾选任意 2–3 款 SKU 重新对比。"
                : "I've pulled verified reviews and highlighted our top two Audio picks:\n\n"
                + "1. **HuskyAudio Pulse ANC (`HG-AUD-PULSE`)** — **$199.00** · 4.8★ (48h battery, -45dB adaptive ANC)\n"
                + "2. **AcousticPro Studio Buds (`HG-AUD-STUDIO`)** — **$149.00** · 4.7★ (IPX5 sweat-proof, 6-mic calls)\n\n"
                + "Check the **Structured Comparison Matrix** below or select any 2–3 SKUs to re-run a typed comparison.";
        return textResponse(reply, onEvent, 295, 68);
    }

    private ChatResponse handleDiscoveryFlow(String prompt, int toolMessageCount, boolean zh, Consumer<StreamEvent> onEvent) {
        String category = (prompt.contains("audio") || prompt.contains("headphone") || prompt.contains("earbud")
                || prompt.contains("音频") || prompt.contains("耳机") || prompt.contains("降噪"))
                ? "Audio"
                : ((prompt.contains("desk") || prompt.contains("keyboard") || prompt.contains("dock")
                || prompt.contains("桌面") || prompt.contains("键盘") || prompt.contains("扩展坞") || prompt.contains("灯"))
                ? "Desk Tech" : "Running");
        double maxPrice = prompt.contains("200") ? 200.0 : (prompt.contains("250") ? 250.0 : 300.0);
        String topSku = switch (category) {
            case "Audio" -> "HG-AUD-PULSE";
            case "Desk Tech" -> "HG-DSK-KEY80";
            default -> maxPrice <= 200.0 ? "HG-RUN-PACE" : "HG-RUN-CLOUD";
        };
        String altSku = switch (category) {
            case "Audio" -> "HG-AUD-STUDIO";
            case "Desk Tech" -> "HG-DSK-LAMP";
            default -> "HG-RUN-PACE";
        };

        if (toolMessageCount == 0) {
            return toolResponse(List.of(
                    toolCall("search_catalog", Map.of("category", category, "maxPrice", maxPrice)),
                    toolCall("get_product_reviews", Map.of("sku", topSku)),
                    toolCall("check_inventory", Map.of("sku", topSku))
            ), 180, 44);
        }
        if (toolMessageCount == 1) {
            List<String> picks = topSku.equals(altSku) ? List.of(topSku) : List.of(topSku, altSku);
            return toolResponse(List.of(
                    toolCall("highlight_products", Map.of(
                            "skus", picks,
                            "reason", zh
                                    ? "$" + Math.round(maxPrice) + " 以内 " + category + " 高分精选"
                                    : "Top " + category + " picks under $" + Math.round(maxPrice)
                    ))
            ), 250, 36);
        }
        Product primary = store.findProduct(topSku).orElseThrow();
        Product secondary = store.findProduct(altSku).orElse(primary);
        StringBuilder sb = new StringBuilder();
        if (zh) {
            sb.append("以下是 **$").append(Math.round(maxPrice)).append("** 以内的 **").append(category).append("** 热门精选：\n\n");
            sb.append("- **").append(primary.title()).append(" (`").append(primary.sku()).append("`)** — **$")
                    .append(String.format("%.2f", primary.price())).append("** · ").append(primary.rating())
                    .append("★（库存 ").append(primary.stock()).append(" 件）。").append(primary.specs()).append('\n');
            if (!secondary.sku().equals(primary.sku())) {
                sb.append("- **").append(secondary.title()).append(" (`").append(secondary.sku()).append("`)** — **$")
                        .append(String.format("%.2f", secondary.price())).append("** · ").append(secondary.rating())
                        .append("★（库存 ").append(secondary.stock()).append(" 件）。高性价比备选。\n");
            }
            sb.append("\n两款商品已在左侧商城高亮展示 — 您可以直接点击 **加入购物车**，或让我帮您发起人工审批下单。");
        } else {
            sb.append("Here are the top **").append(category).append("** matches under $").append(Math.round(maxPrice)).append(":\n\n");
            sb.append("- **").append(primary.title()).append(" (`").append(primary.sku()).append("`)** — **$")
                    .append(String.format("%.2f", primary.price())).append("** · ").append(primary.rating())
                    .append("★ (").append(primary.stock()).append(" in stock). ").append(primary.description()).append('\n');
            if (!secondary.sku().equals(primary.sku())) {
                sb.append("- **").append(secondary.title()).append(" (`").append(secondary.sku()).append("`)** — **$")
                        .append(String.format("%.2f", secondary.price())).append("** · ").append(secondary.rating())
                        .append("★ (").append(secondary.stock()).append(" in stock). Best value alternative.\n");
            }
            sb.append("\nBoth are highlighted on the storefront — click **Add to Cart** or ask me to check out anytime.");
        }
        return textResponse(sb.toString(), onEvent, 305, 72);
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
        List<ContentBlock> blocks = List.copyOf(calls);
        TokenUsage usage = new TokenUsage(inTokens, outTokens, 0, 0);
        return new ChatResponse(
                new Message.AssistantMessage(blocks, StopReason.TOOL_USE, usage, Map.of()),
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

    private static List<Message.UserMessage> steeringMessages(List<Message> turnMessages) {
        List<Message.UserMessage> result = new ArrayList<>();
        for (Message m : turnMessages) {
            if (m instanceof Message.UserMessage um && Boolean.TRUE.equals(um.metadata().get("steering"))) {
                result.add(um);
            }
        }
        return result;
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

    private static boolean isCheckoutPrompt(String prompt) {
        return prompt.contains("place order")
                || prompt.contains("place_order")
                || prompt.contains("checkout")
                || (prompt.contains("add") && prompt.contains("order"))
                || prompt.contains("下单")
                || prompt.contains("结算")
                || prompt.contains("加购")
                || prompt.contains("加入购物车")
                || prompt.contains("购买");
    }

    private static boolean isComparePrompt(String prompt) {
        return prompt.contains("compare") || prompt.contains("对比") || prompt.contains("比较");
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

    private static boolean hasToolCallNamed(List<Message> messages, String toolName) {
        for (Message m : messages) {
            if (m instanceof Message.AssistantMessage am) {
                for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                    if (toolName.equals(tc.name())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasToolArgContaining(List<Message> messages, String needle) {
        for (Message m : messages) {
            if (m instanceof Message.AssistantMessage am) {
                for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                    if (tc.argumentsJson() != null && tc.argumentsJson().contains(needle)) {
                        return true;
                    }
                }
            }
        }
        return false;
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
