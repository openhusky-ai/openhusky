package dev.openhusky.sandbox;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.ToolResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming UTF-8 file reader implementation backing {@link SandboxToolkit.ReadFileTool}.
 */
final class SandboxFileReader {

    static final ToolSpec SPEC = buildSpec();

    private final AgentSandbox sandbox;
    @SuppressWarnings("unused")
    private final int maxReadBytes;

    SandboxFileReader(AgentSandbox sandbox, int maxReadBytes) {
        this.sandbox = sandbox;
        this.maxReadBytes = maxReadBytes;
    }

    ToolResult execute(Map<String, Object> arguments) {
        String path = SandboxToolArgs.optionalNonBlankString(arguments, "path");
        if (path == null) {
            return ToolResult.error("Missing required argument: path");
        }
        Integer rawOffset = SandboxToolArgs.optionalIntBoxed(arguments, "offset");
        if (rawOffset == null) {
            rawOffset = SandboxToolArgs.optionalIntBoxed(arguments, "start_line");
        }
        int startLine = Math.max(1, rawOffset != null ? rawOffset : 1);
        Integer rawLimit = SandboxToolArgs.optionalIntBoxed(arguments, "limit");
        Integer userLimit = rawLimit != null ? Math.max(1, rawLimit) : null;

        final StreamSelection selection;
        try {
            selection = selectLinesFromStream(path, startLine - 1, userLimit);
        } catch (BinaryFileException e) {
            return ToolResult.error("Cannot read binary file: '" + path + "'");
        } catch (CharacterCodingException e) {
            return ToolResult.error("File '" + path + "' is not valid UTF-8 text");
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }

        int totalLines = selection.totalLines();
        if (totalLines == 0) {
            return ToolResult.okWithDetails("(empty file)", baseDetails(path, 0, 1, 0, false, null, false));
        }
        if (startLine > totalLines) {
            return ToolResult.error(
                    "Offset " + startLine + " is beyond end of file (" + totalLines + " lines total)",
                    baseDetails(path, totalLines, startLine, totalLines, false, null, false));
        }

        List<String> formattedLines = formatNumberedLines(selection.storedLines(), startLine);
        OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                String.join("\n", formattedLines), OutputTruncator.DEFAULT_MAX_LINES, OutputTruncator.DEFAULT_MAX_BYTES);
        int endLine = truncation.firstLineExceedsLimit() ? 0 : (startLine + truncation.outputLines() - 1);
        Map<String, Object> details = baseDetails(path, totalLines, startLine, endLine,
                truncation.truncated(), truncation.truncatedBy(), truncation.firstLineExceedsLimit());
        String outputText = buildOutputWithFooter(truncation, formattedLines, selection, startLine, endLine, userLimit);
        return ToolResult.okWithDetails(outputText, details);
    }

    private static Map<String, Object> baseDetails(
            String path,
            int totalLines,
            int startLine,
            int endLine,
            boolean truncated,
            String truncatedBy,
            boolean firstLineExceedsLimit
    ) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("path", path);
        details.put("totalLines", totalLines);
        details.put("startLine", startLine);
        details.put("endLine", endLine);
        details.put("truncated", truncated);
        details.put("truncatedBy", truncatedBy);
        details.put("firstLineExceedsLimit", firstLineExceedsLimit);
        return details;
    }

    private static List<String> formatNumberedLines(List<String> stored, int startLine) {
        int fromIdx = startLine - 1;
        int maxDisplayedLineNum = fromIdx + Math.min(OutputTruncator.DEFAULT_MAX_LINES, stored.size());
        int numWidth = Math.max(3, String.valueOf(maxDisplayedLineNum).length());
        String fmt = "%" + numWidth + "d | %s";

        List<String> formattedLines = new ArrayList<>(stored.size());
        for (int i = 0; i < stored.size(); i++) {
            formattedLines.add(String.format(fmt, startLine + i, stored.get(i)));
        }
        return formattedLines;
    }

    private static String buildOutputWithFooter(
            OutputTruncator.TruncationResult truncation,
            List<String> formattedLines,
            StreamSelection selection,
            int startLine,
            int endLine,
            Integer userLimit
    ) {
        int totalLines = selection.totalLines();
        if (truncation.firstLineExceedsLimit()) {
            int firstFormattedBytes = formattedLines.isEmpty() ? 0 : OutputTruncator.utf8Length(formattedLines.get(0));
            long displayBytes = Math.max(selection.firstLineRawBytes(), firstFormattedBytes);
            return "[Line " + startLine + " is " + OutputTruncator.formatSize(displayBytes)
                    + ", exceeds " + OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES)
                    + " limit. Use shell_exec or a narrower slice to inspect this line.]";
        }
        if (truncation.truncated()) {
            int nextOffset = endLine + 1;
            if ("lines".equals(truncation.truncatedBy())) {
                return truncation.content() + "\n\n[Showing lines " + startLine + "-" + endLine
                        + " of " + totalLines + ". Use offset=" + nextOffset + " to continue.]";
            }
            return truncation.content() + "\n\n[Showing lines " + startLine + "-" + endLine
                    + " of " + totalLines + " (" + OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES)
                    + " limit). Use offset=" + nextOffset + " to continue.]";
        }
        if (userLimit != null && endLine < totalLines) {
            int remaining = totalLines - endLine;
            int nextOffset = endLine + 1;
            return truncation.content() + "\n\n[" + remaining
                    + " more lines in file. Use offset=" + nextOffset + " to continue.]";
        }
        return truncation.content();
    }

    private record StreamSelection(List<String> storedLines, int totalLines, long firstLineRawBytes) {}

    private static final class BinaryFileException extends RuntimeException {}

    private StreamSelection selectLinesFromStream(String path, int startIdx, Integer userLimit)
            throws BinaryFileException, CharacterCodingException {
        LineWindowCollector collector = new LineWindowCollector(startIdx, userLimit);

        try (InputStream rawIn = sandbox.openReadStream(path)) {
            byte[] chunk = new byte[8192];
            int binaryChecked = 0;
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer inBuf = ByteBuffer.allocate(8192);
            CharBuffer outBuf = CharBuffer.allocate(8192);

            while (true) {
                int read = rawIn.read(chunk);
                boolean eof = read == -1;
                if (!eof) {
                    rejectNullBytes(chunk, read, binaryChecked);
                    binaryChecked += read;
                    inBuf = appendBytes(inBuf, chunk, read);
                }

                inBuf.flip();
                while (true) {
                    outBuf.clear();
                    CoderResult cr = decoder.decode(inBuf, outBuf, eof);
                    if (cr.isMalformed() || cr.isUnmappable()) {
                        cr.throwException();
                    }
                    outBuf.flip();
                    while (outBuf.hasRemaining()) {
                        collector.acceptChar(outBuf.get());
                    }
                    if (!cr.isOverflow()) {
                        break;
                    }
                }
                inBuf.compact();

                if (eof) {
                    CoderResult flush = decoder.flush(outBuf);
                    if (flush.isError()) {
                        flush.throwException();
                    }
                    break;
                }
            }
        } catch (CharacterCodingException e) {
            throw e;
        } catch (IOException e) {
            throw new SandboxException("Failed to read file '" + path + "': " + e.getMessage(), e);
        }

        return collector.finishEof();
    }

    private static void rejectNullBytes(byte[] chunk, int read, int binaryChecked) {
        int checkEnd = Math.min(read, Math.max(0, 8192 - binaryChecked));
        for (int i = 0; i < checkEnd; i++) {
            if (chunk[i] == 0) {
                throw new BinaryFileException();
            }
        }
    }

    private static ByteBuffer appendBytes(ByteBuffer inBuf, byte[] chunk, int read) {
        ByteBuffer target = inBuf;
        if (target.remaining() < read) {
            ByteBuffer grown = ByteBuffer.allocate(Math.max(target.capacity() * 2, target.position() + read));
            target.flip();
            grown.put(target);
            target = grown;
        }
        target.put(chunk, 0, read);
        return target;
    }

    private static final class LineWindowCollector {
        private static final int LINE_CAP_WITH_SENTINEL = OutputTruncator.DEFAULT_MAX_LINES + 1;
        private static final int BYTE_CAP_WITH_MARGIN = OutputTruncator.DEFAULT_MAX_BYTES + 4096;
        private static final int LINE_BUF_BYTE_CAP = OutputTruncator.DEFAULT_MAX_BYTES + 256;

        private final int startIdx;
        private final long endIdxExclusive;
        private final List<String> storedLines = new ArrayList<>();
        private final StringBuilder lineBuf = new StringBuilder();
        private int storedApproxBytes;
        private boolean storedPastCaps;
        private long firstLineRawBytes;
        private int lineIndex;
        private boolean sawAnyChar;
        private boolean endedWithNewline;
        private int lineBufUtf8Bytes;
        private long currentLineRawBytes;

        LineWindowCollector(int startIdx, Integer userLimit) {
            this.startIdx = startIdx;
            this.endIdxExclusive = userLimit == null ? Long.MAX_VALUE : (long) startIdx + userLimit;
        }

        void acceptChar(char c) {
            sawAnyChar = true;
            if (c == '\n') {
                finishCurrentLine();
                endedWithNewline = true;
                return;
            }
            endedWithNewline = false;
            if (isCurrentLineSelected() && !storedPastCaps) {
                int charBytes = utf8CharBytes(c);
                currentLineRawBytes += charBytes;
                if (lineBufUtf8Bytes <= LINE_BUF_BYTE_CAP) {
                    lineBuf.append(c);
                    lineBufUtf8Bytes += charBytes;
                }
            }
        }

        void finishCurrentLine() {
            if (isCurrentLineSelected() && !storedPastCaps) {
                int len = lineBuf.length();
                if (len > 0 && lineBuf.charAt(len - 1) == '\r') {
                    lineBuf.setLength(len - 1);
                    currentLineRawBytes = Math.max(0L, currentLineRawBytes - 1L);
                }
                if (storedLines.isEmpty()) {
                    firstLineRawBytes = currentLineRawBytes;
                }
                String finished = lineBuf.toString();
                storedApproxBytes += OutputTruncator.utf8Length(finished) + (storedLines.isEmpty() ? 0 : 1);
                storedLines.add(finished);
                if (storedLines.size() >= LINE_CAP_WITH_SENTINEL || storedApproxBytes > BYTE_CAP_WITH_MARGIN) {
                    storedPastCaps = true;
                }
            }
            lineBuf.setLength(0);
            lineBufUtf8Bytes = 0;
            currentLineRawBytes = 0;
            lineIndex++;
        }

        StreamSelection finishEof() {
            if (sawAnyChar && !endedWithNewline) {
                finishCurrentLine();
            }
            int totalLines = sawAnyChar ? lineIndex : 0;
            return new StreamSelection(storedLines, totalLines, firstLineRawBytes);
        }

        private boolean isCurrentLineSelected() {
            return lineIndex >= startIdx && lineIndex < endIdxExclusive;
        }
    }

    private static int utf8CharBytes(char c) {
        if (c < 0x80) {
            return 1;
        }
        if (c < 0x800) {
            return 2;
        }
        if (Character.isSurrogate(c)) {
            return 2;
        }
        return 3;
    }

    private static ToolSpec buildSpec() {
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Relative path to the UTF-8 text file inside the sandbox workspace.");
        props.putObject("offset")
                .put("type", "integer")
                .put("description", "1-based line number to start reading from (default: 1).");
        props.putObject("start_line")
                .put("type", "integer")
                .put("description", "Backward-compatible alias for offset (1-based line number).");
        props.putObject("limit")
                .put("type", "integer")
                .put("description", "Maximum number of lines to read (default: up to 2000 lines or 50KB).");
        ArrayNode req = schema.putArray("required");
        req.add("path");
        return new ToolSpec(
                "read_file",
                "Read a UTF-8 text file from the sandbox workspace and return 1-based line-numbered content (supports offset/limit pagination with 2000-line / 50KB truncation).",
                schema
        );
    }
}
