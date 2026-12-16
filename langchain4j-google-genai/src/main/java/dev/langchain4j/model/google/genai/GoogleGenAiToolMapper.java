package dev.langchain4j.model.google.genai;

import static dev.langchain4j.internal.JsonSchemaElementUtils.toMap;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Tool;
import com.google.genai.types.Type;
import dev.langchain4j.agent.tool.ToolSpecification;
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
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class GoogleGenAiToolMapper {

    static boolean canBeMapped(JsonSchemaElement element) {
        // Gemini's typed schema represents enum entries as strings; use the JSON Schema path
        // rather than coercing numeric/boolean values or dropping the constraint.
        if ((element instanceof JsonIntegerSchema integer
                        && !integer.enumValues().isEmpty())
                || (element instanceof JsonNumberSchema number
                        && !number.enumValues().isEmpty())
                || (element instanceof JsonBooleanSchema bool
                        && !bool.enumValues().isEmpty())) {
            return false;
        }
        if (element == null) {
            return true;
        }
        if (element instanceof JsonReferenceSchema || element instanceof JsonRawSchema) {
            return false;
        }
        if (element instanceof JsonObjectSchema objectSchema) {
            return objectSchema.definitions().isEmpty()
                    && objectSchema.properties().values().stream().allMatch(GoogleGenAiToolMapper::canBeMapped);
        }
        if (element instanceof JsonArraySchema arraySchema) {
            return canBeMapped(arraySchema.items());
        }
        if (element instanceof JsonAnyOfSchema anyOfSchema) {
            return anyOfSchema.anyOf().stream().allMatch(GoogleGenAiToolMapper::canBeMapped);
        }
        return true;
    }

    static Tool convertToGoogleTool(ToolSpecification spec) {
        return Tool.builder()
                .functionDeclarations(List.of(convertToGoogleFunction(spec)))
                .build();
    }

    static FunctionDeclaration convertToGoogleFunction(ToolSpecification spec) {
        FunctionDeclaration.Builder fdBuilder = FunctionDeclaration.builder()
                .name(spec.name())
                .description(isNullOrBlank(spec.description()) ? "" : spec.description());
        if (spec.parameters() != null) {
            if (canBeMapped(spec.parameters())) {
                fdBuilder.parameters(convertToGoogleSchema(spec.parameters()));
            } else {
                fdBuilder.parametersJsonSchema(toMap(spec.parameters()));
            }
        }
        return fdBuilder.build();
    }

    static Schema convertToGoogleSchema(JsonSchemaElement element) {
        if (element == null) {
            return null;
        }

        if (element instanceof JsonObjectSchema objectSchema) {
            Map<String, Schema> properties = new LinkedHashMap<>();
            if (objectSchema.properties() != null) {
                objectSchema
                        .properties()
                        .forEach((String key, JsonSchemaElement value) ->
                                properties.put(key, convertToGoogleSchema(value)));
            }

            Schema.Builder builder = Schema.builder()
                    .type(Type.Known.OBJECT)
                    .properties(properties)
                    .required(getOrDefault(objectSchema.required(), Collections.emptyList()))
                    .description(getOrDefault(objectSchema.description(), ""));
            if (properties.size() > 1) {
                builder.propertyOrdering(new ArrayList<>(properties.keySet()));
            }
            return builder.build();
        }

        if (element instanceof JsonStringSchema stringSchema) {
            return Schema.builder()
                    .type(Type.Known.STRING)
                    .description(getOrDefault(stringSchema.description(), ""))
                    .build();
        }

        if (element instanceof JsonEnumSchema enumSchema) {
            return Schema.builder()
                    .type(Type.Known.STRING)
                    .format("enum")
                    .enum_(enumSchema.enumValues())
                    .description(getOrDefault(enumSchema.description(), ""))
                    .build();
        }

        if (element instanceof JsonIntegerSchema) {
            return Schema.builder()
                    .type(Type.Known.INTEGER)
                    .description(getOrDefault(element.description(), ""))
                    .build();
        }

        if (element instanceof JsonNumberSchema) {
            return Schema.builder()
                    .type(Type.Known.NUMBER)
                    .description(getOrDefault(element.description(), ""))
                    .build();
        }

        if (element instanceof JsonBooleanSchema) {
            return Schema.builder()
                    .type(Type.Known.BOOLEAN)
                    .description(getOrDefault(element.description(), ""))
                    .build();
        }

        if (element instanceof JsonArraySchema arraySchema) {
            return Schema.builder()
                    .type(Type.Known.ARRAY)
                    .items(convertToGoogleSchema(arraySchema.items()))
                    .description(getOrDefault(arraySchema.description(), ""))
                    .build();
        }

        if (element instanceof JsonAnyOfSchema anyOfSchema) {
            return Schema.builder()
                    .anyOf(anyOfSchema.anyOf().stream()
                            .map(GoogleGenAiToolMapper::convertToGoogleSchema)
                            .toList())
                    .description(getOrDefault(anyOfSchema.description(), ""))
                    .build();
        }

        if (element instanceof JsonNullSchema) {
            return Schema.builder().type(Type.Known.NULL).build();
        }

        throw new IllegalArgumentException("Unknown schema type: " + element.getClass());
    }
}
