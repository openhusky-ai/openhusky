package dev.openhusky.core.interceptor;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.core.tool.ToolResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Built-in {@link ToolInterceptor} that protects the context window from oversized tool text outputs
 * by spilling full text to disk (optional) and returning a bounded head+tail preview while preserving
 * non-text blocks such as {@link ContentBlock.ImageBlock} and {@link ContentBlock.DocumentBlock}.
 */
public final class OutputOffloadToolInterceptor implements ToolInterceptor {

    public static final int DEFAULT_MAX_INLINE_CHARS = 32_768;
    public static final int MIN_INLINE_CHARS = 256;

    private final int maxInlineChars;
    private final Path offloadDir;
    private final double headRatio;
    private final double tailRatio;

    private OutputOffloadToolInterceptor(Builder builder) {
        this.maxInlineChars = builder.maxInlineChars;
        this.offloadDir = builder.offloadDir != null ? builder.offloadDir.toAbsolutePath().normalize() : null;
        this.headRatio = builder.headRatio;
        this.tailRatio = builder.tailRatio;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static OutputOffloadToolInterceptor inMemory(int maxInlineChars) {
        return builder().maxInlineChars(maxInlineChars).build();
    }

    public static OutputOffloadToolInterceptor spillingTo(Path offloadDir, int maxInlineChars) {
        return builder().offloadDir(Objects.requireNonNull(offloadDir, "offloadDir"))
                .maxInlineChars(maxInlineChars)
                .build();
    }

    @Override
    public ToolResult intercept(Invocation invocation, Chain next) {
        ToolResult result = next.proceed(invocation);
        if (result == null) {
            return null;
        }

        String fullText = result.plainText();
        int originalChars = fullText.length();
        if (originalChars <= maxInlineChars) {
            return result;
        }

        Path spilledPath = null;
        if (offloadDir != null) {
            spilledPath = spillToDisk(
                    invocation.context().sessionId(),
                    invocation.context().toolCallId(),
                    fullText
            );
        }

        int headChars = Math.max(1, Math.min(originalChars, (int) Math.floor(maxInlineChars * headRatio)));
        int remaining = Math.max(0, originalChars - headChars);
        int tailChars = Math.min(remaining, Math.max(0, (int) Math.floor(maxInlineChars * tailRatio)));

        String head = fullText.substring(0, headChars);
        String tail = tailChars > 0 ? fullText.substring(originalChars - tailChars) : "";
        String marker = "\n\n... [output truncated from " + originalChars + " chars"
                + (spilledPath != null ? "; full output saved to " + spilledPath : "")
                + "] ...\n\n";
        String truncated = head + marker + tail;

        List<ContentBlock> updatedBlocks = new ArrayList<>(result.content().size());
        boolean insertedText = false;
        for (ContentBlock block : result.content()) {
            if (block instanceof ContentBlock.TextBlock) {
                if (!insertedText) {
                    updatedBlocks.add(new ContentBlock.TextBlock(truncated));
                    insertedText = true;
                }
            } else {
                updatedBlocks.add(block);
            }
        }
        if (!insertedText) {
            updatedBlocks.add(0, new ContentBlock.TextBlock(truncated));
        }

        Map<String, Object> extraDetails = new LinkedHashMap<>();
        extraDetails.put("truncated", true);
        extraDetails.put("originalChars", originalChars);
        if (spilledPath != null) {
            extraDetails.put("offloadPath", spilledPath.toString());
        }

        return new ToolResult(
                updatedBlocks,
                result.isError(),
                result.stateNamespace(),
                result.stateDelta(),
                result.details()
        ).withDetails(extraDetails);
    }

    private Path spillToDisk(String sessionId, String toolCallId, String fullText) {
        String safeSession = sanitizeSegment(sessionId, "session");
        String safeCallId = sanitizeSegment(toolCallId, "toolcall");
        Path sessionDir = offloadDir.resolve(safeSession).normalize();
        if (!sessionDir.startsWith(offloadDir)) {
            throw new IllegalArgumentException("Unsafe offload session directory: " + sessionId);
        }
        Path target = sessionDir.resolve(safeCallId + ".txt").normalize();
        if (!target.startsWith(sessionDir) || !target.getParent().equals(sessionDir)) {
            throw new IllegalArgumentException("Unsafe offload file path: " + toolCallId);
        }

        Path tempFile = null;
        try {
            Files.createDirectories(sessionDir);
            tempFile = Files.createTempFile(sessionDir, ".tmp-" + safeCallId + "-", ".txt");
            Files.writeString(tempFile, fullText, StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile = null;
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to offload tool output to " + target, e);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // Best-effort cleanup
                }
            }
        }
    }

    private static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String sanitized = sb.toString();
        if (sanitized.isBlank() || ".".equals(sanitized) || "..".equals(sanitized)) {
            return fallback;
        }
        return sanitized;
    }

    public static final class Builder {
        private int maxInlineChars = DEFAULT_MAX_INLINE_CHARS;
        private Path offloadDir;
        private double headRatio = 0.60;
        private double tailRatio = 0.20;

        private Builder() {}

        public Builder maxInlineChars(int maxInlineChars) {
            if (maxInlineChars < MIN_INLINE_CHARS) {
                throw new IllegalArgumentException("maxInlineChars must be >= " + MIN_INLINE_CHARS);
            }
            this.maxInlineChars = maxInlineChars;
            return this;
        }

        public Builder offloadDir(Path offloadDir) {
            this.offloadDir = offloadDir;
            return this;
        }

        public Builder headRatio(double headRatio) {
            if (headRatio <= 0.0 || headRatio >= 1.0) {
                throw new IllegalArgumentException("headRatio must be in (0, 1)");
            }
            this.headRatio = headRatio;
            return this;
        }

        public Builder tailRatio(double tailRatio) {
            if (tailRatio < 0.0 || tailRatio >= 1.0) {
                throw new IllegalArgumentException("tailRatio must be in [0, 1)");
            }
            this.tailRatio = tailRatio;
            return this;
        }

        public OutputOffloadToolInterceptor build() {
            if (headRatio + tailRatio > 1.0) {
                throw new IllegalArgumentException("headRatio + tailRatio must be <= 1.0");
            }
            return new OutputOffloadToolInterceptor(this);
        }
    }
}
