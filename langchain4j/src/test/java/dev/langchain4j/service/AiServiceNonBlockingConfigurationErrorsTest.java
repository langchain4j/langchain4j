package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A configuration error of an asynchronous or reactive AI Service method is reported through the returned future or
 * publisher, like any other failure: the method call does not throw it.
 */
class AiServiceNonBlockingConfigurationErrorsTest {

    interface AsyncAssistant {

        CompletableFuture<String> chat(String first, String second);
    }

    interface ReactiveAssistant {

        Flow.Publisher<String> chat(String first, String second);

        Flow.Publisher<Integer> numbers(String message);
    }

    @Test
    void should_fail_the_future_when_a_parameter_is_not_annotated() {
        MockChatModel model = MockChatModel.thatResponds("unused");
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .build();

        CompletableFuture<String> future = assistant.chat("Hello", "World");

        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalConfigurationException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_fail_the_publisher_when_a_parameter_is_not_annotated() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .build();

        Flow.Publisher<String> publisher = assistant.chat("Hello", "World");

        List<Throwable> errors = new CopyOnWriteArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
            }

            @Override
            public void onComplete() {}
        });

        assertThat(errors).singleElement().isInstanceOf(IllegalConfigurationException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_when_a_publisher_has_an_unsupported_element_type() {
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds("unused"))
                .build();

        // no publisher of Integer can be built, so there is nothing to fail through
        assertThatThrownBy(() -> assistant.numbers("Hello")).isInstanceOf(IllegalConfigurationException.class);
    }
}
