package dev.openhusky.eval;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.session.SessionJsonCodec;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Lossless JSONL codec for {@link TrajectoryCassette} built on a dedicated copy of
 * {@link SessionJsonCodec#sharedObjectMapper()} so the shared mapper is never mutated.
 *
 * <p>Preserves polymorphic {@link dev.openhusky.ai.model.Message}, {@link dev.openhusky.ai.model.ContentBlock},
 * {@link ResponseFormat}, and explicit {@code null} map values inside {@link dev.openhusky.core.tool.ToolResult#stateDelta()}.</p>
 */
public final class TrajectoryCodec {

    private static final ObjectMapper MAPPER = buildMapper();

    private TrajectoryCodec() {}

    private static ObjectMapper buildMapper() {
        ObjectMapper mapper = SessionJsonCodec.sharedObjectMapper().copy();
        mapper.setSerializationInclusion(JsonInclude.Include.ALWAYS);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.addMixIn(ResponseFormat.class, ResponseFormatMixIn.class);
        mapper.addMixIn(ServerTool.class, ServerToolMixIn.class);
        return mapper;
    }

    static ObjectMapper mapper() {
        return MAPPER;
    }

    public static String encode(TrajectoryCassette cassette) {
        Objects.requireNonNull(cassette, "cassette");
        try {
            return MAPPER.writeValueAsString(cassette);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize TrajectoryCassette '" + cassette.trajectoryId() + "'", e);
        }
    }

    public static TrajectoryCassette decode(String jsonLine) {
        if (jsonLine == null || jsonLine.isBlank()) {
            throw new IllegalArgumentException("TrajectoryCassette JSON line must not be blank");
        }
        try {
            TrajectoryCassette cassette = MAPPER.readValue(jsonLine, TrajectoryCassette.class);
            if (cassette == null) {
                throw new IllegalArgumentException("Decoded null TrajectoryCassette");
            }
            return cassette;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to deserialize TrajectoryCassette JSON: " + e.getMessage(), e);
        }
    }

    public static List<TrajectoryCassette> readAll(Path jsonlFile) {
        Objects.requireNonNull(jsonlFile, "jsonlFile");
        if (!Files.exists(jsonlFile)) {
            return List.of();
        }
        List<TrajectoryCassette> cassettes = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(jsonlFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    cassettes.add(decode(line));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read TrajectoryCassette JSONL from " + jsonlFile, e);
        }
        return List.copyOf(cassettes);
    }

    public static void writeAll(Path jsonlFile, List<TrajectoryCassette> cassettes) {
        Objects.requireNonNull(jsonlFile, "jsonlFile");
        Objects.requireNonNull(cassettes, "cassettes");
        try {
            Path parent = jsonlFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (BufferedWriter writer = Files.newBufferedWriter(jsonlFile, StandardCharsets.UTF_8)) {
                for (TrajectoryCassette cassette : cassettes) {
                    writer.write(encode(cassette));
                    writer.newLine();
                }
                writer.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write TrajectoryCassette JSONL to " + jsonlFile, e);
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ResponseFormat.Text.class, name = "text"),
            @JsonSubTypes.Type(value = ResponseFormat.JsonObject.class, name = "json_object"),
            @JsonSubTypes.Type(value = ResponseFormat.JsonSchema.class, name = "json_schema")
    })
    private interface ResponseFormatMixIn {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ServerTool.WebSearch.class, name = "web_search"),
            @JsonSubTypes.Type(value = ServerTool.CodeExecution.class, name = "code_execution"),
            @JsonSubTypes.Type(value = ServerTool.UrlContext.class, name = "url_context"),
            @JsonSubTypes.Type(value = ServerTool.Raw.class, name = "raw")
    })
    private interface ServerToolMixIn {}
}
