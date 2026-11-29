package dev.openhusky.sandbox;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Glob and grep search implementations backing {@link SandboxToolkit.GlobFilesTool}
 * and {@link SandboxToolkit.GrepFilesTool}.
 */
final class SandboxFileSearch {

    private static final int DEFAULT_GLOB_LIMIT = 1000;
    private static final int DEFAULT_GREP_LIMIT = 100;

    static final ToolSpec GLOB_SPEC = buildGlobSpec();
    static final ToolSpec GREP_SPEC = buildGrepSpec();

    private final AgentSandbox sandbox;

    SandboxFileSearch(AgentSandbox sandbox) {
        this.sandbox = sandbox;
    }

    ToolResult globFiles(Map<String, Object> arguments) {
        String pattern = SandboxToolArgs.optionalNonBlankString(arguments, "pattern");
        if (pattern == null) {
            return ToolResult.error("Missing required argument: pattern");
        }
        String basePath = SandboxToolArgs.optionalNonBlankString(arguments, "path");
        if (basePath == null) {
            basePath = SandboxPaths.ROOT;
        }
        Integer rawLimit = SandboxToolArgs.optionalIntBoxed(arguments, "limit");
        if (rawLimit == null) {
            rawLimit = SandboxToolArgs.optionalIntBoxed(arguments, "max_results");
        }
        int effectiveLimit = Math.max(1, rawLimit != null ? rawLimit : DEFAULT_GLOB_LIMIT);

        try {
            List<String> matches = sandbox.glob(pattern, basePath, effectiveLimit + 1);
            boolean resultLimitReached = matches.size() > effectiveLimit;
            List<String> shown = resultLimitReached ? matches.subList(0, effectiveLimit) : matches;

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("pattern", pattern);
            details.put("path", basePath);
            details.put("count", shown.size());

            if (shown.isEmpty()) {
                return ToolResult.okWithDetails("No files found matching pattern", details);
            }

            String rawOutput = String.join("\n", shown);
            OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                    rawOutput,
                    Integer.MAX_VALUE,
                    OutputTruncator.DEFAULT_MAX_BYTES
            );

            String resultOutput = truncation.content();
            List<String> notices = new ArrayList<>();
            if (resultLimitReached) {
                notices.add(effectiveLimit + " results limit reached. Use limit=" + (effectiveLimit * 2) + " for more, or refine pattern");
                details.put("resultLimitReached", effectiveLimit);
            }
            if (truncation.truncated()) {
                notices.add(OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES) + " limit reached");
                details.put("truncated", true);
                details.put("truncationBytes", truncation.outputBytes());
            }
            if (!notices.isEmpty()) {
                resultOutput += "\n\n[" + String.join(". ", notices) + "]";
            }
            return ToolResult.okWithDetails(resultOutput, details);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    ToolResult grepFiles(Map<String, Object> arguments) {
        String pattern = SandboxToolArgs.optionalRawString(arguments, "pattern");
        if (pattern == null || pattern.isEmpty()) {
            return ToolResult.error("Missing required argument: pattern");
        }
        String basePath = SandboxToolArgs.optionalNonBlankString(arguments, "path");
        if (basePath == null) {
            basePath = SandboxPaths.ROOT;
        }
        String fileGlob = SandboxToolArgs.optionalNonBlankString(arguments, "glob");
        boolean ignoreCase = SandboxToolArgs.optionalBooleanAny(arguments, false, "ignore_case", "ignoreCase", "case_insensitive");
        boolean literal = SandboxToolArgs.optionalBoolean(arguments, "literal", false);

        Integer rawContext = SandboxToolArgs.optionalIntBoxed(arguments, "context");
        if (rawContext == null) {
            rawContext = SandboxToolArgs.optionalIntBoxed(arguments, "context_lines");
        }
        int contextLines = Math.max(0, rawContext != null ? rawContext : 0);

        Integer rawLimit = SandboxToolArgs.optionalIntBoxed(arguments, "limit");
        if (rawLimit == null) {
            rawLimit = SandboxToolArgs.optionalIntBoxed(arguments, "max_matches");
        }
        int effectiveLimit = Math.max(1, rawLimit != null ? rawLimit : DEFAULT_GREP_LIMIT);

        GrepOptions options = GrepOptions.builder()
                .ignoreCase(ignoreCase)
                .literal(literal)
                .contextLines(contextLines)
                .maxMatches(effectiveLimit)
                .build();

        try {
            GrepResult result = sandbox.grep(pattern, basePath, fileGlob, options);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("pattern", pattern);
            details.put("path", basePath);
            details.put("literal", literal);
            details.put("ignoreCase", ignoreCase);
            details.put("context", contextLines);
            details.put("matchCount", result.matchCount());

            if (result.matchCount() == 0) {
                return ToolResult.okWithDetails("No matches found", details);
            }

            boolean linesTruncated = false;
            List<String> formatted = new ArrayList<>(result.entries().size());
            for (GrepResult.GrepEntry entry : result.entries()) {
                OutputTruncator.LineTruncation lt = OutputTruncator.truncateLine(entry.lineText());
                if (lt.wasTruncated()) {
                    linesTruncated = true;
                }
                String line = entry.match()
                        ? entry.relativePath() + ":" + entry.lineNumber() + ": " + lt.text()
                        : entry.relativePath() + "-" + entry.lineNumber() + "- " + lt.text();
                formatted.add(line);
            }

            OutputTruncator.TruncationResult truncation = OutputTruncator.truncateHead(
                    String.join("\n", formatted),
                    Integer.MAX_VALUE,
                    OutputTruncator.DEFAULT_MAX_BYTES
            );

            String output = truncation.content();
            List<String> notices = new ArrayList<>();
            if (result.matchLimitReached()) {
                notices.add(effectiveLimit + " matches limit reached. Use limit=" + (effectiveLimit * 2) + " for more, or refine pattern");
                details.put("matchLimitReached", effectiveLimit);
            }
            if (truncation.truncated()) {
                notices.add(OutputTruncator.formatSize(OutputTruncator.DEFAULT_MAX_BYTES) + " limit reached");
                details.put("truncated", true);
                details.put("truncationBytes", truncation.outputBytes());
            }
            if (linesTruncated) {
                notices.add("Some lines truncated to " + OutputTruncator.GREP_MAX_LINE_LENGTH + " chars. Use read_file tool to see full lines");
                details.put("linesTruncated", true);
            }
            if (!notices.isEmpty()) {
                output += "\n\n[" + String.join(". ", notices) + "]";
            }
            return ToolResult.okWithDetails(output, details);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    private static ToolSpec buildGlobSpec() {
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("pattern")
                .put("type", "string")
                .put("description", "Glob pattern relative to search directory, e.g. 'src/**/*.java'. Without '/', e.g. '*.java', matches file names at any depth.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Optional relative base directory (default: '.').");
        props.putObject("limit")
                .put("type", "integer")
                .put("description", "Maximum number of results (default: 1000).");
        props.putObject("max_results")
                .put("type", "integer")
                .put("description", "Backward-compatible alias for limit.");
        ArrayNode req = schema.putArray("required");
        req.add("pattern");
        return new ToolSpec(
                "glob_files",
                "Find files (not directories) matching a glob pattern inside the sandbox workspace, sorted by modification time descending.",
                schema
        );
    }

    private static ToolSpec buildGrepSpec() {
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("pattern")
                .put("type", "string")
                .put("description", "Regular expression (or literal string when literal=true) to search for.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Optional relative file or directory path (default: '.').");
        props.putObject("glob")
                .put("type", "string")
                .put("description", "Optional file filter glob such as '*.java' or 'src/**/*.java'.");
        props.putObject("ignore_case")
                .put("type", "boolean")
                .put("description", "Case-insensitive search (default: false).");
        props.putObject("literal")
                .put("type", "boolean")
                .put("description", "When true, treats pattern as a literal substring instead of regex (default: false).");
        props.putObject("context")
                .put("type", "integer")
                .put("description", "Number of lines to show before and after each match (default: 0).");
        props.putObject("limit")
                .put("type", "integer")
                .put("description", "Maximum matches to return (default: 100).");
        props.putObject("max_matches")
                .put("type", "integer")
                .put("description", "Backward-compatible alias for limit.");
        ArrayNode req = schema.putArray("required");
        req.add("pattern");
        return new ToolSpec(
                "grep_files",
                "Search UTF-8 text files inside the sandbox workspace with a regular expression (or literal substring when literal=true). Returns matching lines with 1-based line numbers and optional context.",
                schema
        );
    }
}
