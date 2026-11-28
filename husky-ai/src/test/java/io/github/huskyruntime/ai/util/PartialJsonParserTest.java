package io.github.huskyruntime.ai.util;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PartialJsonParserTest {

    @Test
    void returnsEmptyForNullBlankAndUnrecoverableGarbage() {
        assertTrue(PartialJsonParser.parse(null).isEmpty());
        assertTrue(PartialJsonParser.parse("").isEmpty());
        assertTrue(PartialJsonParser.parse("   \n\t ").isEmpty());
        assertTrue(PartialJsonParser.parse("not json at all").isEmpty());
        assertTrue(PartialJsonParser.parse("}}}").isEmpty());
        assertTrue(PartialJsonParser.parse("}{").isEmpty());
        assertTrue(PartialJsonParser.parse(":123").isEmpty());
    }

    @Test
    void parsesCompleteJsonExactly() {
        Optional<JsonNode> node = PartialJsonParser.parse(
                "{\"city\":\"Tokyo\",\"temp\":24.5,\"ok\":true,\"tags\":[\"a\",null,false]}");
        assertTrue(node.isPresent());
        assertEquals("Tokyo", node.get().path("city").asText());
        assertEquals(24.5, node.get().path("temp").asDouble());
        assertTrue(node.get().path("ok").asBoolean());
        assertEquals("a", node.get().path("tags").get(0).asText());
        assertTrue(node.get().path("tags").get(1).isNull());
        assertFalse(node.get().path("tags").get(2).asBoolean());
    }

    @Test
    void repairsUnclosedStringsAndDanglingEscapes() {
        JsonNode unclosed = PartialJsonParser.parse("{\"msg\":\"hello wor").orElseThrow();
        assertEquals("hello wor", unclosed.path("msg").asText());

        JsonNode danglingSlash = PartialJsonParser.parse("{\"msg\":\"line1\\").orElseThrow();
        assertEquals("line1", danglingSlash.path("msg").asText());

        JsonNode partialUnicode = PartialJsonParser.parse("{\"msg\":\"hi\\u00").orElseThrow();
        assertEquals("hi", partialUnicode.path("msg").asText());

        JsonNode escapedQuote = PartialJsonParser.parse("{\"msg\":\"say \\\"hi\\\"").orElseThrow();
        assertEquals("say \"hi\"", escapedQuote.path("msg").asText());
    }

    @Test
    void repairsNestedContainersTrailingCommasColonsAndPartialLiterals() {
        JsonNode danglingColon = PartialJsonParser.parse("{\"a\": 1, \"b\":").orElseThrow();
        assertEquals(1, danglingColon.path("a").asInt());
        assertFalse(danglingColon.has("b"));

        JsonNode danglingKey = PartialJsonParser.parse("{\"a\": 1, \"ke").orElseThrow();
        assertEquals(1, danglingKey.path("a").asInt());
        assertEquals(1, danglingKey.size());

        JsonNode trailingCommaArr = PartialJsonParser.parse("{\"items\": [1, 2,").orElseThrow();
        assertEquals(2, trailingCommaArr.path("items").size());
        assertEquals(2, trailingCommaArr.path("items").get(1).asInt());

        assertTrue(PartialJsonParser.parse("{\"t\": tru").orElseThrow().path("t").asBoolean());

        JsonNode falseNode = PartialJsonParser.parse("{\"f\": fals").orElseThrow();
        assertTrue(falseNode.has("f"));
        assertFalse(falseNode.path("f").asBoolean());

        assertTrue(PartialJsonParser.parse("{\"n\": nul").orElseThrow().path("n").isNull());
        assertEquals(12, PartialJsonParser.parse("{\"num1\": 12.").orElseThrow().path("num1").asInt());
        assertEquals(3.5, PartialJsonParser.parse("{\"num2\": 3.5e+").orElseThrow().path("num2").asDouble());

        JsonNode nested = PartialJsonParser.parse("{\"arr\":[{\"k\": tru").orElseThrow();
        assertTrue(nested.path("arr").get(0).path("k").asBoolean());
    }
}
