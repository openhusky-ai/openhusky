package dev.openhusky.a2a.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.a2a.model.AgentCapabilities;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentInterface;
import dev.openhusky.a2a.model.AgentProvider;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.tool.AgentTool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private mapper converting between OpenHusky core messages/events/metadata
 * and A2A wire models ({@link A2aStreamEvent}, {@link A2aMessage}, {@link AgentCard}).
 */
final class A2aMessageMapper {

    private A2aMessageMapper() {}

    static A2aStreamEvent mapAgentEvent(
            String taskId,
            String contextId,
            String streamArtifactId,
            StringBuilder streamedText,
            AgentEvent event
    ) {
        if (event instanceof AgentEvent.TextDelta td) {
            if (td.delta() != null && !td.delta().isEmpty()) {
                streamedText.append(td.delta());
                A2aArtifact chunk = A2aArtifact.text(streamArtifactId, "response", td.delta());
                return new A2aStreamEvent.TaskArtifactUpdateEvent(
                        taskId, contextId, chunk, true, false, Map.of());
            }
        } else if (event instanceof AgentEvent.ToolCallStarted tcs) {
            A2aTaskStatus status = A2aTaskStatus.of(
                    A2aTaskState.WORKING,
                    A2aMessage.agentText("Calling tool: " + tcs.toolName(), contextId, taskId)
            );
            return new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, status, false, Map.of("toolName", tcs.toolName(), "toolCallId", tcs.toolCallId()));
        } else if (event instanceof AgentEvent.ToolCallProgress tcp) {
            if (tcp.message() != null && !tcp.message().isBlank()) {
                A2aTaskStatus status = A2aTaskStatus.of(
                        A2aTaskState.WORKING,
                        A2aMessage.agentText(tcp.message(), contextId, taskId)
                );
                return new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, status, false, Map.of("toolName", tcp.toolName()));
            }
        } else if (event instanceof AgentEvent.StepStarted ss) {
            if (ss.stepIndex() > 1) {
                A2aTaskStatus status = A2aTaskStatus.of(
                        A2aTaskState.WORKING,
                        A2aMessage.agentText("Step " + ss.stepIndex(), contextId, taskId)
                );
                return new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, status, false, Map.of("stepIndex", ss.stepIndex()));
            }
        }
        return null;
    }

    static A2aMessage buildPendingApprovalMessage(
            PendingApprovalInfo info,
            String contextId,
            String taskId
    ) {
        Map<String, Object> approvalData = new LinkedHashMap<>();
        approvalData.put("approvalId", info.approvalId());
        if (info.runId() != null) {
            approvalData.put("runId", info.runId());
        }
        approvalData.put("toolCallId", info.toolCallId());
        approvalData.put("toolName", info.toolName());
        approvalData.put("arguments", parseArgumentsObjectOrRaw(info.argumentsJson()));
        if (info.argumentsJson() != null) {
            approvalData.put("argumentsJson", info.argumentsJson());
        }
        if (info.reason() != null) {
            approvalData.put("reason", info.reason());
        }

        String promptText = "Approval required for tool '" + info.toolName() + "'"
                + (info.reason() != null && !info.reason().isBlank() ? ": " + info.reason() : "");
        return A2aMessage.agent(
                List.of(A2aPart.text(promptText), A2aPart.data(approvalData)),
                contextId,
                taskId
        );
    }

    static Message.UserMessage toUserMessage(A2aMessage incoming) {
        List<ContentBlock> blocks = new ArrayList<>();
        for (A2aPart part : incoming.parts()) {
            if (part instanceof A2aPart.TextPart tp) {
                if (tp.text() != null && !tp.text().isEmpty()) {
                    blocks.add(new ContentBlock.TextBlock(tp.text()));
                }
            } else if (part instanceof A2aPart.DataPart dp) {
                if (!dp.data().isEmpty()) {
                    blocks.add(new ContentBlock.TextBlock(A2aJsonRpcCodec.toJson(dp.data())));
                }
            } else if (part instanceof A2aPart.FilePart fp) {
                A2aPart.FileContent fc = fp.file();
                boolean hasBytes = fc.bytes() != null && !fc.bytes().isBlank();
                boolean hasUri = fc.uri() != null && !fc.uri().isBlank();
                boolean isImage = fc.mimeType() != null
                        && fc.mimeType().toLowerCase(Locale.ROOT).startsWith("image/");
                if (isImage && hasBytes) {
                    blocks.add(ContentBlock.ImageBlock.fromBase64(fc.mimeType(), fc.bytes()));
                } else if (isImage && hasUri) {
                    blocks.add(ContentBlock.ImageBlock.fromUrl(fc.uri()));
                } else if (hasBytes) {
                    String effectiveMime = (fc.mimeType() != null && !fc.mimeType().isBlank())
                            ? fc.mimeType()
                            : "application/octet-stream";
                    blocks.add(ContentBlock.DocumentBlock.fromBase64(effectiveMime, fc.name(), fc.bytes()));
                } else if (hasUri) {
                    blocks.add(ContentBlock.DocumentBlock.fromUrl(fc.mimeType(), fc.name(), fc.uri()));
                } else {
                    String label = fc.name() != null ? fc.name() : "attachment";
                    String mime = fc.mimeType() != null ? fc.mimeType() : "application/octet-stream";
                    blocks.add(new ContentBlock.TextBlock("[File: " + label + " (" + mime + ")]"));
                }
            } else {
                throw new IllegalStateException("Unhandled A2aPart: " + part);
            }
        }
        if (blocks.isEmpty()) {
            throw A2aException.invalidParams("Message must contain at least one non-empty part");
        }
        return new Message.UserMessage(blocks, Map.of());
    }

    static List<A2aPart> toA2aParts(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        List<A2aPart> parts = new ArrayList<>(blocks.size());
        for (ContentBlock block : blocks) {
            if (block instanceof ContentBlock.TextBlock tb) {
                if (!tb.text().isEmpty()) {
                    parts.add(A2aPart.text(tb.text()));
                }
            } else if (block instanceof ContentBlock.ImageBlock ib) {
                if (ib.base64Data() != null && !ib.base64Data().isBlank()) {
                    parts.add(A2aPart.file(A2aPart.FileContent.fromBytes(null, ib.mediaType(), ib.base64Data())));
                } else if (ib.url() != null && !ib.url().isBlank()) {
                    parts.add(A2aPart.file(A2aPart.FileContent.fromUri(null, ib.mediaType(), ib.url())));
                }
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                if (doc.base64Data() != null) {
                    parts.add(A2aPart.file(A2aPart.FileContent.fromBytes(
                            doc.filename(), doc.mediaType(), doc.base64Data())));
                } else if (doc.url() != null) {
                    parts.add(A2aPart.file(A2aPart.FileContent.fromUri(
                            doc.filename(), doc.mediaType(), doc.url())));
                } else if (doc.fileId() != null) {
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("fileId", doc.fileId());
                    if (doc.filename() != null) {
                        meta.put("filename", doc.filename());
                    }
                    if (doc.mediaType() != null) {
                        meta.put("mediaType", doc.mediaType());
                    }
                    parts.add(A2aPart.text("[Document fileId: " + doc.fileId() + "]", meta));
                }
            }
        }
        return List.copyOf(parts);
    }

    @SuppressWarnings("unchecked")
    static Object parseArgumentsObjectOrRaw(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = A2aJsonRpcCodec.objectMapper().readTree(argumentsJson);
            if (node != null && node.isObject()) {
                return Collections.unmodifiableMap(
                        new LinkedHashMap<>(A2aJsonRpcCodec.objectMapper().convertValue(node, Map.class)));
            }
        } catch (JsonProcessingException ignored) {
            // Fall back to raw string.
        }
        return argumentsJson;
    }

    static AgentCard buildDefaultAgentCard(
            String configuredName,
            String configuredDescription,
            String configuredVersion,
            String url,
            boolean streaming,
            AgentCapabilities configuredCapabilities,
            AgentProvider provider,
            List<AgentSkill> configuredSkills,
            AgentRuntime runtime
    ) {
        String name = (configuredName != null && !configuredName.isBlank()) ? configuredName : "openhusky-agent";
        String description = configuredDescription != null ? configuredDescription : "OpenHusky A2A Agent";
        String version = (configuredVersion != null && !configuredVersion.isBlank()) ? configuredVersion : "1.0.0";
        AgentCapabilities capabilities = configuredCapabilities != null
                ? configuredCapabilities
                : AgentCapabilities.withStreaming(streaming);

        List<AgentSkill> skills = new ArrayList<>(configuredSkills);
        if (skills.isEmpty() && !runtime.tools().isEmpty()) {
            for (AgentTool tool : runtime.tools().values()) {
                if (tool instanceof dev.openhusky.core.interaction.InteractionTool) {
                    continue;
                }
                skills.add(AgentSkill.of(
                        tool.spec().name(),
                        tool.spec().name(),
                        tool.spec().description()
                ));
            }
        }

        AgentCard.Builder cardBuilder = AgentCard.builder(name)
                .description(description)
                .version(version)
                .capabilities(capabilities)
                .skills(skills)
                .provider(provider);
        if (url != null && !url.isBlank()) {
            cardBuilder.url(url);
            cardBuilder.addInterface(AgentInterface.jsonRpc(url));
        }
        return cardBuilder.build();
    }
}
