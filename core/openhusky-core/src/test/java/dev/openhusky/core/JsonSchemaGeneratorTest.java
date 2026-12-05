package dev.openhusky.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.core.schema.JsonSchemaGenerator;
import dev.openhusky.core.tool.ToolParam;
import org.junit.jupiter.api.Test;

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
}
