package dev.openhusky.sandbox.instabox;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Package-private bounded UTF-8 tail buffer and incremental line emitter used for exec output streams.
 */
final class InstaBoxOutputBuffers {

    static final int MAX_OUTPUT_LINE_BYTES = 16 * 1024;
    private static final String LINE_TRUNCATED_SUFFIX = "... [truncated]";

    private InstaBoxOutputBuffers() {}

    /**
     * Bounded circular tail UTF-8 byte buffer matching {@code ProcessRunner}'s tail-retention semantics.
     */
    static final class BoundedTailBuffer {
        private final int maxBytes;
        private byte[] ring;
        private int writePos = 0;
        private int count = 0;
        private long totalBytes = 0;

        BoundedTailBuffer(int maxBytes) {
            this.maxBytes = maxBytes;
            this.ring = new byte[Math.min(maxBytes, 4096)];
        }

        void append(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            byte[] src = text.getBytes(StandardCharsets.UTF_8);
            int len = src.length;
            totalBytes += len;
            if (len >= maxBytes) {
                if (ring.length < maxBytes) {
                    ring = new byte[maxBytes];
                }
                System.arraycopy(src, len - maxBytes, ring, 0, maxBytes);
                writePos = 0;
                count = maxBytes;
                return;
            }
            if (count + len > ring.length && ring.length < maxBytes) {
                int newCap = Math.min(maxBytes, Math.max(ring.length * 2, count + len));
                byte[] grown = new byte[newCap];
                System.arraycopy(ring, 0, grown, 0, count);
                ring = grown;
                writePos = count;
            }
            int remaining = ring.length - writePos;
            if (len <= remaining) {
                System.arraycopy(src, 0, ring, writePos, len);
                writePos = (writePos + len) % ring.length;
            } else {
                System.arraycopy(src, 0, ring, writePos, remaining);
                int second = len - remaining;
                System.arraycopy(src, remaining, ring, 0, second);
                writePos = second % ring.length;
            }
            count = Math.min(ring.length, count + len);
        }

        boolean isEmpty() {
            return count == 0;
        }

        boolean truncated() {
            return totalBytes > maxBytes;
        }

        String toUtf8String() {
            if (count == 0) {
                return "";
            }
            byte[] out = new byte[count];
            int start = (writePos - count + ring.length) % ring.length;
            int first = Math.min(count, ring.length - start);
            System.arraycopy(ring, start, out, 0, first);
            if (first < count) {
                System.arraycopy(ring, 0, out, first, count - first);
            }
            int utf8Start = 0;
            if (totalBytes > maxBytes) {
                while (utf8Start < out.length && (out[utf8Start] & 0xC0) == 0x80) {
                    utf8Start++;
                }
            }
            return new String(out, utf8Start, out.length - utf8Start, StandardCharsets.UTF_8);
        }
    }

    static final class LineEmitter {
        private final int maxLineBytes;
        private final Consumer<String> consumer;
        private byte[] buf;
        private int len = 0;
        private boolean pendingCarriageReturn = false;
        private boolean discardingLine = false;

        LineEmitter(Consumer<String> consumer) {
            this(MAX_OUTPUT_LINE_BYTES, consumer);
        }

        LineEmitter(int maxLineBytes, Consumer<String> consumer) {
            if (maxLineBytes <= 0) {
                throw new IllegalArgumentException("maxLineBytes must be > 0");
            }
            this.maxLineBytes = maxLineBytes;
            this.consumer = Objects.requireNonNull(consumer, "consumer");
            this.buf = new byte[Math.min(maxLineBytes, 256)];
        }

        int capacity() {
            return buf.length;
        }

        void accept(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
            acceptBytes(bytes, 0, bytes.length);
        }

        private void acceptBytes(byte[] chunk, int offset, int length) {
            int end = offset + length;
            int pos = offset;
            while (pos < end) {
                if (discardingLine) {
                    while (pos < end && chunk[pos] != '\n') {
                        pos++;
                    }
                    if (pos < end) {
                        discardingLine = false;
                        pos++;
                    }
                    continue;
                }
                if (pendingCarriageReturn) {
                    pendingCarriageReturn = false;
                    if (chunk[pos] == '\n') {
                        emitNormalLine();
                        pos++;
                        continue;
                    }
                    emitTruncatedLine();
                    discardingLine = true;
                    continue;
                }

                int nl = pos;
                while (nl < end && chunk[nl] != '\n') {
                    nl++;
                }
                int segLen = nl - pos;
                boolean foundNewline = nl < end;
                int remaining = maxLineBytes - len;

                if (segLen <= remaining) {
                    if (segLen > 0) {
                        ensureCapacity(len + segLen);
                        System.arraycopy(chunk, pos, buf, len, segLen);
                        len += segLen;
                    }
                    if (foundNewline) {
                        emitNormalLine();
                        pos = nl + 1;
                    } else {
                        pos = end;
                    }
                } else {
                    if (remaining > 0) {
                        ensureCapacity(maxLineBytes);
                        System.arraycopy(chunk, pos, buf, len, remaining);
                        len = maxLineBytes;
                        pos += remaining;
                    }
                    if (pos < end && chunk[pos] == '\r') {
                        pendingCarriageReturn = true;
                        pos++;
                        continue;
                    }
                    emitTruncatedLine();
                    discardingLine = true;
                }
            }
        }

        void flush() {
            if (!discardingLine && (len > 0 || pendingCarriageReturn)) {
                pendingCarriageReturn = false;
                emitNormalLine();
            }
        }

        private void ensureCapacity(int needed) {
            if (needed <= buf.length) {
                return;
            }
            int newCap = Math.min(maxLineBytes, Math.max(needed, buf.length * 2));
            buf = Arrays.copyOf(buf, newCap);
        }

        private void emitNormalLine() {
            int effectiveLen = (len > 0 && buf[len - 1] == '\r') ? len - 1 : len;
            String line = new String(buf, 0, effectiveLen, StandardCharsets.UTF_8);
            len = 0;
            deliver(line);
        }

        private void emitTruncatedLine() {
            int safeLen = utf8SafePrefixLength(buf, len);
            String line = new String(buf, 0, safeLen, StandardCharsets.UTF_8) + LINE_TRUNCATED_SUFFIX;
            len = 0;
            deliver(line);
        }

        private void deliver(String line) {
            try {
                consumer.accept(line);
            } catch (Exception ignored) {
                // Callback exceptions must not break stream draining.
            }
        }

        static int utf8SafePrefixLength(byte[] bytes, int length) {
            if (length <= 0) {
                return 0;
            }
            int last = bytes[length - 1] & 0xFF;
            if ((last & 0x80) == 0) {
                return length;
            }
            int i = length - 1;
            int contBytes = 0;
            while (i > 0 && (bytes[i] & 0xC0) == 0x80 && contBytes < 3) {
                i--;
                contBytes++;
            }
            int lead = bytes[i] & 0xFF;
            int expectedLen;
            if ((lead & 0xE0) == 0xC0) {
                expectedLen = 2;
            } else if ((lead & 0xF0) == 0xE0) {
                expectedLen = 3;
            } else if ((lead & 0xF8) == 0xF0) {
                expectedLen = 4;
            } else {
                return length;
            }
            int available = length - i;
            return available < expectedLen ? i : length;
        }
    }
}
