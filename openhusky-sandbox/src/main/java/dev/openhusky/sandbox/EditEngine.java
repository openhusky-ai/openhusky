package dev.openhusky.sandbox;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 surgical file-edit engine faithfully porting
 * {@code pi-coding-agent/src/core/tools/edit-diff.ts} and {@code edit.ts}.
 *
 * <p>Provides UTF-8 BOM stripping/restoration, line-ending normalization with
 * untouched-byte preservation, exact-first + fuzzy fallback matching, multi-edit
 * disjoint validation, and windowed Myers line diff generation.</p>
 */
public final class EditEngine {

    static final int DIFF_WINDOW_MARGIN_LINES = 32;
    static final int DEFAULT_CONTEXT_LINES = 4;

    private static final Pattern SMART_SINGLE_QUOTES = Pattern.compile("[\u2018\u2019\u201A\u201B]");
    private static final Pattern SMART_DOUBLE_QUOTES = Pattern.compile("[\u201C\u201D\u201E\u201F]");
    private static final Pattern UNICODE_DASHES = Pattern.compile("[\u2010\u2011\u2012\u2013\u2014\u2015\u2212]");
    private static final Pattern SPECIAL_SPACES = Pattern.compile("[\u00A0\u2002-\u200A\u202F\u205F\u3000]");

    private EditEngine() {}

    public record BomSplit(String bom, String text) {}

    public record Edit(String oldText, String newText) {
        public Edit {
            oldText = Objects.requireNonNull(oldText, "oldText");
            newText = Objects.requireNonNull(newText, "newText");
        }
    }

    public record TextReplacement(int matchIndex, int matchLength, String newText) {}

    public record FuzzyMatchResult(
            boolean found,
            int index,
            int matchLength,
            boolean usedFuzzyMatch,
            String contentForReplacement
    ) {}

    public record AppliedEditsResult(
            String baseContent,
            String newContent,
            List<TextReplacement> replacements
    ) {}

    public record EditDiff(String diff, Integer firstChangedLine) {}

    public record FullEditOutcome(
            String finalContent,
            int replacementCount,
            EditDiff editDiff
    ) {}

    private record LineSpan(int start, int end) {}

    private record MatchedEdit(int editIndex, int matchIndex, int matchLength, String newText) {}

    public static BomSplit splitBom(String rawContent) {
        if (rawContent != null && rawContent.startsWith("\uFEFF")) {
            return new BomSplit("\uFEFF", rawContent.substring(1));
        }
        return new BomSplit("", rawContent == null ? "" : rawContent);
    }

    public static String normalizeToLF(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    public static String normalizeForFuzzyMatch(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
        String[] rawLines = nfkc.split("\n", -1);
        for (int i = 0; i < rawLines.length; i++) {
            rawLines[i] = trimEndJs(rawLines[i]);
        }
        String joined = String.join("\n", rawLines);
        joined = SMART_SINGLE_QUOTES.matcher(joined).replaceAll("'");
        joined = SMART_DOUBLE_QUOTES.matcher(joined).replaceAll("\"");
        joined = UNICODE_DASHES.matcher(joined).replaceAll("-");
        joined = SPECIAL_SPACES.matcher(joined).replaceAll(" ");
        return joined;
    }

    public static FuzzyMatchResult fuzzyFindText(String content, String oldText) {
        int exactIndex = content.indexOf(oldText);
        if (exactIndex >= 0) {
            return new FuzzyMatchResult(true, exactIndex, oldText.length(), false, content);
        }

        String fuzzyContent = normalizeForFuzzyMatch(content);
        String fuzzyOldText = normalizeForFuzzyMatch(oldText);
        int fuzzyIndex = fuzzyContent.indexOf(fuzzyOldText);
        if (fuzzyIndex < 0) {
            return new FuzzyMatchResult(false, -1, 0, false, content);
        }
        return new FuzzyMatchResult(true, fuzzyIndex, fuzzyOldText.length(), true, fuzzyContent);
    }

    /**
     * Full end-to-end edit pipeline on raw file text (with optional BOM and CRLF/CR/LF):
     * strips BOM, normalizes LF, applies batch or {@code replace_all} edits, generates display diff,
     * and restores original line endings + BOM.
     */
    public static FullEditOutcome applyEdits(
            String rawContent,
            List<Edit> edits,
            boolean replaceAll,
            String path
    ) {
        if (edits == null || edits.isEmpty()) {
            throw new SandboxException("Edit tool input is invalid. edits must contain at least one replacement.");
        }
        if (replaceAll && edits.size() > 1) {
            throw new SandboxException("replace_all=true is only supported for single-edit calls.");
        }

        BomSplit bomSplit = splitBom(rawContent);
        String content = bomSplit.text();
        String normalizedContent = normalizeToLF(content);

        AppliedEditsResult applied = replaceAll
                ? applySingleEditReplaceAll(normalizedContent, edits.get(0), path)
                : applyEditsToNormalizedContent(normalizedContent, edits, path);

        EditDiff editDiff = generateEditDiff(applied.baseContent(), applied.newContent(), applied.replacements(), DEFAULT_CONTEXT_LINES);

        String spliced = content.equals(normalizedContent)
                ? applied.newContent()
                : applyReplacementsToOriginal(content, applied.replacements());
        String finalContent = bomSplit.bom() + spliced;

        return new FullEditOutcome(finalContent, applied.replacements().size(), editDiff);
    }

    public static AppliedEditsResult applyEditsToNormalizedContent(
            String normalizedContent,
            List<Edit> edits,
            String path
    ) {
        if (edits == null || edits.isEmpty()) {
            throw new SandboxException("edits must not be empty in " + path + ".");
        }

        List<Edit> normalizedEdits = new ArrayList<>(edits.size());
        for (Edit edit : edits) {
            normalizedEdits.add(new Edit(normalizeToLF(edit.oldText()), normalizeToLF(edit.newText())));
        }

        for (int i = 0; i < normalizedEdits.size(); i++) {
            if (normalizedEdits.get(i).oldText().isEmpty()) {
                throw new SandboxException(emptyOldTextMessage(path, i, normalizedEdits.size()));
            }
        }

        boolean usedFuzzyMatch = false;
        for (Edit edit : normalizedEdits) {
            if (fuzzyFindText(normalizedContent, edit.oldText()).usedFuzzyMatch()) {
                usedFuzzyMatch = true;
                break;
            }
        }
        String replacementBaseContent = usedFuzzyMatch ? normalizeForFuzzyMatch(normalizedContent) : normalizedContent;

        List<MatchedEdit> matchedEdits = new ArrayList<>(normalizedEdits.size());
        for (int i = 0; i < normalizedEdits.size(); i++) {
            Edit edit = normalizedEdits.get(i);
            FuzzyMatchResult matchResult = fuzzyFindText(replacementBaseContent, edit.oldText());
            if (!matchResult.found()) {
                throw new SandboxException(notFoundMessage(path, i, normalizedEdits.size()));
            }

            int occurrences = countFuzzyOccurrences(replacementBaseContent, edit.oldText());
            if (occurrences > 1) {
                throw new SandboxException(duplicateMessage(path, i, normalizedEdits.size(), occurrences));
            }

            matchedEdits.add(new MatchedEdit(i, matchResult.index(), matchResult.matchLength(), edit.newText()));
        }

        matchedEdits.sort(Comparator.comparingInt(MatchedEdit::matchIndex));
        for (int i = 1; i < matchedEdits.size(); i++) {
            MatchedEdit previous = matchedEdits.get(i - 1);
            MatchedEdit current = matchedEdits.get(i);
            if (previous.matchIndex() + previous.matchLength() > current.matchIndex()) {
                throw new SandboxException(
                        "edits[" + previous.editIndex() + "] and edits[" + current.editIndex()
                                + "] overlap in " + path + ". Merge them into one edit or target disjoint regions.");
            }
        }

        List<TextReplacement> rawReplacements = new ArrayList<>(matchedEdits.size());
        for (MatchedEdit m : matchedEdits) {
            rawReplacements.add(new TextReplacement(m.matchIndex(), m.matchLength(), m.newText()));
        }

        List<TextReplacement> replacements = usedFuzzyMatch
                ? widenReplacementsToLines(normalizedContent, replacementBaseContent, rawReplacements)
                : rawReplacements;

        String newContent = applyReplacements(normalizedContent, replacements, 0);
        if (normalizedContent.equals(newContent)) {
            throw new SandboxException(noChangeMessage(path, normalizedEdits.size()));
        }

        return new AppliedEditsResult(normalizedContent, newContent, replacements);
    }

    private static AppliedEditsResult applySingleEditReplaceAll(
            String normalizedContent,
            Edit rawEdit,
            String path
    ) {
        String oldText = normalizeToLF(rawEdit.oldText());
        String newText = normalizeToLF(rawEdit.newText());
        if (oldText.isEmpty()) {
            throw new SandboxException(emptyOldTextMessage(path, 0, 1));
        }

        FuzzyMatchResult probe = fuzzyFindText(normalizedContent, oldText);
        if (!probe.found()) {
            throw new SandboxException(notFoundMessage(path, 0, 1));
        }

        boolean usedFuzzy = probe.usedFuzzyMatch();
        String baseForMatch = usedFuzzy ? probe.contentForReplacement() : normalizedContent;
        String needle = usedFuzzy ? normalizeForFuzzyMatch(oldText) : oldText;

        List<TextReplacement> matched = new ArrayList<>();
        int pos = 0;
        int idx;
        while ((idx = baseForMatch.indexOf(needle, pos)) >= 0) {
            matched.add(new TextReplacement(idx, needle.length(), newText));
            pos = idx + needle.length();
        }

        List<TextReplacement> replacements = usedFuzzy
                ? widenReplacementsToLines(normalizedContent, baseForMatch, matched)
                : matched;

        String newContent = applyReplacements(normalizedContent, replacements, 0);
        if (normalizedContent.equals(newContent)) {
            throw new SandboxException(noChangeMessage(path, 1));
        }
        return new AppliedEditsResult(normalizedContent, newContent, replacements);
    }

    public static String applyReplacementsToOriginal(String originalContent, List<TextReplacement> replacements) {
        int crlfBefore = 0;
        int nextCrlf = originalContent.indexOf("\r\n");

        StringBuilder parts = new StringBuilder(originalContent.length());
        boolean endsWithCr = false;

        int position = 0;
        for (TextReplacement replacement : replacements) {
            while (nextCrlf != -1 && nextCrlf - crlfBefore < replacement.matchIndex()) {
                crlfBefore++;
                nextCrlf = originalContent.indexOf("\r\n", nextCrlf + 2);
            }
            int start = replacement.matchIndex() + crlfBefore;
            endsWithCr = appendPart(parts, originalContent.substring(position, start), endsWithCr);

            String ending = getLineEndingAt(originalContent, start);
            String adaptedNew = "\n".equals(ending)
                    ? replacement.newText()
                    : replacement.newText().replace("\n", ending);
            endsWithCr = appendPart(parts, adaptedNew, endsWithCr);

            int normEnd = replacement.matchIndex() + replacement.matchLength();
            while (nextCrlf != -1 && nextCrlf - crlfBefore < normEnd) {
                crlfBefore++;
                nextCrlf = originalContent.indexOf("\r\n", nextCrlf + 2);
            }
            position = normEnd + crlfBefore;
        }
        appendPart(parts, originalContent.substring(position), endsWithCr);
        return parts.toString();
    }

    private static boolean appendPart(StringBuilder parts, String part, boolean endsWithCr) {
        if (part.isEmpty()) {
            return endsWithCr;
        }
        if (endsWithCr && part.charAt(0) == '\n') {
            parts.append('\n');
        }
        parts.append(part);
        return part.charAt(part.length() - 1) == '\r';
    }

    static String getLineEndingAt(String content, int offset) {
        int safeOffset = Math.max(0, Math.min(offset, content.length()));
        int lineFeed = content.indexOf('\n', safeOffset);
        if (lineFeed == -1) {
            lineFeed = content.lastIndexOf('\n', safeOffset);
        }
        if (lineFeed == -1) {
            return content.indexOf('\r') >= 0 ? "\r" : "\n";
        }
        return (lineFeed > 0 && content.charAt(lineFeed - 1) == '\r') ? "\r\n" : "\n";
    }

    static List<TextReplacement> widenReplacementsToLines(
            String originalContent,
            String baseContent,
            List<TextReplacement> replacements
    ) {
        List<LineSpan> originalLines = getLineSpans(originalContent);
        List<LineSpan> baseLines = getLineSpans(baseContent);
        if (originalLines.size() != baseLines.size()) {
            throw new SandboxException(
                    "Cannot preserve unchanged lines because the base content has a different line count.");
        }

        List<TextReplacement> sorted = new ArrayList<>(replacements);
        sorted.sort(Comparator.comparingInt(TextReplacement::matchIndex));

        record LineGroup(int startLine, int endLine, List<TextReplacement> items) {}
        List<LineGroup> groups = new ArrayList<>();

        for (TextReplacement rep : sorted) {
            int[] range = getReplacementLineRange(baseLines, rep);
            int startLine = range[0];
            int endLine = range[1];
            if (!groups.isEmpty()) {
                LineGroup current = groups.get(groups.size() - 1);
                if (startLine < current.endLine()) {
                    current.items().add(rep);
                    groups.set(groups.size() - 1,
                            new LineGroup(current.startLine(), Math.max(current.endLine(), endLine), current.items()));
                    continue;
                }
            }
            List<TextReplacement> list = new ArrayList<>();
            list.add(rep);
            groups.add(new LineGroup(startLine, endLine, list));
        }

        List<TextReplacement> widened = new ArrayList<>(groups.size());
        for (LineGroup group : groups) {
            int groupStartOffset = baseLines.get(group.startLine()).start();
            int groupEndOffset = baseLines.get(group.endLine() - 1).end();
            int originalStart = originalLines.get(group.startLine()).start();
            int originalLength = originalLines.get(group.endLine() - 1).end() - originalStart;
            String updatedSlice = applyReplacements(
                    baseContent.substring(groupStartOffset, groupEndOffset),
                    group.items(),
                    groupStartOffset
            );
            widened.add(new TextReplacement(originalStart, originalLength, updatedSlice));
        }
        return widened;
    }

    public static EditDiff generateEditDiff(
            String baseContent,
            String newContent,
            List<TextReplacement> replacements,
            int contextLines
    ) {
        return EditDiffGenerator.generateEditDiff(baseContent, newContent, replacements, contextLines);
    }

    public static EditDiff generateDiffString(String oldContent, String newContent, int contextLines) {
        return EditDiffGenerator.generateDiffString(oldContent, newContent, contextLines);
    }

    private static List<LineSpan> getLineSpans(String content) {
        List<String> lines = EditDiffGenerator.splitLinesWithEndings(content);
        List<LineSpan> spans = new ArrayList<>(lines.size());
        int offset = 0;
        for (String line : lines) {
            int end = offset + line.length();
            spans.add(new LineSpan(offset, end));
            offset = end;
        }
        return spans;
    }

    private static int[] getReplacementLineRange(List<LineSpan> lines, TextReplacement replacement) {
        int replacementStart = replacement.matchIndex();
        int replacementEnd = replacement.matchIndex() + replacement.matchLength();

        int startLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            LineSpan line = lines.get(i);
            if (replacementStart >= line.start() && replacementStart < line.end()) {
                startLine = i;
                break;
            }
        }
        if (startLine == -1) {
            throw new SandboxException("Replacement range is outside the base content.");
        }

        int endLine = startLine;
        while (endLine < lines.size() && lines.get(endLine).end() < replacementEnd) {
            endLine++;
        }
        if (endLine >= lines.size()) {
            throw new SandboxException("Replacement range is outside the base content.");
        }

        return new int[]{startLine, endLine + 1};
    }

    private static String applyReplacements(String content, List<TextReplacement> replacements, int offset) {
        String result = content;
        for (int i = replacements.size() - 1; i >= 0; i--) {
            TextReplacement rep = replacements.get(i);
            int idx = rep.matchIndex() - offset;
            result = result.substring(0, idx) + rep.newText() + result.substring(idx + rep.matchLength());
        }
        return result;
    }

    private static int countFuzzyOccurrences(String content, String oldText) {
        String fuzzyContent = normalizeForFuzzyMatch(content);
        String fuzzyOldText = normalizeForFuzzyMatch(oldText);
        if (fuzzyOldText.isEmpty()) {
            return 0;
        }
        int count = 0;
        int pos = 0;
        int idx;
        while ((idx = fuzzyContent.indexOf(fuzzyOldText, pos)) >= 0) {
            count++;
            pos = idx + fuzzyOldText.length();
        }
        return count;
    }

    private static String trimEndJs(String line) {
        int end = line.length();
        while (end > 0) {
            char c = line.charAt(end - 1);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF') {
                end--;
            } else {
                break;
            }
        }
        return line.substring(0, end);
    }

    private static String notFoundMessage(String path, int editIndex, int totalEdits) {
        if (totalEdits == 1) {
            return "Could not find the exact text in " + path
                    + ". The old text must match exactly including all whitespace and newlines.";
        }
        return "Could not find edits[" + editIndex + "] in " + path
                + ". The oldText must match exactly including all whitespace and newlines.";
    }

    private static String duplicateMessage(String path, int editIndex, int totalEdits, int occurrences) {
        if (totalEdits == 1) {
            return "Found " + occurrences + " occurrences of the text in " + path
                    + ". The text must be unique. Please provide more context to make it unique.";
        }
        return "Found " + occurrences + " occurrences of edits[" + editIndex + "] in " + path
                + ". Each oldText must be unique. Please provide more context to make it unique.";
    }

    private static String emptyOldTextMessage(String path, int editIndex, int totalEdits) {
        if (totalEdits == 1) {
            return "oldText must not be empty in " + path + ".";
        }
        return "edits[" + editIndex + "].oldText must not be empty in " + path + ".";
    }

    private static String noChangeMessage(String path, int totalEdits) {
        if (totalEdits == 1) {
            return "No changes made to " + path
                    + ". The replacement produced identical content. This might indicate an issue with special characters or the text not existing as expected.";
        }
        return "No changes made to " + path + ". The replacements produced identical content.";
    }
}
