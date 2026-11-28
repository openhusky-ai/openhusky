package io.github.huskyruntime.ai.transport;

import io.github.huskyruntime.ai.provider.AbortSignal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Linear-time streaming UTF-8 Server-Sent Events (SSE) decoder ported from {@code pi-ai/src/utils/sse.ts}.
 *
 * <p>Handles LF, CRLF, and CR line endings (including CRLF split across chunk boundaries),
 * multi-byte UTF-8 sequences split across reads, multi-line {@code data:} fields joined by
 * {@code \n}, {@code :} comments, and trailing event flushing when a stream terminates without
 * a final blank line — without buffering the full response body.</p>
 */
public final class SseReader {

    public record SseEvent(String event, String data, List<String> raw) {}

    private static final int BUFFER_SIZE = 8192;

    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private final ByteBuffer carryBuf = ByteBuffer.allocate(BUFFER_SIZE);
    private final CharBuffer outBuf = CharBuffer.allocate(BUFFER_SIZE);
    private final StringBuilder pendingLine = new StringBuilder(256);
    private final List<String> dataLines = new ArrayList<>(4);
    private final List<String> rawLines = new ArrayList<>(4);
    private boolean skipLeadingLf = false;
    private String currentEvent = null;

    /**
     * Streams SSE events from {@code inputStream} to {@code consumer}, checking {@code signal} between reads.
     */
    public static void read(InputStream inputStream, AbortSignal signal, Consumer<SseEvent> consumer) throws IOException {
        Objects.requireNonNull(inputStream, "inputStream");
        Objects.requireNonNull(consumer, "consumer");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        SseReader reader = new SseReader();
        byte[] array = reader.carryBuf.array();

        while (true) {
            effectiveSignal.throwIfAborted();
            int pos = reader.carryBuf.position();
            int cap = reader.carryBuf.limit() - pos;
            int bytesRead = inputStream.read(array, pos, cap);
            if (bytesRead == -1) {
                break;
            }
            effectiveSignal.throwIfAborted();
            if (bytesRead == 0) {
                continue;
            }
            reader.carryBuf.position(pos + bytesRead);
            reader.carryBuf.flip();
            reader.decodeBuffer(reader.carryBuf, false, consumer);
            reader.carryBuf.compact();
        }

        effectiveSignal.throwIfAborted();
        reader.end(consumer);
    }

    /**
     * Feeds a byte chunk into this decoder and delivers any completed events.
     */
    public void push(byte[] bytes, int offset, int length, Consumer<SseEvent> consumer) {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(consumer, "consumer");
        int pos = offset;
        int remaining = length;
        while (remaining > 0) {
            int chunk = Math.min(remaining, carryBuf.remaining());
            carryBuf.put(bytes, pos, chunk);
            pos += chunk;
            remaining -= chunk;

            carryBuf.flip();
            decodeBuffer(carryBuf, false, consumer);
            carryBuf.compact();
        }
    }

    /**
     * Ends decoding and flushes any trailing line/event even if no final blank line was received.
     */
    public void end(Consumer<SseEvent> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        carryBuf.flip();
        decodeBuffer(carryBuf, true, consumer);
        carryBuf.clear();
        finish(consumer);
    }

    private void decodeBuffer(ByteBuffer inBuf, boolean endOfInput, Consumer<SseEvent> consumer) {
        while (true) {
            outBuf.clear();
            CoderResult result = decoder.decode(inBuf, outBuf, endOfInput);
            outBuf.flip();
            if (outBuf.hasRemaining()) {
                processChars(outBuf.array(), outBuf.arrayOffset() + outBuf.position(), outBuf.remaining(), consumer);
            }
            if (result.isUnderflow()) {
                break;
            }
        }
        if (endOfInput) {
            while (true) {
                outBuf.clear();
                CoderResult result = decoder.flush(outBuf);
                outBuf.flip();
                if (outBuf.hasRemaining()) {
                    processChars(outBuf.array(), outBuf.arrayOffset() + outBuf.position(), outBuf.remaining(), consumer);
                }
                if (result.isUnderflow()) {
                    break;
                }
            }
        }
    }

    private void processChars(char[] chars, int offset, int length, Consumer<SseEvent> consumer) {
        if (length == 0) {
            return;
        }
        int end = offset + length;
        int start = (skipLeadingLf && chars[offset] == '\n') ? offset + 1 : offset;
        skipLeadingLf = false;

        for (int i = start; i < end; i++) {
            char c = chars[i];
            if (c != '\r' && c != '\n') {
                continue;
            }
            pendingLine.append(chars, start, i - start);
            decodeLine(pendingLine.toString(), consumer);
            pendingLine.setLength(0);

            if (c == '\r') {
                if (i + 1 == end) {
                    skipLeadingLf = true;
                } else if (chars[i + 1] == '\n') {
                    i++;
                }
            }
            start = i + 1;
        }
        if (start < end) {
            pendingLine.append(chars, start, end - start);
        }
    }

    private void finish(Consumer<SseEvent> consumer) {
        if (!pendingLine.isEmpty()) {
            decodeLine(pendingLine.toString(), consumer);
            pendingLine.setLength(0);
        }
        skipLeadingLf = false;
        flush(consumer);
    }

    private void decodeLine(String line, Consumer<SseEvent> consumer) {
        if (line.isEmpty()) {
            flush(consumer);
            return;
        }
        rawLines.add(line);
        if (line.charAt(0) == ':') {
            return;
        }
        int colon = line.indexOf(':');
        String field = colon == -1 ? line : line.substring(0, colon);
        String value = colon == -1 ? "" : line.substring(colon + 1);
        if (!value.isEmpty() && value.charAt(0) == ' ') {
            value = value.substring(1);
        }
        if ("event".equals(field)) {
            currentEvent = value;
        } else if ("data".equals(field)) {
            dataLines.add(value);
        }
    }

    private void flush(Consumer<SseEvent> consumer) {
        if (currentEvent == null && dataLines.isEmpty()) {
            rawLines.clear();
            return;
        }
        consumer.accept(new SseEvent(
                currentEvent,
                String.join("\n", dataLines),
                List.copyOf(rawLines)
        ));
        currentEvent = null;
        dataLines.clear();
        rawLines.clear();
    }
}
