package dev.openhusky.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.core.schema.JsonSchemaGenerator;
import dev.openhusky.core.tool.ToolParam;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Negative;
import jakarta.validation.constraints.NegativeOrZero;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class JsonSchemaGeneratorTest {

    enum Status {
        OPEN,
        @JsonProperty("in_progress")
        IN_PROGRESS,
        CLOSED
    }

    record Address(String city, String country) {}

    record CustomerOrder(
            @JsonProperty("order_id")
            @JsonPropertyDescription("Unique order identifier")
            UUID orderId,
            Instant createdAt,
            Status status,
            Address shippingAddress,
            List<String> tags,
            Set<Integer> codes,
            Optional<String> note,
            Optional<Address> billingAddress,
            @ToolParam(required = false, description = "Internal priority") Integer priority,
            @JsonIgnore String secretToken
    ) {}

    static class BaseEntity {
        public String id;
    }

    static class CustomPojo extends BaseEntity {
        public String label;
        public transient String cached;
        public static String CONSTANT = "x";
        @JsonIgnore
        public String hidden;
    }

    static class CyclicNode {
        public String name;
        public CyclicNode next;
    }

    record WithMap(Map<String, String> labels) {}

    @Test
    void generatesStrictRecordSchemaWithNullablesDescriptionsAndIgnores() {
        ObjectNode schema = JsonSchemaGenerator.generate(CustomerOrder.class, true);
        assertEquals("object", schema.path("type").asText());
        assertFalse(schema.path("additionalProperties").asBoolean(true));

        JsonNode props = schema.path("properties");
        assertFalse(props.has("secretToken"));
        assertTrue(props.has("order_id"));
        assertFalse(props.has("orderId"));
        assertEquals("string", props.path("order_id").path("type").asText());
        assertEquals("Unique order identifier", props.path("order_id").path("description").asText());
        assertTrue(props.path("order_id").path("format").isMissingNode());

        assertEquals("string", props.path("createdAt").path("type").asText());
        assertTrue(props.path("createdAt").path("description").asText().contains("ISO-8601"));
        assertTrue(props.path("createdAt").path("format").isMissingNode());

        // Enum honors @JsonProperty
        JsonNode enumVals = props.path("status").path("enum");
        assertEquals(3, enumVals.size());
        assertEquals("OPEN", enumVals.get(0).asText());
        assertEquals("in_progress", enumVals.get(1).asText());

        // Nested record in strict mode
        JsonNode addr = props.path("shippingAddress");
        assertEquals("object", addr.path("type").asText());
        assertFalse(addr.path("additionalProperties").asBoolean(true));
        assertEquals(2, addr.path("required").size());

        // Collections
        assertEquals("array", props.path("tags").path("type").asText());
        assertEquals("string", props.path("tags").path("items").path("type").asText());
        assertEquals("array", props.path("codes").path("type").asText());
        assertEquals("integer", props.path("codes").path("items").path("type").asText());

        // Optional simple scalar -> ["string", "null"]
        JsonNode noteType = props.path("note").path("type");
        assertTrue(noteType.isArray());
        assertEquals("string", noteType.get(0).asText());
        assertEquals("null", noteType.get(1).asText());

        // Optional complex object -> anyOf [<schema>, {"type":"null"}]
        JsonNode billingAnyOf = props.path("billingAddress").path("anyOf");
        assertTrue(billingAnyOf.isArray());
        assertEquals(2, billingAnyOf.size());
        assertEquals("object", billingAnyOf.get(0).path("type").asText());
        assertEquals("null", billingAnyOf.get(1).path("type").asText());

        // @ToolParam(required = false) non-primitive scalar -> ["integer", "null"]
        assertTrue(props.path("priority").path("type").isArray());
        assertEquals("integer", props.path("priority").path("type").get(0).asText());
        assertEquals("null", props.path("priority").path("type").get(1).asText());
        assertEquals("Internal priority", props.path("priority").path("description").asText());

        // Every property is listed in required in strict mode
        List<String> req = new ArrayList<>();
        schema.path("required").forEach(n -> req.add(n.asText()));
        assertEquals(9, req.size());
        assertTrue(req.containsAll(List.of(
                "order_id", "createdAt", "status", "shippingAddress",
                "tags", "codes", "note", "billingAddress", "priority")));
    }

    @Test
    void handlesPojosCyclesMapsAndDefaultSchemaNames() {
        ObjectNode pojo = JsonSchemaGenerator.generate(CustomPojo.class, false);
        JsonNode props = pojo.path("properties");
        assertTrue(props.has("id"));
        assertTrue(props.has("label"));
        assertFalse(props.has("cached"));
        assertFalse(props.has("CONSTANT"));
        assertFalse(props.has("hidden"));

        // Cycle terminates safely
        ObjectNode cyclic = JsonSchemaGenerator.generate(CyclicNode.class, true);
        assertEquals("object", cyclic.path("properties").path("next").path("type").asText());
        assertFalse(cyclic.path("properties").path("next").path("additionalProperties").asBoolean(true));

        // Map allowed in non-strict mode, rejected in strict mode
        ObjectNode nonStrictMap = JsonSchemaGenerator.generate(WithMap.class, false);
        assertEquals("string", nonStrictMap.path("properties").path("labels").path("additionalProperties").path("type").asText());
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaGenerator.generate(WithMap.class, true));

        // Default schema name
        assertEquals("CustomerOrder", JsonSchemaGenerator.defaultSchemaName(CustomerOrder.class));
        assertTrue(JsonSchemaGenerator.defaultSchemaName(new TypeReference<List<Address>>() {}.getType())
                .matches("[a-zA-Z0-9_-]{1,64}"));
    }

    static class ToolParamPojo {
        @ToolParam(name = "user_name", description = "Display name", minLength = 2, maxLength = 30, notBlank = true)
        public String name;

        @ToolParam(description = "Retry limit", minimum = 1, maximum = 10, defaultValue = "3")
        public int retries;
    }

    record ConstrainedRecord(
            @ToolParam(description = "Account code", pattern = "^ACC-[0-9]+$", minLength = 5, maxLength = 12, notBlank = true)
            String code,
            @ToolParam(description = "Page size", minimum = 1, maximum = 100, defaultValue = "20")
            int pageSize,
            @NotBlank @Email @Size(min = 5, max = 80)
            String email,
            @NotEmpty @Size(min = 1, max = 5)
            List<String> tags,
            @Min(0) @Max(500)
            int count,
            @DecimalMin(value = "0.5", inclusive = false) @DecimalMax(value = "99.5", inclusive = true)
            BigDecimal weight,
            @Positive int positiveInt,
            @Positive double positiveDouble,
            @PositiveOrZero int nonNeg,
            @Negative int negInt,
            @NegativeOrZero double nonPosDouble,
            @Pattern(regexp = "[A-Z]{2}") String country,
            @javax.validation.constraints.NotBlank @javax.validation.constraints.Min(1)
            String legacyField,
            @Schema(name = "swagger_tier", description = "Pricing tier", allowableValues = {"free", "pro", "enterprise"},
                    defaultValue = "free", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            String tier,
            @Schema(hidden = true)
            String invisible,
            @ToolParam(name = "winner", description = "ToolParam wins", minimum = 5)
            @JsonProperty("loser_jp")
            @Schema(name = "loser_schema", description = "Schema loses", minimum = "1")
            int precedenceTest
    ) {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = EmailAction.class, name = "email"),
            @JsonSubTypes.Type(value = WebhookAction.class, name = "webhook")
    })
    sealed interface TaggedAction permits EmailAction, WebhookAction {}

    record EmailAction(@NotBlank @Email String to, String subject) implements TaggedAction {}
    record WebhookAction(@NotBlank String url) implements TaggedAction {}

    sealed interface PlainSealed permits BranchB, BranchA {}
    record BranchA(String a) implements PlainSealed {}
    record BranchB(int b) implements PlainSealed {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface WrappedAction permits PingAction {}
    @JsonTypeName("ping")
    record PingAction(String host) implements WrappedAction {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface UnsupportedArrayAction permits ArrayLeaf {}
    record ArrayLeaf(String x) implements UnsupportedArrayAction {}

    @Test
    void emitsConstraintsInNonStrictAndStripsWithHintsInStrictForToolParamBeanValidationAndSwagger() {
        // POJO field @ToolParam
        ObjectNode pojoNonStrict = JsonSchemaGenerator.generate(ToolParamPojo.class, false);
        JsonNode pojoProps = pojoNonStrict.path("properties");
        assertTrue(pojoProps.has("user_name"));
        assertEquals("Display name", pojoProps.path("user_name").path("description").asText());
        assertEquals(2, pojoProps.path("user_name").path("minLength").asInt());
        assertEquals(30, pojoProps.path("user_name").path("maxLength").asInt());
        assertEquals(1, pojoProps.path("retries").path("minimum").asInt());
        assertEquals(10, pojoProps.path("retries").path("maximum").asInt());
        assertEquals(3, pojoProps.path("retries").path("default").asInt());
        assertTrue(pojoProps.path("retries").path("default").isIntegralNumber());

        // Non-strict full constraint emission
        ObjectNode nonStrict = JsonSchemaGenerator.generate(ConstrainedRecord.class, false);
        JsonNode props = nonStrict.path("properties");
        assertFalse(props.has("invisible"), "@Schema(hidden=true) must exclude field");
        assertEquals("^ACC-[0-9]+$", props.path("code").path("pattern").asText());
        assertEquals(5, props.path("code").path("minLength").asInt());
        assertEquals(12, props.path("code").path("maxLength").asInt());
        assertEquals(20, props.path("pageSize").path("default").asInt());
        assertEquals("email", props.path("email").path("format").asText());
        assertEquals(5, props.path("email").path("minLength").asInt());
        assertEquals(80, props.path("email").path("maxLength").asInt());
        assertEquals(1, props.path("tags").path("minItems").asInt());
        assertEquals(5, props.path("tags").path("maxItems").asInt());
        assertEquals(0, props.path("count").path("minimum").asInt());
        assertEquals(500, props.path("count").path("maximum").asInt());
        assertEquals(0.5, props.path("weight").path("exclusiveMinimum").asDouble(), 1e-9);
        assertEquals(99.5, props.path("weight").path("maximum").asDouble(), 1e-9);
        assertEquals(1, props.path("positiveInt").path("minimum").asInt());
        assertEquals(0, props.path("positiveDouble").path("exclusiveMinimum").asInt());
        assertEquals(0, props.path("nonNeg").path("minimum").asInt());
        assertEquals(-1, props.path("negInt").path("maximum").asInt());
        assertEquals(0, props.path("nonPosDouble").path("maximum").asInt());
        assertEquals("[A-Z]{2}", props.path("country").path("pattern").asText());
        assertEquals(1, props.path("legacyField").path("minLength").asInt());

        // Swagger @Schema
        assertTrue(props.has("swagger_tier"));
        assertEquals("Pricing tier", props.path("swagger_tier").path("description").asText());
        assertEquals("free", props.path("swagger_tier").path("default").asText());
        assertEquals(3, props.path("swagger_tier").path("enum").size());
        List<String> nonStrictReq = new ArrayList<>();
        nonStrict.path("required").forEach(n -> nonStrictReq.add(n.asText()));
        assertFalse(nonStrictReq.contains("swagger_tier"), "@Schema(NOT_REQUIRED) marks field optional");

        // Precedence: @ToolParam > @JsonProperty > @Schema
        assertTrue(props.has("winner"));
        assertFalse(props.has("loser_jp"));
        assertFalse(props.has("loser_schema"));
        assertEquals("ToolParam wins", props.path("winner").path("description").asText());
        assertEquals(5, props.path("winner").path("minimum").asInt());

        // Strict mode strips unsupported keywords & appends constraint hints to description
        ObjectNode strict = JsonSchemaGenerator.generate(ConstrainedRecord.class, true);
        JsonNode strictProps = strict.path("properties");
        JsonNode strictCode = strictProps.path("code");
        assertTrue(strictCode.path("pattern").isMissingNode());
        assertTrue(strictCode.path("minLength").isMissingNode());
        assertTrue(strictCode.path("maxLength").isMissingNode());
        assertTrue(strictCode.path("description").asText().contains("Account code"));
        assertTrue(strictCode.path("description").asText().contains("non-blank"));
        assertTrue(strictCode.path("description").asText().contains("pattern=^ACC-[0-9]+$"));

        JsonNode strictEmail = strictProps.path("email");
        assertTrue(strictEmail.path("format").isMissingNode());
        assertTrue(strictEmail.path("description").asText().contains("format=email"));

        JsonNode strictPageSize = strictProps.path("pageSize");
        assertTrue(strictPageSize.path("minimum").isMissingNode());
        assertTrue(strictPageSize.path("default").isMissingNode());
        assertTrue(strictPageSize.path("description").asText().contains("min>=1"));
        assertTrue(strictPageSize.path("description").asText().contains("max<=100"));
    }

    @Test
    void generatesDeterministicAnyOfForSealedHierarchiesWithSingleValueEnumDiscriminator() {
        // 1. Sealed + @JsonTypeInfo(As.PROPERTY) + @JsonSubTypes in strict mode
        ObjectNode tagged = JsonSchemaGenerator.generate(TaggedAction.class, true);
        JsonNode anyOf = tagged.path("anyOf");
        assertTrue(anyOf.isArray());
        assertEquals(2, anyOf.size());

        JsonNode emailBranch = anyOf.get(0);
        assertEquals("object", emailBranch.path("type").asText());
        assertFalse(emailBranch.path("additionalProperties").asBoolean(true));
        assertEquals("string", emailBranch.path("properties").path("kind").path("type").asText());
        assertEquals(1, emailBranch.path("properties").path("kind").path("enum").size());
        assertEquals("email", emailBranch.path("properties").path("kind").path("enum").get(0).asText());
        assertTrue(emailBranch.path("properties").path("kind").path("const").isMissingNode(),
                "Must use single-value enum instead of const for cross-vendor strict compatibility");

        JsonNode webhookBranch = anyOf.get(1);
        assertEquals("webhook", webhookBranch.path("properties").path("kind").path("enum").get(0).asText());

        // 2. Plain sealed interface without @JsonTypeInfo sorts leaves deterministically by class name
        ObjectNode plain = JsonSchemaGenerator.generate(PlainSealed.class, false);
        assertEquals(2, plain.path("anyOf").size());
        assertTrue(plain.path("anyOf").get(0).path("properties").has("a"));
        assertTrue(plain.path("anyOf").get(1).path("properties").has("b"));

        // 3. WRAPPER_OBJECT
        ObjectNode wrapped = JsonSchemaGenerator.generate(WrappedAction.class, true);
        assertEquals(1, wrapped.path("anyOf").size());
        assertTrue(wrapped.path("anyOf").get(0).path("properties").has("ping"));
        assertFalse(wrapped.path("anyOf").get(0).path("additionalProperties").asBoolean(true));

        // 4. Unsupported As.WRAPPER_ARRAY throws in strict mode, falls back to plain anyOf in non-strict
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaGenerator.generate(UnsupportedArrayAction.class, true));
        assertEquals(1, JsonSchemaGenerator.generate(UnsupportedArrayAction.class, false).path("anyOf").size());
    }
}
