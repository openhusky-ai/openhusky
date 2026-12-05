package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Output artifact produced by an A2A task.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aArtifact(
        String artifactId,
        String name,
        String description,
        List<A2aPart> parts,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, Object> metadata
) {
    public A2aArtifact {
        artifactId = (artifactId == null || artifactId.isBlank()) ? UUID.randomUUID().toString() : artifactId;
        parts = parts == null ? List.of() : List.copyOf(parts);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public static A2aArtifact text(String artifactId, String name, String text) {
        return new A2aArtifact(artifactId, name, null, List.of(A2aPart.text(text)), Map.of());
    }

    public String plainText() {
        StringBuilder sb = new StringBuilder();
        for (A2aPart part : parts) {
            if (part instanceof A2aPart.TextPart tp && tp.text() != null && !tp.text().isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(tp.text());
            }
        }
        return sb.toString();
    }

    public List<A2aPart.DataPart> dataParts() {
        List<A2aPart.DataPart> result = new ArrayList<>();
        for (A2aPart part : parts) {
            if (part instanceof A2aPart.DataPart dp) {
                result.add(dp);
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Merges an incremental chunk into this artifact, concatenating adjacent {@link A2aPart.TextPart}s
     * to preserve clean streamed text without spurious newlines.
     */
    public A2aArtifact mergeAppend(A2aArtifact chunk) {
        if (chunk == null || chunk.parts().isEmpty()) {
            return this;
        }
        List<A2aPart> merged = new ArrayList<>(this.parts);
        for (A2aPart incoming : chunk.parts()) {
            if (!merged.isEmpty()
                    && incoming instanceof A2aPart.TextPart inText
                    && merged.get(merged.size() - 1) instanceof A2aPart.TextPart lastText
                    && lastText.metadata().isEmpty()
                    && inText.metadata().isEmpty()) {
                merged.set(merged.size() - 1, new A2aPart.TextPart(lastText.text() + inText.text(), Map.of()));
            } else {
                merged.add(incoming);
            }
        }
        Map<String, Object> mergedMeta = new LinkedHashMap<>(this.metadata);
        mergedMeta.putAll(chunk.metadata());
        return new A2aArtifact(
                this.artifactId,
                this.name != null ? this.name : chunk.name(),
                this.description != null ? this.description : chunk.description(),
                merged,
                mergedMeta
        );
    }
}
