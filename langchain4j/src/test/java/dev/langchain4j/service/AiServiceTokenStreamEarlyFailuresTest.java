package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailException;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A failure that happens when a {@link TokenStream} method of an AI Service is called, before the stream starts, is
 * passed to {@link TokenStream#onError} when the stream is started: the method call does not throw it.
 */
class AiServiceTokenStreamEarlyFailuresTest {

    interface Assistant {

        TokenStream chat(String message);
    }

    interface AssistantWithTwoMessages {

        TokenStream chat(String first, String second);
    }

    static class RejectingInputGuardrail implements InputGuardrail {

        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return failure("not allowed");
        }
    }

    private final MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final List<AiServiceErrorEvent> errorEvents = new CopyOnWriteArrayList<>();

    @Test
    void should_pass_a_failed_input_guardrail_to_on_error() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .build();

        TokenStream tokenStream = assistant.chat("Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors)
                .singleElement()
                .isInstanceOf(InputGuardrailException.class)
                .satisfies(error -> assertThat(error.getMessage()).contains("not allowed"));
        assertThat(errorEvents).hasSize(1);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_a_failed_content_retriever_to_on_error() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .contentRetriever(query -> {
                    throw new IllegalStateException("the vector store is down");
                })
                .build();

        TokenStream tokenStream = assistant.chat("Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessage("the vector store is down"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_a_configuration_error_of_the_method_to_on_error() {
        AssistantWithTwoMessages assistant = AiServices.builder(AssistantWithTwoMessages.class)
                .streamingChatModel(model)
                .build();

        TokenStream tokenStream = assistant.chat("Hello", "World");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors).singleElement().isInstanceOf(IllegalConfigurationException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_a_failure_from_before_the_stream_from_start_when_errors_are_ignored() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).ignoreErrors();

        assertThatThrownBy(tokenStream::start).isInstanceOf(InputGuardrailException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_log_and_not_throw_when_the_error_handler_throws_for_a_failure_of_start() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatRequestTransformer(chatRequest -> {
                    throw new IllegalStateException("transformer failed");
                })
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).onError(error -> {
            errors.add(error);
            throw new IllegalStateException("the error handler failed");
        });

        assertThatCode(tokenStream::start).doesNotThrowAnyException();
        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessage("transformer failed"));
    }

    @Test
    void should_still_throw_from_start_when_the_handlers_are_set_in_a_wrong_way() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .build();

        // neither onError nor ignoreErrors
        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {});

        assertThatThrownBy(tokenStream::start).isExactlyInstanceOf(IllegalConfigurationException.class);
        assertThat(model.requests()).isEmpty();
    }
}
