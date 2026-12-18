package dev.langchain4j.guardrail;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OutputGuardrailExecutorChatRequestTest {

    static final ChatResponse GOOD = ChatResponse.builder().aiMessage(AiMessage.from("good")).build();
    static final ChatRequest FIRST_REQUEST =
            ChatRequest.builder().messages(UserMessage.from("Hi")).build();

    // a ChatExecutor that does not override exchange(...), like the ones of other frameworks
    static class CustomExecutor implements ChatExecutor {

        @Override
        public ChatResponse execute() {
            return GOOD;
        }

        @Override
        public ChatResponse execute(List<ChatMessage> chatMessages) {
            return GOOD;
        }

        @Override
        public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> chatMessages) {
            return CompletableFuture.completedFuture(GOOD);
        }
    }

    static class RecordingGuardrail implements OutputGuardrail {

        final List<ChatRequest> chatRequests = new ArrayList<>();

        @Override
        public OutputGuardrailResult validate(OutputGuardrailRequest request) {
            chatRequests.add(request.chatRequest());
            return request.responseFromLLM().aiMessage().text().startsWith("BAD")
                    ? reprompt("bad", "Answer better")
                    : success();
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    }

    static OutputGuardrailRequest request() {
        return request(new CustomExecutor());
    }

    private static OutputGuardrailRequest request(ChatExecutor executor) {
        return OutputGuardrailRequest.builder()
                .responseFromLLM(ChatResponse.builder()
                        .aiMessage(AiMessage.from("BAD answer"))
                        .build())
                .chatExecutor(executor)
                .requestParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(InvocationContext.builder()
                                .interfaceName("SomeInterface")
                                .methodName("someMethod")
                                .build())
                        .build())
                .chatRequest(FIRST_REQUEST)
                .build();
    }

    @Test
    void reprompted_response_of_executor_without_known_request_should_have_no_chat_request() {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        OutputGuardrailExecutor.builder().guardrails(guardrail).build().execute(request());

        assertThat(guardrail.chatRequests).isEqualTo(Arrays.asList(FIRST_REQUEST, null));
    }

    @Test
    void reprompted_response_of_executor_without_known_request_should_have_no_chat_request_async() throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        OutputGuardrailExecutor.builder()
                .guardrails(guardrail)
                .build()
                .executeAsync(request())
                .get(10, SECONDS);

        assertThat(guardrail.chatRequests).isEqualTo(Arrays.asList(FIRST_REQUEST, null));
    }

    @Test
    void synchronous_validation_resumes_only_after_the_async_reprompt_finishes() {
        var pending = new CompletableFuture<ChatResponse>();
        var executor = new CustomExecutor() {
            @Override
            public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> messages) {
                assertThat(messages).containsExactly(UserMessage.from("Answer better"));
                return pending;
            }
        };
        var guardrail = new RecordingGuardrail() {
            @Override
            public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
                throw new AssertionError("TokenStream must call validate");
            }
        };
        var input = request(executor);
        var result = OutputGuardrailExecutor.builder()
                .guardrails(guardrail)
                .build()
                .executeWithAsyncReprompts(input);

        assertThat(result).isNotDone();
        assertThat(guardrail.chatRequests).containsExactly(FIRST_REQUEST);
        pending.complete(GOOD);

        assertThat(result)
                .succeedsWithin(Duration.ofSeconds(1))
                .satisfies(validated -> assertThat(validated.<ChatResponse>response(input))
                        .returns(GOOD.aiMessage(), ChatResponse::aiMessage));
        assertThat(guardrail.chatRequests).containsExactly(FIRST_REQUEST, null);
    }

    @Test
    void canceling_validation_cancels_the_pending_reprompt_and_skips_revalidation() {
        var pending = new CompletableFuture<ChatResponse>();
        var executor = new CustomExecutor() {
            @Override
            public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> messages) {
                return pending;
            }
        };
        var guardrail = new RecordingGuardrail();
        var validation = OutputGuardrailExecutor.builder()
                .guardrails(guardrail)
                .build()
                .executeWithAsyncReprompts(request(executor));

        validation.cancel(false);

        assertThat(pending).isCancelled();
        assertThat(pending.complete(GOOD)).isFalse();
        assertThat(guardrail.chatRequests).containsExactly(FIRST_REQUEST);
    }

    @Test
    void canceling_during_revalidation_prevents_another_model_call() {
        var pending = new CompletableFuture<ChatResponse>();
        var executor = new CustomExecutor() {
            private int modelCalls;

            @Override
            public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> messages) {
                modelCalls++;
                return pending;
            }
        };
        var guardrail = new OutputGuardrail() {
            private CompletableFuture<OutputGuardrailResult> validation;

            @Override
            public OutputGuardrailResult validate(OutputGuardrailRequest request) {
                if (validation != null) {
                    validation.cancel(false);
                }
                return reprompt("bad", "Answer better");
            }
        };
        var config = OutputGuardrailsConfig.builder()
                // Leave one more attempt available when the guardrail cancels during the second validation.
                .maxRetries(3)
                .build();
        guardrail.validation = OutputGuardrailExecutor.builder()
                .config(config)
                .guardrails(guardrail)
                .build()
                .executeWithAsyncReprompts(request(executor));

        pending.complete(GOOD);

        assertThat(guardrail.validation).isCancelled();
        assertThat(executor.modelCalls).isOne();
    }

    @Test
    void an_already_failed_reprompt_reports_the_original_failure() {
        var failure = new IllegalStateException("model failed");
        var executor = new CustomExecutor() {
            @Override
            public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> messages) {
                return CompletableFuture.failedFuture(failure);
            }
        };
        var reported = new AtomicReference<Throwable>();

        OutputGuardrailExecutor.builder()
                .guardrails(new RecordingGuardrail())
                .build()
                .executeWithAsyncReprompts(request(executor))
                .whenComplete((result, error) -> reported.set(error));

        assertThat(reported).hasValue(failure);
    }

    @Test
    void executeAsync_should_return_failed_future_for_null_request() {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        CompletableFuture<OutputGuardrailResult> future =
                OutputGuardrailExecutor.builder().guardrails(guardrail).build().executeAsync(null);

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
        assertThat(guardrail.chatRequests).isEmpty();
    }
}
