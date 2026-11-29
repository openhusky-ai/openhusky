package dev.openhusky.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.ToolResult;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * File write and surgical edit implementations backing {@link SandboxToolkit.WriteFileTool}
 * and {@link SandboxToolkit.EditFileTool}.
 */
final class SandboxFileWriter {

    static final ToolSpec WRITE_SPEC = buildWriteSpec();
    static final ToolSpec EDIT_SPEC = buildEditSpec();

    private final AgentSandbox sandbox;
    private final int maxReadBytes;
    private final int maxWriteBytes;

    SandboxFileWriter(AgentSandbox sandbox, int maxReadBytes, int maxWriteBytes) {
        this.sandbox = sandbox;
        this.maxReadBytes = maxReadBytes;
        this.maxWriteBytes = maxWriteBytes;
    }

    ToolResult writeFile(Map<String, Object> arguments) {
        String path = SandboxToolArgs.optionalNonBlankString(arguments, "path");
        if (path == null) {
            return ToolResult.error("Missing required argument: path");
        }
        String content = SandboxToolArgs.optionalRawString(arguments, "content");
        if (content == null) {
            return ToolResult.error("Missing required argument: content");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxWriteBytes) {
            return ToolResult.error("Content exceeds maxWriteBytes (" + bytes.length + " > " + maxWriteBytes + ")");
        }
        try {
            sandbox.writeBytes(path, bytes);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }

        int lines = SandboxToolArgs.splitLines(content).size();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("path", path);
        details.put("bytes", bytes.length);
        details.put("lines", lines);
        return ToolResult.okWithDetails(
                "Wrote " + bytes.length + " bytes (" + lines + " lines) to '" + path + "'.",
                details);
    }

    ToolResult editFile(Map<String, Object> arguments) {
        String path = SandboxToolArgs.optionalNonBlankString(arguments, "path");
        if (path == null) {
            return ToolResult.error("Missing required argument: path");
        }

        List<EditEngine.Edit> edits = new ArrayList<>();
        String parseError = parseEdits(arguments, edits);
        if (parseError != null) {
            return ToolResult.error(parseError);
        }
        if (edits.isEmpty()) {
            return ToolResult.error("Edit tool input is invalid. Provide 'edits' or 'old_text' and 'new_text'.");
        }

        boolean replaceAll = SandboxToolArgs.optionalBoolean(arguments, "replace_all", false);

        final byte[] bytes;
        try {
            bytes = sandbox.readBytes(path, maxReadBytes);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }

        if (SandboxToolArgs.hasNullByte(bytes)) {
            return ToolResult.error("Cannot edit binary file: '" + path + "'");
        }
        final String content;
        try {
            content = SandboxToolArgs.decodeStrictUtf8(bytes);
        } catch (CharacterCodingException e) {
            return ToolResult.error("File '" + path + "' is not valid UTF-8 text");
        }

        final EditEngine.FullEditOutcome outcome;
        try {
            outcome = EditEngine.applyEdits(content, edits, replaceAll, path);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }

        byte[] updatedBytes = outcome.finalContent().getBytes(StandardCharsets.UTF_8);
        if (updatedBytes.length > maxWriteBytes) {
            return ToolResult.error("Edited content exceeds maxWriteBytes ("
                    + updatedBytes.length + " > " + maxWriteBytes + ")");
        }

        try {
            sandbox.writeBytes(path, updatedBytes);
        } catch (SandboxException e) {
            return ToolResult.error(e.getMessage());
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("path", path);
        details.put("replacements", outcome.replacementCount());
        details.put("bytes", updatedBytes.length);
        details.put("diff", outcome.editDiff().diff());
        if (outcome.editDiff().firstChangedLine() != null) {
            details.put("firstChangedLine", outcome.editDiff().firstChangedLine());
        }

        StringBuilder summary = new StringBuilder();
        summary.append("Successfully replaced ").append(outcome.replacementCount())
                .append(" block(s) in ").append(path).append('.');
        String diff = outcome.editDiff().diff();
        if (!diff.isEmpty()) {
            OutputTruncator.TruncationResult diffTrunc = OutputTruncator.truncateHead(diff);
            summary.append("\n\n").append(diffTrunc.content());
            if (diffTrunc.truncated()) {
                summary.append("\n... [diff truncated]");
            }
        }
        return ToolResult.okWithDetails(summary.toString(), details);
    }

    private static String parseEdits(Map<String, Object> arguments, List<EditEngine.Edit> out) {
        if (arguments == null) {
            return null;
        }
        Object rawEdits = arguments.get("edits");
        if (rawEdits instanceof String jsonStr) {
            String trimmed = jsonStr.trim();
            if (!trimmed.isEmpty()) {
                try {
                    JsonNode node = SandboxToolArgs.MAPPER.readTree(trimmed);
                    if (node.isArray()) {
                        for (JsonNode item : node) {
                            EditEngine.Edit parsed = extractEditFromJson(item);
                            if (parsed == null) {
                                return "Invalid item in edits: each item must have string old_text/oldText and new_text/newText.";
                            }
                            out.add(parsed);
                        }
                    } else if (node.isObject()) {
                        EditEngine.Edit parsed = extractEditFromJson(node);
                        if (parsed == null) {
                            return "Invalid edits object: must have string old_text/oldText and new_text/newText.";
                        }
                        out.add(parsed);
                    }
                } catch (Exception ignored) {
                    return "Invalid JSON string for edits.";
                }
            }
        } else if (rawEdits instanceof Map<?, ?> singleMap) {
            EditEngine.Edit parsed = extractEditFromMap(singleMap);
            if (parsed == null) {
                return "Invalid edits object: must have string old_text/oldText and new_text/newText.";
            }
            out.add(parsed);
        } else if (rawEdits instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    return "Invalid item in edits: expected object with old_text/oldText and new_text/newText.";
                }
                EditEngine.Edit parsed = extractEditFromMap(map);
                if (parsed == null) {
                    return "Invalid item in edits: each item must have string old_text/oldText and new_text/newText.";
                }
                out.add(parsed);
            }
        }

        String legacyOld = SandboxToolArgs.optionalRawStringAny(arguments, "old_text", "oldText");
        String legacyNew = SandboxToolArgs.optionalRawStringAny(arguments, "new_text", "newText");
        if (legacyOld != null || legacyNew != null) {
            if (legacyOld == null) {
                return "Missing required argument: old_text";
            }
            if (legacyNew == null) {
                return "Missing required argument: new_text";
            }
            out.add(new EditEngine.Edit(legacyOld, legacyNew));
        }
        return null;
    }

    private static EditEngine.Edit extractEditFromMap(Map<?, ?> map) {
        Object oldObj = map.containsKey("old_text") ? map.get("old_text") : map.get("oldText");
        Object newObj = map.containsKey("new_text") ? map.get("new_text") : map.get("newText");
        if (oldObj instanceof String oldStr && newObj instanceof String newStr) {
            return new EditEngine.Edit(oldStr, newStr);
        }
        return null;
    }

    private static EditEngine.Edit extractEditFromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode oldNode = node.has("old_text") ? node.get("old_text") : node.get("oldText");
        JsonNode newNode = node.has("new_text") ? node.get("new_text") : node.get("newText");
        if (oldNode != null && oldNode.isTextual() && newNode != null && newNode.isTextual()) {
            return new EditEngine.Edit(oldNode.asText(), newNode.asText());
        }
        return null;
    }

    private static ToolSpec buildWriteSpec() {
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Relative file path inside the sandbox workspace.");
        props.putObject("content")
                .put("type", "string")
                .put("description", "Full UTF-8 text content to write.");
        ArrayNode req = schema.putArray("required");
        req.add("path");
        req.add("content");
        return new ToolSpec(
                "write_file",
                "Create or fully replace a UTF-8 text file in the sandbox workspace, creating parent directories automatically. Read an existing file before overwriting and prefer edit_file for targeted changes.",
                schema
        );
    }

    private static ToolSpec buildEditSpec() {
        ObjectNode schema = SandboxToolArgs.MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Relative path to the UTF-8 text file to edit.");
        ObjectNode editsProp = props.putObject("edits");
        editsProp.put("type", "array")
                .put("description", "One or more targeted replacements matched against the original file (non-overlapping).");
        ObjectNode itemSchema = editsProp.putObject("items");
        itemSchema.put("type", "object");
        ObjectNode itemProps = itemSchema.putObject("properties");
        itemProps.putObject("old_text")
                .put("type", "string")
                .put("description", "Text anchor to replace (also accepts oldText).");
        itemProps.putObject("new_text")
                .put("type", "string")
                .put("description", "Replacement text (also accepts newText).");
        itemSchema.putArray("required").add("old_text").add("new_text");

        props.putObject("old_text")
                .put("type", "string")
                .put("description", "Single-edit text anchor to replace (backward-compatible alternative to edits).");
        props.putObject("new_text")
                .put("type", "string")
                .put("description", "Single-edit replacement text.");
        props.putObject("replace_all")
                .put("type", "boolean")
                .put("description", "Replace all occurrences in single-edit mode (default: false).");
        ArrayNode req = schema.putArray("required");
        req.add("path");
        return new ToolSpec(
                "edit_file",
                "Edit an existing UTF-8 text file by replacing literal text (supports batch edits[], replace_all, BOM/CRLF preservation, fuzzy Unicode/whitespace fallback, and unified diff output). When replace_all is false, old_text must match uniquely; use an empty new_text to delete a match.",
                schema
        );
    }
}
