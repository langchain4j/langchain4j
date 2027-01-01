package dev.langchain4j.service.output;

import static dev.langchain4j.service.output.ParsingUtils.parseAsStringOrJson;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.langchain4j.Internal;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import java.math.BigDecimal;
import java.util.Optional;

@Internal
class BigDecimalOutputParser implements OutputParser<BigDecimal> {

    @Override
    public BigDecimal parse(String text) {
        BigDecimal exactJsonValue = exactJsonValue(text);
        if (exactJsonValue != null) {
            return exactJsonValue;
        }
        return parseAsStringOrJson(text, BigDecimalOutputParser::parseBigDecimal, BigDecimal.class);
    }

    /**
     * Reads the "value" of a JSON object straight into a {@link BigDecimal}.
     * Reading it into a {@code Map} first would turn a JSON number into a {@code double},
     * which keeps only about 16 significant digits and drops trailing zeros.
     *
     * @return the value, or {@code null} if the text is not such a JSON object,
     * so that {@link ParsingUtils#parseAsStringOrJson} parses it and reports any error
     */
    private static BigDecimal exactJsonValue(String text) {
        if (text == null || !text.trim().startsWith("{")) {
            return null;
        }
        try {
            JsonValue jsonValue = Json.fromJson(text, JsonValue.class);
            return jsonValue == null ? null : jsonValue.value();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record JsonValue(BigDecimal value) {}

    private static BigDecimal parseBigDecimal(String text) {
        return new BigDecimal(text.trim());
    }

    @Override
    public Optional<JsonSchema> jsonSchema() {
        JsonSchema jsonSchema = JsonSchema.builder()
                .name("number")
                .rootElement(JsonObjectSchema.builder()
                        .addNumberProperty("value")
                        .required("value")
                        .build())
                .build();
        return Optional.of(jsonSchema);
    }

    @Override
    public String formatInstructions() {
        return "floating point number";
    }
}
