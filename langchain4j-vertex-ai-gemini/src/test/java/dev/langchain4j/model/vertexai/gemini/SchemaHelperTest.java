package dev.langchain4j.model.vertexai.gemini;

import static dev.langchain4j.model.vertexai.gemini.SchemaHelper.fromClass;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.cloud.vertexai.api.GenerationConfig;
import com.google.cloud.vertexai.api.Schema;
import com.google.cloud.vertexai.api.Type;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class SchemaHelperTest {

    @Test
    void should_convert_class_into_schema() {

        // given
        class Person {
            public String name;
            public int age;
            public boolean isStudent;
            public String[] friends;
        }

        // when
        Schema schema = fromClass(Person.class);

        // then
        assertThat(schema.getRequiredList()).contains("name", "age", "isStudent", "friends");
        assertThat(schema.getPropertiesMap()).containsKeys("name", "age", "isStudent", "friends");
        assertThat(schema.getPropertiesMap().get("name").getType()).isEqualTo(Type.STRING);
        assertThat(schema.getPropertiesMap().get("age").getType()).isEqualTo(Type.INTEGER);
        assertThat(schema.getPropertiesMap().get("isStudent").getType()).isEqualTo(Type.BOOLEAN);
        assertThat(schema.getPropertiesMap().get("friends").getType()).isEqualTo(Type.ARRAY);
        assertThat(schema.getPropertiesMap().get("friends").getItems().getType())
                .isEqualTo(Type.STRING);
    }

    @Test
    void should_convert_json_schema_string_into_schema() {

        // when
        Schema schema = SchemaHelper.fromJsonSchema("{\n" + "  \"type\": \"OBJECT\",\n"
                + "  \"properties\": {\n"
                + "    \"artist-name\": {\n"
                + "      \"type\": \"STRING\"\n"
                + "    },\n"
                + "    \"artist-age\": {\n"
                + "      \"type\": \"INTEGER\"\n"
                + "    },\n"
                + "    \"artist-adult\": {\n"
                + "      \"type\": \"BOOLEAN\"\n"
                + "    },\n"
                + "    \"artist-pets\": {\n"
                + "      \"type\": \"ARRAY\",\n"
                + "      \"items\": \n"
                + "        {\n"
                + "          \"type\": \"STRING\"\n"
                + "        }\n"
                + "    },\n"
                + "    \"artist-address\": {\n"
                + "      \"type\": \"STRING\"\n"
                + "    }\n"
                + "  },\n"
                + "  \"required\": [\n"
                + "    \"artist-name\",\n"
                + "    \"artist-age\",\n"
                + "    \"artist-adult\",\n"
                + "    \"artist-pets\",\n"
                + "    \"artist-address\"\n"
                + "  ]\n"
                + "}");

        // then
        assertThat(schema.getRequiredList())
                .contains("artist-name", "artist-age", "artist-adult", "artist-pets", "artist-address");
        assertThat(schema.getPropertiesMap())
                .containsKeys("artist-name", "artist-age", "artist-adult", "artist-pets", "artist-address");
        assertThat(schema.getPropertiesMap().get("artist-name").getType()).isEqualTo(Type.STRING);
        assertThat(schema.getPropertiesMap().get("artist-address").getType()).isEqualTo(Type.STRING);
        assertThat(schema.getPropertiesMap().get("artist-age").getType()).isEqualTo(Type.INTEGER);
        assertThat(schema.getPropertiesMap().get("artist-adult").getType()).isEqualTo(Type.BOOLEAN);
        assertThat(schema.getPropertiesMap().get("artist-pets").getType()).isEqualTo(Type.ARRAY);
        assertThat(schema.getPropertiesMap().get("artist-pets").getItems().getType())
                .isEqualTo(Type.STRING);
    }

    enum Sentiment {
        POSITIVE(1.0),
        NEUTRAL(0.0),
        NEGATIVE(-1.0);
        private final double value;

        Sentiment(double val) {
            this.value = val;
        }

        public double getValue() {
            return this.value;
        }
    }

    static class SentimentClassification {
        private Sentiment sentiment;

        public SentimentClassification() {}

        public Sentiment getSentiment() {
            return this.sentiment;
        }

        public void setSentiment(Sentiment sentiment) {
            this.sentiment = sentiment;
        }

        public boolean equals(final Object o) {
            if (o == this) return true;
            if (!(o instanceof SentimentClassification)) return false;
            final SentimentClassification other = (SentimentClassification) o;
            if (!other.canEqual((Object) this)) return false;
            final Object this$sentiment = this.getSentiment();
            final Object other$sentiment = other.getSentiment();
            if (this$sentiment == null ? other$sentiment != null : !this$sentiment.equals(other$sentiment))
                return false;
            return true;
        }

        protected boolean canEqual(final Object other) {
            return other instanceof SentimentClassification;
        }

        public int hashCode() {
            final int PRIME = 59;
            int result = 1;
            final Object $sentiment = this.getSentiment();
            result = result * PRIME + ($sentiment == null ? 43 : $sentiment.hashCode());
            return result;
        }

        public String toString() {
            return "SchemaHelperTest.SentimentClassification(sentiment=" + this.getSentiment() + ")";
        }
    }

    @Test
    void should_support_enum_schema_without_stackoverflow() {

        // given
        Schema schemaFromEnum = fromClass(SentimentClassification.class);

        Schema expectedSchema = Schema.newBuilder()
                .setType(Type.OBJECT)
                .putProperties(
                        "sentiment",
                        Schema.newBuilder()
                                .setType(Type.STRING)
                                .addAllEnum(Arrays.asList("POSITIVE", "NEUTRAL", "NEGATIVE"))
                                .build())
                .addAllRequired(Collections.singletonList("sentiment"))
                .build();

        // then
        assertThat(schemaFromEnum).isEqualTo(expectedSchema);
    }

    @Test
    void should_create_schema_for_enum_with_custom_toString() {

        // given
        enum MyEnumWithToString {
            A,
            B,
            C;

            @Override
            public String toString() {
                return "[" + name() + "]";
            }
        }

        assertThat(MyEnumWithToString.A.toString()).isEqualTo("[A]");

        // when
        Schema schema = fromClass(MyEnumWithToString.class);

        // then
        assertThat(schema)
                .isEqualTo(Schema.newBuilder()
                        .setType(Type.STRING)
                        .addAllEnum(Arrays.asList("A", "B", "C"))
                        .build());
    }

    @Test
    void should_convert_any_of_with_null_schema() {
        // given
        JsonSchemaElement anyOfSchema = JsonAnyOfSchema.builder()
                .description("Can be string or null")
                .anyOf(JsonStringSchema.builder().build(), new JsonNullSchema())
                .build();

        // when
        Schema schema = SchemaHelper.from(anyOfSchema);

        // then
        assertThat(schema.getDescription()).isEqualTo("Can be string or null");
        assertThat(schema.getAnyOfCount()).isEqualTo(2);
        assertThat(schema.getAnyOf(0).getType()).isEqualTo(Type.STRING);
        assertThat(schema.getAnyOf(1).getNullable()).isTrue();
    }

    @Test
    void should_convert_null_schema() {
        // when
        Schema schema = SchemaHelper.from(new JsonNullSchema());

        // then
        assertThat(schema.getNullable()).isTrue();
    }

    @Test
    void should_convert_any_of_without_description() {
        // given
        JsonSchemaElement anyOfSchema = JsonAnyOfSchema.builder()
                .anyOf(JsonStringSchema.builder().build(), new JsonNullSchema())
                .build();

        // when
        Schema schema = SchemaHelper.from(anyOfSchema);

        // then
        assertThat(schema.getDescription()).isEmpty();
        assertThat(schema.getAnyOfCount()).isEqualTo(2);
        assertThat(schema.getAnyOf(1).getNullable()).isTrue();
    }

    @Test
    void should_convert_object_schema_after_null_check() {
        // given
        JsonObjectSchema objectSchema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .required("name")
                .build();

        // when
        Schema schema = SchemaHelper.from(objectSchema);

        // then
        assertThat(schema.getType()).isEqualTo(Type.OBJECT);
        assertThat(schema.getRequiredList()).containsExactly("name");
        assertThat(schema.getPropertiesMap().get("name").getType()).isEqualTo(Type.STRING);
    }

    @Test
    void response_schema_with_non_string_enums_is_sent_as_json_schema() {
        JsonObjectSchema rootElement = JsonObjectSchema.builder()
                .addProperty(
                        "shift",
                        JsonIntegerSchema.builder().enumValues(List.of(1, 2, 3)).build())
                .addProperty(
                        "ratio",
                        JsonNumberSchema.builder()
                                .enumValues(List.of(0.25, 0.5))
                                .build())
                .addProperty(
                        "enabled",
                        JsonBooleanSchema.builder().enumValues(List.of(true)).build())
                .build();
        GenerationConfig.Builder configBuilder = GenerationConfig.newBuilder();

        SchemaHelper.setResponseSchema(configBuilder, rootElement);

        GenerationConfig config = configBuilder.build();
        assertThat(config.hasResponseSchema()).isFalse();
        assertThat(config.hasResponseJsonSchema()).isTrue();
        Struct properties = config.getResponseJsonSchema()
                .getStructValue()
                .getFieldsOrThrow("properties")
                .getStructValue();
        assertThat(properties
                        .getFieldsOrThrow("shift")
                        .getStructValue()
                        .getFieldsOrThrow("enum")
                        .getListValue()
                        .getValuesList())
                .extracting(Value::getNumberValue)
                .containsExactly(1.0, 2.0, 3.0);
        assertThat(properties
                        .getFieldsOrThrow("ratio")
                        .getStructValue()
                        .getFieldsOrThrow("enum")
                        .getListValue()
                        .getValuesList())
                .extracting(Value::getNumberValue)
                .containsExactly(0.25, 0.5);
        assertThat(properties
                        .getFieldsOrThrow("enabled")
                        .getStructValue()
                        .getFieldsOrThrow("enum")
                        .getListValue()
                        .getValuesList())
                .extracting(Value::getBoolValue)
                .containsExactly(true);
    }

    @Test
    void response_schema_without_non_string_enums_is_sent_as_typed_schema() {
        JsonObjectSchema rootElement = JsonObjectSchema.builder()
                .addIntegerProperty("shift")
                .addStringProperty("name")
                .build();
        GenerationConfig.Builder configBuilder = GenerationConfig.newBuilder();

        SchemaHelper.setResponseSchema(configBuilder, rootElement);

        GenerationConfig config = configBuilder.build();
        assertThat(config.hasResponseJsonSchema()).isFalse();
        assertThat(config.getResponseSchema().getPropertiesOrThrow("shift").getType())
                .isEqualTo(Type.INTEGER);
    }
}
