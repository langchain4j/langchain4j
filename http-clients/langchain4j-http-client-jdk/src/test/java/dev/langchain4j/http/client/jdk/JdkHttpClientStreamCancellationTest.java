package dev.langchain4j.http.client.jdk;

import static dev.langchain4j.http.client.HttpMethod.GET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import java.net.http.HttpClient.Version;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JdkHttpClientStreamCancellationTest {

    /**
     * The JDK client creates the response body when the response head arrives, and only then completes the future
     * of {@code sendAsync}. A cancellation in between completes the future first, so the response never reaches
     * it. Its body must be cancelled all the same: {@code HttpClient.close()} waits for as long as a body is
     * neither read nor cancelled.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_cancel_the_body_of_a_response_that_the_cancellation_kept_from_the_future(boolean backpressure) {
        AtomicBoolean bodyCancelled = new AtomicBoolean();
        java.net.http.HttpClient delegate = mock(java.net.http.HttpClient.class);
        when(delegate.sendAsync(any(), any())).thenAnswer(invocation -> {
            BodyHandler<?> bodyHandler = invocation.getArgument(1);
            BodySubscriber<?> bodySubscriber = bodyHandler.apply(responseHead());
            bodySubscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {}

                @Override
                public void cancel() {
                    bodyCancelled.set(true);
                }
            });
            return new CompletableFuture<>(); // the response is still on its way to the future
        });
        java.net.http.HttpClient.Builder delegateBuilder = mock(java.net.http.HttpClient.Builder.class);
        when(delegateBuilder.build()).thenReturn(delegate);
        JdkHttpClient client = JdkHttpClient.builder()
                .httpClientBuilder(delegateBuilder)
                .streamingBackpressure(backpressure)
                .build();
        HttpRequest request =
                HttpRequest.builder().method(GET).url("http://localhost/stream").build();

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        client.stream(request, new DefaultServerSentEventParser()).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(1);
            }

            @Override
            public void onNext(HttpStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });
        subscription.get().cancel();

        assertThat(bodyCancelled).isTrue();
    }

    private static ResponseInfo responseHead() {
        return new ResponseInfo() {
            @Override
            public int statusCode() {
                return 200;
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(Map.<String, List<String>>of(), (name, value) -> true);
            }

            @Override
            public Version version() {
                return Version.HTTP_1_1;
            }
        };
    }
}
