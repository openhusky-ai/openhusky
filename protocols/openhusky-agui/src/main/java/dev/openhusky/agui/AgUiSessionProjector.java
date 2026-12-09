package dev.openhusky.agui;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.session.SessionEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Projects an OpenHusky {@link SessionEntry} branch into AG-UI standard message lists and snapshots
 * for thread replay/reconnect, preserving full uncompacted {@link SessionEntry.MessageEntry} history.
 */
public final class AgUiSessionProjector {

    private static final int MAX_DERIVED_TITLE_CHARS = 80;
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    private AgUiSessionProjector() {}

    /**
     * Converts all {@link SessionEntry.MessageEntry} records in {@code branch} (across compaction
     * boundaries) into AG-UI standard message maps ({@code user}, {@code assistant}, {@code tool}).
     */
    public static List<Map<String, Object>> toMessages(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (SessionEntry entry : branch) {
            if (!(entry instanceof SessionEntry.MessageEntry me)) {
                continue;
            }
            Message msg = me.message();
            if (msg instanceof Message.UserMessage um) {
                out.add(projectUserMessage(me.id(), um));
            } else if (msg instanceof Message.AssistantMessage am) {
                out.add(projectAssistantMessage(me.id(), am));
            } else if (msg instanceof Message.ToolMessage tm) {
                projectToolMessage(me.id(), tm, out);
            } else if (msg instanceof Message.SystemMessage) {
                // System instructions are runtime config, not AG-UI chat messages.
            } else {
                throw new IllegalStateException("Unhandled Message: " + msg);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Builds an AG-UI {@link AgUiEvent.MessagesSnapshot} from {@code branch}.
     */
    public static AgUiEvent.MessagesSnapshot toMessagesSnapshot(List<SessionEntry> branch) {
        return new AgUiEvent.MessagesSnapshot(toMessages(branch), System.currentTimeMillis(), Map.of());
    }

    /**
     * Derives a concise display title from {@code branch}: prefers the latest non-blank
     * {@link SessionEntry.SessionInfoEntry#title()}, falling back to the first real user prompt.
     */
    public static Optional<String> deriveTitle(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return Optional.empty();
        }
        String explicitTitle = null;
        String firstUserPrompt = null;
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.SessionInfoEntry si) {
                if (si.title() != null && !si.title().isBlank()) {
                    explicitTitle = si.title().trim();
                }
            } else if (firstUserPrompt == null && entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.UserMessage um && isRealUserTurn(um)) {
                    String collapsed = collapseWhitespace(um.plainText());
                    if (!collapsed.isEmpty()) {
                        firstUserPrompt = collapsed;
                    }
                }
            }
        }
        if (explicitTitle != null) {
            return Optional.of(explicitTitle);
        }
        if (firstUserPrompt == null) {
            return Optional.empty();
        }
        if (firstUserPrompt.length() <= MAX_DERIVED_TITLE_CHARS) {
            return Optional.of(firstUserPrompt);
        }
        return Optional.of(firstUserPrompt.substring(0, MAX_DERIVED_TITLE_CHARS - 3).trim() + "...");
    }

    private static Map<String, Object> projectUserMessage(String entryId, Message.UserMessage um) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", entryId);
        out.put("role", "user");

        boolean hasImages = um.content().stream().anyMatch(ContentBlock.ImageBlock.class::isInstance);
        boolean hasDocuments = um.content().stream().anyMatch(ContentBlock.DocumentBlock.class::isInstance);
        if (!hasImages && !hasDocuments) {
            out.put("content", um.plainText());
        } else {
            List<Map<String, Object>> parts = new ArrayList<>(um.content().size());
            for (ContentBlock block : um.content()) {
                if (block instanceof ContentBlock.TextBlock tb) {
                    Map<String, Object> textPart = new LinkedHashMap<>();
                    textPart.put("type", "text");
                    textPart.put("text", tb.text());
                    parts.add(Collections.unmodifiableMap(textPart));
                } else if (block instanceof ContentBlock.ImageBlock ib) {
                    Map<String, Object> binPart = new LinkedHashMap<>();
                    binPart.put("type", "binary");
                    if (ib.mediaType() != null && !ib.mediaType().isBlank()) {
                        binPart.put("mimeType", ib.mediaType());
                    }
                    if (ib.base64Data() != null && !ib.base64Data().isBlank()) {
                        binPart.put("data", ib.base64Data());
                    } else if (ib.url() != null && !ib.url().isBlank()) {
                        binPart.put("url", ib.url());
                    }
                    parts.add(Collections.unmodifiableMap(binPart));
                } else if (block instanceof ContentBlock.DocumentBlock doc) {
                    Map<String, Object> binPart = new LinkedHashMap<>();
                    binPart.put("type", "binary");
                    if (doc.mediaType() != null) {
                        binPart.put("mimeType", doc.mediaType());
                    }
                    if (doc.filename() != null) {
                        binPart.put("filename", doc.filename());
                    }
                    if (doc.base64Data() != null) {
                        binPart.put("data", doc.base64Data());
                    } else if (doc.url() != null) {
                        binPart.put("url", doc.url());
                    } else if (doc.fileId() != null) {
                        binPart.put("fileId", doc.fileId());
                    }
                    parts.add(Collections.unmodifiableMap(binPart));
                }
            }
            out.put("content", List.copyOf(parts));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Object> projectAssistantMessage(String entryId, Message.AssistantMessage am) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", entryId);
        out.put("role", "assistant");

        StringBuilder textBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        List<Map<String, Object>> toolCalls = new ArrayList<>();

        for (ContentBlock block : am.content()) {
            if (block instanceof ContentBlock.TextBlock tb && !tb.text().isEmpty()) {
                if (!textBuf.isEmpty()) {
                    textBuf.append('\n');
                }
                textBuf.append(tb.text());
            } else if (block instanceof ContentBlock.ThinkingBlock th && !th.thinking().isEmpty()) {
                if (!reasoningBuf.isEmpty()) {
                    reasoningBuf.append('\n');
                }
                reasoningBuf.append(th.thinking());
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", tc.name());
                fn.put("arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}");
                Map<String, Object> tcMap = new LinkedHashMap<>();
                tcMap.put("id", tc.id());
                tcMap.put("type", "function");
                tcMap.put("function", Collections.unmodifiableMap(fn));
                toolCalls.add(Collections.unmodifiableMap(tcMap));
            }
        }

        if (!textBuf.isEmpty()) {
            out.put("content", textBuf.toString());
        } else if (toolCalls.isEmpty() && reasoningBuf.isEmpty()) {
            out.put("content", "");
        }
        if (!reasoningBuf.isEmpty()) {
            out.put("reasoning", reasoningBuf.toString());
        }
        if (!toolCalls.isEmpty()) {
            out.put("toolCalls", List.copyOf(toolCalls));
        }
        return Collections.unmodifiableMap(out);
    }

    private static void projectToolMessage(String entryId, Message.ToolMessage tm, List<Map<String, Object>> out) {
        List<ContentBlock.ToolResultBlock> results = tm.toolResults();
        Map<?, ?> toolDetails = asMap(tm.metadata().get("toolDetails"));
        Map<?, ?> approvalMods = asMap(tm.metadata().get("approvalModifications"));
        boolean multi = results.size() > 1;

        for (ContentBlock.ToolResultBlock tr : results) {
            Map<String, Object> tMsg = new LinkedHashMap<>();
            tMsg.put("id", multi ? entryId + ":" + tr.toolCallId() : entryId);
            tMsg.put("role", "tool");
            tMsg.put("toolCallId", tr.toolCallId());
            tMsg.put("toolName", tr.toolName());
            tMsg.put("content", tr.plainText());
            tMsg.put("isError", tr.isError());
            if (toolDetails != null) {
                Object detailsObj = toolDetails.get(tr.toolCallId());
                if (detailsObj instanceof Map<?, ?> detailsMap && !detailsMap.isEmpty()) {
                    tMsg.put("details", detailsMap);
                }
            }
            if (approvalMods != null) {
                Object modObj = approvalMods.get(tr.toolCallId());
                if (modObj instanceof String modJson && !modJson.isBlank()) {
                    tMsg.put("modifiedArguments", modJson);
                }
            }
            out.add(Collections.unmodifiableMap(tMsg));
        }
    }

    private static boolean isRealUserTurn(Message.UserMessage um) {
        Map<String, Object> meta = um.metadata();
        if (meta == null || meta.isEmpty()) {
            return true;
        }
        return !Boolean.TRUE.equals(meta.get("steering"))
                && !Boolean.TRUE.equals(meta.get("structuredOutputRetry"))
                && meta.get("compactionEntryId") == null;
    }

    private static String collapseWhitespace(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return WHITESPACE_PATTERN.matcher(text.trim()).replaceAll(" ");
    }

    private static Map<?, ?> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? m : null;
    }
}
