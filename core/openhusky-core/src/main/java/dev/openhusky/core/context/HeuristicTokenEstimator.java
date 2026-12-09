package dev.openhusky.core.context;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ToolSpec;

import java.util.List;
import java.util.Locale;

/**
 * Zero-dependency, single-pass, script-aware heuristic {@link TokenEstimator}.
 *
 * <p>Uses fixed-point integer arithmetic (1/100 token units) over UTF-16 code units with zero
 * intermediate {@code byte[]} allocations:</p>
 * <ul>
 *   <li>ASCII letters, digits, whitespace: {@code 0.25} tokens/char (~4 chars/token)</li>
 *   <li>ASCII punctuation &amp; code/JSON symbols: {@code 0.40} tokens/char</li>
 *   <li>2-byte UTF-8 characters ({@code U+0080..U+07FF}): {@code 0.60} tokens/char</li>
 *   <li>CJK &amp; 3-byte UTF-8 characters ({@code >= U+0800}): {@code 1.25} tokens/char</li>
 *   <li>Surrogate pairs / emoji: {@code 2.00} tokens/code point</li>
 * </ul>
 *
 * <p>Multimodal {@link ContentBlock.ImageBlock} instances (both top-level and nested inside
 * {@link ContentBlock.ToolResultBlock#content()}) are counted at a fixed {@link #tokensPerImage()}
 * cost (default {@value #DEFAULT_IMAGE_TOKENS}) without ever scanning {@code base64Data}.</p>
 */
public final class HeuristicTokenEstimator implements TokenEstimator {

    public static final int DEFAULT_IMAGE_TOKENS = 1_200;
    public static final int DEFAULT_DOCUMENT_TOKENS = 2_000;
    public static final int MESSAGE_OVERHEAD_TOKENS = 4;
    public static final int REQUEST_PRIMING_TOKENS = 3;
    public static final int TOOL_SCHEMA_OVERHEAD_TOKENS = 24;

    public static final HeuristicTokenEstimator DEFAULT =
            new HeuristicTokenEstimator(DEFAULT_IMAGE_TOKENS, DEFAULT_DOCUMENT_TOKENS);

    private static final long ASCII_ALNUM_WS_UNITS = 25L;
    private static final long ASCII_SYMBOL_UNITS = 40L;
    private static final long TWO_BYTE_UTF8_UNITS = 60L;
    private static final long THREE_BYTE_CJK_UNITS = 125L;
    private static final long SURROGATE_PAIR_UNITS = 200L;
    private static final long LONE_SURROGATE_UNITS = 100L;

    private final int tokensPerImage;
    private final int tokensPerDocument;

    public HeuristicTokenEstimator(int tokensPerImage) {
        this(tokensPerImage, DEFAULT_DOCUMENT_TOKENS);
    }

    public HeuristicTokenEstimator(int tokensPerImage, int tokensPerDocument) {
        if (tokensPerImage < 0) {
            throw new IllegalArgumentException("tokensPerImage must be >= 0: " + tokensPerImage);
        }
        if (tokensPerDocument < 0) {
            throw new IllegalArgumentException("tokensPerDocument must be >= 0: " + tokensPerDocument);
        }
        this.tokensPerImage = tokensPerImage;
        this.tokensPerDocument = tokensPerDocument;
    }

    public int tokensPerImage() {
        return tokensPerImage;
    }

    public int tokensPerDocument() {
        return tokensPerDocument;
    }

    @Override
    public int estimateText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long units = 0L;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                units += SURROGATE_PAIR_UNITS;
                if (i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                    i++;
                }
            } else if (Character.isLowSurrogate(c)) {
                units += LONE_SURROGATE_UNITS;
            } else if (c < 0x80) {
                if ((c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c <= ' ') {
                    units += ASCII_ALNUM_WS_UNITS;
                } else {
                    units += ASCII_SYMBOL_UNITS;
                }
            } else if (c < 0x800) {
                units += TWO_BYTE_UTF8_UNITS;
            } else {
                units += THREE_BYTE_CJK_UNITS;
            }
        }
        return clampToInt((units + 99L) / 100L);
    }

    @Override
    public int estimateMessage(Message message) {
        if (message == null) {
            return 0;
        }
        long total = MESSAGE_OVERHEAD_TOKENS;
        for (ContentBlock block : message.content()) {
            total += estimateBlock(block);
        }
        return clampToInt(total);
    }

    @Override
    public int estimateTools(List<ToolSpec> tools) {
        if (tools == null || tools.isEmpty()) {
            return 0;
        }
        long total = 0L;
        for (ToolSpec tool : tools) {
            if (tool == null) {
                continue;
            }
            total += TOOL_SCHEMA_OVERHEAD_TOKENS;
            total += estimateText(tool.name());
            total += estimateText(tool.description());
            total += estimateText(tool.inputSchema().toString());
        }
        return clampToInt(total);
    }

    private long estimateBlock(ContentBlock block) {
        if (block == null) {
            return 0L;
        }
        if (block instanceof ContentBlock.TextBlock tb) {
            return estimateText(tb.text());
        } else if (block instanceof ContentBlock.ThinkingBlock th) {
            return estimateText(th.thinking());
        } else if (block instanceof ContentBlock.ImageBlock) {
            return tokensPerImage;
        } else if (block instanceof ContentBlock.DocumentBlock doc) {
            return estimateDocument(doc);
        } else if (block instanceof ContentBlock.ToolCallBlock tc) {
            return (long) estimateText(tc.id())
                    + estimateText(tc.name())
                    + estimateText(tc.argumentsJson());
        } else if (block instanceof ContentBlock.ToolResultBlock tr) {
            long nested = (long) estimateText(tr.toolCallId()) + estimateText(tr.toolName());
            for (ContentBlock child : tr.content()) {
                nested += estimateBlock(child);
            }
            return nested;
        } else {
            throw new IllegalStateException("Unhandled ContentBlock: " + block);
        }
    }

    private long estimateDocument(ContentBlock.DocumentBlock doc) {
        if (doc.base64Data() != null) {
            long decodedBytes = (doc.base64Data().length() * 3L) / 4L;
            if (doc.mediaType() != null && doc.mediaType().toLowerCase(Locale.ROOT).startsWith("text/")) {
                return Math.max(1L, decodedBytes / 4L);
            }
            return Math.max(tokensPerDocument, Math.min(100_000L, decodedBytes / 40L));
        }
        return tokensPerDocument;
    }

    private static int clampToInt(long value) {
        if (value <= 0L) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, value);
    }
}
