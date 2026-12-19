package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.list;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.ToolServiceResult;
import dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import dev.langchain4j.service.tool.search.ToolSearchService;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AiServiceToolLoopDispatchTest {

    interface ChatAssistant {
        Result<String> chat(String message);

        CompletableFuture<Result<String>> chatAsync(String message);
    }

    interface Assistant extends ChatAssistant {
        Result<String> resume(ToolApprovalResponse response);

        CompletableFuture<Result<String>> resumeAsync(ToolApprovalResponse response);
    }

    private static final AiMessage CALL = AiMessage.from(toolCall("lookup", Map.of()));
    private static final AiMessage ANSWER = AiMessage.from("Found it");
    private final AiServiceContext context = AiServiceContext.create(Assistant.class);
    private final CountingToolService service = new CountingToolService();
    private final List<ToolLoopRequest> requests = new CopyOnWriteArrayList<>();
    private final ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
    private final DefaultAiServices<Assistant> builder = new DefaultAiServices<>(context);

    @BeforeEach
    void configureService() {
        context.toolService = service;
        context.toolLoopRunner = request -> {
            requests.add(request);
            return ToolLoopRunner.instance().run(request);
        };
        builder.chatMemory(memory);
    }

    private DefaultAiServices<ChatAssistant> chatAssistantBuilder() {
        var chatContext = AiServiceContext.create(ChatAssistant.class);
        chatContext.toolService = service;
        chatContext.toolLoopRunner = context.toolLoopRunner;
        return new DefaultAiServices<>(chatContext);
    }

    @Test
    void dispatches_once_to_the_blocking_override() {
        var assistant = chatAssistantBuilder()
                .chatModel(MockChatModel.thatResponds(ANSWER))
                .build();
        assertThat(assistant.chat("Find it")).returns("Found it", Result::content);
        assertThat(service.dispatchCounts()).containsExactly(1, 0, 0, 0);
        assertFirstResponseStart(ToolLoopExecutionProfile.sync());
    }

    @Test
    void dispatches_once_to_the_future_override() {
        var assistant = chatAssistantBuilder()
                .chatModel(MockChatModel.thatResponds(ANSWER))
                .build();
        assertThat(assistant.chatAsync("Find it").join()).returns("Found it", Result::content);
        assertThat(service.dispatchCounts()).containsExactly(0, 1, 0, 0);
        assertFirstResponseStart(ToolLoopExecutionProfile.async());
    }

    private void assertFirstResponseStart(ToolLoopExecutionProfile profile) {
        assertThat(requests)
                .singleElement()
                .returns(profile, ToolLoopRequest::executionProfile)
                .returns(Optional.empty(), ToolLoopRequest::firstRequest)
                .returns(Optional.empty(), ToolLoopRequest::staticToolResolver)
                .returns(Optional.of(ANSWER), request -> request.firstResponse().map(ChatResponse::aiMessage));
    }

    @Test
    void dispatches_once_to_the_blocking_resume_override() {
        var assistant = assistantRequiringApproval();
        var response = assistant.chat("Find it").toolApprovalRequest().approveAll();
        assertThat(assistant.resume(response)).returns("Found it", Result::content);
        assertThat(service.dispatchCounts()).containsExactly(1, 0, 1, 0);
        assertResumeStart(response, ToolLoopExecutionProfile.sync());
    }

    @Test
    void dispatches_once_to_the_future_resume_override() {
        var assistant = assistantRequiringApproval();
        var response =
                assistant.chatAsync("Find it").join().toolApprovalRequest().approveAll();
        assertThat(assistant.resumeAsync(response).join()).returns("Found it", Result::content);
        assertThat(service.dispatchCounts()).containsExactly(0, 1, 0, 1);
        assertResumeStart(response, ToolLoopExecutionProfile.async());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overlapping_resumes_with_live_history_execute_the_approved_tool_only_once(boolean isAsync) {
        var executions = new AtomicInteger();
        var transfer = new Object() {
            @Tool
            String transfer() {
                executions.incrementAndGet();
                return "Done";
            }
        };
        var resumeDuringLookup = new AtomicReference<Runnable>(() -> {});
        var call = AiMessage.from(toolCall("transfer", Map.of()));
        var assistant = builder.chatMemory(new LiveChatMemory())
                .chatModel(MockChatModel.thatResponds(call, ANSWER, ANSWER))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .tools(transfer)
                .toolProvider(request -> {
                    resumeDuringLookup.getAndSet(() -> {}).run();
                    return new ToolProviderResult(List.of());
                })
                .build();
        var response = chat(assistant, isAsync).toolApprovalRequest().approveAll();
        resumeDuringLookup.set(
                () -> assertThat(resume(assistant, response, isAsync)).returns("Found it", Result::content));

        if (isAsync) {
            assertThat(assistant.resumeAsync(response))
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(ToolApprovalStateException.class);
        } else {
            assertThatThrownBy(() -> assistant.resume(response)).isInstanceOf(ToolApprovalStateException.class);
        }
        assertThat(executions).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overlapping_resumes_executing_on_a_shared_live_list_run_the_approved_tool_only_once(boolean isAsync) {
        var executions = new AtomicInteger();
        var transfer = new Object() {
            @Tool
            String transfer() {
                executions.incrementAndGet();
                return "Done";
            }
        };
        var history = new LiveChatMemory();
        // Bypasses the snapshot of DefaultAiServices: the resume gets the live list of the memory itself.
        service.resumeMessages = ignored -> history.messages();
        var resumeDuringLookup = new AtomicReference<Runnable>(() -> {});
        var call = AiMessage.from(toolCall("transfer", Map.of()));
        var assistant = builder.chatMemory(history)
                .chatModel(MockChatModel.thatResponds(call, ANSWER, ANSWER))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .tools(transfer)
                .toolProvider(request -> {
                    resumeDuringLookup.getAndSet(() -> {}).run();
                    return new ToolProviderResult(List.of());
                })
                .build();
        var response = chat(assistant, isAsync).toolApprovalRequest().approveAll();
        resumeDuringLookup.set(
                () -> assertThat(resume(assistant, response, isAsync)).returns("Found it", Result::content));

        if (isAsync) {
            assertThat(assistant.resumeAsync(response))
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(ToolApprovalStateException.class);
        } else {
            assertThatThrownBy(() -> assistant.resume(response)).isInstanceOf(ToolApprovalStateException.class);
        }
        assertThat(executions).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_resume_override_can_supply_the_approved_tool_missing_from_the_provider(boolean isAsync) {
        var tools = ToolService.findTools(new Lookup());
        var lookup = tools.get(0);
        var resolutions = new AtomicInteger();
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolProvider(
                        request -> new ToolProviderResult((resolutions.incrementAndGet() == 1) ? tools : List.of()))
                .build();
        service.prepareResumeTools = received -> {
            assertThat(received.tools()).isEmpty();
            return received.toBuilder()
                    .availableTools(List.of(lookup.toolSpecification()))
                    .effectiveTools(List.of(lookup.toolSpecification()))
                    .toolExecutors(Map.of(lookup.name(), lookup.toolExecutor()))
                    .tools(Map.of(lookup.name(), lookup))
                    .build();
        };

        var response = chat(assistant, isAsync).toolApprovalRequest().approveAll();
        var result = resume(assistant, response, isAsync);

        assertThat(resolutions).hasValue(2);
        assertThat(result)
                .returns("Found it", Result::content)
                .extracting(Result::toolExecutions, list(ToolExecution.class))
                .singleElement()
                .returns("result", ToolExecution::result)
                .extracting(ToolExecution::request)
                .returns("lookup", ToolExecutionRequest::name);
    }

    private Result<String> chat(ChatAssistant assistant, boolean isAsync) {
        if (isAsync) {
            return assistant.chatAsync("Find it").join();
        } else {
            return assistant.chat("Find it");
        }
    }

    private String chat(ImmediateAssistant assistant, boolean isAsync) {
        if (isAsync) {
            return assistant.chatAsync("Book it").join();
        } else {
            return assistant.chat("Book it");
        }
    }

    private Result<String> resume(Assistant assistant, ToolApprovalResponse response, boolean isAsync) {
        if (isAsync) {
            return assistant.resumeAsync(response).join();
        } else {
            return assistant.resume(response);
        }
    }

    @Test
    void configuration_uses_the_strategy_of_the_installed_search_service() {
        var strategy = new SimpleToolSearchStrategy();
        service.toolSearchStrategy(new SimpleToolSearchStrategy());
        service.toolSearchService(new ToolSearchService(strategy));

        assertThat(service.createToolLoopConfig(context).toolSearchStrategy()).containsSame(strategy);
    }

    @Test
    void a_blocking_call_uses_the_policy_from_build_and_the_latest_before_execution_callback() {
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .tools(new Lookup())
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
                .build();
        var executions = new CopyOnWriteArrayList<BeforeToolExecution>();
        context.toolService.toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
        context.toolService.beforeToolExecution(executions::add);

        assertThat(assistant.chat("Find it"))
                .returns("Found it", Result::content)
                .returns(null, Result::toolApprovalRequest);
        assertThat(executions)
                .extracting(BeforeToolExecution::request)
                .extracting(ToolExecutionRequest::name)
                .containsExactly("lookup");
    }

    @Test
    void a_blocking_call_offers_the_search_strategy_installed_after_build_in_both_rounds() {
        var search = AiMessage.from(toolCall("search", Map.of("terms", List.of("lookup"))));
        var model = MockChatModel.thatResponds(search, ANSWER);
        var assistant = builder.chatModel(model)
                .tools(new Lookup())
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
                .build();
        context.toolService.toolSearchStrategy(
                SimpleToolSearchStrategy.builder().toolName("search").build());

        assertThat(assistant.chat("Find it")).returns("Found it", Result::content);
        assertThat(context.toolLoopConfig.toolSearchStrategy()).isEmpty();
        assertThat(model.requests())
                .extracting(request -> request.toolSpecifications().stream()
                        .map(ToolSpecification::name)
                        .toList())
                .containsExactly(List.of("search"), List.of("search", "lookup"));
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void the_first_and_follow_up_requests_use_the_captured_transformer(boolean isAsync, boolean replaceConfig) {
        var transformations = new CopyOnWriteArrayList<String>();
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .tools(new Lookup())
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
                .chatRequestTransformer(request -> {
                    transformations.add("built");
                    return request;
                })
                .build();
        context.chatRequestTransformer = (request, id) -> {
            transformations.add("live");
            return request;
        };
        if (replaceConfig) {
            context.toolLoopConfig = context.toolLoopConfig.toBuilder()
                    .chatRequestTransformer((request, id) -> {
                        transformations.add("replacement");
                        return request;
                    })
                    .build();
        }
        context.toolService.beforeToolExecution(execution -> context.chatRequestTransformer = (request, id) -> {
            transformations.add("during execution");
            return request;
        });
        assertThat(chat(assistant, isAsync)).returns("Found it", Result::content);
        var expected = replaceConfig ? "replacement" : "built";
        assertThat(transformations).containsExactly(expected, expected);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void approval_preparation_keeps_the_method_key_when_no_tools_are_available(boolean isAsync, boolean provider) {
        if (provider) {
            builder.toolProvider(request -> new ToolProviderResult(List.of()));
        }
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .build();
        service.toolCallPolicy((ToolCallPolicy) null);
        assertThat(chat(assistant, isAsync).toolApprovalRequest()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clearing_the_live_policy_during_provider_lookup_keeps_approval_for_unknown_tools(boolean isAsync) {
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolProvider(request -> {
                    service.toolCallPolicy((ToolCallPolicy) null);
                    return new ToolProviderResult(List.of());
                })
                .build();

        var approval = chat(assistant, isAsync).toolApprovalRequest();

        assertThat(approval.toolCalls()).singleElement().returns("lookup", ToolCallWithStatus::toolName);
        assertThat(requests)
                .singleElement()
                .returns(Optional.of(approval.suspendedMethodKey()), ToolLoopRequest::methodKey);
    }

    @Test
    void enabling_approval_during_lookup_cannot_admit_a_tool_that_requires_it() {
        var user = UserMessage.from("Find it");
        var invocation = InvocationContext.builder().userMessage(user).build();
        var lookup = ToolService.findTools(new Lookup()).get(0).toBuilder()
                .requiresApproval(true)
                .build();
        service.toolProvider(request -> {
            service.toolApprovalEnabled(true);
            return new ToolProviderResult(List.of(lookup));
        });

        assertThatThrownBy(() -> service.createContext(invocation, user, List.of(user), null, false))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("requires approval");
        // The failed invocation must release its captured flag before a direct framework call.
        assertThat(service.createContext(invocation, user, List.of(user)).tools())
                .containsEntry("lookup", lookup);
    }

    @Test
    void nested_context_creation_in_a_framework_override_restores_the_outer_approval_setting() {
        var user = UserMessage.from("Find it");
        var outer = InvocationContext.builder().userMessage(user).build();
        var inner = InvocationContext.builder().userMessage(user).build();
        var tools = new ToolService() {
            @Override
            public ToolServiceContext createContext(
                    InvocationContext invocation,
                    UserMessage message,
                    List<ChatMessage> messages,
                    GuardrailRequestParams params) {
                if (invocation == outer) {
                    toolApprovalEnabled(false);
                    assertThat(createContext(inner, message, messages)).isSameAs(ToolServiceContext.Empty.INSTANCE);
                    assertThat(createContext(inner, message, messages, params, false))
                            .isSameAs(ToolServiceContext.Empty.INSTANCE);
                }
                return super.createContext(invocation, message, messages, params);
            }
        };
        tools.toolApprovalEnabled(true);

        var prepared = tools.createContext(outer, user, List.of(user), null, true);

        assertThat(prepared).isNotInstanceOf(ToolServiceContext.Empty.class);
        assertThat(tools.createContext(outer, user, List.of(user))).isSameAs(ToolServiceContext.Empty.INSTANCE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_decorator_can_adjust_the_round_limit_without_losing_prepared_tools_or_the_resume(boolean isAsync) {
        context.toolLoopRunner = request -> {
            var config =
                    request.config().toBuilder().maxToolCallingRoundTrips(2).build();
            var incompatible = config.toBuilder()
                    .toolGuardrailService(
                            ToolGuardrailService.builder(Assistant.class).build())
                    .build();
            assertThatIllegalArgumentException()
                    .isThrownBy(request.toBuilder(incompatible)::build)
                    .withMessageContaining("guardrail service");
            var copy = request.toBuilder(config).build();
            assertThat(copy.cancellation()).isSameAs(request.cancellation());
            assertThat(copy.config()).isNotSameAs(request.config());
            return ToolLoopRunner.instance().run(copy);
        };
        var assistant = assistantRequiringApproval();
        var approval = chat(assistant, isAsync).toolApprovalRequest().approveAll();
        assertThat(resume(assistant, approval, isAsync)).returns("Found it", Result::content);
        assertThat(context.toolLoopConfig.maxToolCallingRoundTrips()).isNotEqualTo(2);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void adding_a_live_approval_policy_does_not_enable_approval_on_an_existing_service(
            boolean isAsync, boolean provider) {
        var chatContext = AiServiceContext.create(ChatAssistant.class);
        var serviceBuilder =
                AiServices.<ChatAssistant>builder(chatContext).chatModel(MockChatModel.thatResponds(ANSWER));
        if (provider) {
            serviceBuilder.toolProvider(request -> new ToolProviderResult(List.of()));
        }
        var assistant = serviceBuilder.build();
        chatContext.toolService.toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
        assertThat(chat(assistant, isAsync)).returns("Found it", Result::content);
        assertThat(chatContext.toolLoopConfig.isToolApprovalEnabled()).isFalse();
    }

    @Test
    void rebuilding_updates_the_transformer_on_services_sharing_the_context() {
        var chatContext = AiServiceContext.create(ChatAssistant.class);
        var transforms = new CopyOnWriteArrayList<String>();
        var serviceBuilder = AiServices.<ChatAssistant>builder(chatContext)
                .chatModel(MockChatModel.thatResponds(ANSWER, ANSWER))
                .chatRequestTransformer(request -> {
                    transforms.add("first");
                    return request;
                });
        var original = serviceBuilder.build();
        serviceBuilder.chatRequestTransformer(request -> {
            transforms.add("second");
            return request;
        });
        original.chat("before rebuild");
        serviceBuilder.build();
        original.chat("after rebuild");
        assertThat(transforms).containsExactly("first", "second");
    }

    @Test
    void concurrent_request_copies_keep_their_own_round_limits() {
        var chatContext = AiServiceContext.create(ChatAssistant.class);
        var limits = new CopyOnWriteArrayList<Integer>();
        var release = new CompletableFuture<Void>();
        var bothReady = new CompletableFuture<Void>();
        var arrivals = new AtomicInteger();
        chatContext.toolLoopRunner = request -> {
            int limit = arrivals.incrementAndGet();
            var replacement =
                    request.config().toBuilder().maxToolCallingRoundTrips(limit).build();
            var copy = request.toBuilder(replacement).build();
            if (limit == 2) {
                bothReady.complete(null);
            }
            return release.thenCompose(ignored -> {
                limits.add(copy.config().maxToolCallingRoundTrips());
                return ToolLoopRunner.instance().run(copy);
            });
        };
        var assistant = AiServices.<ChatAssistant>builder(chatContext)
                .chatModel(MockChatModel.thatResponds(ANSWER, ANSWER))
                .maxToolCallingRoundTrips(5)
                .build();
        var first = assistant.chatAsync("first");
        var second = assistant.chatAsync("second");
        try {
            assertThat(bothReady).succeedsWithin(Duration.ofSeconds(5));
        } finally {
            release.complete(null);
        }
        assertThat(CompletableFuture.allOf(first, second)).succeedsWithin(Duration.ofSeconds(5));
        assertThat(limits).containsExactlyInAnyOrder(1, 2);
        assertThat(chatContext.toolLoopConfig.maxToolCallingRoundTrips()).isEqualTo(5);
    }

    private Assistant assistantRequiringApproval() {
        return builder.chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .tools(new Lookup())
                .build();
    }

    private void assertResumeStart(ToolApprovalResponse approval, ToolLoopExecutionProfile profile) {
        assertThat(requests)
                .hasSize(2)
                .last()
                .returns(Optional.of(approval), ToolLoopRequest::resume)
                .returns(profile, ToolLoopRequest::executionProfile)
                .returns(Optional.empty(), ToolLoopRequest::userMessageForModel)
                .returns(Optional.empty(), ToolLoopRequest::staticToolResolver)
                .extracting(ToolLoopRequest::config)
                .isSameAs(requests.get(0).config());
    }

    @Test
    void decorates_the_shared_runner_and_post_processes_its_answer() {
        var delegate = ToolLoopRunner.instance();
        context.toolLoopRunner = request -> delegate.run(request).thenApply(this::postProcess);
        var assistant = chatAssistantBuilder()
                .chatModel(MockChatModel.thatResponds(ANSWER))
                .build();
        assertThat(assistant.chat("Find it")).returns("Decorated answer", Result::content);
    }

    private ToolLoopResult postProcess(ToolLoopResult result) {
        var completed = (ToolLoopResult.Completed) result;
        return completed.toBuilder()
                .finalResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("Decorated answer"))
                        .build())
                .build();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void suspends_unknown_calls_with_review_inputs_even_without_tools(boolean isAsync, boolean hasEmptyProvider) {
        if (hasEmptyProvider) {
            builder.toolProvider(request -> new ToolProviderResult(List.of()));
        }
        var assistant = builder.chatModel(MockChatModel.thatResponds(CALL))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .contentRetriever(new DocumentRetriever())
                .build();
        var approval = chat(assistant, isAsync).toolApprovalRequest();
        assertThat(approval).isNotNull();
        assertThat(requests)
                .singleElement()
                .returns(Optional.of(approval.suspendedMethodKey()), ToolLoopRequest::methodKey)
                .returns(Optional.of(UserMessage.from("Find it")), ToolLoopRequest::userMessageForReview)
                .returns(List.of("document"), ToolLoopRequest::retrievedTextsForReview)
                .satisfies(
                        request -> assertThat(request.guardrailRequestParams()).isPresent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reprompt_reuses_tools_and_cancellation_but_leaves_retrieved_content_out_of_memory(boolean isAsync) {
        var draft = AiMessage.from("draft");
        var model = MockChatModel.thatResponds(CALL, draft, CALL, ANSWER);
        var assistant = chatAssistantBuilder()
                .chatMemory(memory)
                .chatModel(model)
                .contentRetriever(new DocumentRetriever())
                .storeRetrievedContentInChatMemory(false)
                .tools(new Lookup())
                .outputGuardrails(new RejectDraft())
                .maxToolCallingRoundTrips(1)
                .build();

        var answer = chat(assistant, isAsync);

        assertThat(answer).returns("Found it", Result::content);
        assertThat(service.dispatchCounts()).isEqualTo(isAsync ? List.of(0, 1, 0, 0) : List.of(1, 0, 0, 0));
        assertThat(requests).hasSize(2);
        var original = requests.get(0);
        var reprompt = requests.get(1);
        var augmented = original.userMessageForModel().orElseThrow();
        assertThat(augmented.singleText()).contains("document");
        var modelRequests = model.requests();
        assertThat(modelRequests.get(1).messages()).startsWith(augmented);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(UserMessage.from("Find it"))
                .endsWith(draft);
        assertThat(reprompt)
                .returns(Optional.empty(), ToolLoopRequest::staticToolResolver)
                .returns(List.of(), ToolLoopRequest::dynamicToolProviders)
                .returns(Optional.empty(), ToolLoopRequest::chatMemory)
                .returns(Optional.empty(), ToolLoopRequest::userMessageForModel)
                .returns(modelRequests.get(2).messages(), ToolLoopRequest::messages)
                .satisfies(request -> assertThat(request.reusingToolsOf()).isPresent())
                .satisfies(request -> assertThat(request.cancellation()).isSameAs(original.cancellation()))
                .satisfies(request -> assertThat(request.parameters()).isSameAs(original.parameters()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_guardrail_reprompt_reuses_the_decorated_result_and_its_tools(boolean isAsync) {
        var resolutions = new AtomicInteger();
        var delegate = context.toolLoopRunner;
        context.toolLoopRunner = request -> delegate.run(request)
                .thenApply(result ->
                        ((ToolLoopResult.Completed) result).toBuilder().build());
        var assistant = chatAssistantBuilder()
                .chatModel(MockChatModel.thatResponds(AiMessage.from("draft"), CALL, ANSWER))
                .toolProvider(request -> {
                    resolutions.incrementAndGet();
                    return new ToolProviderResult(ToolService.findTools(new Lookup()));
                })
                .outputGuardrails(new RejectDraft())
                .build();

        assertThat(chat(assistant, isAsync)).returns("Found it", Result::content);
        assertThat(resolutions).hasValue(1);
        assertThat(requests).hasSize(2).last().satisfies(reprompt -> {
            assertThat(reprompt.reusingToolsOf()).isPresent();
            assertThat(reprompt.cancellation()).isSameAs(requests.get(0).cancellation());
        });
    }

    interface ImmediateAssistant {
        String chat(String message);

        CompletableFuture<String> chatAsync(String message);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void a_decorated_immediate_return_uses_the_tool_added_in_the_last_round(boolean isAsync, boolean rebuild) {
        var chatContext = AiServiceContext.create(ImmediateAssistant.class);
        chatContext.toolLoopRunner = request -> ToolLoopRunner.instance()
                .run(request)
                .thenApply(result -> {
                    var immediate = (ToolLoopResult.ReturnedImmediately) result;
                    if (!rebuild) {
                        return immediate.toBuilder().build();
                    }
                    return ToolLoopResult.ReturnedImmediately.builder()
                            .finalResponse(immediate.finalResponse())
                            .intermediateResponses(immediate.intermediateResponses())
                            .toolExecutions(immediate.toolExecutions())
                            .lastRoundToolExecutions(immediate.lastRoundToolExecutions())
                            .lastChatRequest(immediate.lastChatRequest().orElseThrow())
                            .returnBehaviors(Map.of("book", ReturnBehavior.IMMEDIATE))
                            .build();
                });
        var assistant = new DefaultAiServices<ImmediateAssistant>(chatContext)
                .chatModel(MockChatModel.thatResponds(CALL).thenCallsTool("book", Map.of()))
                .tools(new Lookup())
                .toolProvider(new ToolProvider() {
                    @Override
                    public boolean isDynamic() {
                        return true;
                    }

                    @Override
                    public ToolProviderResult provideTools(ToolProviderRequest request) {
                        if (request.messages().stream().anyMatch(ToolExecutionResultMessage.class::isInstance)) {
                            return new ToolProviderResult(ToolService.findTools(new Booking()));
                        } else {
                            return new ToolProviderResult(List.of());
                        }
                    }
                })
                .build();

        assertThat(chat(assistant, isAsync)).isEqualTo("Booked");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_mixed_immediate_round_still_rejects_a_result_intended_for_the_model(boolean isAsync) {
        var mixed = AiMessage.from(toolCall("lookup", Map.of()), toolCall("book", Map.of()));
        var assistant = AiServices.builder(ImmediateAssistant.class)
                .chatModel(MockChatModel.thatResponds(mixed))
                .tools(new Lookup(), new LastBooking())
                .build();
        assertThatThrownBy(() -> chat(assistant, isAsync)).hasMessageContaining("also called 'lookup'");
    }

    private static class LastBooking {
        @Tool(returnBehavior = ReturnBehavior.IMMEDIATE_IF_LAST)
        String book() {
            return "Booked";
        }
    }

    private static class Booking {
        @Tool(returnBehavior = ReturnBehavior.IMMEDIATE)
        String book() {
            return "Booked";
        }
    }

    private static class RejectDraft implements OutputGuardrail {
        @Override
        public OutputGuardrailResult validate(AiMessage message) {
            return "draft".equals(message.text()) ? reprompt("Draft", "Try again") : success();
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(
                    validate(request.responseFromLLM().aiMessage()));
        }
    }

    private static class DocumentRetriever implements ContentRetriever {
        @Override
        public List<Content> retrieve(Query query) {
            return List.of(Content.from("document"));
        }

        @Override
        public CompletableFuture<List<Content>> retrieveAsync(Query query) {
            return CompletableFuture.completedFuture(retrieve(query));
        }
    }

    private static class LiveChatMemory implements ChatMemory {
        private final List<ChatMessage> history = new CopyOnWriteArrayList<>();

        @Override
        public Object id() {
            return "default";
        }

        @Override
        public void add(ChatMessage message) {
            history.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return Collections.unmodifiableList(history);
        }

        @Override
        public void clear() {
            history.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            add(messages);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            set(messages);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return CompletableFuture.completedFuture(messages());
        }
    }

    private static class Lookup {
        @Tool
        String lookup() {
            return "result";
        }
    }

    private static class CountingToolService extends ToolService {
        private UnaryOperator<ToolServiceContext> prepareResumeTools = UnaryOperator.identity();
        private UnaryOperator<List<ChatMessage>> resumeMessages = UnaryOperator.identity();
        private int blockingCalls;
        private int futureCalls;
        private int blockingResumes;
        private int futureResumes;

        private List<Integer> dispatchCounts() {
            return List.of(blockingCalls, futureCalls, blockingResumes, futureResumes);
        }

        @Override
        public ToolServiceResult executeInferenceAndToolsLoop(
                AiServiceContext context,
                Object memoryId,
                ChatResponse chatResponse,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                ToolServiceContext toolServiceContext,
                Function<ChatRequest, ChatResponse> chatModelInvoker) {
            blockingCalls++;
            return super.executeInferenceAndToolsLoop(
                    context,
                    memoryId,
                    chatResponse,
                    parameters,
                    messages,
                    chatMemory,
                    invocationContext,
                    toolServiceContext,
                    chatModelInvoker);
        }

        @Override
        public CompletableFuture<ToolServiceResult> executeInferenceAndToolsLoopAsync(
                AiServiceContext context,
                Object memoryId,
                ChatResponse chatResponse,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                ToolServiceContext toolServiceContext,
                CompletableFuture<?> cancellation) {
            futureCalls++;
            return super.executeInferenceAndToolsLoopAsync(
                    context,
                    memoryId,
                    chatResponse,
                    parameters,
                    messages,
                    chatMemory,
                    invocationContext,
                    toolServiceContext,
                    cancellation);
        }

        @Override
        public ToolServiceResult resumeInferenceAndToolsLoop(
                AiServiceContext context,
                Object memoryId,
                AiMessage suspendedAiMessage,
                ToolApprovalResponse response,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                ToolServiceContext toolServiceContext,
                Function<ChatRequest, ChatResponse> chatModelInvoker) {
            blockingResumes++;
            return super.resumeInferenceAndToolsLoop(
                    context,
                    memoryId,
                    suspendedAiMessage,
                    response,
                    parameters,
                    resumeMessages.apply(messages),
                    chatMemory,
                    invocationContext,
                    prepareResumeTools.apply(toolServiceContext),
                    chatModelInvoker);
        }

        @Override
        public CompletableFuture<ToolServiceResult> resumeInferenceAndToolsLoopAsync(
                AiServiceContext context,
                Object memoryId,
                AiMessage suspendedAiMessage,
                ToolApprovalResponse response,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                ToolServiceContext toolServiceContext,
                CompletableFuture<?> cancellation) {
            futureResumes++;
            return super.resumeInferenceAndToolsLoopAsync(
                    context,
                    memoryId,
                    suspendedAiMessage,
                    response,
                    parameters,
                    resumeMessages.apply(messages),
                    chatMemory,
                    invocationContext,
                    prepareResumeTools.apply(toolServiceContext),
                    cancellation);
        }
    }
}
