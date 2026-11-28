package io.github.huskyruntime.skills;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FrontmatterParserTest {

    @Test
    void parsesMinimalValidSkillWithBomAndCrlf() {
        String raw = "\uFEFF---\r\n"
                + "name: a\r\n"
                + "description: Minimal single-char skill.\r\n"
                + "---\r\n\r\n"
                + "# Body\r\nLine 2\r\n";

        FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(raw, "unit-test");
        assertEquals("a", parsed.metadata().name());
        assertEquals("Minimal single-char skill.", parsed.metadata().description());
        assertNull(parsed.metadata().license());
        assertNull(parsed.metadata().compatibility());
        assertTrue(parsed.metadata().allowedTools().isEmpty());
        assertTrue(parsed.metadata().metadata().isEmpty());
        assertEquals("unit-test", parsed.metadata().sourceDescription());
        assertEquals("# Body\nLine 2", parsed.body());
    }

    @Test
    void parsesQuotesCommentsMultilineBlocksNestedMetadataAndAllowedTools() {
        String raw = """
                ---
                # leading comment
                name: "order-triage" # inline comment
                description: >-
                  Handles customer order issues
                  and refunds.

                  Supports escalation.
                license: 'MIT ''custom'' # not a comment'
                compatibility: |
                  JDK 21+
                  Requires network
                allowed-tools: [Read, "Bash(git:*)", 'Grep'] # trailing comment
                metadata:
                  owner: "platform-team"
                  tier: gold # comment
                ---
                ...
                # Instructions
                Use `refund-matrix.md`.
                """;
        // Verify ... delimiter works too in a separate assertion; here --- closes frontmatter.
        FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(raw);
        SkillMetadata meta = parsed.metadata();
        assertEquals("order-triage", meta.name());
        assertEquals("Handles customer order issues and refunds.\nSupports escalation.", meta.description());
        assertEquals("MIT 'custom' # not a comment", meta.license());
        assertEquals("JDK 21+\nRequires network\n", meta.compatibility());
        assertEquals(List.of("Read", "Bash(git:*)", "Grep"), meta.allowedTools());
        assertEquals(Map.of("owner", "platform-team", "tier", "gold"), meta.metadata());
        assertEquals("...\n# Instructions\nUse `refund-matrix.md`.", parsed.body());
    }

    @Test
    void supportsLiteralStripKeepFoldedAndSpaceOrBlockAllowedTools() {
        String raw = """
                ---
                name: block-test
                description: |-
                  Line A
                  Line B
                compatibility: >+
                  First part
                  second part

                allowed-tools: Read Bash Grep
                ---
                Body
                """;
        FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(raw);
        assertEquals("Line A\nLine B", parsed.metadata().description());
        assertEquals("First part second part\n\n", parsed.metadata().compatibility());
        assertEquals(List.of("Read", "Bash", "Grep"), parsed.metadata().allowedTools());

        String blockList = """
                ---
                name: block-list
                description: "Line 1\\nLine 2\\t\\"quoted\\" \\\\ok"
                allowed-tools:
                  - Read
                  - "Write" # comment
                  - 'Edit'
                ---
                ...
                """;
        // Closing ... when frontmatter is closed by --- or ...
        FrontmatterParser.ParsedSkill parsedBlock = FrontmatterParser.parse(blockList.replace("\n...\n", "\n---\n"));
        assertEquals("Line 1\nLine 2\t\"quoted\" \\ok", parsedBlock.metadata().description());
        assertEquals(List.of("Read", "Write", "Edit"), parsedBlock.metadata().allowedTools());

        String dotClose = """
                ---
                name: dot-close
                description: Closed with dots
                ...
                Hello
                """;
        FrontmatterParser.ParsedSkill parsedDot = FrontmatterParser.parse(dotClose);
        assertEquals("dot-close", parsedDot.metadata().name());
        assertEquals("Hello", parsedDot.body());
    }

    @Test
    void enforcesAgentSkillsValidationRules() {
        // Missing delimiters
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("name: a\ndescription: b"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: a\ndescription: b\n"));

        // Invalid names
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\ndescription: missing name\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: UpperCase\ndescription: d\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: bad--name\ndescription: d\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: -leading\ndescription: d\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: trailing-\ndescription: d\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: bad_underscore\ndescription: d\n---\n"));
        String tooLongName = "a".repeat(65);
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: " + tooLongName + "\ndescription: d\n---\n"));

        // Invalid descriptions
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: valid-name\n---\n"));
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: valid-name\ndescription: \"   \"\n---\n"));
        String tooLongDesc = "x".repeat(1025);
        assertThrows(SkillException.class, () -> FrontmatterParser.parse("---\nname: valid-name\ndescription: " + tooLongDesc + "\n---\n"));

        // Invalid compatibility (> 500 chars)
        String tooLongCompat = "c".repeat(501);
        assertThrows(SkillException.class, () -> FrontmatterParser.parse(
                "---\nname: valid-name\ndescription: ok\ncompatibility: " + tooLongCompat + "\n---\n"));
    }
}
