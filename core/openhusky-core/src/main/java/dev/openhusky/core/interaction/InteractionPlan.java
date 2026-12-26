package dev.openhusky.core.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable plan returned by {@link InteractionTool#prepare} (RFC-033 §3.1).
 *
 * <p>Plans carry no callbacks, URLs, credentials, or principal overrides — only structured
 * prompts/fields for {@link Question} or an adapter-bound JSON payload for {@link ExternalJob}.</p>
 */
public sealed interface InteractionPlan permits InteractionPlan.Question, InteractionPlan.ExternalJob {

    Duration ttl();

    InteractionKind kind();

    enum FieldType {
        TEXT("text"),
        SINGLE("single"),
        MULTI("multi");

        private final String wireValue;

        FieldType(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static FieldType fromWireValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Field type must not be blank");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "text" -> TEXT;
                case "single" -> SINGLE;
                case "multi" -> MULTI;
                default -> throw new IllegalArgumentException("Unsupported field type: " + raw);
            };
        }
    }

    record Option(String value, String label) {
        public Option {
            if (value == null || value.isEmpty() || value.isBlank()) {
                throw new IllegalArgumentException("Option value must not be blank");
            }
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("Option label must not be blank");
            }
        }
    }

    record Field(String id, FieldType type, String label, boolean required, List<Option> options) {
        public Field {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("Field id must not be blank");
            }
            type = Objects.requireNonNull(type, "type");
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("Field label must not be blank");
            }
            options = options == null ? List.of() : List.copyOf(options);
        }

        public static Field text(String id, String label, boolean required) {
            return new Field(id, FieldType.TEXT, label, required, List.of());
        }

        public static Field single(String id, String label, boolean required, List<Option> options) {
            return new Field(id, FieldType.SINGLE, label, required, options);
        }

        public static Field multi(String id, String label, boolean required, List<Option> options) {
            return new Field(id, FieldType.MULTI, label, required, options);
        }
    }

    record Question(String prompt, List<Field> fields, Duration ttl) implements InteractionPlan {
        public Question {
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException("Question prompt must not be blank");
            }
            fields = fields == null ? List.of() : List.copyOf(fields);
            if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
                throw new IllegalArgumentException("Question ttl must be positive: " + ttl);
            }
            InteractionCodec.validateQuestionStructure(prompt, fields);
        }

        public Question(String prompt, List<Field> fields) {
            this(prompt, fields, null);
        }

        @Override
        public InteractionKind kind() {
            return InteractionKind.USER;
        }
    }

    record ExternalJob(String adapterId, JsonNode payload, Duration ttl) implements InteractionPlan {
        public ExternalJob {
            if (adapterId == null || adapterId.isBlank()) {
                throw new IllegalArgumentException("ExternalJob adapterId must not be blank");
            }
            adapterId = adapterId.trim();
            payload = payload == null ? NullNode.getInstance() : payload.deepCopy();
            if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
                throw new IllegalArgumentException("ExternalJob ttl must be positive: " + ttl);
            }
        }

        public ExternalJob(String adapterId, JsonNode payload) {
            this(adapterId, payload, null);
        }

        @Override
        public JsonNode payload() {
            return payload.deepCopy();
        }

        @Override
        public InteractionKind kind() {
            return InteractionKind.EXTERNAL;
        }
    }
}
