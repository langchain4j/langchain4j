package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.UsageBudgets;
import dev.langchain4j.invocation.UsageLimitExceededException;
import dev.langchain4j.invocation.UsageLimits;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AiServiceUsageLimitsTest {

    interface Assistant {

        String chat(String userMessage);
    }

    interface AsyncAssistant {

        CompletableFuture<String> chat(String userMessage);
    }

    interface StreamingAssistant {

        TokenStream chat(String userMessage);
    }

    static class CountingTool {

        final AtomicInteger calls = new AtomicInteger();

        @Tool
        String ping() {
            calls.incrementAndGet();
            return "pong";
        }
    }

    /**
     * A model that asks for the {@code ping} tool on every request (the runaway loop the limits are for), unless
     * {@code answerAfter} requests were already made. Every response reports {@code tokensPerResponse} tokens.
     */
    static class LoopingModel implements ChatModel {

        final AtomicInteger requests = new AtomicInteger();
        final int answerAfter;
        final int tokensPerResponse;

        LoopingModel(int answerAfter, int tokensPerResponse) {
            this.answerAfter = answerAfter;
            this.tokensPerResponse = tokensPerResponse;
        }

        static LoopingModel forever(int tokensPerResponse) {
            return new LoopingModel(Integer.MAX_VALUE, tokensPerResponse);
        }

        ChatResponse next() {
            int n = requests.incrementAndGet();
            AiMessage aiMessage = n > answerAfter
                    ? AiMessage.from("done")
                    : AiMessage.from(ToolExecutionRequest.builder()
                            .id("call-" + n)
                            .name("ping")
                            .arguments("{}")
                            .build());
            return ChatResponse.builder()
                    .aiMessage(aiMessage)
                    .metadata(ChatResponseMetadata.builder()
                            .tokenUsage(new TokenUsage(tokensPerResponse - 1, 1))
                            .build())
                    .build();
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            return next();
        }

        @Override
        public CompletableFuture<ChatResponse> doChatAsync(ChatRequest chatRequest) {
            return CompletableFuture.completedFuture(next());
        }

        StreamingChatModel streaming() {
            return new StreamingChatModel() {

                @Override
                public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                    handler.onCompleteResponse(next());
                }
            };
        }
    }

    @Test
    void should_stop_before_the_model_request_over_the_limit() {
        LoopingModel model = LoopingModel.forever(10);
        CountingTool tool = new CountingTool();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(tool)
                .usageLimits(UsageLimits.builder().maxModelRequests(3).build())
                .build();

        assertThatThrownBy(() -> assistant.chat("hi")).isInstanceOfSatisfying(UsageLimitExceededException.class, e -> {
            assertThat(e.limit()).isEqualTo(UsageLimits.Limit.MODEL_REQUESTS);
            assertThat(e.limitValue()).isEqualTo(3);
            assertThat(e.usage().modelRequests()).isEqualTo(3);
            assertThat(e.usage().toolCalls()).isEqualTo(3);
            assertThat(e.usage().totalTokens()).isEqualTo(30);
        });
        assertThat(model.requests).hasValue(3);
        assertThat(tool.calls).hasValue(3);
    }

    @Test
    void should_stop_before_the_tool_call_over_the_limit() {
        LoopingModel model = LoopingModel.forever(10);
        CountingTool tool = new CountingTool();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(tool)
                .usageLimits(UsageLimits.builder().maxToolCalls(2).build())
                .build();

        assertThatThrownBy(() -> assistant.chat("hi")).isInstanceOfSatisfying(UsageLimitExceededException.class, e -> {
            assertThat(e.limit()).isEqualTo(UsageLimits.Limit.TOOL_CALLS);
            assertThat(e.usage().toolCalls()).isEqualTo(2);
            assertThat(e.usage().modelRequests()).isEqualTo(3);
        });
        assertThat(tool.calls).hasValue(2);
    }

    @Test
    void should_stop_once_the_tokens_reach_the_limit_and_report_the_overshoot() {
        LoopingModel model = LoopingModel.forever(10);
        CountingTool tool = new CountingTool();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(tool)
                .usageLimits(UsageLimits.builder().maxTotalTokens(25).build())
                .build();

        // 10, 20 tokens: under the limit; the 3rd response brings it to 30, and the tool call it asks for is not run
        assertThatThrownBy(() -> assistant.chat("hi")).isInstanceOfSatisfying(UsageLimitExceededException.class, e -> {
            assertThat(e.limit()).isEqualTo(UsageLimits.Limit.TOTAL_TOKENS);
            assertThat(e.limitValue()).isEqualTo(25);
            assertThat(e.usage().totalTokens()).isEqualTo(30);
            assertThat(e.usage().tokenUsage().inputTokenCount()).isEqualTo(27);
        });
        assertThat(model.requests).hasValue(3);
        assertThat(tool.calls).hasValue(2);
    }

    @Test
    void should_change_nothing_under_the_limits_and_release_the_budget_at_the_end() {
        LoopingModel model = new LoopingModel(2, 10);
        CountingTool tool = new CountingTool();
        AtomicReference<InvocationContext> invocation = new AtomicReference<>();
        List<Integer> requestsAtCompletion = new ArrayList<>();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(tool)
                .usageLimits(UsageLimits.builder()
                        .maxModelRequests(3)
                        .maxToolCalls(2)
                        .maxTotalTokens(31)
                        .build())
                .registerListener((AiServiceRequestIssuedListener) event -> {
                    invocation.set(event.invocationContext());
                    requestsAtCompletion.add(
                            UsageBudgets.usage(event.invocationContext()).modelRequests());
                })
                .build();

        assertThat(assistant.chat("hi")).isEqualTo("done");
        assertThat(model.requests).hasValue(3);
        assertThat(tool.calls).hasValue(2);
        // counted before each request is issued, once per request
        assertThat(requestsAtCompletion).containsExactly(1, 2, 3);
        assertThat(UsageBudgets.usage(invocation.get())).isNull();
    }

    @Test
    void should_count_the_requests_once_each_as_the_request_events() {
        LoopingModel model = new LoopingModel(4, 10);
        AtomicInteger requestEvents = new AtomicInteger();
        AtomicReference<Integer> countedAtEnd = new AtomicReference<>();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new CountingTool())
                .usageLimits(UsageLimits.builder().maxModelRequests(100).build())
                .registerListener((AiServiceRequestIssuedListener) event -> requestEvents.incrementAndGet())
                .registerListener((AiServiceCompletedListener) event -> countedAtEnd.set(requestEvents.get()))
                .build();

        assistant.chat("hi");

        assertThat(model.requests).hasValue(5);
        assertThat(requestEvents).hasValue(5);
        assertThat(countedAtEnd.get()).isEqualTo(5);
    }

    interface Inner {

        String work(String task);
    }

    static class DelegatingTool {

        final Inner inner;

        DelegatingTool(Inner inner) {
            this.inner = inner;
        }

        @Tool
        String ping() {
            return inner.work("loop");
        }
    }

    @Test
    void should_count_nested_invocations_against_the_enclosing_budget() {
        // the inner AI Service has no limits of its own and loops forever
        LoopingModel innerModel = LoopingModel.forever(10);
        Inner inner = AiServices.builder(Inner.class)
                .chatModel(innerModel)
                .tools(new CountingTool())
                .build();
        LoopingModel outerModel = LoopingModel.forever(10);
        Assistant outer = AiServices.builder(Assistant.class)
                .chatModel(outerModel)
                .tools(new DelegatingTool(inner))
                .usageLimits(UsageLimits.builder().maxModelRequests(4).build())
                .build();

        assertThatThrownBy(() -> outer.chat("hi"))
                .isInstanceOfSatisfying(
                        UsageLimitExceededException.class,
                        e -> assertThat(e.limit()).isEqualTo(UsageLimits.Limit.MODEL_REQUESTS));
        assertThat(outerModel.requests.get() + innerModel.requests.get()).isEqualTo(4);
    }

    @Test
    void should_apply_the_limits_of_a_nested_invocation_as_well() {
        LoopingModel innerModel = LoopingModel.forever(10);
        Inner inner = AiServices.builder(Inner.class)
                .chatModel(innerModel)
                .tools(new CountingTool())
                .usageLimits(UsageLimits.builder().maxModelRequests(2).build())
                .build();
        LoopingModel outerModel = new LoopingModel(1, 10);
        Assistant outer = AiServices.builder(Assistant.class)
                .chatModel(outerModel)
                .tools(new DelegatingTool(inner))
                .usageLimits(UsageLimits.builder().maxModelRequests(100).build())
                .build();

        // the inner limit fails the tool call, which the outer model gets as a tool error, then it answers
        assertThat(outer.chat("hi")).isEqualTo("done");
        assertThat(innerModel.requests).hasValue(2);
    }

    @Test
    void should_fail_the_future_when_a_limit_is_reached() {
        LoopingModel model = LoopingModel.forever(10);
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .tools(new CountingTool())
                .usageLimits(UsageLimits.builder().maxModelRequests(2).build())
                .build();

        CompletableFuture<String> future = assistant.chat("hi");

        assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasRootCauseInstanceOf(UsageLimitExceededException.class);
        assertThat(model.requests).hasValue(2);
    }

    @Test
    void should_send_the_error_to_the_token_stream_when_a_limit_is_reached() throws Exception {
        LoopingModel model = LoopingModel.forever(10);
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model.streaming())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(100))
                .tools(new CountingTool())
                .usageLimits(UsageLimits.builder().maxToolCalls(2).build())
                .build();

        CompletableFuture<Throwable> error = new CompletableFuture<>();
        assistant
                .chat("hi")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(response -> error.complete(null))
                .onError(error::complete)
                .start();

        Throwable throwable = error.get(10, TimeUnit.SECONDS);
        assertThat(throwable).isNotNull();
        UsageLimitExceededException e = throwable instanceof UsageLimitExceededException u
                ? u
                : (UsageLimitExceededException) rootCause(throwable);
        assertThat(e.limit()).isEqualTo(UsageLimits.Limit.TOOL_CALLS);
        assertThat(e.usage().toolCalls()).isEqualTo(2);
    }

    @Test
    void should_reject_limits_that_are_not_positive() {
        assertThatThrownBy(() -> UsageLimits.builder().maxModelRequests(0).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }
}
