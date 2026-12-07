package dev.openhusky.sandbox.instabox;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * Package-private bounded UTF-8 tail buffer and incremental line emitter used for exec output streams.
 */
final class InstaBoxOutputBuffers {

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
        private final Consumer<String> consumer;
        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();

        LineEmitter(Consumer<String> consumer) {
            this.consumer = consumer;
        }

        void accept(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
                if (b == '\n') {
                    emitCurrent();
                } else {
                    lineBuf.write(b);
                }
            }
        }

        void flush() {
            if (lineBuf.size() > 0) {
                emitCurrent();
            }
        }

        private void emitCurrent() {
            byte[] raw = lineBuf.toByteArray();
            lineBuf.reset();
            int len = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
            String line = new String(raw, 0, len, StandardCharsets.UTF_8);
            try {
                consumer.accept(line);
            } catch (Exception ignored) {
                // Callback exceptions must not break stream draining.
            }
        }
    }
}
