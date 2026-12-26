package dev.openhusky.ai.transform;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cross-provider message normalizer for portable multi-turn conversation history.
 *
 * <p>Guarantees lossless thinking-signature handoff within the same model/provider, safe stripping
 * of incompatible thinking blocks across providers, deterministic {@code toolCallId} normalization
 * synced across {@link ContentBlock.ToolCallBlock} and {@link ContentBlock.ToolResultBlock},
 * skipped errored/aborted assistant messages, and synthetic error results for orphaned tool calls.</p>
 */
public final class MessageTransformer {

    public static final String META_PROVIDER = "provider";
    public static final String META_MODEL = "model";
    public static final String META_PROTOCOL = "protocol";

    private static final Pattern ANTHROPIC_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final Pattern DISALLOWED_ID_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");

    private MessageTransformer() {}

    /** Transformed message list alongside the raw-to-normalized {@code toolCallId} mapping. */
    public record TransformResult(List<Message> messages, Map<String, String> toolCallIdMap) {
        public TransformResult {
            messages = messages == null ? List.of() : List.copyOf(messages);
            toolCallIdMap = toolCallIdMap == null ? Map.of() : Map.copyOf(toolCallIdMap);
        }
    }

    public static List<Message> transform(List<Message> messages, ModelSpec targetModel) {
        return transform(messages, Target.from(targetModel));
    }

    public static List<Message> transform(List<Message> messages, Target target) {
        return transformWithIdMap(messages, target).messages();
    }

    public static TransformResult transformWithIdMap(List<Message> messages, Target target) {
        Objects.requireNonNull(target, "target");
        if (messages == null || messages.isEmpty()) {
            return new TransformResult(List.of(), Map.of());
        }

        // Pass 1: thinking-block filtering, cross-provider toolCallId normalization, and toolResult ID remapping.
        Map<String, String> toolCallIdMap = new HashMap<>();
        List<Message> pass1 = new ArrayList<>(messages.size());

        for (Message msg : messages) {
            if (msg == null) {
                continue;
            }
            if (msg instanceof Message.SystemMessage || msg instanceof Message.UserMessage) {
                pass1.add(msg);
                continue;
            }
            if (msg instanceof Message.ToolMessage tm) {
                pass1.add(remapToolResults(tm, toolCallIdMap));
                continue;
            }
            if (msg instanceof Message.AssistantMessage am) {
                if (am.stopReason() == StopReason.ERROR || am.stopReason() == StopReason.ABORTED) {
                    continue;
                }
                Message.AssistantMessage transformedAssistant = transformAssistant(am, target, toolCallIdMap);
                if (transformedAssistant != null) {
                    pass1.add(transformedAssistant);
                }
            }
        }

        // Pass 2: synthesize error results for orphaned tool calls while preserving system message ordering.
        List<Message> result = new ArrayList<>(pass1.size());
        List<ContentBlock.ToolCallBlock> pendingToolCalls = new ArrayList<>();
        Set<String> existingToolResultIds = new HashSet<>();
        List<Message> heldSystemMessages = new ArrayList<>();

        for (Message msg : pass1) {
            if (msg instanceof Message.AssistantMessage am) {
                closePendingToolCalls(result, pendingToolCalls, existingToolResultIds, heldSystemMessages);
                List<ContentBlock.ToolCallBlock> toolCalls = am.toolCalls();
                if (!toolCalls.isEmpty()) {
                    pendingToolCalls.addAll(toolCalls);
                }
                result.add(am);
            } else if (msg instanceof Message.ToolMessage tm) {
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    existingToolResultIds.add(tr.toolCallId());
                }
                result.add(tm);
            } else if (msg instanceof Message.SystemMessage sm) {
                if (!pendingToolCalls.isEmpty()) {
                    heldSystemMessages.add(sm);
                } else {
                    result.add(sm);
                }
            } else if (msg instanceof Message.UserMessage um) {
                closePendingToolCalls(result, pendingToolCalls, existingToolResultIds, heldSystemMessages);
                result.add(um);
            } else {
                result.add(msg);
            }
        }
        closePendingToolCalls(result, pendingToolCalls, existingToolResultIds, heldSystemMessages);

        return new TransformResult(result, toolCallIdMap);
    }

    private static Message.AssistantMessage transformAssistant(
            Message.AssistantMessage am,
            Target target,
            Map<String, String> toolCallIdMap
    ) {
        boolean sameModel = isSameModel(am.metadata(), target);
        List<ContentBlock> outBlocks = new ArrayList<>(am.content().size());

        for (ContentBlock block : am.content()) {
            if (block instanceof ContentBlock.ThinkingBlock tb) {
                if (!sameModel) {
                    continue;
                }
                boolean hasSignature = tb.signature() != null && !tb.signature().isBlank();
                if (target.protocol() == ModelSpec.Protocol.ANTHROPIC_MESSAGES && !tb.redacted() && !hasSignature) {
                    continue;
                }
                if (tb.redacted() || hasSignature || !tb.thinking().isBlank()) {
                    outBlocks.add(tb);
                }
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                String normalizedId = normalizeToolCallId(tc.id(), target, sameModel);
                String keptSignature = sameModel ? tc.thoughtSignature() : null;
                if (!normalizedId.equals(tc.id()) || !Objects.equals(keptSignature, tc.thoughtSignature())) {
                    if (!normalizedId.equals(tc.id())) {
                        toolCallIdMap.put(tc.id(), normalizedId);
                    }
                    outBlocks.add(new ContentBlock.ToolCallBlock(normalizedId, tc.name(), tc.argumentsJson(), keptSignature));
                } else {
                    outBlocks.add(tc);
                }
            } else {
                outBlocks.add(block);
            }
        }

        if (!hasMeaningfulAssistantContent(outBlocks)) {
            return null;
        }
        return new Message.AssistantMessage(outBlocks, am.stopReason(), am.usage(), am.metadata());
    }

    private static Message.ToolMessage remapToolResults(Message.ToolMessage tm, Map<String, String> toolCallIdMap) {
        if (toolCallIdMap.isEmpty()) {
            return tm;
        }
        boolean changed = false;
        List<ContentBlock> updated = new ArrayList<>(tm.content().size());
        for (ContentBlock block : tm.content()) {
            if (block instanceof ContentBlock.ToolResultBlock tr) {
                String mappedId = toolCallIdMap.get(tr.toolCallId());
                if (mappedId != null && !mappedId.equals(tr.toolCallId())) {
                    changed = true;
                    updated.add(new ContentBlock.ToolResultBlock(mappedId, tr.toolName(), tr.content(), tr.isError()));
                } else {
                    updated.add(tr);
                }
            } else {
                updated.add(block);
            }
        }
        return changed ? new Message.ToolMessage(updated, tm.metadata()) : tm;
    }

    private static void closePendingToolCalls(
            List<Message> result,
            List<ContentBlock.ToolCallBlock> pendingToolCalls,
            Set<String> existingToolResultIds,
            List<Message> heldSystemMessages
    ) {
        if (!pendingToolCalls.isEmpty()) {
            List<ContentBlock.ToolResultBlock> missing = new ArrayList<>();
            for (ContentBlock.ToolCallBlock tc : pendingToolCalls) {
                if (!existingToolResultIds.contains(tc.id())) {
                    missing.add(ContentBlock.ToolResultBlock.text(tc.id(), tc.name(), "No result provided", true));
                }
            }
            if (!missing.isEmpty()) {
                result.add(Message.ToolMessage.of(missing));
            }
            pendingToolCalls.clear();
            existingToolResultIds.clear();
        }
        if (!heldSystemMessages.isEmpty()) {
            result.addAll(heldSystemMessages);
            heldSystemMessages.clear();
        }
    }

    private static boolean isSameModel(Map<String, Object> metadata, Target target) {
        if (metadata == null || metadata.isEmpty()) {
            return false;
        }
        String provider = stringMeta(metadata, META_PROVIDER, "providerId");
        String model = stringMeta(metadata, META_MODEL, "modelId");
        if (provider == null || model == null) {
            return false;
        }
        if (!provider.equals(target.providerId()) || !model.equals(target.modelId())) {
            return false;
        }
        String protocol = stringMeta(metadata, META_PROTOCOL, null);
        return protocol == null || protocol.equals(target.protocol().name());
    }

    private static String stringMeta(Map<String, Object> metadata, String primaryKey, String fallbackKey) {
        Object val = metadata.get(primaryKey);
        if (val == null && fallbackKey != null) {
            val = metadata.get(fallbackKey);
        }
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static boolean hasMeaningfulAssistantContent(List<ContentBlock> blocks) {
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.TextBlock tb) {
                if (!tb.text().isBlank()) {
                    return true;
                }
            } else {
                return true;
            }
        }
        return false;
    }

    private static String normalizeToolCallId(String id, Target target, boolean sameModel) {
        if (target.protocol() == ModelSpec.Protocol.ANTHROPIC_MESSAGES) {
            if (ANTHROPIC_ID_PATTERN.matcher(id).matches()) {
                return id;
            }
            String sanitized = DISALLOWED_ID_CHARS.matcher(id).replaceAll("_");
            if (sanitized.isEmpty()) {
                return "tc_" + shortHash(id, 12);
            }
            if (sanitized.length() <= 64) {
                // Include a deterministic prefix/hash when characters were replaced to avoid collisions like a|b vs a_b.
                String hash = shortHash(id, 8);
                if (sanitized.length() + 1 + hash.length() <= 64) {
                    return sanitized + "_" + hash;
                }
            }
            String hash = shortHash(id, 12);
            return sanitized.substring(0, 64 - 1 - hash.length()) + "_" + hash;
        }

        if (target.protocol() == ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS) {
            if (id.contains("|")) {
                int sep = id.indexOf('|');
                String callId = DISALLOWED_ID_CHARS.matcher(id.substring(0, sep)).replaceAll("_");
                String itemId = DISALLOWED_ID_CHARS.matcher(id.substring(sep + 1)).replaceAll("_");
                String combined = itemId.isEmpty() ? callId : callId + "_" + itemId;
                if (combined.length() <= 40 && !combined.isEmpty()) {
                    return combined;
                }
                String hash = shortHash(id, 8);
                String prefix = callId.isEmpty() ? "tc" : callId.substring(0, Math.min(callId.length(), 40 - 1 - hash.length()));
                return prefix + "_" + hash;
            }
            if (!sameModel && id.length() > 40) {
                String hash = shortHash(id, 8);
                return id.substring(0, 40 - 1 - hash.length()) + "_" + hash;
            }
            return id;
        }

        if (target.protocol() == ModelSpec.Protocol.OPENAI_RESPONSES && !sameModel) {
            if (id.contains("|")) {
                int sep = id.indexOf('|');
                String callPart = sanitizeTruncate(id.substring(0, sep), 64);
                String itemPart = sanitizeTruncate(id.substring(sep + 1), 64);
                if (!itemPart.startsWith("fc_")) {
                    itemPart = sanitizeTruncate("fc_" + shortHash(id.substring(sep + 1), 16), 64);
                }
                return callPart + "|" + itemPart;
            }
            return sanitizeTruncate(id, 64);
        }

        if (target.protocol() == ModelSpec.Protocol.GOOGLE_GEMINI && !sameModel) {
            if (ANTHROPIC_ID_PATTERN.matcher(id).matches()) {
                return id;
            }
            String sanitized = sanitizeTruncate(id, 64);
            return sanitized.isEmpty() ? "tc_" + shortHash(id, 12) : sanitized;
        }

        return id;
    }

    private static String sanitizeTruncate(String part, int maxLen) {
        String sanitized = DISALLOWED_ID_CHARS.matcher(part).replaceAll("_");
        if (sanitized.length() > maxLen) {
            sanitized = sanitized.substring(0, maxLen);
        }
        return sanitized.replaceAll("_+$", "");
    }

    private static String shortHash(String input, int hexChars) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return hex.substring(0, Math.min(hexChars, hex.length()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record Target(
            ModelSpec.Protocol protocol,
            String providerId,
            String modelId
    ) {
        public Target {
            protocol = Objects.requireNonNull(protocol, "protocol");
            providerId = providerId == null ? "" : providerId;
            modelId = modelId == null ? "" : modelId;
        }

        public static Target from(ModelSpec spec) {
            Objects.requireNonNull(spec, "spec");
            return new Target(spec.protocol(), spec.provider(), spec.id());
        }
    }
}
