package dev.langchain4j.service.tool;

import static dev.langchain4j.service.tool.ToolService.executeWithErrorHandling;
import static dev.langchain4j.service.tool.ToolService.refreshDynamicProviders;
import static dev.langchain4j.service.tool.ToolService.shouldReturnImmediately;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.tool.ToolService.CompensableToolExecution;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ToolServiceTest {

    @Test
    void a_call_limit_keeps_separate_histories_for_empty_tool_contexts() {
        var service = new ToolService();
        service.toolCallPolicy(ToolCallPolicy.limitCalls("test", 1));
        service.toolProvider(request -> new ToolProviderResult(List.of()));
        var user = UserMessage.from("Run it");

        var first = service.createContext(DUMMY_CONTEXT, user, List.of(user));
        ToolService.recordCallsOfTheTurn(first, List.of(DUMMY_REQUEST));
        var next = service.createContext(DUMMY_CONTEXT, user, List.of(user));

        assertThat(first.callsOfTheTurn()).containsExactly(DUMMY_REQUEST);
        assertThat(next.callsOfTheTurn()).isEmpty();
    }

    @Test
    void tools_with_immediate_return_names_registers_through_the_overridable_tools_method() {
        List<String> registered = new ArrayList<>();
        ToolService toolService = new ToolService() {
            @Override
            public void tools(Map<ToolSpecification, ToolExecutor> tools) {
                tools.keySet().forEach(specification -> registered.add(specification.name()));
                super.tools(tools);
            }
        };
        ToolSpecification notify = ToolSpecification.builder().name("notify").build();

        toolService.tools(Map.of(notify, (request, memoryId) -> "notified"), Set.of("notify"));

        assertThat(registered).containsExactly("notify");
        assertThat(toolService.toolSpecifications()).containsExactly(notify);
    }

    private static final ToolExecutionRequest DUMMY_REQUEST =
            ToolExecutionRequest.builder().name("test").arguments("{}").build();

    private static final InvocationContext DUMMY_CONTEXT =
            InvocationContext.builder().build();

    private static final ToolArgumentsErrorHandler DEFAULT_ARGS_HANDLER = (error, ctx) -> {
        if (error instanceof RuntimeException re) throw re;
        throw new RuntimeException(error);
    };

    private static final ToolExecutionErrorHandler DEFAULT_EXEC_HANDLER =
            (error, ctx) -> ToolErrorHandlerResult.text(error.getMessage());

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrent_runner_tools_rethrow_the_original_virtual_machine_error(boolean earlierFailure) {
        var service = new ToolService();
        service.executeToolsConcurrently(Runnable::run);
        service.executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        var fatal = new StackOverflowError("tool");
        ToolExecutor tool = (request, memoryId) -> {
            if (earlierFailure && "first".equals(request.id())) {
                throw new IllegalArgumentException("ordinary tool failure");
            }
            throw fatal;
        };
        var context = ToolServiceContext.builder()
                .toolExecutors(Map.of("test", tool))
                .build();
        var round = service.startRound(context, DUMMY_CONTEXT, AiServiceListenerRegistrar.newInstance());
        var calls = List.of(
                DUMMY_REQUEST.toBuilder().id("first").build(),
                DUMMY_REQUEST.toBuilder().id("second").build());

        assertThatThrownBy(() -> service.executeToolsAndCollectOutcome(round, calls))
                .isSameAs(fatal);
    }

    @Test
    void startTool_should_return_a_failed_future_when_the_executor_rejects_the_tool() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();

        CompletableFuture<ToolExecutionResult> future =
                new ToolService().startTool(DUMMY_REQUEST, Map.of(), DUMMY_CONTEXT, null, null, executor);

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void compensateIfNeededAsync_should_return_a_failed_future_when_collecting_the_tools_throws_an_error() {
        ToolService toolService = new ToolService();
        toolService.compensateOnToolErrors(true);
        AssertionError error = new AssertionError("broken list of compensable tools");
        ToolExecutionRound.Outcome emptyRound = toolService
                .startRound(ToolServiceContext.builder().build(), DUMMY_CONTEXT, null)
                .completeAsync(List.of())
                .join();

        var future = toolService.compensateIfNeededAsync(
                emptyRound,
                new ToolService.ToolResultsOutcome(true, List.of(), List.of()),
                failingOnEveryCall(error),
                null,
                List.of(),
                DUMMY_CONTEXT,
                AiServiceListenerRegistrar.newInstance());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isSameAs(error);
    }

    @Test
    void compensateOnCancellationAsync_should_return_a_failed_future_when_collecting_the_tools_throws_an_error() {
        ToolService toolService = new ToolService();
        toolService.compensateOnToolErrors(true);
        AssertionError error = new AssertionError("broken list of compensable tools");

        CompletableFuture<Void> future = toolService.compensateOnCancellationAsync(
                null, failingOnEveryCall(error), null, null, DUMMY_CONTEXT,
                AiServiceListenerRegistrar.newInstance());

        assertThat(future).failsWithin(Duration.ofSeconds(1)).withThrowableThat().havingCause().isSameAs(error);
    }

    @SuppressWarnings("unchecked")
    private static List<CompensableToolExecution> failingOnEveryCall(Error error) {
        return mock(List.class, invocation -> {
            throw error;
        });
    }

    @Test
    void shouldReturnImmediately_empty_list_should_not_crash() {
        assertThatNoException().isThrownBy(() -> shouldReturnImmediately(false, List.of()));
    }

    @SuppressWarnings("unused")
    public static class DateTool {

        @Tool("returns the current date")
        public String getCurrentDate() {
            return "2024-04-29";
        }
    }

    /**
     * Overrides the tool method without repeating the annotation and delegates to it,
     * just like the subclasses generated by class-based proxies (CGLIB, Byte Buddy).
     */
    public static class InterceptedDateTool extends DateTool {

        boolean intercepted;

        @Override
        public String getCurrentDate() {
            intercepted = true;
            return super.getCurrentDate();
        }
    }

    @Test
    void findTools_should_find_tool_annotated_on_overridden_method() {
        List<AiServiceTool> tools = ToolService.findTools(new InterceptedDateTool());

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).name()).isEqualTo("getCurrentDate");
        assertThat(tools.get(0).toolSpecification().description()).isEqualTo("returns the current date");
    }

    @Test
    void findTools_should_execute_tool_through_overriding_method() {
        InterceptedDateTool objectWithTools = new InterceptedDateTool();

        ToolExecutor toolExecutor = ToolService.findTools(objectWithTools).get(0).toolExecutor();
        String result = toolExecutor.execute(
                ToolExecutionRequest.builder().name("getCurrentDate").arguments("{}").build(), null);

        assertThat(result).isEqualTo("2024-04-29");
        assertThat(objectWithTools.intercepted).isTrue();
    }

    // --- error handler returns text ---

    @Test
    void text_factory_returns_error_result() {
        RuntimeException original = new RuntimeException("fail");
        ToolExecutor executor = (req, ctx) -> {
            throw original;
        };

        ToolExecutionResult result = executeWithErrorHandling(
                DUMMY_REQUEST, executor, DUMMY_CONTEXT, DEFAULT_ARGS_HANDLER, DEFAULT_EXEC_HANDLER);

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("fail");
    }

    @Test
    void propagated_tool_execution_exception_is_unwrapped() {
        RuntimeException original = new RuntimeException("boom");
        ToolExecutor executor = (req, ctx) -> {
            throw new ToolExecutionException(original);
        };

        ToolExecutionErrorHandler handler = (error, ctx) -> {
            assertThat(error).isSameAs(original);
            assertThat(ctx.rawError())
                    .isInstanceOf(ToolExecutionException.class)
                    .hasCause(original);
            return ToolErrorHandlerResult.text(error.getMessage());
        };

        ToolExecutionResult result =
                executeWithErrorHandling(DUMMY_REQUEST, executor, DUMMY_CONTEXT, DEFAULT_ARGS_HANDLER, handler);

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("boom");
    }

    // --- rawError tests ---

    @Test
    void rawError_available_in_context() {
        RuntimeException original = new RuntimeException("outer", new IllegalArgumentException("inner"));
        ToolExecutor executor = (req, ctx) -> {
            throw original;
        };

        ToolExecutionErrorHandler handler = (error, ctx) -> {
            assertThat(ctx.rawError()).isSameAs(original);
            assertThat(error).isSameAs(original.getCause());
            return ToolErrorHandlerResult.text("handled");
        };

        ToolExecutionResult result =
                executeWithErrorHandling(DUMMY_REQUEST, executor, DUMMY_CONTEXT, DEFAULT_ARGS_HANDLER, handler);

        assertThat(result.isError()).isTrue();
    }

    @Test
    void rawError_null_when_not_set() {
        ToolErrorContext ctx = ToolErrorContext.builder()
                .toolExecutionRequest(DUMMY_REQUEST)
                .invocationContext(DUMMY_CONTEXT)
                .build();

        assertThat(ctx.rawError()).isNull();
    }

    @Test
    void rawError_differs_from_cause() {
        IllegalArgumentException cause = new IllegalArgumentException("bad arg");
        RuntimeException wrapper = new RuntimeException("wrapper", cause);
        ToolExecutor executor = (req, ctx) -> {
            throw wrapper;
        };

        ToolExecutionErrorHandler handler = (error, ctx) -> {
            assertThat(error).isSameAs(cause);
            assertThat(ctx.rawError()).isSameAs(wrapper);
            return ToolErrorHandlerResult.text("ok");
        };

        executeWithErrorHandling(DUMMY_REQUEST, executor, DUMMY_CONTEXT, DEFAULT_ARGS_HANDLER, handler);
    }

    @Test
    void rawError_allows_handler_to_throw_directly() {
        RuntimeException original = new IllegalStateException("critical");
        ToolExecutor executor = (req, ctx) -> {
            throw original;
        };

        ToolExecutionErrorHandler handler = (error, ctx) -> {
            throw (RuntimeException) ctx.rawError();
        };

        assertThatThrownBy(() ->
                        executeWithErrorHandling(DUMMY_REQUEST, executor, DUMMY_CONTEXT, DEFAULT_ARGS_HANDLER, handler))
                .isSameAs(original);
    }

    // --- callback getter tests ---

    @Test
    void beforeToolExecution_getter() {
        ToolService toolService = new ToolService();
        Consumer<BeforeToolExecution> callback = before -> {};
        toolService.beforeToolExecution(callback);
        assertThat(toolService.beforeToolExecution()).isSameAs(callback);
    }

    @Test
    void afterToolExecution_getter() {
        ToolService toolService = new ToolService();
        Consumer<ToolExecution> callback = after -> {};
        toolService.afterToolExecution(callback);
        assertThat(toolService.afterToolExecution()).isSameAs(callback);
    }

    @Test
    void callbacks_null_by_default() {
        ToolService toolService = new ToolService();
        assertThat(toolService.beforeToolExecution()).isNull();
        assertThat(toolService.afterToolExecution()).isNull();
    }

    // --- refreshDynamicProviders ---

    private static ToolServiceContext contextWith(ToolProvider dynamicProvider) {
        return ToolServiceContext.builder()
                .effectiveTools(new ArrayList<>())
                .availableTools(new ArrayList<>())
                .toolExecutors(new HashMap<>())
                .returnBehaviors(new HashMap<>())
                .dynamicToolProviders(List.of(dynamicProvider))
                .build();
    }

    @ParameterizedTest
    @CsvSource({",AUTO", "REQUIRED,REQUIRED"})
    void requests_after_a_round_of_tools_default_to_the_parameters_of_the_tool_context(
            ToolChoice toolChoiceOfTheInvocation, ToolChoice expectedToolChoice) {
        ToolSpecification lookup = ToolSpecification.builder().name("lookup").build();
        ToolServiceContext toolServiceContext = ToolServiceContext.builder()
                .effectiveTools(List.of(lookup))
                .availableTools(List.of(lookup))
                .toolExecutors(Map.of("lookup", (request, memoryId) -> "found"))
                .requestParametersAfterTools(ChatRequestParameters.builder()
                        .toolChoice(ToolChoice.AUTO)
                        .build())
                .build();
        AiServiceContext context = AiServiceContext.create(Object.class);
        List<ChatRequest> issued = new ArrayList<>();
        context.eventListenerRegistrar.register((AiServiceRequestIssuedListener) event -> issued.add(event.request()));
        UserMessage userMessage = UserMessage.from("Look it up");
        ChatResponse responseCallingTheTool = ChatResponse.builder()
                .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("lookup")
                        .arguments("{}")
                        .build()))
                .build();
        List<ChatRequest> sent = new ArrayList<>();

        ToolServiceResult result = context.toolService.executeInferenceAndToolsLoop(
                context,
                "default",
                responseCallingTheTool,
                // the parameters of the invocation win over the ones of the context
                ChatRequestParameters.builder()
                        .toolSpecifications(lookup)
                        .toolChoice(toolChoiceOfTheInvocation)
                        .build(),
                new ArrayList<>(List.of(userMessage)),
                null,
                InvocationContext.builder().userMessage(userMessage).build(),
                toolServiceContext,
                request -> {
                    sent.add(request);
                    return ChatResponse.builder().aiMessage(AiMessage.from("Found")).build();
                });

        assertThat(result.finalResponse().aiMessage().text()).isEqualTo("Found");
        assertThat(sent)
                .singleElement()
                .extracting(request -> request.parameters().toolChoice())
                .isEqualTo(expectedToolChoice);
        assertThat(sent.get(0).parameters().toolSpecifications()).containsExactly(lookup);
        // the event carries the request that is sent
        assertThat(issued).containsExactlyElementsOf(sent);
    }

    @Test
    void refreshDynamicProviders_uses_invocation_user_message_when_evicted_from_messages() {
        List<ChatMessage> messages = List.of(
                AiMessage.from(ToolExecutionRequest.builder()
                        .name("previous")
                        .arguments("{}")
                        .build()),
                ToolExecutionResultMessage.from("id", "previous", "result"));

        UserMessage currentUserMessage = UserMessage.from("do the thing");
        InvocationContext invocationContext =
                InvocationContext.builder().userMessage(currentUserMessage).build();

        AtomicReference<UserMessage> seenByProvider = new AtomicReference<>();
        ToolProvider dynamicProvider = request -> {
            seenByProvider.set(request.userMessage());
            return ToolProviderResult.builder()
                    .add(ToolSpecification.builder().name("dynamic_tool").build(), (req, memoryId) -> "ok")
                    .build();
        };

        ToolServiceContext refreshed =
                refreshDynamicProviders(contextWith(dynamicProvider), messages, invocationContext);

        assertThat(seenByProvider.get()).isEqualTo(currentUserMessage);
        assertThat(refreshed.toolExecutors()).containsKey("dynamic_tool");
        assertThat(refreshed.effectiveTools())
                .extracting(ToolSpecification::name)
                .contains("dynamic_tool");
    }

    @Test
    void refreshDynamicProviders_returns_context_unchanged_when_no_user_message_available() {
        List<ChatMessage> messages = List.of(
                AiMessage.from(ToolExecutionRequest.builder()
                        .name("previous")
                        .arguments("{}")
                        .build()),
                ToolExecutionResultMessage.from("id", "previous", "result"));

        InvocationContext invocationContext = InvocationContext.builder().build();

        ToolProvider dynamicProvider = request -> ToolProviderResult.builder()
                .add(ToolSpecification.builder().name("dynamic_tool").build(), (req, memoryId) -> "ok")
                .build();

        ToolServiceContext context = contextWith(dynamicProvider);
        ToolServiceContext refreshed = refreshDynamicProviders(context, messages, invocationContext);

        assertThat(refreshed).isSameAs(context);
        assertThat(refreshed.toolExecutors()).doesNotContainKey("dynamic_tool");
    }

    @Test
    void legacy_result_processing_adds_the_execution_before_reporting_it_even_when_the_observer_throws() {
        var service = new ToolService();
        var context = AiServiceContext.create(ToolServiceTest.class);
        var executions = new ArrayList<ToolExecution>();
        var notifications = new ArrayList<String>();
        var failure = new IllegalStateException("registration failed");
        var credit = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor((request, id) -> "credited")
                .compensatingAction(execution -> CompletableFuture.completedFuture(null))
                .build();
        service.tools(List.<AiServiceTool>of(credit));
        context.eventListenerRegistrar.register((ToolExecutedEventListener) event ->
                notifications.add("event after %s".formatted(executions.size())));
        service.onCompensableToolExecution((execution, action) -> {
            notifications.add("registration after %s".formatted(executions.size()));
            throw failure;
        });
        var user = UserMessage.from("transfer");
        var tools = service.createContext(DUMMY_CONTEXT, user, List.of(user));
        var round = service.startRound(tools, DUMMY_CONTEXT, context.eventListenerRegistrar);
        var call = ToolExecutionRequest.builder()
                .id("1")
                .name("credit")
                .arguments("{}")
                .build();
        round.executeTool(0, call, null, null);

        assertThatThrownBy(() ->
                        service.processToolResults(context, round.complete(), executions, DUMMY_CONTEXT, tools))
                .isSameAs(failure);
        assertThat(executions).singleElement()
                .returns(call, ToolExecution::request)
                .returns("credited", ToolExecution::result);
        assertThat(notifications).containsExactly("event after 1", "registration after 1");
    }

    @Test
    void should_report_a_call_as_compensable_when_it_has_a_programmatic_compensating_action() {
        List<String> calls = new ArrayList<>();
        AiServiceTool credit = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor((request, memoryId) -> {
                    calls.add("credit");
                    return "credited";
                })
                .compensatingAction(toolExecution -> {
                    calls.add("uncredit:" + toolExecution.result());
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        ToolService toolService = new ToolService();
        toolService.tools(List.<AiServiceTool>of(credit));
        toolService.tools(Map.of(ToolSpecification.builder().name("balance").build(), (request, memoryId) -> "42"));
        List<ToolExecution> compensableExecutions = new ArrayList<>();
        List<Consumer<ToolExecution>> compensatingActions = new ArrayList<>();
        toolService.onCompensableToolExecution((toolExecution, compensatingAction) -> {
            compensableExecutions.add(toolExecution);
            compensatingActions.add(compensatingAction);
        });
        ToolExecutionRequest creditCall =
                ToolExecutionRequest.builder().id("1").name("credit").arguments("{}").build();
        ToolExecutionRequest balanceCall =
                ToolExecutionRequest.builder().id("2").name("balance").arguments("{}").build();
        UserMessage userMessage = UserMessage.from("transfer");
        ToolServiceContext toolServiceContext =
                toolService.createContext(DUMMY_CONTEXT, userMessage, List.of(userMessage));
        AiServiceContext context = AiServiceContext.create(ToolServiceTest.class);
        ToolExecutionRound round =
                toolService.startRound(toolServiceContext, DUMMY_CONTEXT, context.eventListenerRegistrar);
        round.executeTool(0, creditCall, null, null);
        round.executeTool(1, balanceCall, null, null);

        toolService.processToolResults(
                context, round.complete(), new ArrayList<>(), DUMMY_CONTEXT, toolServiceContext);

        // the tool without a compensating action is not reported
        assertThat(compensableExecutions).singleElement().satisfies(toolExecution -> {
            assertThat(toolExecution.request()).isEqualTo(creditCall);
            assertThat(toolExecution.result()).isEqualTo("credited");
        });
        compensatingActions.get(0).accept(compensableExecutions.get(0));
        assertThat(calls).containsExactly("credit", "uncredit:credited");
    }

    @Test
    void should_report_a_compensable_call_with_the_request_it_was_executed_with_when_reported_with_another_one() {
        List<String> compensatedArguments = new ArrayList<>();
        AiServiceTool credit = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor((request, memoryId) -> "credited")
                .compensatingAction(toolExecution -> {
                    compensatedArguments.add(toolExecution.request().arguments());
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        ToolService toolService = new ToolService();
        toolService.tools(List.<AiServiceTool>of(credit));
        List<ToolExecution> compensableExecutions = new ArrayList<>();
        List<Consumer<ToolExecution>> compensatingActions = new ArrayList<>();
        toolService.onCompensableToolExecution((toolExecution, compensatingAction) -> {
            compensableExecutions.add(toolExecution);
            compensatingActions.add(compensatingAction);
        });
        // a streaming model announces the call, which starts the tool, and gives it other arguments in its response
        ToolExecutionRequest announcedCall = ToolExecutionRequest.builder()
                .id("announced")
                .name("credit")
                .arguments("{\"amount\":10}")
                .build();
        ToolExecutionRequest finalCall = ToolExecutionRequest.builder()
                .id("final")
                .name("credit")
                .arguments("{\"amount\":20}")
                .build();
        UserMessage userMessage = UserMessage.from("transfer");
        ToolServiceContext toolServiceContext =
                toolService.createContext(DUMMY_CONTEXT, userMessage, List.of(userMessage));
        AiServiceContext context = AiServiceContext.create(ToolServiceTest.class);
        ToolExecutionRound round =
                toolService.startRound(toolServiceContext, DUMMY_CONTEXT, context.eventListenerRegistrar);
        round.executeTool(0, announcedCall, null, null);
        List<ToolExecution> toolExecutions = new ArrayList<>();

        toolService.processToolResults(
                context,
                round.completeAsync(List.of(finalCall)).join(),
                toolExecutions,
                DUMMY_CONTEXT,
                toolServiceContext);

        assertThat(toolExecutions).singleElement().satisfies(toolExecution -> assertThat(toolExecution.request())
                .isEqualTo(finalCall));
        assertThat(compensableExecutions).singleElement().satisfies(toolExecution -> assertThat(toolExecution.request())
                .isEqualTo(announcedCall));
        compensatingActions.get(0).accept(compensableExecutions.get(0));
        assertThat(compensatedArguments).containsExactly("{\"amount\":10}");
    }

    @Test
    void annotated_compensating_method_takes_precedence_over_programmatic_action() {
        List<String> calls = new ArrayList<>();
        Object bank = new Object() {
            @Tool
            String credit() {
                return "credited";
            }

            @CompensateFor("credit")
            void uncredit(ToolExecution execution) {
                calls.add("annotated:" + execution.result());
            }
        };
        ToolService toolService = new ToolService();
        toolService.tools(List.<Object>of(bank));
        UserMessage userMessage = UserMessage.from("transfer");
        ToolServiceContext context = toolService.createContext(DUMMY_CONTEXT, userMessage, List.of(userMessage));
        AiServiceTool credit = context.tools().get("credit").toBuilder()
                .compensatingAction(execution -> {
                    calls.add("programmatic");
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        ToolServiceContext roundContext = context.toBuilder().tools(Map.of("credit", credit)).build();
        List<Runnable> compensations = new ArrayList<>();
        toolService.onCompensableToolExecution((execution, action) -> compensations.add(() -> action.accept(execution)));
        AiServiceContext serviceContext = AiServiceContext.create(ToolServiceTest.class);
        ToolExecutionRound round =
                toolService.startRound(roundContext, DUMMY_CONTEXT, serviceContext.eventListenerRegistrar);
        round.executeTool(0, ToolExecutionRequest.builder().id("1").name("credit").arguments("{}").build(), null, null);
        toolService.processToolResults(
                serviceContext, round.complete(), new ArrayList<>(), DUMMY_CONTEXT, roundContext);

        assertThat(compensations).singleElement().satisfies(Runnable::run);
        assertThat(calls).containsExactly("annotated:credited");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cross_agent_compensation_should_wrap_a_thrown_error_or_null_future(boolean throwsError) {
        List<String> calls = new ArrayList<>();
        AssertionError failure = new AssertionError("cannot compensate");
        AiServiceTool failing = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("second").build())
                .toolExecutor((request, memoryId) -> "ok")
                .compensatingAction(execution -> {
                    if (throwsError) {
                        throw failure;
                    }
                    return null;
                })
                .build();
        AiServiceTool succeeding = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("first").build())
                .toolExecutor((request, memoryId) -> "ok")
                .compensatingAction(execution -> {
                    calls.add("compensated");
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        ToolService toolService = new ToolService();
        toolService.tools(List.<AiServiceTool>of(succeeding, failing));
        List<Runnable> compensations = new ArrayList<>();
        toolService.onCompensableToolExecution((execution, action) -> compensations.add(() -> action.accept(execution)));
        UserMessage userMessage = UserMessage.from("transfer");
        ToolServiceContext toolServiceContext =
                toolService.createContext(DUMMY_CONTEXT, userMessage, List.of(userMessage));
        AiServiceContext context = AiServiceContext.create(ToolServiceTest.class);
        ToolExecutionRound round =
                toolService.startRound(toolServiceContext, DUMMY_CONTEXT, context.eventListenerRegistrar);
        round.executeTool(0, ToolExecutionRequest.builder().id("1").name("first").arguments("{}").build(), null, null);
        round.executeTool(1, ToolExecutionRequest.builder().id("2").name("second").arguments("{}").build(), null, null);
        toolService.processToolResults(
                context, round.complete(), new ArrayList<>(), DUMMY_CONTEXT, toolServiceContext);

        List<Exception> failures = new ArrayList<>();
        for (int i = compensations.size() - 1; i >= 0; i--) {
            try {
                compensations.get(i).run();
            } catch (Exception e) {
                failures.add(e);
            }
        }

        assertThat(calls).containsExactly("compensated");
        assertThat(failures).singleElement().satisfies(error -> {
            assertThat(error).isInstanceOf(CompletionException.class);
            if (throwsError) {
                assertThat(error.getCause()).isSameAs(failure);
            } else {
                assertThat(error.getCause()).isInstanceOf(IllegalStateException.class).hasMessageContaining("returned null");
            }
        });
    }

    @Test
    void should_attach_a_failing_listener_exception_to_the_tool_error_of_a_failed_round() {
        AiServiceListenerRegistrar registrar = AiServiceListenerRegistrar.newInstance(true);
        RuntimeException listenerError = new RuntimeException("listener failed");
        registrar.register((ToolExecutedEventListener) event -> {
            throw listenerError;
        });
        ToolExecutionRequest succeeded =
                ToolExecutionRequest.builder().id("1").name("succeed").arguments("{}").build();
        ToolExecutionRequest failed =
                ToolExecutionRequest.builder().id("2").name("fail").arguments("{}").build();
        RuntimeException toolError = new RuntimeException("tool failed");

        ToolService.fireToolExecutedEventsOfFailedRound(
                InvocationContext.builder().build(),
                List.of(succeeded, failed),
                Map.of(succeeded, ToolExecutionResult.builder().resultText("ok").build()),
                Map.of(failed, toolError),
                registrar);

        assertThat(toolError.getSuppressed()).containsExactly(listenerError);
    }

    private static final Map<String, ToolExecutor> BOOK_ROOM_EXECUTORS =
            Map.of("bookRoom", (request, memoryId) -> "booked");

    // separate but equal tool calls, as from a provider that sends no tool call ids (for example Gemini)
    private static ToolExecutionRequest bookRoomWithoutId() {
        return ToolExecutionRequest.builder().name("bookRoom").arguments("{}").build();
    }

    private static List<String> toolResultTexts(ChatMemory memory) {
        return memory.messages().stream()
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
    }

    // a call of a round as the round reports it when it ended normally
    private static ToolExecutionRoundCall succeeded(ToolExecutionRequest call, String resultText) {
        return ToolExecutionRoundCall.unguarded(
                call, ToolExecutionResult.builder().resultText(resultText).build());
    }

    // a call of a round as the round reports it when it failed with an exception: an error result with its message
    private static ToolExecutionRoundCall failed(ToolExecutionRequest call, Throwable error) {
        ToolExecutionResult errorResult = ToolExecutionResult.builder()
                .isError(true)
                .resultText(error.getMessage())
                .build();
        return new ToolExecutionRoundCall(call, errorResult, null, null, null, false, true, null, call);
    }

    private static ToolExecutionRound.Outcome outcome(Throwable firstError, ToolExecutionRoundCall... calls) {
        return new DefaultToolExecutionRoundOutcome(List.of(calls), firstError);
    }

    @Test
    void failRoundBeforeRethrow_should_not_store_a_successful_result_for_an_equal_tool_call_that_failed() {
        ToolExecutionRequest first = bookRoomWithoutId();
        ToolExecutionRequest second = bookRoomWithoutId();
        RuntimeException toolError = new RuntimeException("No room left in hotel 42");
        ToolService toolService = new ToolService();
        ToolExecutionRound round = toolService.startRound(
                ToolServiceContext.builder().toolExecutors(BOOK_ROOM_EXECUTORS).build(),
                DUMMY_CONTEXT,
                AiServiceListenerRegistrar.newInstance(false));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        toolService.failRoundBeforeRethrow(
                round,
                outcome(toolError, succeeded(first, "booked"), failed(second, toolError)),
                true,
                toolError,
                null,
                memory,
                null);

        assertThat(toolResultTexts(memory))
                .containsExactly("booked", "Tool 'bookRoom' failed, so the request was stopped");
    }

    @Test
    void saveResultsOfFailedRoundAsync_should_not_store_the_tool_error_of_equal_tool_calls() {
        ToolExecutionRequest first = bookRoomWithoutId();
        ToolExecutionRequest second = bookRoomWithoutId();
        RuntimeException toolError = new RuntimeException("No room left in hotel 42");
        ToolExecutionResultMessage withToolError = ToolExecutionResultMessage.builder()
                .toolName("bookRoom")
                .text(toolError.getMessage())
                .isError(true)
                .build();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        assertThat(new ToolService()
                        .saveResultsOfFailedRoundAsync(
                                memory,
                                outcome(toolError, failed(first, toolError), failed(second, toolError)),
                                List.of(withToolError, withToolError),
                                BOOK_ROOM_EXECUTORS,
                                toolError))
                .succeedsWithin(Duration.ofSeconds(1));

        assertThat(toolResultTexts(memory))
                .containsExactly(
                        "Tool 'bookRoom' failed, so the request was stopped",
                        "Tool 'bookRoom' failed, so the request was stopped");
    }

    // a memory whose asynchronous add fails with the given error
    private static class FailingChatMemory implements ChatMemory {

        private final RuntimeException error;

        FailingChatMemory(RuntimeException error) {
            this.error = error;
        }

        @Override
        public Object id() {
            return "default";
        }

        @Override
        public void add(ChatMessage message) {
            throw error;
        }

        @Override
        public List<ChatMessage> messages() {
            return List.of();
        }

        @Override
        public void clear() {}

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            return CompletableFuture.failedFuture(error);
        }
    }

    @Test
    void saveResultsOfFailedRoundAsync_should_not_suppress_the_tool_error_in_itself() {
        ToolExecutionRequest request = bookRoomWithoutId();
        RuntimeException error = new RuntimeException("the store and the tool share this error");
        CompletableFuture<Void> saved = new ToolService()
                .saveResultsOfFailedRoundAsync(
                        new FailingChatMemory(error),
                        outcome(error, failed(request, error)),
                        List.of(ToolExecutionResultMessage.from(request, error.getMessage())),
                        BOOK_ROOM_EXECUTORS,
                        error);

        assertThat(saved).succeedsWithin(Duration.ofSeconds(1));
        assertThat(error.getSuppressed()).isEmpty();
    }
}
