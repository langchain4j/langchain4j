package dev.langchain4j.model.embedding;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.MapEntry.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.model.embedding.listener.EmbeddingModelErrorContext;
import dev.langchain4j.model.embedding.listener.EmbeddingModelListener;
import dev.langchain4j.model.embedding.listener.EmbeddingModelRequestContext;
import dev.langchain4j.model.embedding.listener.EmbeddingModelResponseContext;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.test.mock.MockEmbeddingModel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class EmbeddingModelListenerTest {

    static class TestEmbeddingModel implements EmbeddingModel {
        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
            return Response.from(List.of(Embedding.from(List.of(1f, 2f, 3f))));
        }
    }

    static class SuccessfulListener implements EmbeddingModelListener {

        @Override
        public void onRequest(EmbeddingModelRequestContext requestContext) {}

        @Override
        public void onResponse(EmbeddingModelResponseContext responseContext) {}

        @Override
        public void onError(EmbeddingModelErrorContext errorContext) {}
    }

    static class FailingListener implements EmbeddingModelListener {

        @Override
        public void onRequest(EmbeddingModelRequestContext requestContext) {
            throw new RuntimeException("something went wrong in onRequest()");
        }

        @Override
        public void onResponse(EmbeddingModelResponseContext responseContext) {
            throw new RuntimeException("something went wrong in onResponse()");
        }

        @Override
        public void onError(EmbeddingModelErrorContext errorContext) {
            throw new RuntimeException("something went wrong in onError()");
        }
    }

    @Test
    void should_call_listeners_in_order_of_declaration() {
        // given
        EmbeddingModelListener listener1 = spy(new SuccessfulListener());
        EmbeddingModelListener listener2 = spy(new SuccessfulListener());
        EmbeddingModel model = new TestEmbeddingModel().addListeners(List.of(listener1, listener2));

        // when
        model.embedAll(List.of(TextSegment.from("hi")));

        // then
        InOrder inOrder = inOrder(listener1, listener2);
        inOrder.verify(listener1).onRequest(any());
        inOrder.verify(listener2).onRequest(any());
        inOrder.verify(listener1).onResponse(any());
        inOrder.verify(listener2).onResponse(any());
        inOrder.verifyNoMoreInteractions();
        verifyNoMoreInteractions(listener1, listener2);
    }

    @Test
    void should_observe_embed_textSegment_even_if_delegate_overrides_it() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        EmbeddingModel delegate = new TestEmbeddingModel() {
            @Override
            public Response<Embedding> embed(TextSegment textSegment) {
                return Response.from(Embedding.from(List.of(9f)));
            }

            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                return Response.from(List.of(Embedding.from(List.of(1f))));
            }
        };
        EmbeddingModel model = delegate.addListener(listener);

        // when
        Response<Embedding> response = model.embed(TextSegment.from("hi"));

        // then - make sure we delegated to embed(TextSegment), not embedAll(...)
        assertThat(response.content().vector()).containsExactly(9f);
        verify(listener).onRequest(any());
        verify(listener).onResponse(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void should_observe_embed_string_even_if_delegate_overrides_it() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        EmbeddingModel delegate = new TestEmbeddingModel() {
            @Override
            public Response<Embedding> embed(String text) {
                return Response.from(Embedding.from(List.of(7f)));
            }

            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                return Response.from(List.of(Embedding.from(List.of(1f))));
            }
        };
        EmbeddingModel model = delegate.addListener(listener);

        // when
        Response<Embedding> response = model.embed("hi");

        // then - make sure we delegated to embed(String), not embedAll(...)
        assertThat(response.content().vector()).containsExactly(7f);
        verify(listener).onRequest(any());
        verify(listener).onResponse(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void should_ignore_exceptions_thrown_by_listeners() {
        // given
        EmbeddingModelListener failingListener = spy(new FailingListener());
        EmbeddingModelListener successfulListener = spy(new SuccessfulListener());
        EmbeddingModel model = new TestEmbeddingModel().addListeners(List.of(failingListener, successfulListener));

        // when - then
        assertThatNoException().isThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))));

        verify(failingListener).onRequest(any());
        verify(failingListener).onResponse(any());
        verifyNoMoreInteractions(failingListener);

        verify(successfulListener).onRequest(any());
        verify(successfulListener).onResponse(any());
        verifyNoMoreInteractions(successfulListener);
    }

    @Test
    void should_pass_attributes_from_one_listener_to_another() {
        // given
        EmbeddingModelListener listener1 = spy(new EmbeddingModelListener() {
            @Override
            public void onRequest(EmbeddingModelRequestContext requestContext) {
                requestContext.attributes().put("my-attribute", "my-value");
            }
        });
        EmbeddingModelListener listener2 = spy(new EmbeddingModelListener() {
            @Override
            public void onResponse(EmbeddingModelResponseContext responseContext) {
                assertThat(responseContext.attributes()).containsExactly(entry("my-attribute", "my-value"));
            }
        });
        EmbeddingModel model = new TestEmbeddingModel().addListeners(List.of(listener1, listener2));

        // when
        model.embedAll(List.of(TextSegment.from("hi")));

        // then
        verify(listener2).onResponse(any());
    }

    @Test
    void should_call_onError_when_delegate_throws_exception() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        EmbeddingModel failingModel = new TestEmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                throw new RuntimeException("Embedding model failed");
            }
        };
        EmbeddingModel model = failingModel.addListener(listener);

        // when
        assertThatThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Embedding model failed");

        // then
        verify(listener).onRequest(any());
        verify(listener).onError(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void addListener_should_observe_embedAsync_before_dispatch_and_after_completion() {
        // given
        EmbeddingRequest request = EmbeddingRequest.builder().input("hello").build();
        CompletableFuture<EmbeddingResponse> pending = new CompletableFuture<>();
        EmbeddingModel delegate = spy(EmbeddingModel.class);
        doReturn(pending).when(delegate).embedAsync(request);
        EmbeddingModelListener listener = mock(EmbeddingModelListener.class);
        EmbeddingModel model = delegate.addListener(listener);

        // when
        CompletableFuture<EmbeddingResponse> future = model.embedAsync(request);

        // then
        assertThat(future).isNotDone();
        ArgumentCaptor<EmbeddingModelRequestContext> start = ArgumentCaptor.captor();
        InOrder order = inOrder(listener, delegate);
        order.verify(listener).onRequest(start.capture());
        order.verify(delegate).embedAsync(request);
        verifyNoMoreInteractions(listener);
        assertThat(start.getValue().embeddingRequest()).isSameAs(request);
        assertThat(start.getValue().textSegments()).containsExactly(TextSegment.from("hello"));

        // when
        EmbeddingResponse response = EmbeddingResponse.builder()
                .embeddings(List.of(Embedding.from(List.of(1f, 2f))))
                .build();
        pending.complete(response);

        // then
        assertThat(future).isCompletedWithValue(response);
        ArgumentCaptor<EmbeddingModelResponseContext> end = ArgumentCaptor.captor();
        order.verify(listener).onResponse(end.capture());
        verifyNoMoreInteractions(listener);
        assertThat(end.getValue().embeddingResponse()).isSameAs(response);
        assertThat(end.getValue().attributes()).isSameAs(start.getValue().attributes());
        assertThat(end.getValue().response().content()).isEqualTo(response.embeddings());
    }

    @Test
    void addListener_should_preserve_listeners_configured_on_the_model() {
        EmbeddingModelListener configured = mock(EmbeddingModelListener.class);
        EmbeddingModelListener added = mock(EmbeddingModelListener.class);
        EmbeddingModel model =
                MockEmbeddingModel.thatEmbeds(1f, 2f).withListeners(configured).addListener(added);

        var future = model.embedAsync(EmbeddingRequest.builder().input("hello").build());

        assertThat(future).succeedsWithin(5, SECONDS);
        InOrder order = inOrder(added, configured);
        order.verify(added).onRequest(any());
        order.verify(configured).onRequest(any());
        order.verify(configured).onResponse(any());
        order.verify(added).onResponse(any());
        verifyNoMoreInteractions(added, configured);
    }

    @Test
    void addListener_should_forward_image_only_requests_to_embedAsync() {
        EmbeddingRequest request = EmbeddingRequest.builder()
                .input(ImageContent.from("https://example.com/cat.png"))
                .build();
        EmbeddingResponse response = EmbeddingResponse.builder()
                .embeddings(List.of(Embedding.from(List.of(1f, 2f))))
                .build();
        EmbeddingModel delegate = spy(EmbeddingModel.class);
        doReturn(CompletableFuture.completedFuture(response)).when(delegate).embedAsync(request);
        EmbeddingModelListener listener = mock(EmbeddingModelListener.class);

        var future = delegate.addListener(listener).embedAsync(request);

        assertThat(future).isCompletedWithValue(response);
        ArgumentCaptor<EmbeddingModelRequestContext> start = ArgumentCaptor.captor();
        verify(listener).onRequest(start.capture());
        assertThat(start.getValue().embeddingRequest()).isSameAs(request);
        assertThat(start.getValue().textSegments()).isEmpty();
        verify(listener).onResponse(any());
    }

    @Test
    void addListener_should_propagate_cancellation_to_the_underlying_model() {
        EmbeddingRequest request = EmbeddingRequest.builder().input("hello").build();
        CompletableFuture<EmbeddingResponse> pending = new CompletableFuture<>();
        EmbeddingModel delegate = spy(EmbeddingModel.class);
        doReturn(pending).when(delegate).embedAsync(request);
        EmbeddingModelListener listener = mock(EmbeddingModelListener.class);

        var future = delegate.addListener(listener).embedAsync(request);
        future.cancel(true);

        assertThat(pending).isCancelled();
        verify(listener).onRequest(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void addListener_should_report_a_null_future_from_embedAsync_as_a_failure() {
        EmbeddingModel delegate = spy(EmbeddingModel.class);
        doReturn(null).when(delegate).embedAsync(any());
        EmbeddingModelListener listener = mock(EmbeddingModelListener.class);

        var future = delegate.addListener(listener)
                .embedAsync(EmbeddingRequest.builder().input("hi").build());

        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("embedAsync(EmbeddingRequest) returned null");
        verify(listener).onRequest(any());
        verify(listener).onError(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void embedAsync_should_not_report_cancellation_to_listeners() {
        // given: a model whose async call never completes, so we can cancel it while in flight
        CompletableFuture<EmbeddingResponse> pending = new CompletableFuture<>();
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        EmbeddingModel model = new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                throw new UnsupportedOperationException("blocking path not used in this test");
            }

            @Override
            public List<EmbeddingModelListener> listeners() {
                return List.of(listener);
            }

            @Override
            public CompletableFuture<EmbeddingResponse> doEmbedAsync(EmbeddingRequest request) {
                return pending;
            }
        };

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());
        future.cancel(true);

        // then: onRequest fired, but cancellation is a caller action - not reported to listeners as an error
        verify(listener).onRequest(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void embedAsync_should_notify_listeners_on_request_and_error_when_not_supported() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        EmbeddingModel model =
                withoutAsyncSupport(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f).withListeners(listener));

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());

        // then
        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(AsyncNotSupportedException.class);
        ArgumentCaptor<EmbeddingModelErrorContext> errorContext =
                ArgumentCaptor.forClass(EmbeddingModelErrorContext.class);
        InOrder inOrder = inOrder(listener);
        inOrder.verify(listener).onRequest(any());
        inOrder.verify(listener).onError(errorContext.capture());
        verifyNoMoreInteractions(listener);
        assertThat(errorContext.getValue().error()).isInstanceOf(AsyncNotSupportedException.class);
    }

    @Test
    void embedAsync_should_return_failed_future_and_notify_listeners_once_when_doEmbedAsync_returns_null() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        MockEmbeddingModel model = spy(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f).withListeners(listener));
        doReturn(null).when(model).doEmbedAsync(any());

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());

        // then
        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("doEmbedAsync(EmbeddingRequest) returned null");
        InOrder inOrder = inOrder(listener);
        inOrder.verify(listener).onRequest(any());
        inOrder.verify(listener).onError(any());
        verifyNoMoreInteractions(listener);
    }

    @Test
    void embedAsync_without_listeners_should_return_failed_future_when_doEmbedAsync_returns_null() {
        // given
        MockEmbeddingModel model = spy(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f));
        doReturn(null).when(model).doEmbedAsync(any());

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());

        // then
        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("doEmbedAsync(EmbeddingRequest) returned null");
    }

    @Test
    void should_handle_empty_listeners_list() {
        // given
        EmbeddingModel model = new TestEmbeddingModel().addListeners(List.of());

        // when/then
        assertThatNoException().isThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))));
    }

    @Test
    void should_handle_null_listeners_list() {
        // given
        EmbeddingModel model = new TestEmbeddingModel().addListeners(null);

        // when/then
        assertThatNoException().isThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))));
    }

    @Test
    void should_continue_calling_listeners_even_when_some_fail_in_onError() {
        // given
        EmbeddingModelListener failingListener = spy(new FailingListener());
        EmbeddingModelListener successfulListener = spy(new SuccessfulListener());
        EmbeddingModel failingModel = new TestEmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                throw new RuntimeException("Embedding model failed");
            }
        };
        EmbeddingModel model = failingModel.addListeners(List.of(failingListener, successfulListener));

        // when
        assertThatThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))))
                .hasMessage("Embedding model failed");

        // then
        verify(failingListener).onRequest(any());
        verify(failingListener).onError(any());
        verify(successfulListener).onRequest(any());
        verify(successfulListener).onError(any());
        verifyNoMoreInteractions(failingListener, successfulListener);
    }

    @Test
    void should_maintain_attributes_across_request_and_error() {
        // given
        EmbeddingModelListener listener1 = spy(new EmbeddingModelListener() {
            @Override
            public void onRequest(EmbeddingModelRequestContext requestContext) {
                requestContext.attributes().put("test-key", "test-value");
            }
        });
        EmbeddingModelListener listener2 = spy(new EmbeddingModelListener() {
            @Override
            public void onError(EmbeddingModelErrorContext errorContext) {
                assertThat(errorContext.attributes()).containsExactly(entry("test-key", "test-value"));
            }
        });
        EmbeddingModel failingModel = new TestEmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
                throw new RuntimeException("Test error");
            }
        };
        EmbeddingModel model = failingModel.addListeners(List.of(listener1, listener2));

        // when
        assertThatThrownBy(() -> model.embedAll(List.of(TextSegment.from("hi"))))
                .hasMessage("Test error");

        // then
        verify(listener2).onError(any());
    }

    @Test
    void wrapper_delegates_capability_and_description_methods() {
        EmbeddingModel delegate = new TestEmbeddingModel() {
            @Override
            public java.util.Set<dev.langchain4j.data.message.ContentType> supportedContentTypes() {
                return java.util.Set.of(
                        dev.langchain4j.data.message.ContentType.TEXT, dev.langchain4j.data.message.ContentType.IMAGE);
            }

            @Override
            public java.util.Set<dev.langchain4j.model.embedding.request.EmbeddingParameter<?>> supportedParameters() {
                return java.util.Set.of(dev.langchain4j.model.embedding.request.EmbeddingRequestParameters.DIMENSIONS);
            }

            @Override
            public dev.langchain4j.model.ModelProvider provider() {
                return dev.langchain4j.model.ModelProvider.COHERE;
            }

            @Override
            public String modelName() {
                return "multimodal-model";
            }

            @Override
            public int dimension() {
                return 42;
            }
        };

        EmbeddingModel wrapper = delegate.addListener(new SuccessfulListener());

        // the wrapper must report the delegate's capabilities, not the interface defaults
        assertThat(wrapper.supportedContentTypes())
                .containsExactlyInAnyOrder(
                        dev.langchain4j.data.message.ContentType.TEXT, dev.langchain4j.data.message.ContentType.IMAGE);
        assertThat(wrapper.supportedParameters())
                .containsExactly(dev.langchain4j.model.embedding.request.EmbeddingRequestParameters.DIMENSIONS);
        assertThat(wrapper.provider()).isEqualTo(dev.langchain4j.model.ModelProvider.COHERE);
        assertThat(wrapper.modelName()).isEqualTo("multimodal-model");
        assertThat(wrapper.dimension()).isEqualTo(42);
    }

    @Test
    void embedAsync_should_return_failed_future_and_notify_listeners_once_when_doEmbedAsync_throws_an_error() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        MockEmbeddingModel model = spy(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f).withListeners(listener));
        NoClassDefFoundError error = new NoClassDefFoundError("MissingOptionalDependency");
        doThrow(error).when(model).doEmbedAsync(any());

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());

        // then
        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isSameAs(error);
        ArgumentCaptor<EmbeddingModelErrorContext> errorContext =
                ArgumentCaptor.forClass(EmbeddingModelErrorContext.class);
        InOrder inOrder = inOrder(listener);
        inOrder.verify(listener).onRequest(any());
        inOrder.verify(listener).onError(errorContext.capture());
        verifyNoMoreInteractions(listener);
        assertThat(errorContext.getValue().error()).isSameAs(error);
    }

    @Test
    void embedAsync_should_return_failed_future_without_calling_the_model_when_a_listener_on_request_throws_an_error() {
        // given
        EmbeddingModelListener listener = spy(new SuccessfulListener());
        NoClassDefFoundError error = new NoClassDefFoundError("MissingOptionalDependency");
        doThrow(error).when(listener).onRequest(any());
        MockEmbeddingModel model = spy(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f).withListeners(listener));

        // when
        CompletableFuture<EmbeddingResponse> future =
                model.embedAsync(EmbeddingRequest.builder().input("hi").build());

        // then
        assertThat(future)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isSameAs(error);
        verify(model, never()).doEmbedAsync(any());
    }

    private static MockEmbeddingModel withoutAsyncSupport(MockEmbeddingModel model) {
        MockEmbeddingModel withoutAsync = spy(model); // an embedding model without asynchronous support
        doAnswer(invocation -> AsyncNotSupported.failedFuture(MockEmbeddingModel.class, "doEmbedAsync"))
                .when(withoutAsync)
                .doEmbedAsync(any());
        return withoutAsync;
    }

    @Test
    void embedAsync_should_return_a_failed_future_for_a_null_request_without_notifying_listeners() {
        EmbeddingModelListener listener = mock(EmbeddingModelListener.class);
        MockEmbeddingModel model = MockEmbeddingModel.thatEmbeds(1f, 2f).withListeners(listener);

        CompletableFuture<EmbeddingResponse> future = model.embedAsync(null);

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage("request cannot be null");
        verifyNoInteractions(listener);
        assertThat(model.requests()).isEmpty();
    }
}
