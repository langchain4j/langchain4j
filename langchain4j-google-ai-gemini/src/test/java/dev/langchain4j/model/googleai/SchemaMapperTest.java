package dev.langchain4j.model.googleai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class SchemaMapperTest {
    @Test
    public void should_map_string_schema() {
        // given
        JsonStringSchema stringSchema =
                JsonStringSchema.builder().description("The name of the tool").build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(stringSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.STRING);
        assertThat(result.getDescription()).isEqualTo("The name of the tool");
    }

    @Test
    public void should_map_boolean_schema() {
        // given
        JsonBooleanSchema boolSchema = JsonBooleanSchema.builder()
                .description("Whether the tool is enabled")
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(boolSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.BOOLEAN);
        assertThat(result.getDescription()).isEqualTo("Whether the tool is enabled");
    }

    @Test
    public void should_map_number_schema() {
        // given
        JsonNumberSchema numberSchema = JsonNumberSchema.builder()
                .description("The confidence threshold for tool execution")
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(numberSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.NUMBER);
        assertThat(result.getDescription()).isEqualTo("The confidence threshold for tool execution");
    }

    @Test
    public void should_map_integer_schema() {
        // given
        JsonIntegerSchema integerSchema = JsonIntegerSchema.builder()
                .description("Maximum number of tool calls allowed")
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(integerSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.INTEGER);
        assertThat(result.getDescription()).isEqualTo("Maximum number of tool calls allowed");
    }

    @Test
    public void should_map_enum_schema() {
        // given
        List<String> values = Arrays.asList("search", "calculate", "retrieve");
        JsonEnumSchema enumSchema = JsonEnumSchema.builder()
                .description("Type of tool operation")
                .enumValues(values)
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(enumSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.STRING);
        assertThat(result.getDescription()).isEqualTo("Type of tool operation");
        assertThat(result.getEnumeration()).containsExactlyElementsOf(values);
    }

    @Test
    public void should_map_array_schema() {
        // given
        JsonArraySchema arraySchema = JsonArraySchema.builder()
                .description("List of supported file formats")
                .items(JsonStringSchema.builder()
                        .description("File format extension")
                        .build())
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(arraySchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.ARRAY);
        assertThat(result.getDescription()).isEqualTo("List of supported file formats");
        assertThat(result.getItems()).isNotNull();
        assertThat(result.getItems().getType()).isEqualTo(GeminiType.STRING);
        assertThat(result.getItems().getDescription()).isEqualTo("File format extension");
    }

    @Test
    public void should_map_object_schema() {
        // given
        Map<String, JsonSchemaElement> properties = new HashMap<>();
        properties.put(
                "query",
                JsonStringSchema.builder().description("Search query string").build());
        properties.put(
                "limit",
                JsonIntegerSchema.builder()
                        .description("Maximum number of results")
                        .build());

        JsonObjectSchema objectSchema = JsonObjectSchema.builder()
                .description("Search tool parameters")
                .addProperties(properties)
                .required("query")
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(objectSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.OBJECT);
        assertThat(result.getDescription()).isEqualTo("Search tool parameters");
        assertThat(result.getProperties()).hasSize(2);
        assertThat(result.getProperties().get("query").getType()).isEqualTo(GeminiType.STRING);
        assertThat(result.getProperties().get("limit").getType()).isEqualTo(GeminiType.INTEGER);
        assertThat(result.getRequired()).containsExactly("query");
    }

    @Test
    public void should_map_nested_object_schema() {
        // given
        JsonObjectSchema filterSchema = JsonObjectSchema.builder()
                .description("Search filters")
                .addStringProperty("category", "Category to filter by")
                .addStringProperty("domain", "Domain to limit search to")
                .build();

        JsonObjectSchema searchSchema = JsonObjectSchema.builder()
                .description("Web search tool")
                .addStringProperty("query", "Search query text")
                .addProperty("filters", filterSchema)
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(searchSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.OBJECT);
        assertThat(result.getProperties()).hasSize(2);
        assertThat(result.getProperties().get("filters").getType()).isEqualTo(GeminiType.OBJECT);
        assertThat(result.getProperties().get("filters").getProperties()).hasSize(2);
    }

    @Test
    public void should_map_complex_schema() {
        // given
        JsonSchema schema = JsonSchema.builder()
                .name("WeatherTool")
                .rootElement(JsonObjectSchema.builder()
                        .description("Weather forecast tool")
                        .addStringProperty("location", "City or address to check weather for")
                        .addIntegerProperty("days", "Number of days to forecast")
                        .addProperty(
                                "units",
                                JsonEnumSchema.builder()
                                        .description("Temperature units")
                                        .enumValues("celsius", "fahrenheit")
                                        .build())
                        .addProperty(
                                "features",
                                JsonArraySchema.builder()
                                        .description("Weather data features to include")
                                        .items(JsonStringSchema.builder().build())
                                        .build())
                        .addProperty(
                                "options",
                                JsonObjectSchema.builder()
                                        .description("Additional query options")
                                        .addBooleanProperty("includeHourly", "Include hourly breakdown")
                                        .addBooleanProperty("includeAlerts", "Include weather alerts")
                                        .required("includeHourly")
                                        .build())
                        .required("location", "days")
                        .build())
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(schema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.OBJECT);
        assertThat(result.getProperties()).hasSize(5);
        assertThat(result.getRequired()).containsExactly("location", "days");

        // Check features array
        GeminiSchema features = result.getProperties().get("features");
        assertThat(features.getType()).isEqualTo(GeminiType.ARRAY);
        assertThat(features.getItems().getType()).isEqualTo(GeminiType.STRING);

        // Check options object
        GeminiSchema options = result.getProperties().get("options");
        assertThat(options.getType()).isEqualTo(GeminiType.OBJECT);
        assertThat(options.getProperties()).hasSize(2);
        assertThat(options.getRequired()).containsExactly("includeHourly");
    }

    @Test
    void should_keep_declared_property_order_and_send_it_as_property_ordering() {
        // given
        JsonObjectSchema schema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .addStringProperty("breed")
                .addIntegerProperty("age")
                .addStringProperty("color")
                .addBooleanProperty("vaccinated")
                .addStringProperty("owner")
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(schema);

        // then
        assertThat(result.getProperties().keySet())
                .containsExactly("name", "breed", "age", "color", "vaccinated", "owner");
        assertThat(result.getPropertyOrdering())
                .containsExactly("name", "breed", "age", "color", "vaccinated", "owner");
    }

    @Test
    void should_send_property_ordering_for_nested_objects() {
        // given
        JsonObjectSchema address = JsonObjectSchema.builder()
                .addStringProperty("street")
                .addStringProperty("city")
                .addStringProperty("country")
                .build();
        JsonObjectSchema schema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .addProperty("shippingAddress", address)
                .addProperty("billingAddress", address)
                .addProperty(
                        "previousAddresses",
                        JsonArraySchema.builder().items(address).build())
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(schema);

        // then
        assertThat(result.getPropertyOrdering())
                .containsExactly("name", "shippingAddress", "billingAddress", "previousAddresses");
        assertThat(result.getProperties().get("shippingAddress").getPropertyOrdering())
                .containsExactly("street", "city", "country");
        assertThat(result.getProperties().get("billingAddress").getPropertyOrdering())
                .containsExactly("street", "city", "country");
        assertThat(result.getProperties().get("previousAddresses").getItems().getPropertyOrdering())
                .containsExactly("street", "city", "country");
    }

    @Test
    void should_not_send_property_ordering_for_a_single_property() {
        // given
        JsonObjectSchema schema =
                JsonObjectSchema.builder().addStringProperty("query").build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(schema);

        // then
        assertThat(result.getProperties()).containsOnlyKeys("query");
        assertThat(result.getPropertyOrdering()).isNull();
        assertThat(Json.toJson(result)).doesNotContain("propertyOrdering");
    }

    @Test
    void should_serialize_property_ordering() {
        // given
        JsonObjectSchema schema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .addStringProperty("breed")
                .build();

        // when
        String json = Json.toJson(SchemaMapper.fromJsonSchemaToGSchema(schema));

        // then
        assertThat(json.replaceAll("\\s", "")).contains("\"propertyOrdering\":[\"name\",\"breed\"]");
    }

    @Test
    public void should_handle_anyof_schema() {
        // given
        JsonSchemaElement anyOfSchema = JsonAnyOfSchema.builder()
                .description("A value that can be either a string or a number")
                .anyOf(
                        JsonStringSchema.builder().build(),
                        JsonNumberSchema.builder().build())
                .build();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(anyOfSchema);

        // then
        assertThat(result.getDescription()).isEqualTo("A value that can be either a string or a number");
        assertThat(result.getAnyOf()).hasSize(2);
        assertThat(result.getAnyOf().get(0).getType()).isEqualTo(GeminiType.STRING);
        assertThat(result.getAnyOf().get(1).getType()).isEqualTo(GeminiType.NUMBER);
    }

    @Test
    public void should_handle_null_schema() {
        // given
        JsonSchemaElement nullSchema = new JsonNullSchema();

        // when
        GeminiSchema result = SchemaMapper.fromJsonSchemaToGSchema(nullSchema);

        // then
        assertThat(result.getType()).isEqualTo(GeminiType.NULL);
    }

    @Test
    public void should_report_every_element_the_mapper_handles_as_mappable() {
        assertThat(SchemaMapper.canBeMapped(new JsonStringSchema())).isTrue();
        assertThat(SchemaMapper.canBeMapped(new JsonBooleanSchema())).isTrue();
        assertThat(SchemaMapper.canBeMapped(new JsonNumberSchema())).isTrue();
        assertThat(SchemaMapper.canBeMapped(new JsonIntegerSchema())).isTrue();
        assertThat(SchemaMapper.canBeMapped(new JsonNullSchema())).isTrue();
        assertThat(SchemaMapper.canBeMapped(
                        JsonEnumSchema.builder().enumValues("A", "B").build()))
                .isTrue();
        assertThat(SchemaMapper.canBeMapped(
                        JsonObjectSchema.builder().addStringProperty("query").build()))
                .isTrue();
        assertThat(SchemaMapper.canBeMapped(JsonArraySchema.builder().build())).isTrue();
    }

    @Test
    public void should_report_raw_and_reference_elements_as_not_mappable() {
        assertThat(SchemaMapper.canBeMapped(JsonRawSchema.from("{\"type\":\"integer\",\"minimum\":1}")))
                .isFalse();
        assertThat(SchemaMapper.canBeMapped(
                        JsonReferenceSchema.builder().reference("PriceRange").build()))
                .isFalse();
    }

    @Test
    public void should_report_an_unknown_element_as_not_mappable() {
        // An element type the mapper does not handle must take the alternative rather than throw.
        JsonSchemaElement unknown = () -> "unknown";

        assertThat(SchemaMapper.canBeMapped(unknown)).isFalse();
    }

    @Test
    public void should_look_below_containers() {
        JsonSchemaElement raw = JsonRawSchema.from("{\"type\":\"integer\"}");

        assertThat(SchemaMapper.canBeMapped(
                        JsonObjectSchema.builder().addProperty("size", raw).build()))
                .isFalse();
        assertThat(SchemaMapper.canBeMapped(JsonArraySchema.builder().items(raw).build()))
                .isFalse();
        assertThat(SchemaMapper.canBeMapped(JsonAnyOfSchema.builder()
                        .anyOf(new JsonStringSchema(), raw)
                        .build()))
                .isFalse();
        assertThat(SchemaMapper.canBeMapped(JsonObjectSchema.builder()
                        .addProperty(
                                "filters",
                                JsonArraySchema.builder()
                                        .items(JsonObjectSchema.builder()
                                                .addProperty("size", raw)
                                                .build())
                                        .build())
                        .build()))
                .isFalse();
    }

    @Test
    public void should_report_definitions_as_not_mappable() {
        // GeminiSchema has nowhere to put $defs, so the typed form would drop them without a word.
        JsonObjectSchema withDefinitions = JsonObjectSchema.builder()
                .definitions(Map.of(
                        "PriceRange",
                        JsonObjectSchema.builder()
                                .addNumberProperty("min")
                                .addNumberProperty("max")
                                .build()))
                .addStringProperty("query")
                .build();

        assertThat(SchemaMapper.canBeMapped(withDefinitions)).isFalse();
    }
}
