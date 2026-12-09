package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.Message;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Zero-dependency O(n) multi-keyword blocklist guardrail powered by a pure-Java Aho-Corasick
 * automaton, implementing both {@link InputGuardrail} ({@link ExecutionMode#BLOCKING}) and
 * {@link OutputStreamGuardrail}.
 *
 * <p>Streaming output inspection uses active-trie-depth holdback: benign text ({@code node.depth == 0})
 * flushes immediately with zero buffering latency, while active keyword prefixes hold strictly the
 * trailing {@code node.depth} characters so split chunks (e.g. {@code "se" + "cr" + "et"}) are caught
 * before any character of the blocked keyword leaks to the client.</p>
 */
public final class KeywordBlocklistGuardrail implements InputGuardrail, OutputStreamGuardrail {

    public enum Mode {
        BLOCK,
        MASK
    }

    private static final class AcNode {
        final Map<Character, Integer> children = new HashMap<>(4);
        int fail;
        int depth;
        int matchLength;
        String matchedKeyword;

        AcNode(int depth) {
            this.depth = depth;
        }
    }

    private final String name;
    private final Mode mode;
    private final boolean caseSensitive;
    private final boolean scanThinking;
    private final String maskText;
    private final String fallbackMessage;
    private final String replacementText;
    private final HistoryPolicy historyPolicy;
    private final boolean retractPreviousOnBlock;
    private final AcNode[] nodes;
    private final boolean empty;

    private KeywordBlocklistGuardrail(Builder builder) {
        this.name = builder.name;
        this.mode = builder.mode;
        this.caseSensitive = builder.caseSensitive;
        this.scanThinking = builder.scanThinking;
        this.maskText = builder.maskText;
        this.fallbackMessage = builder.fallbackMessage;
        this.replacementText = builder.replacementText;
        this.historyPolicy = builder.historyPolicy;
        this.retractPreviousOnBlock = builder.retractPreviousOnBlock;
        this.nodes = buildAutomaton(builder.keywords, this.caseSensitive);
        this.empty = this.nodes.length <= 1;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public ExecutionMode executionMode() {
        return ExecutionMode.BLOCKING;
    }

    @Override
    public Result evaluate(InputGuardrail.Context context) {
        Objects.requireNonNull(context, "context");
        if (empty) {
            return Result.allow();
        }
        if (mode == Mode.BLOCK) {
            String hit = findFirstMatch(context.plainText());
            if (hit != null) {
                return Result.block(
                        "KEYWORD_BLOCKED",
                        "Matched blocked keyword",
                        fallbackMessage,
                        historyPolicy
                );
            }
            return Result.allow();
        }
        Message.UserMessage masked = InputGuardrail.mapTextBlocks(context.message(), this::maskText);
        if (masked == context.message()) {
            return Result.allow();
        }
        return Result.modify(masked, "KEYWORD_MASKED", "Masked blocked keywords in user input");
    }

    @Override
    public Session openSession(OutputStreamGuardrail.Context context) {
        Objects.requireNonNull(context, "context");
        return new AcStreamingSession();
    }

    /** Returns the first matched keyword in {@code text}, or {@code null} if none matched. */
    public String findFirstMatch(String text) {
        if (empty || text == null || text.isEmpty()) {
            return null;
        }
        int node = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = normalize(text.charAt(i));
            node = transition(node, c);
            if (nodes[node].matchLength > 0) {
                return nodes[node].matchedKeyword;
            }
        }
        return null;
    }

    /** Replaces all matched keywords in {@code text} with {@code maskText}. */
    public String maskText(String text) {
        if (empty || text == null || text.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        StringBuilder buf = new StringBuilder();
        int node = 0;
        boolean changed = false;
        for (int i = 0; i < text.length(); i++) {
            char raw = text.charAt(i);
            buf.append(raw);
            node = transition(node, normalize(raw));
            int matchLen = nodes[node].matchLength;
            if (matchLen > 0) {
                int matchStart = buf.length() - matchLen;
                if (matchStart > 0) {
                    out.append(buf, 0, matchStart);
                }
                out.append(maskText);
                buf.setLength(0);
                node = 0;
                changed = true;
            } else {
                int safeLen = buf.length() - nodes[node].depth;
                if (safeLen > 0) {
                    out.append(buf, 0, safeLen);
                    buf.delete(0, safeLen);
                }
            }
        }
        if (!changed) {
            return text;
        }
        if (buf.length() > 0) {
            out.append(buf);
        }
        return out.toString();
    }

    private char normalize(char c) {
        return caseSensitive ? c : Character.toLowerCase(c);
    }

    private int transition(int currentNode, char c) {
        int node = currentNode;
        while (node != 0 && !nodes[node].children.containsKey(c)) {
            node = nodes[node].fail;
        }
        Integer next = nodes[node].children.get(c);
        return next != null ? next : 0;
    }

    private static AcNode[] buildAutomaton(List<String> keywords, boolean caseSensitive) {
        List<AcNode> list = new ArrayList<>();
        list.add(new AcNode(0)); // root = 0

        for (String raw : keywords) {
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            int current = 0;
            for (int i = 0; i < raw.length(); i++) {
                char c = caseSensitive ? raw.charAt(i) : Character.toLowerCase(raw.charAt(i));
                Integer next = list.get(current).children.get(c);
                if (next == null) {
                    int newIdx = list.size();
                    list.add(new AcNode(list.get(current).depth + 1));
                    list.get(current).children.put(c, newIdx);
                    current = newIdx;
                } else {
                    current = next;
                }
            }
            AcNode terminal = list.get(current);
            if (raw.length() > terminal.matchLength) {
                terminal.matchLength = raw.length();
                terminal.matchedKeyword = raw;
            }
        }

        // BFS to build failure links and propagate output links
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int child : list.get(0).children.values()) {
            list.get(child).fail = 0;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            int u = queue.poll();
            AcNode uNode = list.get(u);
            for (Map.Entry<Character, Integer> entry : uNode.children.entrySet()) {
                char ch = entry.getKey();
                int v = entry.getValue();
                int f = uNode.fail;
                while (f != 0 && !list.get(f).children.containsKey(ch)) {
                    f = list.get(f).fail;
                }
                int failTarget = list.get(f).children.getOrDefault(ch, 0);
                AcNode vNode = list.get(v);
                vNode.fail = failTarget;
                AcNode failNode = list.get(failTarget);
                if (failNode.matchLength > vNode.matchLength) {
                    vNode.matchLength = failNode.matchLength;
                    vNode.matchedKeyword = failNode.matchedKeyword;
                }
                queue.add(v);
            }
        }

        return list.toArray(new AcNode[0]);
    }

    private final class AcStreamingSession implements Session {
        private final StringBuilder textBuf = new StringBuilder();
        private final StringBuilder thinkingBuf = new StringBuilder();
        private int textNode;
        private int thinkingNode;

        @Override
        public ChunkAction onChunk(Channel channel, String delta) {
            if (delta == null || delta.isEmpty()) {
                return ChunkAction.hold();
            }
            if (empty || (channel == Channel.THINKING && !scanThinking)) {
                return ChunkAction.emit(delta);
            }

            StringBuilder buf = channel == Channel.THINKING ? thinkingBuf : textBuf;
            int node = channel == Channel.THINKING ? thinkingNode : textNode;
            StringBuilder out = new StringBuilder(delta.length());

            for (int i = 0; i < delta.length(); i++) {
                char raw = delta.charAt(i);
                buf.append(raw);
                node = transition(node, normalize(raw));
                int matchLen = nodes[node].matchLength;
                if (matchLen > 0) {
                    if (mode == Mode.BLOCK) {
                        buf.setLength(0);
                        setNode(channel, 0);
                        return ChunkAction.block(
                                "KEYWORD_BLOCKED",
                                "Matched blocked keyword",
                                replacementText,
                                retractPreviousOnBlock
                        );
                    }
                    // Mode.MASK
                    int matchStart = buf.length() - matchLen;
                    if (matchStart > 0) {
                        out.append(buf, 0, matchStart);
                    }
                    out.append(maskText);
                    buf.setLength(0);
                    node = 0;
                } else {
                    int safeLen = buf.length() - nodes[node].depth;
                    if (safeLen > 0) {
                        out.append(buf, 0, safeLen);
                        buf.delete(0, safeLen);
                    }
                }
            }
            setNode(channel, node);
            return out.length() > 0 ? ChunkAction.emit(out.toString()) : ChunkAction.hold();
        }

        @Override
        public FinalAction onComplete(Channel channel) {
            if (empty || (channel == Channel.THINKING && !scanThinking)) {
                return FinalAction.pass();
            }
            StringBuilder buf = channel == Channel.THINKING ? thinkingBuf : textBuf;
            if (buf.length() == 0) {
                return FinalAction.pass();
            }
            String tail = buf.toString();
            buf.setLength(0);
            setNode(channel, 0);
            return FinalAction.pass(tail);
        }

        private void setNode(Channel channel, int node) {
            if (channel == Channel.THINKING) {
                thinkingNode = node;
            } else {
                textNode = node;
            }
        }
    }

    public static final class Builder {
        private String name = "KeywordBlocklistGuardrail";
        private Mode mode = Mode.BLOCK;
        private boolean caseSensitive = false;
        private boolean scanThinking = false;
        private String maskText = "***";
        private String fallbackMessage = "Your request contains restricted terms and cannot be processed.";
        private String replacementText = "The response was blocked due to restricted content.";
        private HistoryPolicy historyPolicy = HistoryPolicy.OMIT;
        private boolean retractPreviousOnBlock = false;
        private final List<String> keywords = new ArrayList<>();

        private Builder() {}

        public Builder name(String name) {
            if (name != null && !name.isBlank()) {
                this.name = name.trim();
            }
            return this;
        }

        public Builder keyword(String keyword) {
            if (keyword != null && !keyword.isEmpty()) {
                this.keywords.add(keyword);
            }
            return this;
        }

        public Builder keywords(String... keywords) {
            if (keywords != null) {
                for (String kw : keywords) {
                    keyword(kw);
                }
            }
            return this;
        }

        public Builder keywords(Collection<String> keywords) {
            if (keywords != null) {
                for (String kw : keywords) {
                    keyword(kw);
                }
            }
            return this;
        }

        public Builder mode(Mode mode) {
            this.mode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder caseSensitive(boolean caseSensitive) {
            this.caseSensitive = caseSensitive;
            return this;
        }

        public Builder scanThinking(boolean scanThinking) {
            this.scanThinking = scanThinking;
            return this;
        }

        public Builder maskText(String maskText) {
            this.maskText = maskText != null ? maskText : "***";
            return this;
        }

        public Builder fallbackMessage(String fallbackMessage) {
            this.fallbackMessage = fallbackMessage != null ? fallbackMessage : "";
            return this;
        }

        public Builder replacementText(String replacementText) {
            this.replacementText = replacementText != null ? replacementText : "";
            return this;
        }

        public Builder historyPolicy(HistoryPolicy historyPolicy) {
            this.historyPolicy = historyPolicy != null ? historyPolicy : HistoryPolicy.OMIT;
            return this;
        }

        public Builder retractPreviousOnBlock(boolean retractPreviousOnBlock) {
            this.retractPreviousOnBlock = retractPreviousOnBlock;
            return this;
        }

        public KeywordBlocklistGuardrail build() {
            return new KeywordBlocklistGuardrail(this);
        }
    }
}
