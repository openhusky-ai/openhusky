package io.github.huskyruntime.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EditEngineTest {

    @Test
    void preservesUtf8BomAndCrlfOnUntouchedAndInsertedLines() {
        String raw = "\uFEFFline1\r\nline2\r\nline3\r\n";
        EditEngine.FullEditOutcome outcome = EditEngine.applyEdits(
                raw,
                List.of(new EditEngine.Edit("line2", "line2a\nline2b")),
                false,
                "win.txt"
        );

        assertEquals("\uFEFFline1\r\nline2a\r\nline2b\r\nline3\r\n", outcome.finalContent());
        assertEquals(1, outcome.replacementCount());
        assertEquals(2, outcome.editDiff().firstChangedLine());
        assertTrue(outcome.editDiff().diff().contains("-2 line2"));
        assertTrue(outcome.editDiff().diff().contains("+2 line2a"));
        assertTrue(outcome.editDiff().diff().contains("+3 line2b"));
    }

    @Test
    void preservesLoneCrMacEndingsWithoutMergingSeams() {
        String raw = "alpha\rbeta\rgamma\r";
        EditEngine.FullEditOutcome outcome = EditEngine.applyEdits(
                raw,
                List.of(new EditEngine.Edit("beta", "B1\nB2")),
                false,
                "mac.txt"
        );
        assertEquals("alpha\rB1\rB2\rgamma\r", outcome.finalContent());
    }

    @Test
    void fuzzyMatchesQuotesDashesSpacesTrailingWhitespaceWhilePreservingUntouchedLines() {
        // Untouched line 1 has smart quotes + trailing spaces + NBSP that MUST remain intact!
        // Line 2 has smart quotes, em-dash, NBSP, and trailing spaces matched fuzzily.
        String raw = "const untouched = \u201Ckeep\u201D;  \n"
                + "const msg = \u201Chello\u201D\u00A0\u2014\u00A0\u2018world\u2019;   \n"
                + "const end = \u2018stay\u2019;\t\n";

        EditEngine.FullEditOutcome outcome = EditEngine.applyEdits(
                raw,
                List.of(new EditEngine.Edit("const msg = \"hello\" - 'world';", "const msg = \"updated\";")),
                false,
                "fuzzy.js"
        );

        assertTrue(outcome.finalContent().startsWith("const untouched = \u201Ckeep\u201D;  \n"));
        assertTrue(outcome.finalContent().contains("const msg = \"updated\";\n"));
        assertTrue(outcome.finalContent().endsWith("const end = \u2018stay\u2019;\t\n"));
    }

    @Test
    void supportsBatchEditsAndRejectsOverlapsDuplicatesEmptyAndNoOp() {
        String content = "a = 1\nb = 2\nc = 3\nd = 4\n";
        EditEngine.FullEditOutcome batch = EditEngine.applyEdits(
                content,
                List.of(
                        new EditEngine.Edit("a = 1", "a = 10"),
                        new EditEngine.Edit("d = 4", "d = 40")
                ),
                false,
                "vars.txt"
        );
        assertEquals("a = 10\nb = 2\nc = 3\nd = 40\n", batch.finalContent());
        assertEquals(2, batch.replacementCount());
        assertEquals(1, batch.editDiff().firstChangedLine());

        // Overlapping edits rejected
        SandboxException overlap = assertThrows(SandboxException.class, () -> EditEngine.applyEdits(
                content,
                List.of(
                        new EditEngine.Edit("a = 1\nb = 2", "x"),
                        new EditEngine.Edit("b = 2\nc = 3", "y")
                ),
                false,
                "vars.txt"
        ));
        assertTrue(overlap.getMessage().contains("overlap"));

        // Empty oldText rejected
        SandboxException empty = assertThrows(SandboxException.class, () -> EditEngine.applyEdits(
                content,
                List.of(new EditEngine.Edit("", "x")),
                false,
                "vars.txt"
        ));
        assertTrue(empty.getMessage().contains("must not be empty"));

        // Duplicate ambiguity rejected
        SandboxException dup = assertThrows(SandboxException.class, () -> EditEngine.applyEdits(
                "dup\nother\ndup\n",
                List.of(new EditEngine.Edit("dup", "x")),
                false,
                "dup.txt"
        ));
        assertTrue(dup.getMessage().contains("2 occurrences"));

        // No-op rejected
        SandboxException noop = assertThrows(SandboxException.class, () -> EditEngine.applyEdits(
                content,
                List.of(new EditEngine.Edit("b = 2", "b = 2")),
                false,
                "vars.txt"
        ));
        assertTrue(noop.getMessage().contains("No changes made"));
    }

    @Test
    void windowedDiffSkipsFarApartUnchangedRegionsWithEllipsis() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 120; i++) {
            sb.append(String.format("line-%03d%n", i));
        }
        EditEngine.FullEditOutcome outcome = EditEngine.applyEdits(
                sb.toString(),
                List.of(
                        new EditEngine.Edit("line-003", "line-003-edited"),
                        new EditEngine.Edit("line-115", "line-115-edited")
                ),
                false,
                "long.txt"
        );

        String diff = outcome.editDiff().diff();
        assertEquals(3, outcome.editDiff().firstChangedLine());
        assertTrue(diff.contains("-  3 line-003"));
        assertTrue(diff.contains("+  3 line-003-edited"));
        assertTrue(diff.contains(" ..."));
        assertTrue(diff.contains("-115 line-115"));
        assertTrue(diff.contains("+115 line-115-edited"));
        // Line 60 is far outside both 32-line windows + 4-line context
        assertFalse(diff.contains("line-060"));
    }
}
