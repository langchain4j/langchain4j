package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link ToolCallPolicy#limitCalls(String, int)} in AI Services: calls over the limit do not run, across rounds, across a
 * suspension for approval and together with other policies.
 */
class ToolApprovalCallLimitsTest {

    private static final String OVER_THE_LIMIT =
            "The tool 'search' was not called: it can be called at most 2 times per user message.";

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    interface StreamingAssistant {

        TokenStream chat(String message);

        TokenStream resume(ToolApprovalResponse response);
    }

    interface AssistantWithoutResume {

        String chat(String message);
    }

    interface StreamingAssistantWithoutResume {

        TokenStream chat(String message);
    }

    static class SearchTools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String search(@P(name = "query") String query) {
            calls.add("search " + query);
            return "results for " + query;
        }
    }

    static class Tools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String search(@P(name = "query") String query) {
            calls.add("search " + query);
            return "results for " + query;
        }

        @Tool(requiresApproval = true)
        String sendEmail(@P(name = "to") String to) {
            calls.add("sendEmail " + to);
            return "sent";
        }
    }

    final Tools tools = new Tools();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(100);
    final List<ToolCallDecidedEvent> events = new CopyOnWriteArrayList<>();

    static AiMessage search(String... queries) {
        return AiMessage.from(
                Arrays.stream(queries).map(q -> toolCall("search", Map.of("query", q))).toList());
    }

    Assistant assistant(MockChatModel model, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(tools)
                .toolCallPolicy(policy)
                .registerListeners((ToolCallDecidedListener) events::add)
                .build();
    }

    static List<String> toolResults(ChatRequest request) {
        return request.messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
    }

    static List<String> lastToolResults(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        int i = messages.size();
        while (i > 0 && messages.get(i - 1) instanceof ToolExecutionResultMessage) {
            i--;
        }
        return messages.subList(i, messages.size()).stream()
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
    }

    @Test
    void calls_over_the_limit_across_rounds_do_not_run_and_the_llm_gets_the_reason() {
        MockChatModel model = MockChatModel.thatResponds(search("a"))
                .thenResponds(search("b", "c"))
                .thenResponds(search("d"))
                .thenResponds("Here is what I found.");
        Assistant assistant = assistant(model, ToolCallPolicy.limitCalls("search", 2));

        Result<String> result = assistant.chat("Research this");

        assertThat(result.content()).isEqualTo("Here is what I found.");
        assertThat(tools.calls).containsExactly("search a", "search b");
        assertThat(lastToolResults(model.requests().get(2))).containsExactly("results for b", OVER_THE_LIMIT);
        assertThat(lastToolResults(model.requests().get(3))).containsExactly(OVER_THE_LIMIT);
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(
                        ToolCallDecidedEvent.Outcome.ALLOWED,
                        ToolCallDecidedEvent.Outcome.ALLOWED,
                        ToolCallDecidedEvent.Outcome.DENIED,
                        ToolCallDecidedEvent.Outcome.DENIED);
        assertThat(result.toolExecutions())
                .extracting(execution -> execution.request().arguments())
                .containsExactly("{\"query\":\"a\"}", "{\"query\":\"b\"}");
    }

    @Test
    void the_limit_starts_again_with_each_user_message() {
        MockChatModel model = MockChatModel.thatResponds(search("a", "b"))
                .thenResponds("First answer.")
                .thenResponds(search("c", "d", "e"))
                .thenResponds("Second answer.");
        Assistant assistant = assistant(model, ToolCallPolicy.limitCalls("search", 2));

        assistant.chat("First question");
        assistant.chat("Second question");

        assertThat(tools.calls).containsExactly("search a", "search b", "search c", "search d");
        assertThat(lastToolResults(model.requests().get(3)))
                .containsExactly("results for c", "results for d", OVER_THE_LIMIT);
    }

    @Test
    void calls_before_a_suspension_count_after_the_resume() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("search", Map.of("query", "a")), toolCall("sendEmail", Map.of("to", "Bob"))))
                .thenResponds(search("b", "c"))
                .thenResponds("Done.");
        Assistant assistant = assistant(model, ToolCallPolicy.limitCalls("search", 2));

        Result<String> suspended = assistant.chat("Search and email Bob");
        assertThat(suspended.toolApprovalRequest()).isNotNull();
        assertThat(tools.calls).isEmpty();

        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(resumed.content()).isEqualTo("Done.");
        assertThat(tools.calls).containsExactly("search a", "sendEmail Bob", "search b");
        assertThat(lastToolResults(model.requests().get(2))).containsExactly("results for b", OVER_THE_LIMIT);
    }

    @Test
    void a_call_over_the_limit_of_a_tool_that_requires_approval_is_denied_without_a_suspension() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("sendEmail", Map.of("to", "Bob")), toolCall("sendEmail", Map.of("to", "Eve"))))
                .thenResponds("Done.");
        Assistant assistant = assistant(model, ToolCallPolicy.limitCalls("sendEmail", 1));

        Result<String> suspended = assistant.chat("Email Bob and Eve");

        assertThat(suspended.toolApprovalRequest().toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.APPROVAL_REQUIRED, ToolCallWithStatus.Status.DENIED);

        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(resumed.content()).isEqualTo("Done.");
        assertThat(tools.calls).containsExactly("sendEmail Bob");
        assertThat(lastToolResults(model.requests().get(1)))
                .containsExactly(
                        "sent", "The tool 'sendEmail' was not called: it can be called at most 1 time per user message.");
    }

    @Test
    void several_limits_and_other_policies_combine_with_strictest() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("search", Map.of("query", "a")),
                        toolCall("search", Map.of("query", "b")),
                        toolCall("sendEmail", Map.of("to", "Bob")),
                        toolCall("sendEmail", Map.of("to", "Eve"))))
                .thenResponds("Done.");
        ToolCallPolicy policy = ToolCallPolicy.strictest(
                ToolCallPolicy.limitCalls("search", 1), ToolCallPolicy.limitCalls("sendEmail", 1));
        // sendEmail requires approval: an approver approves the calls the limits let through
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(tools)
                .toolCallPolicy(policy)
                .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve()))
                .registerListeners((ToolCallDecidedListener) events::add)
                .build();

        Result<String> result = assistant.chat("Search and email");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(tools.calls).containsExactly("search a", "sendEmail Bob");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(
                        ToolCallDecidedEvent.Outcome.ALLOWED,
                        ToolCallDecidedEvent.Outcome.DENIED,
                        ToolCallDecidedEvent.Outcome.APPROVED,
                        ToolCallDecidedEvent.Outcome.DENIED);
    }

    @Test
    void works_in_an_asynchronous_ai_service() {
        MockChatModel model = MockChatModel.thatResponds(search("a", "b", "c")).thenResponds("Done.");
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(tools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        Result<String> result = assistant.chat("Research this").join();

        assertThat(result.content()).isEqualTo("Done.");
        assertThat(tools.calls).containsExactlyInAnyOrder("search a", "search b");
        assertThat(toolResults(model.requests().get(1))).containsExactly("results for a", "results for b", OVER_THE_LIMIT);
    }

    @Test
    void works_in_a_streaming_ai_service() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(search("a"))
                .thenResponds(search("b", "c"))
                .thenResponds("Done.");
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(tools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Research this")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();

        assertThat(end.get(10, SECONDS)).isInstanceOf(ChatResponse.class);
        assertThat(tools.calls).containsExactly("search a", "search b");
        assertThat(lastToolResults(model.requests().get(2))).containsExactly("results for b", OVER_THE_LIMIT);
    }

    @Test
    void a_call_limit_alone_cannot_suspend_so_the_ai_service_needs_no_resume_method() {
        SearchTools searchTools = new SearchTools();
        MockChatModel model = MockChatModel.thatResponds(search("a", "b", "c")).thenResponds("Done.");
        AssistantWithoutResume assistant = AiServices.builder(AssistantWithoutResume.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(searchTools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        String answer = assistant.chat("Research this");

        assertThat(answer).isEqualTo("Done.");
        assertThat(searchTools.calls).containsExactly("search a", "search b");
        assertThat(toolResults(model.requests().get(1))).containsExactly("results for a", "results for b", OVER_THE_LIMIT);
    }

    @Test
    void a_call_limit_alone_cannot_suspend_so_a_token_stream_needs_no_onToolApprovalRequested() throws Exception {
        SearchTools searchTools = new SearchTools();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(search("a", "b", "c")).thenResponds("Done.");
        StreamingAssistantWithoutResume assistant = AiServices.builder(StreamingAssistantWithoutResume.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(searchTools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Research this")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();

        assertThat(end.get(10, SECONDS)).isInstanceOf(ChatResponse.class);
        assertThat(searchTools.calls).containsExactly("search a", "search b");
    }

    @Test
    void a_call_limit_with_a_policy_that_can_suspend_can_suspend() {
        assertThat(ToolCallPolicy.limitCalls("search", 2).canRequireApproval()).isFalse();
        assertThat(ToolCallPolicy.strictest(ToolCallPolicy.limitCalls("search", 2)).canRequireApproval())
                .isFalse();
        assertThat(ToolCallPolicy.strictest(
                                ToolCallPolicy.limitCalls("search", 2), ToolCallPolicy.requireApprovalFor("sendEmail"))
                        .canRequireApproval())
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void an_empty_provider_preserves_the_call_limit_after_memory_eviction(boolean isDynamic) {
        var handled = new AtomicInteger();
        var lookups = new AtomicInteger();
        var provider = new ToolProvider() {
            @Override
            public boolean isDynamic() {
                return isDynamic;
            }

            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                lookups.incrementAndGet();
                return new ToolProviderResult(List.of());
            }
        };
        var model = MockChatModel.thatResponds(search("a"), search("b"), search("c"), AiMessage.from("Done."));
        var assistant = AiServices.builder(AssistantWithoutResume.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(2))
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .toolProvider(provider)
                .hallucinatedToolNameStrategy(request -> {
                    handled.incrementAndGet();
                    return ToolExecutionResultMessage.from(request, "unknown");
                })
                .build();

        assertThat(assistant.chat("Research this")).isEqualTo("Done.");
        assertThat(lookups).hasValue(isDynamic ? 4 : 1);
        assertThat(handled).hasValue(2);
        assertThat(toolResults(model.requests().get(3))).containsExactly(OVER_THE_LIMIT);
    }

    @Test
    void a_policy_that_cannot_require_approval_gets_fresh_history_per_invocation_with_an_empty_provider() {
        var counts = new CopyOnWriteArrayList<Integer>();
        var policy = new ToolCallPolicy() {
            @Override
            public boolean canRequireApproval() {
                return false;
            }

            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                assertThat(request.callsOfTheTurn()).isNotNull();
                counts.add(request.callsOfTheTurn().size());
                return ToolCallPolicyResult.from(ToolCallPolicyDecision.deny("denied"));
            }
        };
        var model = MockChatModel.thatResponds(search("a"), search("b"), search("c"), AiMessage.from("Done."))
                .thenResponds(search("d"))
                .thenResponds("Next answer.");
        var assistant = AiServices.builder(AssistantWithoutResume.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(2))
                .toolCallPolicy(policy)
                .toolProvider(request -> new ToolProviderResult(List.of()))
                .build();

        assertThat(assistant.chat("Research this")).isEqualTo("Done.");
        assertThat(assistant.chat("And this")).isEqualTo("Next answer.");
        assertThat(counts).containsExactly(0, 1, 2, 0);
    }

    @Test
    void the_limit_holds_when_the_memory_window_no_longer_holds_the_earlier_calls() {
        SearchTools searchTools = new SearchTools();
        MockChatModel model = MockChatModel.thatResponds(search("a"))
                .thenResponds(search("b"))
                .thenResponds(search("c"))
                .thenResponds(search("d"))
                .thenResponds("Done.");
        AssistantWithoutResume assistant = AiServices.builder(AssistantWithoutResume.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(3))
                .tools(searchTools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        assertThat(assistant.chat("Research this")).isEqualTo("Done.");

        assertThat(searchTools.calls).containsExactly("search a", "search b");
    }

    @Test
    void the_limit_holds_in_a_streaming_ai_service_when_the_memory_window_no_longer_holds_the_earlier_calls()
            throws Exception {
        SearchTools searchTools = new SearchTools();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(search("a"))
                .thenResponds(search("b"))
                .thenResponds(search("c"))
                .thenResponds("Done.");
        StreamingAssistantWithoutResume assistant = AiServices.builder(StreamingAssistantWithoutResume.class)
                .streamingChatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(3))
                .tools(searchTools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Research this")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();

        assertThat(end.get(10, SECONDS)).isInstanceOf(ChatResponse.class);
        assertThat(searchTools.calls).containsExactly("search a", "search b");
    }

    @Test
    void after_a_resume_the_calls_before_the_suspension_still_count_when_the_memory_window_drops_them() {
        MockChatModel model = MockChatModel.thatResponds(search("a"))
                .thenResponds(AiMessage.from(toolCall("sendEmail", Map.of("to", "bob"))))
                .thenResponds(search("b"))
                .thenResponds(search("c"))
                .thenResponds(search("d"))
                .thenResponds("Done.");
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(4))
                .tools(tools)
                .toolCallPolicy(ToolCallPolicy.limitCalls("search", 2))
                .build();

        ToolApprovalRequest suspended = assistant.chat("Research this and email Bob").toolApprovalRequest();
        assertThat(assistant.resume(suspended.approveAll()).content()).isEqualTo("Done.");

        assertThat(tools.calls).containsExactly("search a", "sendEmail bob", "search b");
    }
}
