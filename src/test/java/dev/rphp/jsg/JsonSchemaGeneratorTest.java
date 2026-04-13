package dev.rphp.jsg;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonSchemaGeneratorTest {

    private final JsonSchemaGenerator generator = new JsonSchemaGenerator();

    @Test
    void generatesSchemaForClassDtoAndAppliesAnnotations() {
        ObjectNode schema = generator.generateSchema(UserDto.class);

        assertEquals("object", schema.path("type").asString());
        assertTrue(schema.path("required").toString().contains("id"));
        assertTrue(schema.path("required").toString().contains("username"));

        ObjectNode username = unwrap(schema.path("properties").path("username"));
        assertEquals(3, username.path("minLength").asInt());
        assertEquals(20, username.path("maxLength").asInt());
        assertEquals("User login", username.path("description").asString());

        ObjectNode email = unwrap(schema.path("properties").path("email"));
        assertEquals("email", email.path("format").asString());
        assertEquals("none", email.path("default").asString());

        ObjectNode age = unwrap(schema.path("properties").path("age"));
        assertEquals("integer", age.path("type").asString());
        assertEquals(18, age.path("minimum").asInt());
    }

    @Test
    void generatesSchemaForRecordAndNestedTypes() {
        ObjectNode schema = generator.generateSchema(OrderDto.class);

        assertEquals("Order", schema.path("title").asString());
        assertTrue(schema.has("$defs"));

        ObjectNode items = unwrap(schema.path("properties").path("items"));
        assertEquals("array", items.path("type").asString());
        assertTrue(items.path("items").path("$ref").asString().contains("LineItem"));
    }

    private static ObjectNode unwrap(JsonNode node) {
        if (node.has("anyOf")) {
            return (ObjectNode) node.path("anyOf").get(0);
        }
        return (ObjectNode) node;
    }

    @SuppressWarnings("unused")
    static final class UserDto {
        @JsonProperty(required = true)
        int id;

        @NotBlank
        @Size(min = 3, max = 20)
        @Schema(description = "User login")
        String username;

        @Email
        @JsonProperty(defaultValue = "none")
        String email;

        @Schema(minimum = "18")
        Integer age;

        @NotNull
        @JsonPropertyDescription("status should be available")
        Status status;
    }

    @Schema(title = "Order")
    record OrderDto(
        @NotNull String orderId,
        List<LineItem> items,
        Optional<String> note
    ) {
    }

    record LineItem(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String sku,
        int amount
    ) {
    }

    enum Status {
        ACTIVE,
        DISABLED
    }
}
