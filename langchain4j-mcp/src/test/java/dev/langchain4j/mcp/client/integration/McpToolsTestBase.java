package dev.langchain4j.mcp.client.integration;

import static dev.langchain4j.data.message.ImageContent.DetailLevel.AUTO;
import static dev.langchain4j.model.openai.OpenAiChatModelName.GPT_4_O_MINI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.is;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.ToolErrorVisibleToLlm;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.McpToolExecutor;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.McpApplicationErrorException;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AbstractAiServicesWithToolErrorHandlerTest;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

public abstract class McpToolsTestBase extends AbstractAiServicesWithToolErrorHandlerTest {

    static McpClient mcpClient;

    @Test
    public void verifyToolSpecifications() {
        ToolProviderResult toolProviderResult = obtainTools();

        Map<ToolSpecification, ToolExecutor> tools = toolProviderResult.tools();
        assertThat(tools).hasSize(14);

        ToolSpecification echoString = toolProviderResult.toolSpecificationByName("echoString");
        assertThat(echoString.description()).isEqualTo("Echoes a string");
        JsonStringSchema echoStringParam =
                (JsonStringSchema) echoString.parameters().properties().get("input");
        assertThat(echoStringParam.description()).isEqualTo("The string to be echoed");

        ToolSpecification echoInteger = toolProviderResult.toolSpecificationByName("echoInteger");
        assertThat(echoInteger.description()).isEqualTo("Echoes an integer");
        JsonIntegerSchema echoIntegerParam =
                (JsonIntegerSchema) echoInteger.parameters().properties().get("input");
        assertThat(echoIntegerParam.description()).isEqualTo("The integer to be echoed");

        ToolSpecification echoBoolean = toolProviderResult.toolSpecificationByName("echoBoolean");
        assertThat(echoBoolean.description()).isEqualTo("Echoes a boolean");
        JsonBooleanSchema echoBooleanParam =
                (JsonBooleanSchema) echoBoolean.parameters().properties().get("input");
        assertThat(echoBooleanParam.description()).isEqualTo("The boolean to be echoed");

        ToolSpecification longOperation = toolProviderResult.toolSpecificationByName("longOperation");
        assertThat(longOperation.description())
                .isEqualTo("Takes 10 seconds to complete. "
                        + "If the execution is cancelled, the wasCancellationReceived tool will start returning true");
        assertThat(longOperation.parameters().properties()).isEmpty();

        ToolSpecification error = toolProviderResult.toolSpecificationByName("error");
        assertThat(error.description()).isEqualTo("Throws a business error");
        assertThat(error.parameters().properties()).isEmpty();

        ToolSpecification errorResponse = toolProviderResult.toolSpecificationByName("errorResponse");
        assertThat(errorResponse.description()).isEqualTo("Returns a response as an error");
        assertThat(errorResponse.parameters().properties()).isEmpty();

        ToolSpecification structuredContent = toolProviderResult.toolSpecificationByName("structuredContent");
        assertThat(structuredContent.description()).isEqualTo("Returns structured content");
        assertThat(structuredContent.parameters().properties()).isEmpty();
    }

    @Test
    public void executeTool() {
        ToolProviderResult toolProviderResult = obtainTools();
        ToolExecutor executor = toolProviderResult.toolExecutorByName("echoString");
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().arguments("{\"input\": \"abc\"}").build();
        String toolExecutionResultString = executor.execute(toolExecutionRequest, null);
        assertThat(toolExecutionResultString).isEqualTo("abc");
    }

    @Test
    public void executeToolThatReturnsNativeImage() {
        ToolProviderResult toolProviderResult = obtainTools();
        McpToolExecutor executor = (McpToolExecutor) toolProviderResult.toolExecutorByName("getImage");
        ToolExecutionRequest request =
                ToolExecutionRequest.builder().name("getImage").arguments("{}").build();
        ToolExecutionResult result =
                executor.executeWithContext(request, InvocationContext.builder().build());
        assertThat(result.resultContents()).containsExactly(ImageContent.from("AQID", "image/png", AUTO));
        assertThat(result.isError()).isFalse();
    }

    @Test
    public void executeToolThatReturnsStructuredContent() {
        ToolProviderResult toolProviderResult = obtainTools();
        McpToolExecutor executor = (McpToolExecutor) toolProviderResult.toolExecutorByName("structuredContent");
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().arguments("").build();
        ToolExecutionResult toolExecutionResult = executor.executeWithContext(
                toolExecutionRequest, InvocationContext.builder().build());
        assertThat(toolExecutionResult.resultText()).isEqualTo("{\"bar\":1,\"baz\":\"hello\"}");
        assertThat(toolExecutionResult.result()).isInstanceOf(Map.class);
        Map<String, Object> resultMap = (Map<String, Object>) toolExecutionResult.result();
        assertThat(resultMap).hasSize(2);
        assertThat(resultMap.get("bar")).isEqualTo(1);
        assertThat(resultMap.get("baz")).isEqualTo("hello");
    }

    @Test
    public void executeToolWithWrongArgumentType() {
        ToolProviderResult toolProviderResult = obtainTools();
        ToolExecutor executor = toolProviderResult.toolExecutorByName("echoString");
        ToolExecutionRequest toolExecutionRequest = ToolExecutionRequest.builder()
                .arguments("{\"input\": {\"a\":\"b\"}}") // wrong argument type
                .build();
        assertThatThrownBy(() -> executor.execute(toolExecutionRequest, null))
                .isInstanceOf(ToolExecutionException.class);
    }

    @Test
    public void executeToolThatThrowsBusinessError() {
        ToolProviderResult toolProviderResult = obtainTools();
        ToolExecutor executor = toolProviderResult.toolExecutorByName("error");
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().arguments("{}").build();
        assertThatThrownBy(() -> executor.execute(toolExecutionRequest, null))
                .isExactlyInstanceOf(ToolExecutionException.class)
                .as("a protocol error is not written for the model and must not reach it")
                .isNotInstanceOf(ToolErrorVisibleToLlm.class)
                .hasMessage("Internal error")
                .hasFieldOrPropertyWithValue("errorCode", -32603);
    }

    @Test
    public void executeToolThatReturnsError() {
        ToolProviderResult toolProviderResult = obtainTools();
        ToolExecutor executor = toolProviderResult.toolExecutorByName("errorResponse");
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().arguments("{}").build();
        assertThatThrownBy(() -> executor.execute(toolExecutionRequest, null))
                .isExactlyInstanceOf(McpApplicationErrorException.class)
                .as("the text of an application-level error is written by the server for the model")
                .isInstanceOf(ToolErrorVisibleToLlm.class)
                .hasMessage("This is an actual error");
    }

    @Test
    public void timeout() {
        ToolProviderResult toolProviderResult = obtainTools();
        ToolExecutor executor = toolProviderResult.toolExecutorByName("longOperation");
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().arguments("{}").build();
        String toolExecutionResultString = executor.execute(toolExecutionRequest, null);
        assertThat(toolExecutionResultString).isEqualTo("There was a timeout executing the tool");
        verifyCancellationReceived(toolProviderResult);
    }

    protected void verifyCancellationReceived(ToolProviderResult toolProviderResult) {
        ToolExecutionRequest checkCancellationRequest =
                ToolExecutionRequest.builder().arguments("{}").build();
        // wait until the server can confirm that the cancellation notification was received
        await().timeout(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(5))
                .until(
                        () -> toolProviderResult
                                .toolExecutorByName("wasCancellationReceived")
                                .execute(checkCancellationRequest, null),
                        is("true"));
    }

    @Test
    public void rewriteToolOutputIncludingErrorResponseWithGlobalGuardrail() {
        var toolResults = executeEchoAndErrorToolsWithOutputGuardrail(new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return successWith("[rewritten:%s] %s".formatted(request.isError(), request.text()));
            }
        });

        assertThat(toolResults)
                .extracting(
                        ToolExecutionResultMessage::toolName,
                        ToolExecutionResultMessage::isError,
                        ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("echoString", false, "[rewritten:false] hello"),
                        tuple("errorResponse", true, "[rewritten:true] This is an actual error"));
    }

    @Test
    public void rejectToolOutputIncludingErrorResponseWithGlobalGuardrail() {
        var toolResults = executeEchoAndErrorToolsWithOutputGuardrail(new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return failure("rejected %s (isError=%s)".formatted(request.toolName(), request.isError()));
            }
        });

        assertThat(toolResults)
                .extracting(
                        ToolExecutionResultMessage::toolName,
                        ToolExecutionResultMessage::isError,
                        ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("echoString", true, "rejected echoString (isError=false)"),
                        tuple("errorResponse", true, "rejected errorResponse (isError=true)"));
    }

    private static List<ToolExecutionResultMessage> executeEchoAndErrorToolsWithOutputGuardrail(
            ToolOutputGuardrail delegateGuardrail) {
        var echoRequest = ToolExecutionRequest.builder()
                .id("1")
                .name("echoString")
                .arguments("{\"input\": \"hello\"}")
                .build();
        var errorRequest = ToolExecutionRequest.builder()
                .id("2")
                .name("errorResponse")
                .arguments("{}")
                .build();
        var chatModel = MockChatModel.thatResponds(
                AiMessage.from(echoRequest), AiMessage.from(errorRequest), AiMessage.from("done"));
        var chatMemory = MessageWindowChatMemory.withMaxMessages(10);
        var seenRequests = new ArrayList<ToolOutputGuardrailRequest>();
        ToolOutputGuardrail recordingGuardrail = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                seenRequests.add(request);
                return delegateGuardrail.validate(request);
            }
        };

        var service = AiServices.builder(ChatService.class)
                .chatModel(chatModel)
                .chatMemory(chatMemory)
                .toolProvider(createMcpToolProvider())
                .toolOutputGuardrails(recordingGuardrail)
                .build();

        var response = service.chat("Run echoString and errorResponse");

        assertThat(response).isEqualTo("done");
        // a generated client key changes at every start, so it is not part of the tool source
        var expectedSource =
                mcpClient.hasExplicitKey() ? ToolSource.mcp(mcpClient.key()) : ToolSource.mcp(List.of());
        assertThat(seenRequests)
                .extracting(
                        ToolOutputGuardrailRequest::toolName,
                        ToolOutputGuardrailRequest::toolSource,
                        ToolOutputGuardrailRequest::isError,
                        ToolOutputGuardrailRequest::text)
                .containsExactly(
                        tuple("echoString", expectedSource, false, "hello"),
                        tuple("errorResponse", expectedSource, true, "This is an actual error"));
        return chatMemory.messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    public void executeToolWithUntypedArrayParameter() {

        ChatModel chatModel = OpenAiChatModel.builder()
                .baseUrl(System.getenv("OPENAI_BASE_URL"))
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .organizationId(System.getenv("OPENAI_ORGANIZATION_ID"))
                .modelName(GPT_4_O_MINI)
                .temperature(0.0)
                .logRequests(true)
                .logResponses(true)
                .build();

        ChatService service = AiServices.builder(ChatService.class)
                .toolProvider(createMcpToolProvider())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .chatModel(chatModel)
                .build();

        String response = service.chat(
                "Call the tool named 'untypedArray' with this array as the 'arr' parameter: [0, \"abs\", null], and pass me the result.");

        assertThat(response).contains("6789");
    }

    interface ChatService {
        String chat(String prompt);
    }

    ToolProviderResult obtainTools() {
        return createMcpToolProvider().provideTools(null);
    }

    @Override
    protected void configureGetWeatherThrowingExceptionTool(RuntimeException ignored, AiServices<?> aiServiceBuilder) {
        aiServiceBuilder.toolProvider(createMcpToolProvider());
    }

    @Override
    protected void configureGetWeatherThrowingExceptionWithoutMessageTool(
            RuntimeException ignored, AiServices<?> aiServiceBuilder) {
        configureGetWeatherThrowingExceptionTool(ignored, aiServiceBuilder);
    }

    @Override
    protected void configureGetWeatherTool(AiServices<?> aiServiceBuilder) {
        aiServiceBuilder.toolProvider(createMcpToolProvider());
    }

    @Override
    protected void configureGetImageTool(AiServices<?> aiServiceBuilder) {
        aiServiceBuilder.toolProvider(createMcpToolProvider());
    }

    @Override
    protected String toolNameThrowingExceptionWithoutCause() {
        return "getAudio";
    }

    @Override
    protected String exceptionWithoutCauseMessage() {
        return "Unsupported content type: \"audio\"";
    }

    private static McpToolProvider createMcpToolProvider() {
        return McpToolProvider.builder().mcpClients(mcpClient).build();
    }
}
