package dev.langchain4j.guardrail;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class OutputGuardrailPreviousAttemptsTest {

    static ChatResponse response(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }

    // returns the given answers one after the other on each retry or reprompt
    static class ScriptedExecutor implements ChatExecutor {

        final Deque<String> answers;

        ScriptedExecutor(String... answers) {
            this.answers = new ArrayDeque<>(List.of(answers));
        }

        @Override
        public ChatResponse execute() {
            return response(answers.pop());
        }

        @Override
        public ChatResponse execute(List<ChatMessage> chatMessages) {
            return response(answers.pop());
        }

        @Override
        public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> chatMessages) {
            return CompletableFuture.completedFuture(response(answers.pop()));
        }
    }

    // reprompts (or retries) every answer that starts with "BAD", and records what it saw
    static class RecordingGuardrail implements OutputGuardrail {

        final boolean retry;
        final List<Integer> attempts = new ArrayList<>();
        final List<List<String>> previousTexts = new ArrayList<>();
        final List<List<String>> previousMessages = new ArrayList<>();

        RecordingGuardrail(boolean retry) {
            this.retry = retry;
        }

        @Override
        public OutputGuardrailResult validate(OutputGuardrailRequest request) {
            attempts.add(request.attempt());
            previousTexts.add(request.previousAttempts().stream()
                    .map(a -> a.responseFromLLM().aiMessage().text())
                    .toList());
            previousMessages.add(request.previousAttempts().stream()
                    .map(a -> a.result().failures().get(0).message())
                    .toList());
            String text = request.responseFromLLM().aiMessage().text();
            if (!text.startsWith("BAD")) {
                return success();
            }
            return retry ? retry("bad " + text) : reprompt("bad " + text, "Answer better");
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    }

    static OutputGuardrailRequest request(ChatExecutor executor) {
        return OutputGuardrailRequest.builder()
                .responseFromLLM(response("BAD 1"))
                .chatExecutor(executor)
                .requestParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(InvocationContext.builder()
                                .interfaceName("SomeInterface")
                                .methodName("someMethod")
                                .build())
                        .build())
                .build();
    }

    static OutputGuardrailExecutor executor(OutputGuardrail guardrail, int maxRetries) {
        return OutputGuardrailExecutor.builder()
                .config(OutputGuardrailsConfig.builder().maxRetries(maxRetries).build())
                .guardrails(guardrail)
                .build();
    }

    @Test
    void first_response_should_have_no_previous_attempts() {

        OutputGuardrailRequest request = request(new ScriptedExecutor());

        assertThat(request.previousAttempts()).isEmpty();
        assertThat(request.attempt()).isEqualTo(1);
    }

    @Test
    void reprompted_responses_should_see_earlier_attempts() {

        RecordingGuardrail guardrail = new RecordingGuardrail(false);

        executor(guardrail, 3).execute(request(new ScriptedExecutor("BAD 2", "good 3")));

        assertThat(guardrail.attempts).containsExactly(1, 2, 3);
        assertThat(guardrail.previousTexts).containsExactly(List.of(), List.of("BAD 1"), List.of("BAD 1", "BAD 2"));
        assertThat(guardrail.previousMessages)
                .containsExactly(List.of(), List.of("bad BAD 1"), List.of("bad BAD 1", "bad BAD 2"));
    }

    @Test
    void reprompted_responses_should_see_earlier_attempts_async() throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail(false);

        executor(guardrail, 3)
                .executeAsync(request(new ScriptedExecutor("BAD 2", "good 3")))
                .get(10, SECONDS);

        assertThat(guardrail.attempts).containsExactly(1, 2, 3);
        assertThat(guardrail.previousTexts).containsExactly(List.of(), List.of("BAD 1"), List.of("BAD 1", "BAD 2"));
        assertThat(guardrail.previousMessages)
                .containsExactly(List.of(), List.of("bad BAD 1"), List.of("bad BAD 1", "bad BAD 2"));
    }

    @Test
    void retried_responses_should_see_earlier_attempts() {

        RecordingGuardrail guardrail = new RecordingGuardrail(true);

        executor(guardrail, 3).execute(request(new ScriptedExecutor("BAD 2", "good 3")));

        assertThat(guardrail.attempts).containsExactly(1, 2, 3);
        assertThat(guardrail.previousTexts).containsExactly(List.of(), List.of("BAD 1"), List.of("BAD 1", "BAD 2"));
    }

    @Test
    void retried_responses_should_see_earlier_attempts_async() throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail(true);

        executor(guardrail, 3)
                .executeAsync(request(new ScriptedExecutor("BAD 2", "good 3")))
                .get(10, SECONDS);

        assertThat(guardrail.attempts).containsExactly(1, 2, 3);
        assertThat(guardrail.previousTexts).containsExactly(List.of(), List.of("BAD 1"), List.of("BAD 1", "BAD 2"));
    }

    @Test
    void guardrail_can_fail_a_reprompted_response_that_changed_other_values() {

        // a guardrail that only accepts a reprompted answer that kept the first answer's prefix
        OutputGuardrail driftGuardrail = new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(OutputGuardrailRequest request) {
                String text = request.responseFromLLM().aiMessage().text();
                if (request.attempt() == 1) {
                    return reprompt("missing unit", "Add the unit");
                }
                String first = request.previousAttempts()
                        .get(0)
                        .responseFromLLM()
                        .aiMessage()
                        .text();
                return text.startsWith(first) ? success() : fatal("reprompt changed the value");
            }
        };

        assertThat(executor(driftGuardrail, 3)
                        .execute(OutputGuardrailRequest.builder()
                                .responseFromLLM(response("42"))
                                .chatExecutor(new ScriptedExecutor("42 USD"))
                                .requestParams(request(new ScriptedExecutor()).requestParams())
                                .build())
                        .isSuccess())
                .isTrue();

        assertThatThrownBy(() -> executor(driftGuardrail, 3)
                        .execute(OutputGuardrailRequest.builder()
                                .responseFromLLM(response("42"))
                                .chatExecutor(new ScriptedExecutor("43 USD"))
                                .requestParams(request(new ScriptedExecutor()).requestParams())
                                .build()))
                .isInstanceOf(OutputGuardrailException.class)
                .hasMessageContaining("reprompt changed the value");
    }

    @Test
    void previous_attempts_should_be_copied_and_unmodifiable() {

        List<OutputGuardrailAttempt> attempts = new ArrayList<>();
        attempts.add(new OutputGuardrailAttempt(response("BAD 0"), OutputGuardrailResult.success()));

        OutputGuardrailRequest request = OutputGuardrailRequest.builder()
                .responseFromLLM(response("next"))
                .chatExecutor(new ScriptedExecutor())
                .requestParams(request(new ScriptedExecutor()).requestParams())
                .previousAttempts(attempts)
                .build();
        attempts.clear();

        assertThat(request.previousAttempts()).hasSize(1);
        assertThat(request.attempt()).isEqualTo(2);
        assertThatThrownBy(() -> request.previousAttempts().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void withText_should_keep_previous_attempts() {

        OutputGuardrailRequest request = OutputGuardrailRequest.builder()
                .responseFromLLM(response("next"))
                .chatExecutor(new ScriptedExecutor())
                .requestParams(request(new ScriptedExecutor()).requestParams())
                .previousAttempts(
                        List.of(new OutputGuardrailAttempt(response("BAD 0"), OutputGuardrailResult.success())))
                .build();

        assertThat(request.withText("rewritten").previousAttempts()).isEqualTo(request.previousAttempts());
        assertThat(request.withText("rewritten").attempt()).isEqualTo(2);
    }
}
