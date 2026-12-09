package dev.openhusky.core.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Streaming, UTF-8 and UTF-16 surrogate-safe paginated reader for {@link ArtifactStore#readUtf8Slice}.
 */
public final class ArtifactSliceReader {

    private static final int SKIP_BUFFER_SIZE = 4096;

    private ArtifactSliceReader() {}

    public static ArtifactSlice read(
            ArtifactMetadata metadata,
            InputStream stream,
            int charOffset,
            int maxChars
    ) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(stream, "stream");
        if (charOffset < 0) {
            throw new IllegalArgumentException("charOffset must be >= 0: " + charOffset);
        }
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be > 0: " + maxChars);
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        try (InputStream in = stream; Reader reader = new InputStreamReader(in, decoder)) {
            char[] skipBuf = new char[SKIP_BUFFER_SIZE];
            long remainingToSkip = charOffset;
            while (remainingToSkip > 0) {
                int toRead = (int) Math.min(skipBuf.length, remainingToSkip);
                int read = reader.read(skipBuf, 0, toRead);
                if (read == -1) {
                    return new ArtifactSlice(
                            metadata.id(),
                            metadata.name(),
                            metadata.contentType(),
                            metadata.byteSize(),
                            charOffset,
                            0,
                            "",
                            false,
                            charOffset
                    );
                }
                remainingToSkip -= read;
            }

            StringBuilder sb = new StringBuilder(Math.min(maxChars, 8192));
            char[] readBuf = new char[Math.min(maxChars, 4096)];
            boolean eofReached = false;
            while (sb.length() < maxChars) {
                int toRead = Math.min(readBuf.length, maxChars - sb.length());
                int read = reader.read(readBuf, 0, toRead);
                if (read == -1) {
                    eofReached = true;
                    break;
                }
                sb.append(readBuf, 0, read);
            }

            boolean backedOff = false;
            if (sb.length() > 0 && Character.isHighSurrogate(sb.charAt(sb.length() - 1))) {
                if (sb.length() > 1) {
                    sb.setLength(sb.length() - 1);
                    backedOff = true;
                } else if (!eofReached) {
                    int low = reader.read();
                    if (low == -1) {
                        eofReached = true;
                    } else if (Character.isLowSurrogate((char) low)) {
                        sb.append((char) low);
                    }
                }
            }

            boolean hasMore;
            if (backedOff) {
                hasMore = true;
            } else if (eofReached) {
                hasMore = false;
            } else {
                hasMore = reader.read() != -1;
            }

            String text = sb.toString();
            int charCount = text.length();
            int nextCharOffset = hasMore ? charOffset + charCount : charOffset + charCount;
            return new ArtifactSlice(
                    metadata.id(),
                    metadata.name(),
                    metadata.contentType(),
                    metadata.byteSize(),
                    charOffset,
                    charCount,
                    text,
                    hasMore,
                    nextCharOffset
            );
        } catch (IOException e) {
            throw new ArtifactException("Failed to read artifact slice for '" + metadata.id() + "'", e);
        }
    }
}
