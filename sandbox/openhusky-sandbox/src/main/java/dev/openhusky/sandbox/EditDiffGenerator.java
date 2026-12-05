package dev.openhusky.sandbox;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 windowed Myers line-diff engine backing {@link EditEngine}.
 */
final class EditDiffGenerator {

    private static final int MAX_MYERS_DISTANCE = 1024;
    private static final Pattern LINE_WITH_ENDING = Pattern.compile("[^\\n]*\\n|[^\\n]+");

    private EditDiffGenerator() {}

    private record DiffWindow(
            int oldStart,
            int oldEnd,
            int oldLine,
            int newStart,
            int newEnd,
            int newLine
    ) {}

    private enum DiffOpKind {
        EQUAL,
        REMOVED,
        ADDED
    }

    private record DiffPart(DiffOpKind kind, List<String> lines) {}

    private record DisplayResult(List<String> output, Integer firstChangedLine) {}

    static EditEngine.EditDiff generateEditDiff(
            String baseContent,
            String newContent,
            List<EditEngine.TextReplacement> replacements,
            int contextLines
    ) {
        int lineNumWidth = String.valueOf(Math.max(countLines(baseContent), countLines(newContent))).length();
        String skipMarker = " " + " ".repeat(lineNumWidth) + " ...";
        List<String> output = new ArrayList<>();
        Integer firstChangedLine = null;

        for (DiffWindow window : getDiffWindows(baseContent, replacements)) {
            String oldText = baseContent.substring(window.oldStart(), window.oldEnd());
            String newText = newContent.substring(window.newStart(), window.newEnd());
            List<DiffPart> parts = diffLines(oldText, newText);
            DisplayResult shown = formatDisplayDiff(
                    parts,
                    window.oldLine() + 1,
                    window.newLine() + 1,
                    lineNumWidth,
                    contextLines
            );
            if (firstChangedLine == null) {
                firstChangedLine = shown.firstChangedLine();
            }
            List<String> shownLines = shown.output();
            if (!output.isEmpty() && output.get(output.size() - 1).equals(skipMarker)
                    && !shownLines.isEmpty() && shownLines.get(0).equals(skipMarker)) {
                shownLines = shownLines.subList(1, shownLines.size());
            }
            output.addAll(shownLines);
        }

        return new EditEngine.EditDiff(String.join("\n", output), firstChangedLine);
    }

    static EditEngine.EditDiff generateDiffString(String oldContent, String newContent, int contextLines) {
        int lineNumWidth = String.valueOf(Math.max(countLines(oldContent), countLines(newContent))).length();
        DisplayResult res = formatDisplayDiff(diffLines(oldContent, newContent), 1, 1, lineNumWidth, contextLines);
        return new EditEngine.EditDiff(String.join("\n", res.output()), res.firstChangedLine());
    }

    private static DisplayResult formatDisplayDiff(
            List<DiffPart> parts,
            int oldStartLine,
            int newStartLine,
            int lineNumWidth,
            int contextLines
    ) {
        List<String> output = new ArrayList<>();
        int oldLineNum = oldStartLine;
        int newLineNum = newStartLine;
        boolean lastWasChange = false;
        Integer firstChangedLine = null;

        for (int i = 0; i < parts.size(); i++) {
            DiffPart part = parts.get(i);
            List<String> raw = part.lines();

            if (part.kind() == DiffOpKind.ADDED || part.kind() == DiffOpKind.REMOVED) {
                if (firstChangedLine == null) {
                    firstChangedLine = newLineNum;
                }
                for (String line : raw) {
                    if (part.kind() == DiffOpKind.ADDED) {
                        output.add("+" + padLeft(newLineNum, lineNumWidth) + " " + line);
                        newLineNum++;
                    } else {
                        output.add("-" + padLeft(oldLineNum, lineNumWidth) + " " + line);
                        oldLineNum++;
                    }
                }
                lastWasChange = true;
            } else {
                boolean nextPartIsChange = i < parts.size() - 1
                        && parts.get(i + 1).kind() != DiffOpKind.EQUAL;
                boolean hasLeadingChange = lastWasChange;
                boolean hasTrailingChange = nextPartIsChange;

                if (hasLeadingChange && hasTrailingChange) {
                    if (raw.size() <= contextLines * 2) {
                        for (String line : raw) {
                            output.add(" " + padLeft(oldLineNum, lineNumWidth) + " " + line);
                            oldLineNum++;
                            newLineNum++;
                        }
                    } else {
                        List<String> leadingLines = raw.subList(0, contextLines);
                        List<String> trailingLines = raw.subList(raw.size() - contextLines, raw.size());
                        int skippedLines = raw.size() - leadingLines.size() - trailingLines.size();

                        for (String line : leadingLines) {
                            output.add(" " + padLeft(oldLineNum, lineNumWidth) + " " + line);
                            oldLineNum++;
                            newLineNum++;
                        }
                        output.add(" " + " ".repeat(lineNumWidth) + " ...");
                        oldLineNum += skippedLines;
                        newLineNum += skippedLines;
                        for (String line : trailingLines) {
                            output.add(" " + padLeft(oldLineNum, lineNumWidth) + " " + line);
                            oldLineNum++;
                            newLineNum++;
                        }
                    }
                } else if (hasLeadingChange) {
                    int shownCount = Math.min(contextLines, raw.size());
                    int skippedLines = raw.size() - shownCount;
                    for (int j = 0; j < shownCount; j++) {
                        output.add(" " + padLeft(oldLineNum, lineNumWidth) + " " + raw.get(j));
                        oldLineNum++;
                        newLineNum++;
                    }
                    if (skippedLines > 0) {
                        output.add(" " + " ".repeat(lineNumWidth) + " ...");
                        oldLineNum += skippedLines;
                        newLineNum += skippedLines;
                    }
                } else if (hasTrailingChange) {
                    int skippedLines = Math.max(0, raw.size() - contextLines);
                    if (skippedLines > 0) {
                        output.add(" " + " ".repeat(lineNumWidth) + " ...");
                        oldLineNum += skippedLines;
                        newLineNum += skippedLines;
                    }
                    for (int j = skippedLines; j < raw.size(); j++) {
                        output.add(" " + padLeft(oldLineNum, lineNumWidth) + " " + raw.get(j));
                        oldLineNum++;
                        newLineNum++;
                    }
                } else {
                    oldLineNum += raw.size();
                    newLineNum += raw.size();
                }

                lastWasChange = false;
            }
        }

        return new DisplayResult(output, firstChangedLine);
    }

    private static List<DiffWindow> getDiffWindows(String baseContent, List<EditEngine.TextReplacement> replacements) {
        List<DiffWindow> windows = new ArrayList<>();
        int offsetDelta = 0;
        int lineDelta = 0;
        int cursorOffset = 0;
        int cursorLine = 0;

        for (EditEngine.TextReplacement replacement : replacements) {
            int matchEnd = replacement.matchIndex() + replacement.matchLength();
            int start = lineStartBefore(baseContent, replacement.matchIndex());
            for (int i = 0; i < EditEngine.DIFF_WINDOW_MARGIN_LINES && start > 0; i++) {
                start = lineStartBefore(baseContent, start - 1);
            }
            int end = matchEnd;
            for (int i = 0; i <= EditEngine.DIFF_WINDOW_MARGIN_LINES && end < baseContent.length(); i++) {
                int searchFrom = (i == 0) ? Math.max(matchEnd - 1, replacement.matchIndex()) : end;
                int lineFeed = baseContent.indexOf('\n', searchFrom);
                end = (lineFeed == -1) ? baseContent.length() : lineFeed + 1;
            }

            int replacementOffsetDelta = replacement.newText().length() - replacement.matchLength();
            int replacementLineDelta = countLineFeeds(replacement.newText(), 0, replacement.newText().length())
                    - countLineFeeds(baseContent, replacement.matchIndex(), matchEnd);

            if (!windows.isEmpty() && start <= windows.get(windows.size() - 1).oldEnd()) {
                DiffWindow prev = windows.get(windows.size() - 1);
                int mergedOldEnd = Math.max(prev.oldEnd(), end);
                int mergedNewEnd = mergedOldEnd + offsetDelta + replacementOffsetDelta;
                windows.set(windows.size() - 1, new DiffWindow(
                        prev.oldStart(), mergedOldEnd, prev.oldLine(),
                        prev.newStart(), mergedNewEnd, prev.newLine()));
            } else {
                cursorLine += countLineFeeds(baseContent, cursorOffset, start);
                cursorOffset = start;
                windows.add(new DiffWindow(
                        start,
                        end,
                        cursorLine,
                        start + offsetDelta,
                        end + offsetDelta + replacementOffsetDelta,
                        cursorLine + lineDelta
                ));
            }

            offsetDelta += replacementOffsetDelta;
            lineDelta += replacementLineDelta;
        }
        return windows;
    }

    /**
     * Pure JDK 21 line-level Myers diff algorithm with prefix/suffix trimming.
     * Matches jsdiff's {@code diffLines} semantics: tokens preserve trailing {@code \n} so
     * EOF-newline changes are represented accurately, and {@link DiffOpKind#REMOVED} precedes
     * {@link DiffOpKind#ADDED} within contiguous change blocks.
     */
    private static List<DiffPart> diffLines(String oldText, String newText) {
        List<String> oldTokens = splitLinesWithEndings(oldText);
        List<String> newTokens = splitLinesWithEndings(newText);

        int oldLen = oldTokens.size();
        int newLen = newTokens.size();

        int prefix = 0;
        while (prefix < oldLen && prefix < newLen && oldTokens.get(prefix).equals(newTokens.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (oldLen - prefix) && suffix < (newLen - prefix)
                && oldTokens.get(oldLen - 1 - suffix).equals(newTokens.get(newLen - 1 - suffix))) {
            suffix++;
        }

        List<String> aMid = oldTokens.subList(prefix, oldLen - suffix);
        List<String> bMid = newTokens.subList(prefix, newLen - suffix);

        record Op(DiffOpKind kind, String line) {}
        List<Op> ops = new ArrayList<>();

        for (int i = 0; i < prefix; i++) {
            ops.add(new Op(DiffOpKind.EQUAL, stripTrailingLf(oldTokens.get(i))));
        }

        if (!aMid.isEmpty() || !bMid.isEmpty()) {
            List<DiffOpKind> midKinds = myersDiff(aMid, bMid);
            if (midKinds != null) {
                int ai = 0;
                int bi = 0;
                for (DiffOpKind kind : midKinds) {
                    switch (kind) {
                        case EQUAL -> {
                            ops.add(new Op(DiffOpKind.EQUAL, stripTrailingLf(aMid.get(ai++))));
                            bi++;
                        }
                        case REMOVED -> ops.add(new Op(DiffOpKind.REMOVED, stripTrailingLf(aMid.get(ai++))));
                        case ADDED -> ops.add(new Op(DiffOpKind.ADDED, stripTrailingLf(bMid.get(bi++))));
                    }
                }
            } else {
                // Fallback for huge edits (> MAX_MYERS_DISTANCE): emit block delete then block insert
                for (String s : aMid) {
                    ops.add(new Op(DiffOpKind.REMOVED, stripTrailingLf(s)));
                }
                for (String s : bMid) {
                    ops.add(new Op(DiffOpKind.ADDED, stripTrailingLf(s)));
                }
            }
        }

        for (int i = oldLen - suffix; i < oldLen; i++) {
            ops.add(new Op(DiffOpKind.EQUAL, stripTrailingLf(oldTokens.get(i))));
        }

        List<DiffPart> parts = new ArrayList<>();
        for (Op op : ops) {
            if (!parts.isEmpty() && parts.get(parts.size() - 1).kind() == op.kind()) {
                parts.get(parts.size() - 1).lines().add(op.line());
            } else {
                List<String> lines = new ArrayList<>();
                lines.add(op.line());
                parts.add(new DiffPart(op.kind(), lines));
            }
        }
        return parts;
    }

    private static List<DiffOpKind> myersDiff(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int maxD = Math.min(n + m, MAX_MYERS_DISTANCE);
        int offset = maxD;
        int[] v = new int[2 * maxD + 1];
        Arrays.fill(v, 0);
        List<int[]> trace = new ArrayList<>();

        for (int d = 0; d <= maxD; d++) {
            trace.add(v.clone());
            for (int k = -d; k <= d; k += 2) {
                int x;
                if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    x = v[offset + k + 1];
                } else {
                    x = v[offset + k - 1] + 1;
                }
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[offset + k] = x;
                if (x >= n && y >= m) {
                    return backtrackMyers(trace, a, b, d, offset);
                }
            }
        }
        return null;
    }

    private static List<DiffOpKind> backtrackMyers(
            List<int[]> trace,
            List<String> a,
            List<String> b,
            int finalD,
            int offset
    ) {
        List<DiffOpKind> reversed = new ArrayList<>();
        int x = a.size();
        int y = b.size();

        for (int d = finalD; d > 0; d--) {
            int[] prevV = trace.get(d);
            int k = x - y;
            int prevK;
            if (k == -d || (k != d && prevV[offset + k - 1] < prevV[offset + k + 1])) {
                prevK = k + 1;
            } else {
                prevK = k - 1;
            }
            int prevX = prevV[offset + prevK];
            int prevY = prevX - prevK;

            while (x > prevX && y > prevY) {
                reversed.add(DiffOpKind.EQUAL);
                x--;
                y--;
            }
            if (x == prevX) {
                reversed.add(DiffOpKind.ADDED);
            } else {
                reversed.add(DiffOpKind.REMOVED);
            }
            x = prevX;
            y = prevY;
        }
        while (x > 0 && y > 0) {
            reversed.add(DiffOpKind.EQUAL);
            x--;
            y--;
        }
        Collections.reverse(reversed);
        return reversed;
    }

    static List<String> splitLinesWithEndings(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        Matcher m = LINE_WITH_ENDING.matcher(content);
        while (m.find()) {
            lines.add(m.group());
        }
        return lines;
    }

    private static String stripTrailingLf(String token) {
        return token.endsWith("\n") ? token.substring(0, token.length() - 1) : token;
    }

    private static int lineStartBefore(String text, int offset) {
        return offset <= 0 ? 0 : text.lastIndexOf('\n', offset - 1) + 1;
    }

    private static int countLines(String text) {
        return countLineFeeds(text, 0, text.length()) + 1;
    }

    private static int countLineFeeds(String text, int start, int end) {
        int count = 0;
        for (int idx = text.indexOf('\n', start); idx != -1 && idx < end; idx = text.indexOf('\n', idx + 1)) {
            count++;
        }
        return count;
    }

    private static String padLeft(int value, int width) {
        String s = String.valueOf(value);
        if (s.length() >= width) {
            return s;
        }
        return " ".repeat(width - s.length()) + s;
    }
}
