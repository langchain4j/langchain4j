package dev.langchain4j.model.vertexai.gemini;

import static dev.langchain4j.model.vertexai.gemini.FunctionCallHelper.unwrapProtoValue;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.cloud.vertexai.api.FunctionCall;
import com.google.cloud.vertexai.api.FunctionDeclaration;
import com.google.cloud.vertexai.api.Schema;
import com.google.cloud.vertexai.api.Tool;
import com.google.cloud.vertexai.api.Type;
import com.google.gson.JsonParser;
import com.google.protobuf.ListValue;
import com.google.protobuf.NullValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

class FunctionCallHelperTest {

    @Test
    void should_preserve_number_enums_in_json_tool_parameters() {
        ToolSpecification specification = ToolSpecification.builder()
                .name("lookup")
                .parameters(JsonObjectSchema.builder()
                        .addProperty(
                                "ratio",
                                JsonNumberSchema.builder()
                                        .enumValues(List.of(0.25, 0.5))
                                        .build())
                        .build())
                .build();
        FunctionDeclaration declaration = FunctionCallHelper.convertToolSpecifications(List.of(specification))
                .getFunctionDeclarations(0);

        assertThat(declaration.hasParameters()).isFalse();
        Value ratio = declaration
                .getParametersJsonSchema()
                .getStructValue()
                .getFieldsOrThrow("properties")
                .getStructValue()
                .getFieldsOrThrow("ratio");
        assertThat(ratio.getStructValue()
                        .getFieldsOrThrow("enum")
                        .getListValue()
                        .getValuesList())
                .extracting(Value::getNumberValue)
                .containsExactly(0.25, 0.5);
    }

    @Test
    void should_unwrap_proto_values() {
        // check basic values
        assertThat(unwrapProtoValue(Value.newBuilder().setStringValue("hello").build()))
                .isEqualTo("hello");
        assertThat(unwrapProtoValue(Value.newBuilder().setBoolValue(false).build()))
                .isEqualTo(false);
        assertThat(unwrapProtoValue(Value.newBuilder().setNumberValue(1.23).build()))
                .isEqualTo(1.23);
        assertThat(unwrapProtoValue(
                        Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build()))
                .isNull();

        // check list unwrapping
        ListValue listValue = ListValue.newBuilder()
                .addValues(Value.newBuilder().setStringValue("hello"))
                .addValues(Value.newBuilder().setBoolValue(true))
                .addValues(Value.newBuilder().setNumberValue(3.14))
                .build();
        assertThat(unwrapProtoValue(Value.newBuilder().setListValue(listValue).build()))
                .isEqualTo(Arrays.asList("hello", true, 3.14));

        // check struct unwrapping
        Struct struct = Struct.newBuilder()
                .putFields(
                        "name", Value.newBuilder().setStringValue("Guillaume").build())
                .putFields("numberOfKids", Value.newBuilder().setNumberValue(2).build())
                .putFields(
                        "kids",
                        Value.newBuilder()
                                .setListValue(ListValue.newBuilder()
                                        .addValues(Value.newBuilder()
                                                .setStringValue("Marion")
                                                .build())
                                        .addValues(Value.newBuilder()
                                                .setStringValue("Érine")
                                                .build())
                                        .build())
                                .build())
                .putFields("flag", Value.newBuilder().setBoolValue(false).build())
                .build();
        HashMap<Object, Object> map = new HashMap<>();
        map.put("name", "Guillaume");
        map.put("numberOfKids", 2.0);
        map.put("kids", Arrays.asList("Marion", "Érine"));
        map.put("flag", false);
        assertThat(unwrapProtoValue(Value.newBuilder().setStructValue(struct).build()))
                .isEqualTo(map);
    }

    @Test
    void should_convert_tool_specs() {
        // given
        ToolSpecification toolSpec = ToolSpecification.builder()
                .description("Give the weather forecast for a location")
                .name("getWeatherForecast")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("location", "the location to get the weather forecast for")
                        .addIntegerProperty("days", "the number of days in the forecast")
                        .required("location")
                        .build())
                .build();

        // when
        Tool tool = FunctionCallHelper.convertToolSpecifications(Collections.singletonList(toolSpec));

        // then
        assertThat(tool.getFunctionDeclarationsCount()).isEqualTo(1);

        FunctionDeclaration funDecl = tool.getFunctionDeclarations(0);
        assertThat(funDecl.getDescription()).isEqualTo("Give the weather forecast for a location");
        assertThat(funDecl.getName()).isEqualTo("getWeatherForecast");

        Schema parameters = funDecl.getParameters();
        assertThat(parameters.getPropertiesCount()).isEqualTo(2);
        assertThat(parameters.getPropertiesMap().get("location").getType()).isEqualTo(Type.STRING);
        assertThat(parameters.getPropertiesMap().get("location").getDescription())
                .isEqualTo("the location to get the weather forecast for");
        assertThat(parameters.getRequiredCount()).isEqualTo(1);
        assertThat(parameters.getRequired(0)).isEqualTo("location");
        assertThat(parameters.getPropertiesMap().get("days").getType()).isEqualTo(Type.INTEGER);
    }

    @Test
    void should_convert_function_calls_to_tool_execution_requests_and_back() {
        // given
        FunctionCall functionCall = FunctionCall.newBuilder()
                .setName("getWeatherForecast")
                .setArgs(Struct.newBuilder()
                        .putFields(
                                "location",
                                Value.newBuilder().setStringValue("Paris").build())
                        .build())
                .build();

        // when
        List<ToolExecutionRequest> toolExecutionRequest =
                FunctionCallHelper.fromFunctionCalls(Collections.singletonList(functionCall));
        FunctionCall sameFunctionCall = FunctionCallHelper.fromToolExecutionRequest(toolExecutionRequest.get(0));

        // then
        assertThat(functionCall).isEqualTo(sameFunctionCall);

        // given
        ToolExecutionRequest newExecutionRequest = ToolExecutionRequest.builder()
                .name("getWeatherForecast")
                .id("0")
                .arguments("{\"location\":\"Paris\"}")
                .build();

        // when
        FunctionCall newFunctionCall = FunctionCallHelper.fromToolExecutionRequest(newExecutionRequest);
        ToolExecutionRequest sameExecutionRequest = FunctionCallHelper.fromFunctionCalls(
                        Collections.singletonList(newFunctionCall))
                .get(0);

        // then
        assertThat(newExecutionRequest).isEqualTo(sameExecutionRequest);
    }

    @Test
    void should_preserve_explicit_null_function_argument() {
        // given
        Value nullValue = Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build();
        FunctionCall functionCall = FunctionCall.newBuilder()
                .setName("update")
                .setArgs(Struct.newBuilder().putFields("nickname", nullValue))
                .build();

        // when
        ToolExecutionRequest request = FunctionCallHelper.fromFunctionCall(0, functionCall);

        // then
        assertThat(request.arguments()).isEqualTo("{\"nickname\":null}");
        assertThat(FunctionCallHelper.fromToolExecutionRequest(request)).isEqualTo(functionCall);
    }

    @Test
    void should_preserve_null_and_non_null_function_arguments_in_objects_and_arrays() {
        // given
        String arguments = """
                {
                  "profile": {"nickname": null, "name": "Paris"},
                  "items": [false, null, {"label": null, "price": 1.25}]
                }
                """;
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("update")
                .id("0")
                .arguments(arguments)
                .build();
        FunctionCall functionCall = FunctionCallHelper.fromToolExecutionRequest(request);

        // when
        ToolExecutionRequest sameRequest = FunctionCallHelper.fromFunctionCall(0, functionCall);

        // then
        assertThat(JsonParser.parseString(sameRequest.arguments())).isEqualTo(JsonParser.parseString(arguments));
    }

    @Test
    void should_convert_function_calls_to_tool_execution_requests_and_back_without_args() {
        // given
        FunctionCall functionCall = FunctionCall.newBuilder()
                .setName("getDataSources")
                .setArgs(Struct.newBuilder())
                .build();

        // when
        List<ToolExecutionRequest> toolExecutionRequest =
                FunctionCallHelper.fromFunctionCalls(Collections.singletonList(functionCall));
        FunctionCall sameFunctionCall = FunctionCallHelper.fromToolExecutionRequest(toolExecutionRequest.get(0));

        // then
        assertThat(functionCall).isEqualTo(sameFunctionCall);

        // given
        ToolExecutionRequest newExecutionRequest = ToolExecutionRequest.builder()
                .id("0")
                .name("getDataSources")
                .arguments("{}")
                .build();

        // when
        FunctionCall newFunctionCall = FunctionCallHelper.fromToolExecutionRequest(newExecutionRequest);
        ToolExecutionRequest sameExecutionRequest = FunctionCallHelper.fromFunctionCalls(
                        Collections.singletonList(newFunctionCall))
                .get(0);

        // then
        assertThat(newExecutionRequest).isEqualTo(sameExecutionRequest);
    }
}
