package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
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
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.search.ToolSearchService;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    @ValueSource(booleans = {false, true})
    void a_decorated_immediate_return_uses_the_tool_added_in_the_last_round(boolean isAsync) {
        var chatContext = AiServiceContext.create(ImmediateAssistant.class);
        chatContext.toolLoopRunner = request -> ToolLoopRunner.instance()
                .run(request)
                .thenApply(result -> ((ToolLoopResult.ReturnedImmediately) result)
                        .toBuilder().build());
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

    private static class Lookup {
        @Tool
        String lookup() {
            return "result";
        }
    }

    private static class CountingToolService extends ToolService {
        private UnaryOperator<ToolServiceContext> prepareResumeTools = UnaryOperator.identity();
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
                    messages,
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
                    messages,
                    chatMemory,
                    invocationContext,
                    prepareResumeTools.apply(toolServiceContext),
                    cancellation);
        }
    }
}
