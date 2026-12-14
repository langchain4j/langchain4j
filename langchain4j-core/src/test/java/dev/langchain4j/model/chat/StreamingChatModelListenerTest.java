package dev.langchain4j.model.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelPartialResponseContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class StreamingChatModelListenerTest {

    static class TestStreamingChatModel implements StreamingChatModel {

        private final List<ChatModelListener> listeners;
        private final boolean shouldFail;
        private final Consumer<StreamingChatResponseHandler> streamAction;

        TestStreamingChatModel(List<ChatModelListener> listeners) {
            this(listeners, false, null);
        }

        TestStreamingChatModel(List<ChatModelListener> listeners, boolean shouldFail) {
            this(listeners, shouldFail, null);
        }

        TestStreamingChatModel(List<ChatModelListener> listeners, Consumer<StreamingChatResponseHandler> streamAction) {
            this(listeners, false, streamAction);
        }

        TestStreamingChatModel(
                List<ChatModelListener> listeners,
                boolean shouldFail,
                Consumer<StreamingChatResponseHandler> streamAction) {
            this.listeners = listeners;
            this.shouldFail = shouldFail;
            this.streamAction = streamAction;
        }

        @Override
        public List<ChatModelListener> listeners() {
            return listeners;
        }

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            if (shouldFail) {
                handler.onError(new RuntimeException("streaming fail"));
            } else {
                if (streamAction != null) {
                    streamAction.accept(handler);
                }
                handler.onCompleteResponse(
                        ChatResponse.builder().aiMessage(AiMessage.from("hi")).build());
            }
        }
    }

    @Test
    void should_propagate_options_attributes_to_listener_on_request_and_response() throws Exception {

        // given
        CompletableFuture<Boolean> verified = new CompletableFuture<>();
        ChatModelListener listener = spy(new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext ctx) {
                assertThat(ctx.attributes()).containsEntry("tenantId", "acme-co");
            }

            @Override
            public void onResponse(ChatModelResponseContext ctx) {
                assertThat(ctx.attributes()).containsEntry("tenantId", "acme-co");
                verified.complete(true);
            }
        });
        TestStreamingChatModel model = new TestStreamingChatModel(List.of(listener));
        ChatRequestOptions options = ChatRequestOptions.builder()
                .addListenerAttribute("tenantId", "acme-co")
                .build();

        // when
        model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build(),
                options,
                new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable error) {}
                });

        // then
        assertThat(verified.get(5, TimeUnit.SECONDS)).isTrue();
        verify(listener).onRequest(any());
        verify(listener).onResponse(any());
    }

    @Test
    void should_propagate_options_attributes_to_listener_on_error() throws Exception {

        // given
        CompletableFuture<Boolean> verified = new CompletableFuture<>();
        ChatModelListener listener = spy(new ChatModelListener() {
            @Override
            public void onError(ChatModelErrorContext ctx) {
                assertThat(ctx.attributes()).containsEntry("key", "value");
                verified.complete(true);
            }
        });
        TestStreamingChatModel model = new TestStreamingChatModel(List.of(listener), true);
        ChatRequestOptions options = ChatRequestOptions.builder()
                .addListenerAttribute("key", "value")
                .build();

        // when
        model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build(),
                options,
                new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable error) {}
                });

        // then
        assertThat(verified.get(5, TimeUnit.SECONDS)).isTrue();
        verify(listener).onError(any());
    }

    @Test
    void should_handle_null_options() {

        // given
        TestStreamingChatModel model = new TestStreamingChatModel(List.of());

        // when/then
        assertThatNoException()
                .isThrownBy(() -> model.chat(
                        ChatRequest.builder().messages(UserMessage.from("hi")).build(),
                        null,
                        new StreamingChatResponseHandler() {
                            @Override
                            public void onCompleteResponse(ChatResponse completeResponse) {}

                            @Override
                            public void onError(Throwable error) {}
                        }));
    }

    @Test
    void should_notify_listener_once_on_first_text_chunk() throws Exception {

        // given
        List<ChatModelPartialResponseContext> contexts = new ArrayList<>();
        CompletableFuture<Void> completed = new CompletableFuture<>();
        ChatModelListener listener = spy(new ChatModelListener() {
            @Override
            public void onFirstPartialResponse(ChatModelPartialResponseContext ctx) {
                contexts.add(ctx);
            }
        });
        MockStreamingChatModel model =
                MockStreamingChatModel.thatStreams("Hel", "lo").withListeners(listener);
        ChatRequestOptions options = ChatRequestOptions.builder()
                .addListenerAttribute("tenantId", "acme-co")
                .build();

        // when
        model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build(),
                options,
                new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {
                        completed.complete(null);
                    }

                    @Override
                    public void onError(Throwable error) {
                        completed.completeExceptionally(error);
                    }
                });

        // then
        completed.get(5, TimeUnit.SECONDS);
        verify(listener, times(1)).onFirstPartialResponse(any());
        assertThat(contexts).hasSize(1);
        assertThat(contexts.get(0).attributes()).containsEntry("tenantId", "acme-co");
        assertThat(contexts.get(0).chatRequest().messages()).containsExactly(UserMessage.from("hi"));
        verify(listener).onRequest(any());
        verify(listener).onResponse(any());
    }

    @Test
    void should_not_notify_listener_when_stream_is_empty() throws Exception {

        // given
        CompletableFuture<Void> completed = new CompletableFuture<>();
        ChatModelListener listener = spy(new ChatModelListener() {});
        MockStreamingChatModel model = MockStreamingChatModel.thatStreams().withListeners(listener);

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                completed.complete(null);
            }

            @Override
            public void onError(Throwable error) {
                completed.completeExceptionally(error);
            }
        });

        // then
        completed.get(5, TimeUnit.SECONDS);
        verify(listener, never()).onFirstPartialResponse(any());
        verify(listener).onResponse(any());
    }

    @Test
    void should_notify_on_first_thinking_chunk() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        TestStreamingChatModel model = new TestStreamingChatModel(List.of(listener), handler -> {
            handler.onPartialThinking(new PartialThinking("hmm"));
            handler.onPartialResponse("hi");
        });

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {}
        });

        // then
        verify(listener, times(1)).onFirstPartialResponse(any());
    }

    @Test
    void should_notify_on_first_partial_tool_call() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        TestStreamingChatModel model = new TestStreamingChatModel(List.of(listener), handler -> {
            handler.onPartialToolCall(PartialToolCall.builder()
                    .index(0)
                    .id("call_1")
                    .name("get_weather")
                    .partialArguments("{\"city\"")
                    .build());
            handler.onCompleteToolCall(new CompleteToolCall(
                    0,
                    ToolExecutionRequest.builder()
                            .id("call_1")
                            .name("get_weather")
                            .arguments("{\"city\":\"Munich\"}")
                            .build()));
        });

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {}
        });

        // then
        verify(listener, times(1)).onFirstPartialResponse(any());
    }

    @Test
    void should_not_notify_on_complete_tool_call_only() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        TestStreamingChatModel model = new TestStreamingChatModel(
                List.of(listener),
                handler -> handler.onCompleteToolCall(new CompleteToolCall(
                        0,
                        ToolExecutionRequest.builder()
                                .id("call_1")
                                .name("get_weather")
                                .arguments("{\"city\":\"Munich\"}")
                                .build())));

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {}
        });

        // then
        verify(listener, never()).onFirstPartialResponse(any());
        verify(listener).onResponse(any());
    }

    @Test
    void should_ignore_empty_string_chunk_and_notify_on_first_non_empty_chunk() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        TestStreamingChatModel model = new TestStreamingChatModel(List.of(listener), handler -> {
            handler.onPartialResponse("");
            handler.onPartialResponse("hi");
        });

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {}
        });

        // then
        verify(listener, times(1)).onFirstPartialResponse(any());
    }

    @Test
    void should_not_notify_on_empty_string_chunk_only() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        TestStreamingChatModel model =
                new TestStreamingChatModel(List.of(listener), handler -> handler.onPartialResponse(""));

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {}
        });

        // then
        verify(listener, never()).onFirstPartialResponse(any());
    }

    @Test
    void should_not_notify_when_subscription_cancelled_before_first_chunk_delivered() {

        // given
        ChatModelListener listener = spy(new ChatModelListener() {});
        MockStreamingChatModel model = MockStreamingChatModel.thatStreams("hi").withListeners(listener);
        Publisher<ChatModelStreamingEvent> publisher = model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        // when: subscribe without requesting, so the first chunk stays buffered, then cancel
        publisher.subscribe(new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription subscription) {
                subscription.cancel();
            }

            @Override
            public void onNext(ChatModelStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });

        // then
        verify(listener, never()).onFirstPartialResponse(any());
    }

    @Test
    void should_notify_once_per_subscription_on_publisher() throws Exception {

        // given
        AtomicInteger firstChunkCount = new AtomicInteger();
        ChatModelListener listener = spy(new ChatModelListener() {
            @Override
            public void onFirstPartialResponse(ChatModelPartialResponseContext ctx) {
                firstChunkCount.incrementAndGet();
            }
        });
        MockStreamingChatModel model =
                MockStreamingChatModel.thatStreams("Hel", "lo").thenRepeats().withListeners(listener);
        Publisher<ChatModelStreamingEvent> publisher = model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());
        CountDownLatch completed = new CountDownLatch(2);

        // when
        for (int i = 0; i < 2; i++) {
            publisher.subscribe(new Subscriber<>() {
                @Override
                public void onSubscribe(Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ChatModelStreamingEvent event) {}

                @Override
                public void onError(Throwable throwable) {
                    completed.countDown();
                }

                @Override
                public void onComplete() {
                    completed.countDown();
                }
            });
        }

        // then
        assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(firstChunkCount.get()).isEqualTo(2);
        verify(listener, times(2)).onFirstPartialResponse(any());
    }

    @Test
    void should_not_break_streaming_when_first_chunk_listener_throws() throws Exception {

        // given
        CompletableFuture<Void> completed = new CompletableFuture<>();
        ChatModelListener listener = spy(new ChatModelListener() {
            @Override
            public void onFirstPartialResponse(ChatModelPartialResponseContext ctx) {
                throw new RuntimeException("listener boom");
            }
        });
        TestStreamingChatModel model =
                new TestStreamingChatModel(List.of(listener), handler -> handler.onPartialResponse("hi"));

        // when
        model.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build(), new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                completed.complete(null);
            }

            @Override
            public void onError(Throwable error) {
                completed.completeExceptionally(error);
            }
        });

        // then
        completed.get(5, TimeUnit.SECONDS);
        verify(listener, times(1)).onFirstPartialResponse(any());
        verify(listener).onResponse(any());
    }
}
