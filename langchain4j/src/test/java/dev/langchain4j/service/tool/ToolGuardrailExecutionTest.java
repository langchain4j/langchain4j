package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.internal.Json;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.event.ToolInputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.event.ToolOutputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.observability.api.listener.ToolInputGuardrailExecutedListener;
import dev.langchain4j.observability.api.listener.ToolOutputGuardrailExecutedListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

class ToolGuardrailExecutionTest {

    private static final String ORIGINAL_ARGUMENTS = "{\"q\":\"a\"}";
    private static final String REWRITTEN_ARGUMENTS = "{\"q\":\"b\"}";
    private static final String MALFORMED_ARGUMENTS = "{\"q\":";
    private static final Object RAW_RESULT = new Object();
    /**
     * Gives a lambda the result factories of {@link ToolInputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolInputGuardrail INPUT = request -> null;

    /**
     * Gives a lambda the result factories of {@link ToolOutputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolOutputGuardrail OUTPUT = request -> null;

    private static final ToolSpecification SEARCH =
            ToolSpecification.builder().name("search").description("Searches").build();

    interface Assistant {

        Result<String> chat(@UserMessage String message);
    }

    /** A tool that records the arguments it ran with and returns a result with attributes and a raw object. */
    static final class RecordingTool implements ToolExecutor {

        final List<String> receivedArguments = new CopyOnWriteArrayList<>();
        private final boolean failing;

        RecordingTool(boolean failing) {
            this.failing = failing;
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            receivedArguments.add(request.arguments());
            if (failing) {
                throw new IllegalStateException("boom");
            }
            return ToolExecutionResult.builder()
                    .resultText("found " + request.arguments())
                    .result(RAW_RESULT)
                    .attributes(Map.of("k", "v"))
                    .build();
        }
    }

    /** Everything a run of the AI service reports. */
    private static final class Run {

        final RecordingTool tool;
        final MockChatModel model;
        final ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        final List<ToolExecution> afterToolExecutions = new CopyOnWriteArrayList<>();
        final List<ToolExecutedEvent> toolEvents = new CopyOnWriteArrayList<>();
        final List<ToolInputGuardrailExecutedEvent> inputGuardrailEvents = new CopyOnWriteArrayList<>();
        final List<ToolOutputGuardrailExecutedEvent> outputGuardrailEvents = new CopyOnWriteArrayList<>();
        final List<ToolInputGuardrailRequest> inputRequests = new CopyOnWriteArrayList<>();
        final List<ToolOutputGuardrailRequest> outputRequests = new CopyOnWriteArrayList<>();
        Result<String> result;

        Run(RecordingTool tool, MockChatModel model) {
            this.tool = tool;
            this.model = model;
        }

        /** The tool result message the LLM got in its second request. */
        ToolExecutionResultMessage toolResultMessageOfSecondRequest() {
            return model.requests().get(1).messages().stream()
                    .filter(ToolExecutionResultMessage.class::isInstance)
                    .map(ToolExecutionResultMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
        }

        /** The tool calls of the AI message that chat memory holds. */
        List<ToolExecutionRequest> toolCallsInMemory() {
            return memory.messages().stream()
                    .filter(AiMessage.class::isInstance)
                    .map(AiMessage.class::cast)
                    .filter(AiMessage::hasToolExecutionRequests)
                    .flatMap(message -> message.toolExecutionRequests().stream())
                    .toList();
        }
    }

    private static ToolExecutionRequest searchCall(String id) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("search")
                .arguments(ORIGINAL_ARGUMENTS)
                .build();
    }

    private static MockChatModel modelCallingSearch() {
        return MockChatModel.thatResponds(AiMessage.from(searchCall("1")), AiMessage.from("done"));
    }

    private static Run run(
            AiServiceTool.Builder toolBuilder, boolean failingTool, Consumer<AiServices<Assistant>> configuration) {
        return run(toolBuilder, failingTool, modelCallingSearch(), configuration);
    }

    private static Run run(
            AiServiceTool.Builder toolBuilder,
            boolean failingTool,
            MockChatModel model,
            Consumer<AiServices<Assistant>> configuration) {
        var run = new Run(new RecordingTool(failingTool), model);
        var tool = toolBuilder.toolSpecification(SEARCH).toolExecutor(run.tool).build();

        var services = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(run.memory)
                .tools(List.<AiServiceTool>of(tool))
                .afterToolExecution(run.afterToolExecutions::add)
                .registerListener((ToolExecutedEventListener) run.toolEvents::add)
                .registerListener((ToolInputGuardrailExecutedListener) run.inputGuardrailEvents::add)
                .registerListener((ToolOutputGuardrailExecutedListener) run.outputGuardrailEvents::add);
        configuration.accept(services);

        run.result = services.build().chat("hello");
        return run;
    }

    private static ToolInputGuardrail recordingInput(
            Run[] holder, Function<ToolInputGuardrailRequest, ToolInputGuardrailResult> action) {
        return request -> action.apply(request);
    }

    private static ToolInputGuardrailResult failInput(String message) {
        return INPUT.failure(message);
    }

    // ---------- calls rewritten to equal requests ----------

    /**
     * A tool loop whose first model response is given, so its tool calls can have no id (as some providers send them;
     * a {@link MockChatModel} gives every call an id). The model then answers {@code done}.
     */
    private static final class EqualRequestsLoop {

        final AtomicInteger runs = new AtomicInteger();
        final MockChatModel model = MockChatModel.thatResponds("done");
        final AiServiceContext context = AiServiceContext.create(Assistant.class);
        final InvocationContext invocationContext = InvocationContext.builder().build();
        final List<ToolExecutedEvent> toolEvents = new CopyOnWriteArrayList<>();
        final List<ChatMessage> messages =
                new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("hello")));
        final ChatResponse firstResponse;

        /** Two calls that an input guardrail rewrites into equal requests. */
        static EqualRequestsLoop rewrittenToEqualCalls() {
            return new EqualRequestsLoop(
                    AiMessage.from(callWithoutId("{\"q\":\"A\"}"), callWithoutId("{\"q\":\"a\"}")));
        }

        /** Two calls that are already equal in the AI message, as a model that sends no ids can make them. */
        static EqualRequestsLoop equalCalls() {
            return new EqualRequestsLoop(
                    AiMessage.from(callWithoutId(ORIGINAL_ARGUMENTS), callWithoutId(ORIGINAL_ARGUMENTS)));
        }

        private EqualRequestsLoop(AiMessage firstAiMessage) {
            this.firstResponse =
                    ChatResponse.builder().aiMessage(firstAiMessage).build();
            ToolInputGuardrail lowercasing = new ToolInputGuardrail() {
                @Override
                public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                    return successWith(request.arguments().toLowerCase(Locale.ROOT));
                }

                @Override
                public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                    return CompletableFuture.completedFuture(validate(request));
                }
            };
            ToolExecutor counting = new ToolExecutor() {
                @Override
                public String execute(ToolExecutionRequest request, Object memoryId) {
                    return "result " + runs.incrementAndGet();
                }

                @Override
                public CompletableFuture<ToolExecutionResult> executeAsync(
                        ToolExecutionRequest request, InvocationContext context) {
                    return CompletableFuture.completedFuture(ToolExecutionResult.builder()
                            .resultText(execute(request, null))
                            .build());
                }
            };
            context.chatModel = model;
            context.eventListenerRegistrar.register((ToolExecutedEventListener) toolEvents::add);
            context.toolService.tools(List.<AiServiceTool>of(AiServiceTool.builder()
                    .toolSpecification(SEARCH)
                    .toolExecutor(counting)
                    .build()));
            context.toolService.toolGuardrailService(ToolGuardrailService.builder(Assistant.class)
                    .inputGuardrails(lowercasing)
                    // this test is about the results of equal calls, not about the note of the rewrite
                    .inputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                            .argumentsRewriteNoteEnabled(false)
                            .build())
                    .build());
        }

        ToolServiceContext toolServiceContext() {
            return context.toolService.createContext(invocationContext, null, messages);
        }

        private static ToolExecutionRequest callWithoutId(String arguments) {
            return ToolExecutionRequest.builder()
                    .name("search")
                    .arguments(arguments)
                    .build();
        }

        /**
         * What the loop made of the two calls: both ran with the same arguments, and each kept its own result. The
         * order of the results is the order in which the tools ran, which a loop that does not block does not fix.
         */
        void assertEachCallKeptItsOwnResult(ToolServiceResult result) {
            assertThat(model.requests())
                    .singleElement()
                    .extracting(request -> request.messages().stream()
                            .filter(ToolExecutionResultMessage.class::isInstance)
                            .map(message -> ((ToolExecutionResultMessage) message).text())
                            .toList())
                    .asInstanceOf(InstanceOfAssertFactories.list(String.class))
                    .containsExactlyInAnyOrder("result 1", "result 2");
            assertThat(result.toolExecutions())
                    .extracting(ToolExecution::request, ToolExecution::result)
                    .containsExactlyInAnyOrder(
                            tuple(callWithoutId(ORIGINAL_ARGUMENTS), "result 1"),
                            tuple(callWithoutId(ORIGINAL_ARGUMENTS), "result 2"));
            assertThat(toolEvents)
                    .extracting(ToolExecutedEvent::resultText)
                    .containsExactlyInAnyOrder("result 1", "result 2");
        }
    }

    @Test
    void calls_without_an_id_rewritten_to_the_same_arguments_keep_their_own_results() {
        var loop = EqualRequestsLoop.rewrittenToEqualCalls();

        var result = loop.context.toolService.executeInferenceAndToolsLoop(
                loop.context,
                null,
                loop.firstResponse,
                ChatRequestParameters.builder().build(),
                loop.messages,
                null,
                loop.invocationContext,
                loop.toolServiceContext(),
                false);

        loop.assertEachCallKeptItsOwnResult(result);
    }

    @Test
    void calls_without_an_id_rewritten_to_the_same_arguments_keep_their_own_results_without_blocking() {
        var loop = EqualRequestsLoop.rewrittenToEqualCalls();

        var result = loop.context.toolService.executeInferenceAndToolsLoopAsync(
                loop.context,
                null,
                loop.firstResponse,
                ChatRequestParameters.builder().build(),
                loop.messages,
                null,
                loop.invocationContext,
                loop.toolServiceContext(),
                null);

        assertThat(result).succeedsWithin(Duration.ofSeconds(10));
        loop.assertEachCallKeptItsOwnResult(result.join());
    }

    @Test
    void calls_that_are_already_equal_in_the_ai_message_keep_their_own_results() {
        var loop = EqualRequestsLoop.equalCalls();

        var result = loop.context.toolService.executeInferenceAndToolsLoop(
                loop.context,
                null,
                loop.firstResponse,
                ChatRequestParameters.builder().build(),
                loop.messages,
                null,
                loop.invocationContext,
                loop.toolServiceContext(),
                false);

        loop.assertEachCallKeptItsOwnResult(result);
        assertThat(loop.runs).hasValue(2);
    }

    @Test
    void calls_that_are_already_equal_in_the_ai_message_keep_their_own_results_without_blocking() {
        var loop = EqualRequestsLoop.equalCalls();

        var result = loop.context.toolService.executeInferenceAndToolsLoopAsync(
                loop.context,
                null,
                loop.firstResponse,
                ChatRequestParameters.builder().build(),
                loop.messages,
                null,
                loop.invocationContext,
                loop.toolServiceContext(),
                null);

        assertThat(result).succeedsWithin(Duration.ofSeconds(10));
        loop.assertEachCallKeptItsOwnResult(result.join());
        assertThat(loop.runs).hasValue(2);
    }

    // ---------- no guardrails ----------

    @Test
    void a_tool_without_guardrails_runs_as_before() {
        var run = run(AiServiceTool.builder(), false, services -> {});

        assertThat(run.tool.receivedArguments).containsExactly(ORIGINAL_ARGUMENTS);
        assertThat(run.result.content()).isEqualTo("done");
        assertThat(run.result.toolExecutions())
                .singleElement()
                .satisfies(execution -> assertThat(execution)
                        .returns("found " + ORIGINAL_ARGUMENTS, ToolExecution::result)
                        .returns(RAW_RESULT, ToolExecution::resultObject)
                        .returns(Map.of("k", "v"), ToolExecution::attributes));
        assertThat(run.inputGuardrailEvents).isEmpty();
        assertThat(run.outputGuardrailEvents).isEmpty();
    }

    @Test
    void guardrails_are_not_applied_to_a_hallucinated_tool_name() {
        var inputCalls = new AtomicInteger();
        var outputCalls = new AtomicInteger();
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("unknown")
                        .arguments("{}")
                        .build()),
                AiMessage.from("done"));

        run(
                AiServiceTool.builder(),
                false,
                model,
                services -> services.hallucinatedToolNameStrategy(
                                request -> ToolExecutionResultMessage.from(request, "no such tool"))
                        .toolInputGuardrails((ToolInputGuardrail) request -> {
                            inputCalls.incrementAndGet();
                            return ToolInputGuardrailResult.success();
                        })
                        .toolOutputGuardrails((ToolOutputGuardrail) request -> {
                            outputCalls.incrementAndGet();
                            return ToolOutputGuardrailResult.success();
                        }));

        assertThat(inputCalls).hasValue(0);
        assertThat(outputCalls).hasValue(0);
    }

    // ---------- input guardrails ----------

    @Test
    void an_input_rewrite_is_what_the_tool_runs_with_and_what_the_events_report_but_memory_keeps_the_original_call() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        var beforeRequests = new ArrayList<ToolExecutionRequest>();

        var run = run(
                AiServiceTool.builder().toolInputGuardrails(rewrite),
                false,
                services -> services.beforeToolExecution(before -> beforeRequests.add(before.request())));

        assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        // beforeToolExecution has already run when the guardrails rewrite, so it saw the original
        assertThat(beforeRequests)
                .singleElement()
                .extracting(ToolExecutionRequest::arguments)
                .isEqualTo(ORIGINAL_ARGUMENTS);
        assertThat(run.afterToolExecutions)
                .singleElement()
                .satisfies(execution -> assertThat(execution.request())
                        .returns("1", ToolExecutionRequest::id)
                        .returns("search", ToolExecutionRequest::name)
                        .returns(REWRITTEN_ARGUMENTS, ToolExecutionRequest::arguments));
        assertThat(run.result.toolExecutions())
                .singleElement()
                .extracting(execution -> execution.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
        assertThat(run.toolEvents)
                .singleElement()
                .extracting(event -> event.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
        // chat memory keeps the tool call as the LLM made it
        assertThat(run.toolCallsInMemory())
                .singleElement()
                .extracting(ToolExecutionRequest::arguments)
                .isEqualTo(ORIGINAL_ARGUMENTS);
    }

    @Test
    void without_chat_memory_the_next_request_carries_the_original_tool_call() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        var model = modelCallingSearch();

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolInputGuardrails(rewrite)
                        .build()))
                .build()
                .chat("hello");

        assertThat(model.requests().get(1).messages())
                .filteredOn(AiMessage.class::isInstance)
                .map(AiMessage.class::cast)
                .singleElement()
                .extracting(message -> message.toolExecutionRequests().get(0).arguments())
                .isEqualTo(ORIGINAL_ARGUMENTS);
    }

    @Test
    void an_input_rewrite_reaches_the_output_guardrail_request() {
        var run = new Run[1];
        var seenArguments = new ArrayList<String>();
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        ToolOutputGuardrail output = request -> {
            seenArguments.add(request.arguments());
            return ToolOutputGuardrailResult.success();
        };

        run[0] = run(
                AiServiceTool.builder().toolInputGuardrails(rewrite).toolOutputGuardrails(output),
                false,
                services -> {});

        assertThat(seenArguments).containsExactly(REWRITTEN_ARGUMENTS);
    }

    @Test
    void a_non_fatal_input_failure_does_not_run_the_tool_and_reports_the_message_verbatim() {
        ToolInputGuardrail reject = request -> failInput("Not allowed: use another query");

        var run = run(AiServiceTool.builder().toolInputGuardrails(reject), false, services -> {});

        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns("Not allowed: use another query", ToolExecutionResultMessage::text);
        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns("Not allowed: use another query", ToolExecution::result);
        assertThat(run.toolEvents).singleElement().returns(true, ToolExecutedEvent::isError);
        assertThat(run.result.content()).isEqualTo("done");
    }

    @Test
    void arguments_an_input_guardrail_cannot_parse_go_to_the_arguments_error_handler() {
        ToolInputGuardrail parsing = request -> {
            request.argumentsAsMap();
            return ToolInputGuardrailResult.success();
        };
        var argumentsErrors = new CopyOnWriteArrayList<Throwable>();
        var model = MockChatModel.thatResponds(
                AiMessage.from(searchCall("1").toBuilder()
                        .arguments(MALFORMED_ARGUMENTS)
                        .build()),
                AiMessage.from("done"));

        var run = run(
                AiServiceTool.builder().toolInputGuardrails(parsing),
                false,
                model,
                services -> services.toolArgumentsErrorHandler((error, context) -> {
                    argumentsErrors.add(error);
                    return ToolErrorHandlerResult.text("fix the arguments");
                }));

        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(argumentsErrors).hasSize(1);
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns("fix the arguments", ToolExecutionResultMessage::text);
        assertThat(run.toolEvents).singleElement().returns(true, ToolExecutedEvent::isError);
        assertThat(run.result.content()).isEqualTo("done");
    }

    @Test
    void arguments_an_input_guardrail_cannot_parse_fail_the_invocation_as_the_arguments_error_handler_decides() {
        ToolInputGuardrail parsing = request -> {
            request.argumentsAsMap();
            return ToolInputGuardrailResult.success();
        };
        var tool = new RecordingTool(false);
        var model = MockChatModel.thatResponds(
                AiMessage.from(searchCall("1").toBuilder()
                        .arguments(MALFORMED_ARGUMENTS)
                        .build()),
                AiMessage.from("done"));

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(parsing)
                        .build()))
                .toolArgumentsErrorHandler((error, context) -> {
                    throw new ArgumentsErrorHandled(error);
                })
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isExactlyInstanceOf(ArgumentsErrorHandled.class);
        assertThat(tool.receivedArguments).isEmpty();
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void an_input_rewrite_that_is_not_a_json_object_aborts_the_invocation_before_the_tool() {
        ToolInputGuardrail invalid = request -> ToolInputGuardrailResult.successWith("not json");
        var tool = new RecordingTool(false);
        var model = modelCallingSearch();
        var memory = MessageWindowChatMemory.withMaxMessages(20);

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(invalid)
                        .build()))
                .build();

        assertThatThrownBy(() -> assistant.chat("hello"))
                .isInstanceOf(ToolInputGuardrailException.class)
                .hasMessageContaining("not a JSON object");
        assertThat(tool.receivedArguments).isEmpty();
    }

    @Test
    void malformed_arguments_that_no_input_guardrail_parses_reach_the_tool_as_before() {
        ToolOutputGuardrail passing = request -> ToolOutputGuardrailResult.success();
        var malformed = "{\"q\":";
        var tool = new RecordingTool(false);
        var model = MockChatModel.thatResponds(
                AiMessage.from(searchCall("1").toBuilder().arguments(malformed).build()), AiMessage.from("done"));

        var result = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolOutputGuardrails(passing)
                        .build()))
                .build()
                .chat("hello");

        assertThat(result.content()).isEqualTo("done");
        assertThat(tool.receivedArguments).containsExactly(malformed);
        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .isEqualTo("found " + malformed);
    }

    @Test
    void a_map_rewrite_reaches_the_tool_with_its_special_characters_intact() {
        var quoted = "it's \"quoted\" \\ {q}";
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWithArguments(Map.of("q", quoted));

        var run = run(AiServiceTool.builder().toolInputGuardrails(rewrite), false, services -> {});

        assertThat(run.tool.receivedArguments)
                .singleElement()
                .extracting(arguments -> Json.fromJson(arguments, Map.class))
                .isEqualTo(Map.of("q", quoted));
    }

    @Test
    void a_null_map_rewrite_aborts_the_invocation_before_the_tool() {
        ToolInputGuardrail redactsToNull = request -> ToolInputGuardrailResult.successWithArguments(null);
        var tool = new RecordingTool(false);

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(redactsToNull)
                        .build()))
                .build();

        assertThatThrownBy(() -> assistant.chat("hello"))
                .isInstanceOf(ToolInputGuardrailException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThat(tool.receivedArguments).isEmpty();
    }

    @Test
    void a_rejected_call_after_a_rewrite_is_reported_with_the_rewritten_request() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        ToolInputGuardrail reject = request -> failInput("no");

        var run = run(AiServiceTool.builder().toolInputGuardrails(rewrite, reject), false, services -> {});

        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.afterToolExecutions)
                .singleElement()
                .extracting(execution -> execution.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
        assertThat(run.toolEvents)
                .singleElement()
                .extracting(event -> event.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
    }

    @Test
    void a_fatal_input_failure_aborts_the_invocation_past_the_tool_execution_error_handler() {
        ToolInputGuardrail fatal = request -> INPUT.fatal("stop");
        var handlerCalls = new AtomicInteger();
        var tool = new RecordingTool(false);
        var model = modelCallingSearch();
        var toolEvents = new CopyOnWriteArrayList<ToolExecutedEvent>();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(fatal)
                        .build()))
                .toolExecutionErrorHandler((error, context) -> {
                    handlerCalls.incrementAndGet();
                    return ToolErrorHandlerResult.text("handled");
                })
                .registerListener((ToolExecutedEventListener) toolEvents::add)
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(ToolInputGuardrailException.class);

        assertThat(handlerCalls).hasValue(0);
        assertThat(tool.receivedArguments).isEmpty();
        assertThat(toolEvents).singleElement().returns(true, ToolExecutedEvent::isError);
    }

    @Test
    void a_tool_that_throws_after_an_input_rewrite_is_reported_with_the_rewritten_request() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        var tool = new RecordingTool(true);
        var events = new CopyOnWriteArrayList<ToolExecutedEvent>();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(rewrite)
                        .build()))
                .toolExecutionErrorHandler((error, context) -> {
                    throw new IllegalArgumentException("rethrown", error);
                })
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).hasMessage("rethrown");

        assertThat(tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        assertThat(events)
                .singleElement()
                .returns(true, ToolExecutedEvent::isError)
                .extracting(event -> event.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
    }

    @Test
    void a_fatal_output_failure_after_an_input_rewrite_is_reported_with_the_rewritten_request() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        ToolOutputGuardrail fatal = request -> OUTPUT.fatal("stop");
        var events = new CopyOnWriteArrayList<ToolExecutedEvent>();
        var model =
                MockChatModel.thatResponds(AiMessage.from(searchCall("1"), searchCall("2")), AiMessage.from("done"));

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolInputGuardrails(rewrite)
                        .toolOutputGuardrails(fatal)
                        .build()))
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(ToolOutputGuardrailException.class);

        // sequential: the first call fails the round, the second never starts
        assertThat(events)
                .singleElement()
                .returns(true, ToolExecutedEvent::isError)
                .satisfies(event -> assertThat(event.request())
                        .returns("1", ToolExecutionRequest::id)
                        .returns(REWRITTEN_ARGUMENTS, ToolExecutionRequest::arguments));
    }

    @Test
    void a_fatal_input_failure_after_a_rewrite_is_reported_with_the_rewritten_request() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        ToolInputGuardrail fatal = request -> INPUT.fatal("stop");
        var events = new CopyOnWriteArrayList<ToolExecutedEvent>();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolInputGuardrails(rewrite, fatal)
                        .build()))
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(ToolInputGuardrailException.class);

        assertThat(events)
                .singleElement()
                .returns(true, ToolExecutedEvent::isError)
                .satisfies(event -> assertThat(event.request())
                        .returns("1", ToolExecutionRequest::id)
                        .returns(REWRITTEN_ARGUMENTS, ToolExecutionRequest::arguments));
    }

    // ---------- output guardrails ----------

    @Test
    void an_output_rewrite_keeps_the_attributes_and_drops_the_raw_result() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("sanitized");

        var run = run(AiServiceTool.builder().toolOutputGuardrails(rewrite), false, services -> {});

        assertThat(run.toolResultMessageOfSecondRequest())
                .returns("sanitized", ToolExecutionResultMessage::text)
                .returns(false, ToolExecutionResultMessage::isError)
                .returns(Map.of("k", "v"), ToolExecutionResultMessage::attributes);
        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns("sanitized", ToolExecution::result)
                .returns(null, ToolExecution::resultObject)
                .returns(Map.of("k", "v"), ToolExecution::attributes);
        assertThat(run.afterToolExecutions).singleElement().returns("sanitized", ToolExecution::result);
        assertThat(run.toolEvents)
                .singleElement()
                .extracting(event -> event.resultContents().get(0))
                .isEqualTo(TextContent.from("sanitized"));
    }

    @Test
    void an_output_guardrail_that_keeps_the_result_keeps_the_raw_result_too() {
        ToolOutputGuardrail keep = request -> ToolOutputGuardrailResult.success();

        var run = run(AiServiceTool.builder().toolOutputGuardrails(keep), false, services -> {});

        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns("found " + ORIGINAL_ARGUMENTS, ToolExecution::result)
                .returns(RAW_RESULT, ToolExecution::resultObject);
    }

    @Test
    void a_non_fatal_output_failure_is_an_error_result_with_the_message_verbatim() {
        ToolOutputGuardrail reject = request -> OUTPUT.failure("Result blocked, do not retry");

        var run = run(AiServiceTool.builder().toolOutputGuardrails(reject), false, services -> {});

        assertThat(run.tool.receivedArguments).containsExactly(ORIGINAL_ARGUMENTS);
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns("Result blocked, do not retry", ToolExecutionResultMessage::text);
        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(null, ToolExecution::resultObject);
    }

    @Test
    void a_fatal_output_failure_aborts_the_invocation_past_the_tool_execution_error_handler() {
        ToolOutputGuardrail fatal = request -> OUTPUT.fatal("stop");
        var handlerCalls = new AtomicInteger();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolOutputGuardrails(fatal)
                        .build()))
                .toolExecutionErrorHandler((error, context) -> {
                    handlerCalls.incrementAndGet();
                    return ToolErrorHandlerResult.text("handled");
                })
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(ToolOutputGuardrailException.class);

        assertThat(handlerCalls).hasValue(0);
    }

    @Test
    void an_output_rewrite_to_empty_contents_aborts_the_invocation() {
        ToolOutputGuardrail empty = request -> OUTPUT.successWith(List.of(), false);

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolOutputGuardrails(empty)
                        .build()))
                .build();

        assertThatThrownBy(() -> assistant.chat("hello"))
                .isInstanceOf(ToolOutputGuardrailException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void output_guardrails_also_see_the_error_result_of_a_failed_tool() {
        var seen = new ArrayList<String>();
        ToolOutputGuardrail rewrite = request -> {
            seen.add(request.isError() + ":" + request.text());
            return ToolOutputGuardrailResult.successWith("sanitized error");
        };

        var run = run(
                AiServiceTool.builder().toolOutputGuardrails(rewrite),
                true,
                services -> services.toolExecutionErrorHandler(
                        (error, context) -> ToolErrorHandlerResult.text("tool failed")));

        assertThat(seen).containsExactly("true:tool failed");
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns("sanitized error", ToolExecutionResultMessage::text);
    }

    @Test
    void an_output_guardrail_can_turn_an_error_result_into_a_success() {
        ToolOutputGuardrail recover =
                request -> ToolOutputGuardrailResult.successWith(List.of(TextContent.from("recovered")), false);

        var run = run(
                AiServiceTool.builder().toolOutputGuardrails(recover),
                true,
                services -> services.toolExecutionErrorHandler(
                        (error, context) -> ToolErrorHandlerResult.text("tool failed")));

        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(false, ToolExecutionResultMessage::isError)
                .returns("recovered", ToolExecutionResultMessage::text);
    }

    // ---------- context of the guardrails ----------

    @Test
    void guardrails_get_the_parameters_of_the_invocation_and_their_events_reach_its_listeners() {
        var templates = new ArrayList<String>();
        ToolInputGuardrail input = request -> {
            templates.add(request.requestParams().userMessageTemplate());
            return ToolInputGuardrailResult.success();
        };
        ToolOutputGuardrail output = request -> ToolOutputGuardrailResult.success();

        var run = run(
                AiServiceTool.builder().toolInputGuardrails(input).toolOutputGuardrails(output), false, services -> {});

        assertThat(templates).containsExactly("hello");
        assertThat(run.inputGuardrailEvents).hasSize(1);
        assertThat(run.outputGuardrailEvents).hasSize(1);
    }

    @Test
    void
            without_invocation_parameters_the_guardrails_run_with_minimal_parameters_and_the_registrar_of_the_invocation() {
        var seen = new ArrayList<ToolInputGuardrailRequest>();
        ToolInputGuardrail input = request -> {
            seen.add(request);
            return ToolInputGuardrailResult.success();
        };
        var events = new CopyOnWriteArrayList<ToolInputGuardrailExecutedEvent>();
        var aiServiceContext = AiServiceContext.create(Assistant.class);
        aiServiceContext.chatModel = MockChatModel.thatResponds("done");
        aiServiceContext.eventListenerRegistrar.register((ToolInputGuardrailExecutedListener) events::add);
        aiServiceContext.toolService.tools(List.<AiServiceTool>of(AiServiceTool.builder()
                .toolSpecification(SEARCH)
                .toolExecutor(new RecordingTool(false))
                .build()));
        aiServiceContext.toolService.toolGuardrailService(ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(input)
                .build());
        var invocationContext = InvocationContext.builder().build();
        List<ChatMessage> messages = List.of(dev.langchain4j.data.message.UserMessage.from("hello"));
        // a context that does not come from an AI service invocation carries no parameters
        var toolServiceContext = aiServiceContext.toolService.createContext(invocationContext, null, messages);

        aiServiceContext.toolService.executeInferenceAndToolsLoop(
                aiServiceContext,
                null,
                ChatResponse.builder()
                        .aiMessage(AiMessage.from(searchCall("1")))
                        .build(),
                ChatRequestParameters.builder().build(),
                messages,
                null,
                invocationContext,
                toolServiceContext,
                false);

        assertThat(seen)
                .singleElement()
                .extracting(ToolInputGuardrailRequest::requestParams)
                .returns("", params -> params.userMessageTemplate())
                .returns(Map.of(), params -> params.variables());
        assertThat(events).hasSize(1);
    }

    @Test
    void guardrails_of_every_level_apply_with_the_tool_source() {
        var sources = new ArrayList<String>();
        ToolInputGuardrail global = request -> {
            sources.add(request.toolSource().toString());
            return ToolInputGuardrailResult.success();
        };

        run(AiServiceTool.builder(), false, services -> services.toolInputGuardrails(global));

        assertThat(sources).hasSize(1);
    }

    // ---------- execution modes ----------

    @Test
    void guardrails_apply_to_every_tool_of_a_round_executed_concurrently() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        var tool = new RecordingTool(false);
        var model = MockChatModel.thatResponds(
                AiMessage.from(searchCall("1"), searchCall("2"), searchCall("3")), AiMessage.from("done"));
        var events = new CopyOnWriteArrayList<ToolExecutedEvent>();
        var memory = MessageWindowChatMemory.withMaxMessages(20);

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .executeToolsConcurrently()
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(rewrite)
                        .build()))
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        var result = assistant.chat("hello");

        assertThat(tool.receivedArguments)
                .containsExactly(REWRITTEN_ARGUMENTS, REWRITTEN_ARGUMENTS, REWRITTEN_ARGUMENTS);
        assertThat(result.toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("1", "2", "3");
        assertThat(events).extracting(event -> event.request().arguments()).containsOnly(REWRITTEN_ARGUMENTS);
        assertThat(memory.messages())
                .filteredOn(AiMessage.class::isInstance)
                .map(AiMessage.class::cast)
                .filteredOn(AiMessage::hasToolExecutionRequests)
                .singleElement()
                .extracting(message -> message.toolExecutionRequests().stream()
                        .map(ToolExecutionRequest::arguments)
                        .toList())
                .isEqualTo(List.of(ORIGINAL_ARGUMENTS, ORIGINAL_ARGUMENTS, ORIGINAL_ARGUMENTS));
    }

    @Test
    void a_fatal_failure_of_a_concurrent_round_fires_the_events_of_the_tools_that_finished() {
        ToolInputGuardrail fatalForSecond =
                request -> request.toolExecutionRequest().id().equals("2")
                        ? INPUT.fatal("stop")
                        : ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        var model =
                MockChatModel.thatResponds(AiMessage.from(searchCall("1"), searchCall("2")), AiMessage.from("done"));
        var events = new CopyOnWriteArrayList<ToolExecutedEvent>();

        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .executeToolsConcurrently()
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .toolInputGuardrails(fatalForSecond)
                        .build()))
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(ToolInputGuardrailException.class);

        assertThat(events).hasSize(2);
        assertThat(events.get(0))
                .returns(false, ToolExecutedEvent::isError)
                .extracting(event -> event.request().arguments())
                .isEqualTo(REWRITTEN_ARGUMENTS);
        assertThat(events.get(1)).returns(true, ToolExecutedEvent::isError);
    }

    // ---------- return behavior ----------

    @Test
    void a_rejected_immediate_tool_does_not_return_immediately() {
        ToolInputGuardrail reject = request -> failInput("no");

        var run = run(
                AiServiceTool.builder().returnBehavior(ReturnBehavior.IMMEDIATE).toolInputGuardrails(reject),
                false,
                services -> {});

        assertThat(run.model.requests()).hasSize(2);
        assertThat(run.result.content()).isEqualTo("done");
    }

    @Test
    void a_rewritten_immediate_tool_returns_immediately_with_the_rewritten_contents() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("sanitized");

        var run = run(
                AiServiceTool.builder().returnBehavior(ReturnBehavior.IMMEDIATE).toolOutputGuardrails(rewrite),
                false,
                services -> {});

        assertThat(run.model.requests()).hasSize(1);
        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns("sanitized", ToolExecution::result)
                .returns(null, ToolExecution::resultObject);
    }

    interface StringAssistant {

        String chat(@UserMessage String message);
    }

    interface BookingAssistant {

        Booking chat(@UserMessage String message);
    }

    record Booking(String id) {}

    /** An immediate tool that returns a {@link Booking} object, and its text for the LLM. */
    private static AiServiceTool.Builder immediateBookingTool() {
        ToolExecutor booking = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder()
                        .result(new Booking("42"))
                        .resultText("booked 42")
                        .build();
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                return CompletableFuture.completedFuture(executeWithContext(request, context));
            }
        };
        return AiServiceTool.builder()
                .toolSpecification(SEARCH)
                .toolExecutor(booking)
                .returnBehavior(ReturnBehavior.IMMEDIATE);
    }

    private static <T> T immediateAssistant(Class<T> type, AiServiceTool tool) {
        return AiServices.builder(type)
                .chatModel(modelCallingSearch())
                .tools(List.<AiServiceTool>of(tool))
                .build();
    }

    @Test
    void an_immediate_tool_without_a_rewrite_returns_the_object_of_the_tool() {
        ToolOutputGuardrail accept = request -> ToolOutputGuardrailResult.success();

        var answer = immediateAssistant(
                        BookingAssistant.class,
                        immediateBookingTool().toolOutputGuardrails(accept).build())
                .chat("hello");

        assertThat(answer).isEqualTo(new Booking("42"));
    }

    @Test
    void a_string_method_gets_the_rewritten_text_of_an_immediate_tool() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("booked <redacted>");

        var answer = immediateAssistant(
                        StringAssistant.class,
                        immediateBookingTool().toolOutputGuardrails(rewrite).build())
                .chat("hello");

        assertThat(answer).isEqualTo("booked <redacted>");
    }

    @Test
    void a_string_method_fails_when_an_immediate_tool_result_is_rewritten_without_text() {
        ToolOutputGuardrail imageOnly = request ->
                ToolOutputGuardrailResult.successWith(List.of(ImageContent.from("http://example.com/a.png")), false);
        var assistant = immediateAssistant(
                StringAssistant.class,
                immediateBookingTool().toolOutputGuardrails(imageOnly).build());

        assertThatThrownBy(() -> assistant.chat("hello"))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("contents without text")
                .hasMessageContaining(Result.class.getName());
    }

    @Test
    void another_return_type_fails_when_an_immediate_tool_result_is_rewritten() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("booked <redacted>");
        var assistant = immediateAssistant(
                BookingAssistant.class,
                immediateBookingTool().toolOutputGuardrails(rewrite).build());

        assertThatThrownBy(() -> assistant.chat("hello"))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("a tool output guardrail rewrote the result")
                .hasMessageContaining("search")
                .hasMessageContaining(Result.class.getName());
    }

    @Test
    void a_result_method_gets_the_rewritten_text_and_no_object_of_an_immediate_tool() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("booked <redacted>");

        var result = immediateAssistant(
                        Assistant.class,
                        immediateBookingTool().toolOutputGuardrails(rewrite).build())
                .chat("hello");

        assertThat(result.toolExecutions())
                .singleElement()
                .returns("booked <redacted>", ToolExecution::result)
                .returns(null, ToolExecution::resultObject)
                .returns(true, ToolExecution::isResultReplaced);
    }

    @Test
    void a_string_method_gets_the_rewritten_texts_of_an_immediate_tool_joined_with_a_newline() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith(
                List.of(
                        TextContent.from("booked"),
                        ImageContent.from("http://example.com/a.png"),
                        TextContent.from("42")),
                false);

        var answer = immediateAssistant(
                        StringAssistant.class,
                        immediateBookingTool().toolOutputGuardrails(rewrite).build())
                .chat("hello");

        assertThat(answer).isEqualTo("booked\n42");
    }

    @Test
    void a_string_method_gets_the_object_an_immediate_tool_made_of_the_rewritten_arguments() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
        ToolExecutor echoing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder()
                        .result("booked " + request.arguments())
                        .resultText("booked")
                        .build();
            }
        };

        var answer = immediateAssistant(
                        StringAssistant.class,
                        AiServiceTool.builder()
                                .toolSpecification(SEARCH)
                                .toolExecutor(echoing)
                                .returnBehavior(ReturnBehavior.IMMEDIATE)
                                .toolInputGuardrails(rewrite)
                                .build())
                .chat("hello");

        // an input rewrite does not replace the result, so the object of the tool is returned
        assertThat(answer).isEqualTo("booked " + REWRITTEN_ARGUMENTS);
    }

    interface FutureBookingAssistant {

        CompletableFuture<Booking> chat(@UserMessage String message);
    }

    @Test
    void another_future_return_type_fails_the_future_when_an_immediate_tool_result_is_rewritten() {
        ToolOutputGuardrail rewrite = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return successWith("booked <redacted>");
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
        var assistant = immediateAssistant(
                FutureBookingAssistant.class,
                immediateBookingTool().toolOutputGuardrails(rewrite).build());

        // not thrown by the call: the future fails
        var answer = assistant.chat("hello");

        assertThat(answer)
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalConfigurationException.class)
                .withMessageContaining("a tool output guardrail rewrote the result");
    }

    @Test
    void a_rewritten_immediate_if_last_tool_returns_immediately_with_the_rewritten_contents() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("sanitized");

        var run = run(
                AiServiceTool.builder()
                        .returnBehavior(ReturnBehavior.IMMEDIATE_IF_LAST)
                        .toolOutputGuardrails(rewrite),
                false,
                services -> {});

        assertThat(run.model.requests()).hasSize(1);
        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns("sanitized", ToolExecution::result)
                .returns(null, ToolExecution::resultObject);
    }

    @Test
    void a_rejected_immediate_if_last_tool_does_not_return_immediately() {
        ToolOutputGuardrail reject = request -> OUTPUT.failure("blocked");

        var run = run(
                AiServiceTool.builder()
                        .returnBehavior(ReturnBehavior.IMMEDIATE_IF_LAST)
                        .toolOutputGuardrails(reject),
                false,
                services -> {});

        assertThat(run.model.requests()).hasSize(2);
        assertThat(run.result.content()).isEqualTo("done");
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns("blocked", ToolExecutionResultMessage::text)
                .returns(true, ToolExecutionResultMessage::isError);
    }

    // ---------- isResultReplaced ----------

    @Test
    void a_result_no_guardrail_replaced_is_not_rewritten() {
        ToolOutputGuardrail accepting = request -> OUTPUT.success();

        var withoutGuardrails = run(AiServiceTool.builder(), false, services -> {});
        var withAnAcceptingGuardrail =
                run(AiServiceTool.builder().toolOutputGuardrails(accepting), false, services -> {});

        assertThat(List.of(withoutGuardrails, withAnAcceptingGuardrail))
                .flatExtracting(run -> run.result.toolExecutions())
                .hasSize(2)
                .allSatisfy(execution -> assertThat(execution)
                        .returns(RAW_RESULT, ToolExecution::resultObject)
                        .returns(false, ToolExecution::isResultReplaced));
    }

    @Test
    void a_tool_that_returned_null_is_not_rewritten() {
        var model = modelCallingSearch();
        var result = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor((request, memoryId) -> null)
                        .toolOutputGuardrails(request -> OUTPUT.success())
                        .build()))
                .build()
                .chat("hello");

        assertThat(result.toolExecutions())
                .singleElement()
                .returns(null, ToolExecution::resultObject)
                .returns(false, ToolExecution::isResultReplaced);
    }

    @Test
    void a_non_fatal_output_failure_replaces_the_result() {
        ToolOutputGuardrail rejecting = request -> OUTPUT.failure("The result contains an account number");

        var run = run(AiServiceTool.builder().toolOutputGuardrails(rejecting), false, services -> {});

        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(null, ToolExecution::resultObject)
                .returns(true, ToolExecution::isResultReplaced);
    }

    @Test
    void a_call_an_input_guardrail_rejected_is_not_rewritten() {
        ToolInputGuardrail rejecting = request -> failInput("Not allowed");

        var run = run(AiServiceTool.builder().toolInputGuardrails(rejecting), false, services -> {});

        assertThat(run.result.toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(false, ToolExecution::isResultReplaced);
        assertThat(run.tool.receivedArguments).isEmpty();
    }

    @Test
    void the_flag_can_be_set_on_the_builder_and_takes_part_in_equals_and_to_string() {
        var request = searchCall("1");
        var result = ToolExecutionResult.builder().resultText("<redacted>").build();
        var context = InvocationContext.builder().build();

        var rewritten = ToolExecution.builder()
                .request(request)
                .result(result)
                .invocationContext(context)
                .resultReplaced(true)
                .build();
        var notReplaced = ToolExecution.builder()
                .request(request)
                .result(result)
                .invocationContext(context)
                .build();

        assertThat(rewritten)
                .returns(true, ToolExecution::isResultReplaced)
                .isNotEqualTo(notReplaced)
                .isEqualTo(ToolExecution.builder()
                        .request(request)
                        .result(result)
                        .invocationContext(context)
                        .resultReplaced(true)
                        .build())
                .hasSameHashCodeAs(ToolExecution.builder()
                        .request(request)
                        .result(result)
                        .invocationContext(context)
                        .resultReplaced(true)
                        .build())
                .asString()
                .contains("isResultReplaced=true");
        assertThat(notReplaced.isResultReplaced()).isFalse();
    }

    // ---------- tool search ----------

    @Test
    void the_built_in_tool_search_tool_is_guarded_by_the_global_guardrails() {
        var calls = new ArrayList<String>();
        ToolInputGuardrail global = request -> {
            calls.add(request.toolName());
            return ToolInputGuardrailResult.success();
        };
        var strategy = new SimpleToolSearchStrategy();
        var searchTool =
                strategy.getToolSearchTools(InvocationContext.builder().build()).get(0);
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name(searchTool.name())
                        .arguments("{\"terms\":[\"search\"]}")
                        .build()),
                AiMessage.from(searchCall("2")),
                AiMessage.from("done"));

        var run = run(
                AiServiceTool.builder(),
                false,
                model,
                services -> services.toolSearchStrategy(strategy).toolInputGuardrails(global));

        assertThat(run.tool.receivedArguments).containsExactly(ORIGINAL_ARGUMENTS);
        // the output of the tool search tool carries tool descriptions, which can carry an injection
        assertThat(calls).containsExactly(searchTool.name(), "search");
    }

    @Test
    void a_global_output_guardrail_checks_the_output_of_the_built_in_tool_search_tool() {
        var strategy = new SimpleToolSearchStrategy();
        var searchTool =
                strategy.getToolSearchTools(InvocationContext.builder().build()).get(0);
        ToolOutputGuardrail sanitizing = request -> request.toolName().equals(searchTool.name())
                ? ToolOutputGuardrailResult.successWith("sanitized tool list")
                : ToolOutputGuardrailResult.success();
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name(searchTool.name())
                        .arguments("{\"terms\":[\"search\"]}")
                        .build()),
                AiMessage.from("done"));

        run(
                AiServiceTool.builder(),
                false,
                model,
                services -> services.toolSearchStrategy(strategy).toolOutputGuardrails(sanitizing));

        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .isEqualTo("sanitized tool list");
    }

    @Test
    void the_built_in_tool_search_tool_is_guarded_also_when_the_ai_service_has_no_other_tool() {
        var calls = new CopyOnWriteArrayList<String>();
        ToolInputGuardrail global = request -> {
            calls.add(request.toolName());
            return ToolInputGuardrailResult.success();
        };
        var strategy = new SimpleToolSearchStrategy();
        var searchTool =
                strategy.getToolSearchTools(InvocationContext.builder().build()).get(0);
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name(searchTool.name())
                        .arguments("{\"terms\":[\"search\"]}")
                        .build()),
                AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .toolSearchStrategy(strategy)
                .toolInputGuardrails(global)
                .build()
                .chat("hello");

        assertThat(calls).containsExactly(searchTool.name());
    }

    @Test
    void a_tool_search_result_that_an_output_guardrail_turned_into_an_error_adds_no_tool() {
        var strategy = new SimpleToolSearchStrategy();
        var searchTool =
                strategy.getToolSearchTools(InvocationContext.builder().build()).get(0);
        ToolOutputGuardrail rejectingTheSearch = request -> request.toolName().equals(searchTool.name())
                ? ToolOutputGuardrailResult.successWith(List.of(TextContent.from("The search failed")), true)
                : ToolOutputGuardrailResult.success();
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name(searchTool.name())
                        .arguments("{\"terms\":[\"search\"]}")
                        .build()),
                AiMessage.from("done"),
                AiMessage.from("done again"));
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(new RecordingTool(false))
                        .build()))
                .toolSearchStrategy(strategy)
                .toolOutputGuardrails(rejectingTheSearch)
                .build();

        assistant.chat("hello");
        assistant.chat("hello again");

        // the request after the search, and the first request of the next invocation, which reads the chat memory
        assertThat(model.requests()).hasSize(3);
        assertThat(model.requests().get(1).toolSpecifications())
                .extracting(ToolSpecification::name)
                .doesNotContain("search");
        assertThat(model.requests().get(2).toolSpecifications())
                .extracting(ToolSpecification::name)
                .doesNotContain("search");
    }

    @Test
    void the_contents_of_a_tool_result_reach_the_llm_as_they_are_when_there_is_no_note() {
        // a subclass of TextContent, such as an integration may return
        var text = new TextContent("found") {};
        ToolExecutor tool = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder()
                        .resultContents(List.of(text))
                        .build();
            }
        };
        ToolInputGuardrail accepting = request -> ToolInputGuardrailResult.success();
        var model = modelCallingSearch();

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .build()))
                .toolInputGuardrails(accepting)
                .build()
                .chat("hello");

        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .satisfies(message ->
                        assertThat(message.contents()).singleElement().isSameAs(text));
    }

    /** Thrown by an arguments error handler, so a test can tell that the handler decided the failure. */
    static final class ArgumentsErrorHandled extends RuntimeException {

        ArgumentsErrorHandled(Throwable cause) {
            super(cause);
        }
    }
}
