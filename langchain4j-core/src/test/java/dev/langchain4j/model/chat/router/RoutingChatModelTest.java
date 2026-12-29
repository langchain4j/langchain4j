package dev.langchain4j.model.chat.router;

import static dev.langchain4j.model.chat.Capability.RESPONSE_FORMAT_JSON_SCHEMA;
import static dev.langchain4j.model.chat.router.RouterTestModels.withoutAsyncSupport;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockDecisionModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RoutingChatModelTest {

    final MockChatModel small =
            MockChatModel.thatResponds("answer from small").withSupportedCapabilities(RESPONSE_FORMAT_JSON_SCHEMA);
    final MockChatModel large = MockChatModel.thatResponds("answer from large");

    static ChatModelRouter nonBlocking(ChatModelRouter router) {
        return new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                return router.route(request);
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return CompletableFuture.completedFuture(route(request));
            }
        };
    }

    static ChatModelRouter byLength() {
        return request -> {
            ChatMessage last = request.chatRequest()
                    .messages()
                    .get(request.chatRequest().messages().size() - 1);
            return ChatModelRoutingResult.route(
                    last instanceof UserMessage userMessage
                                    && userMessage.singleText().length() > 20
                            ? "complex"
                            : "simple");
        };
    }

    RoutingChatModel routingModel(ChatModelRouter router) {
        return RoutingChatModel.builder()
                .route("simple", "Short questions", small)
                .route("complex", "Everything else", large)
                .router(router)
                .defaultRoute("complex")
                .build();
    }

    @Test
    void should_route_requests() {

        ChatModel chatModel = routingModel(byLength());

        assertThat(chatModel.chat("Hi!")).isEqualTo("answer from small");
        assertThat(chatModel.chat("Please analyze the attached quarterly report"))
                .isEqualTo("answer from large");
        assertThat(small.requests()).hasSize(1);
        assertThat(large.requests()).hasSize(1);
    }

    @Test
    void should_pass_routes_to_router() {

        List<ChatModelRoute> seen = new ArrayList<>();
        ChatModel chatModel = routingModel(request -> {
            seen.addAll(request.routes());
            return ChatModelRoutingResult.route("simple");
        });

        chatModel.chat("Hi!");

        assertThat(seen)
                .containsExactly(
                        new ChatModelRoute("simple", "Short questions"),
                        new ChatModelRoute("complex", "Everything else"));
    }

    @Test
    void should_use_default_route_when_router_does_not_select_one() {

        assertThat(routingModel(request -> ChatModelRoutingResult.defaultRoute())
                        .chat("Hi!"))
                .isEqualTo("answer from large");
    }

    @Test
    void should_fail_when_router_returns_null() {

        assertThatThrownBy(() -> routingModel(request -> null).chat("Hi!"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChatModelRoutingResult.defaultRoute()");
    }

    @Test
    void should_pass_several_descriptions_of_a_route_to_the_router() {

        List<ChatModelRoute> seen = new ArrayList<>();
        ChatModel chatModel = RoutingChatModel.builder()
                .route("simple", "Short questions", small)
                .route("complex", List.of("Code", "Law"), large)
                .router(request -> {
                    seen.addAll(request.routes());
                    return ChatModelRoutingResult.route("complex");
                })
                .defaultRoute("simple")
                .build();

        chatModel.chat("Review this NDA");

        assertThat(seen)
                .containsExactly(
                        new ChatModelRoute("simple", "Short questions"),
                        new ChatModelRoute("complex", List.of("Code", "Law")));
        assertThat(seen.get(1).descriptions()).containsExactly("Code", "Law");
    }

    @Test
    void routing_result_should_reject_blank_route_name() {

        assertThatThrownBy(() -> ChatModelRoutingResult.route(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("routeName");
        assertThat(ChatModelRoutingResult.defaultRoute().isDefaultRoute()).isTrue();
        assertThat(ChatModelRoutingResult.route("simple")).isEqualTo(ChatModelRoutingResult.route("simple"));
    }

    @Test
    void should_fail_when_router_selects_unknown_route() {

        assertThatThrownBy(() -> routingModel(request -> ChatModelRoutingResult.route("medium"))
                        .chat("Hi!"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown route 'medium'");
    }

    @Test
    void should_invoke_listeners_of_selected_model() {

        List<ChatRequest> observed = new ArrayList<>();
        small.withListeners(new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext requestContext) {
                observed.add(requestContext.chatRequest());
            }
        });

        routingModel(byLength()).chat("Hi!");

        assertThat(observed).hasSize(1);
    }

    @Test
    void should_keep_tool_calling_loop_on_the_same_model() {

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("1")
                .name("weather")
                .arguments("{}")
                .build();
        MockChatModel small = MockChatModel.thatResponds(AiMessage.from(toolCall), AiMessage.from("It is sunny"));
        List<String> routed = new ArrayList<>();
        ChatModel chatModel = RoutingChatModel.builder()
                .route("simple", small)
                .route("complex", large)
                .router(request -> {
                    routed.add("asked");
                    return ChatModelRoutingResult.route(routed.size() == 1 ? "simple" : "complex");
                })
                .defaultRoute("complex")
                .build();

        UserMessage userMessage = UserMessage.from("Weather?");
        AiMessage toolCallMessage = chatModel
                .chat(ChatRequest.builder().messages(userMessage).build())
                .aiMessage();
        // the route is stored in the message, so it survives a round trip through a persistent chat memory
        assertThat(toolCallMessage.attributes()).containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "simple");
        toolCallMessage = (AiMessage)
                ChatMessageDeserializer.messageFromJson(ChatMessageSerializer.messageToJson(toolCallMessage));
        ChatResponse response = chatModel.chat(ChatRequest.builder()
                .messages(userMessage, toolCallMessage, ToolExecutionResultMessage.from(toolCall, "sunny"))
                .build());

        assertThat(response.aiMessage().text()).isEqualTo("It is sunny");
        assertThat(routed).hasSize(1);
        assertThat(small.requests()).hasSize(2);
        assertThat(large.requests()).isEmpty();
    }

    @Test
    void should_record_route_in_listener_attributes_and_response() {

        List<Object> routes = new ArrayList<>();
        small.withListeners(new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext requestContext) {
                routes.add(requestContext.attributes().get(RoutingChatModel.ROUTE_ATTRIBUTE));
                routes.add(requestContext.attributes().get("tenant"));
            }
        });

        ChatResponse response = routingModel(byLength())
                .chat(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build(),
                        ChatRequestOptions.builder()
                                .addListenerAttribute("tenant", "acme")
                                .build());

        assertThat(routes).containsExactly("simple", "acme");
        assertThat(response.aiMessage().attributes()).containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "simple");
    }

    @Test
    void should_pass_options_to_router() {

        List<ChatRequestOptions> options = new ArrayList<>();
        ChatModel chatModel = routingModel(request -> {
            options.add(request.options());
            return ChatModelRoutingResult.route("simple");
        });

        chatModel.chat(
                ChatRequest.builder().messages(UserMessage.from("Hi!")).build(),
                ChatRequestOptions.builder()
                        .addListenerAttribute("tenant", "acme")
                        .build());

        assertThat(options)
                .singleElement()
                .satisfies(option -> assertThat(option.listenerAttributes()).containsEntry("tenant", "acme"));
    }

    @Test
    void should_ask_router_again_when_tool_calling_message_has_no_route() {

        ToolExecutionRequest toolCall = ToolExecutionRequest.builder()
                .id("1")
                .name("weather")
                .arguments("{}")
                .build();
        List<String> routed = new ArrayList<>();
        ChatModel chatModel = routingModel(request -> {
            routed.add("asked");
            return ChatModelRoutingResult.route("complex");
        });

        chatModel.chat(ChatRequest.builder()
                .messages(
                        UserMessage.from("Weather?"),
                        AiMessage.from(toolCall),
                        ToolExecutionResultMessage.from(toolCall, "sunny"))
                .build());

        assertThat(routed).hasSize(1);
        assertThat(large.requests()).hasSize(1);
    }

    static ToolExecutionRequest toolCall() {
        return ToolExecutionRequest.builder()
                .id("1")
                .name("weather")
                .arguments("{}")
                .build();
    }

    static AiMessage toolCallFrom(String route) {
        return AiMessage.builder()
                .toolExecutionRequests(List.of(toolCall()))
                .attributes(Map.of(RoutingChatModel.ROUTE_ATTRIBUTE, route))
                .build();
    }

    @Test
    void should_ask_router_again_when_stored_route_is_no_longer_configured() {

        List<String> routed = new ArrayList<>();
        ChatModel chatModel = routingModel(request -> {
            routed.add("asked");
            return ChatModelRoutingResult.route("complex");
        });

        chatModel.chat(ChatRequest.builder()
                .messages(
                        UserMessage.from("Weather?"),
                        toolCallFrom("removed-route"),
                        ToolExecutionResultMessage.from(toolCall(), "sunny"))
                .build());

        assertThat(routed).hasSize(1);
        assertThat(large.requests()).hasSize(1);
    }

    @Test
    void should_record_route_in_async_response() {

        ChatResponse response = routingModel(nonBlocking(byLength()))
                .chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .join();

        assertThat(response.aiMessage().attributes()).containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "simple");
    }

    @Test
    void should_fail_async_call_when_router_cannot_route_without_blocking() {

        ChatModel chatModel = routingModel(request -> ChatModelRoutingResult.route("simple"));

        assertThat(chatModel.chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(AsyncNotSupportedException.class)
                .withMessageContaining("routeAsync() is not implemented by")
                .withMessageContaining("CompletableFuture.completedFuture(route(request))");
        assertThat(small.requests()).isEmpty();
    }

    @Test
    void should_return_failed_future_when_async_chat_request_is_null() {

        ChatModel chatModel = routingModel(nonBlocking(byLength()));

        assertThat(chatModel.chatAsync((ChatRequest) null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
        assertThat(small.requests()).isEmpty();
        assertThat(large.requests()).isEmpty();
    }

    @Test
    void should_return_failed_future_when_routed_model_returns_null() {

        MockChatModel modelReturningNull = spy(MockChatModel.thatResponds("unused"));
        doReturn(null).when(modelReturningNull).chatAsync(any(ChatRequest.class), any(ChatRequestOptions.class));
        ChatModel chatModel = RoutingChatModel.builder()
                .route("simple", "Short questions", modelReturningNull)
                .route("complex", "Everything else", large)
                .router(nonBlocking(byLength()))
                .defaultRoute("complex")
                .build();

        assertThat(chatModel.chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".chatAsync(ChatRequest, ChatRequestOptions) returned null");
    }

    @Test
    void should_validate_routes_with_router_when_created() {

        ChatModelRouter router = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                return ChatModelRoutingResult.route("simple");
            }

            @Override
            public void validate(List<ChatModelRoute> routes) {
                throw new IllegalArgumentException(
                        "Routes " + routes.stream().map(ChatModelRoute::name).toList());
            }
        };

        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .route("simple", small)
                        .route("complex", large)
                        .router(router)
                        .defaultRoute("complex")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Routes [simple, complex]");
    }

    @Test
    void should_expose_routes() {

        RoutingChatModel chatModel = routingModel(byLength());

        assertThat(chatModel.routes())
                .containsExactly(
                        new ChatModelRoute("simple", "Short questions"),
                        new ChatModelRoute("complex", "Everything else"));
        assertThat(chatModel.defaultRoute()).isEqualTo("complex");
    }

    @Test
    void should_route_asynchronously() {

        ChatModel chatModel = routingModel(nonBlocking(byLength()));

        ChatResponse response = chatModel
                .chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .join();

        assertThat(response.aiMessage().text()).isEqualTo("answer from small");
    }

    @Test
    void should_support_capabilities_of_any_route() {

        assertThat(routingModel(byLength()).supportedCapabilities()).containsExactly(RESPONSE_FORMAT_JSON_SCHEMA);
        assertThat(RoutingChatModel.builder()
                        .route("complex", large)
                        .router(request -> ChatModelRoutingResult.route("complex"))
                        .defaultRoute("complex")
                        .build()
                        .supportedCapabilities())
                .isEmpty();
    }

    static ChatRequest jsonSchemaRequest(String userMessage) {
        return ChatRequest.builder()
                .messages(UserMessage.from(userMessage))
                .responseFormat(ResponseFormat.builder()
                        .type(ResponseFormatType.JSON)
                        .jsonSchema(JsonSchema.builder()
                                .name("Person")
                                .rootElement(JsonObjectSchema.builder()
                                        .addStringProperty("name")
                                        .build())
                                .build())
                        .build())
                .build();
    }

    @Test
    void should_route_requests_needing_a_capability_only_to_routes_supporting_it() {

        List<ChatModelRoute> seen = new ArrayList<>();
        ChatModel chatModel = routingModel(request -> {
            seen.addAll(request.routes());
            return ChatModelRoutingResult.route(request.routes().get(0).name());
        });

        ChatResponse response = chatModel.chat(jsonSchemaRequest("Please analyze the attached quarterly report"));

        assertThat(response.aiMessage().text()).isEqualTo("answer from small");
        assertThat(seen).containsExactly(new ChatModelRoute("simple", "Short questions"));
    }

    @Test
    void should_fail_when_selected_route_does_not_support_the_needed_capability() {

        assertThatThrownBy(() -> routingModel(request -> ChatModelRoutingResult.route("complex"))
                        .chat(jsonSchemaRequest("Hi!")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Route 'complex' does not support");
    }

    @Test
    void should_route_requests_needing_a_capability_to_all_routes_when_no_route_declares_it() {

        List<ChatModelRoute> seen = new ArrayList<>();
        ChatModel chatModel = RoutingChatModel.builder()
                .route("simple", "Short questions", MockChatModel.thatResponds("answer from small"))
                .route("complex", "Everything else", large)
                .router(request -> {
                    seen.addAll(request.routes());
                    return ChatModelRoutingResult.route("complex");
                })
                .defaultRoute("simple")
                .build();

        ChatResponse response = chatModel.chat(jsonSchemaRequest("Hi!"));

        assertThat(response.aiMessage().text()).isEqualTo("answer from large");
        assertThat(seen).extracting(ChatModelRoute::name).containsExactly("simple", "complex");
    }

    @Test
    void should_use_first_capable_route_when_default_route_does_not_support_needed_capability() {

        ChatResponse response =
                routingModel(request -> ChatModelRoutingResult.defaultRoute()).chat(jsonSchemaRequest("Hi!"));

        assertThat(response.aiMessage().text()).isEqualTo("answer from small");
    }

    @Test
    void should_fail_async_call_when_decision_model_does_not_support_async() {

        DecisionModel decisionModel = withoutAsyncSupport(MockDecisionModel.thatAnswers(
                Map.of("route", ChoiceAnswer.builder().value("simple").build())));
        ChatModel chatModel = routingModel(new DecisionModelChatModelRouter(decisionModel));

        assertThat(chatModel.chatAsync(ChatRequest.builder()
                        .messages(UserMessage.from("Please analyze the attached quarterly report"))
                        .build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(AsyncNotSupportedException.class);
        assertThat(small.requests()).isEmpty();
        assertThat(large.requests()).isEmpty();
    }

    @Test
    void should_cancel_routing_when_async_call_is_cancelled() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        ChatModelRouter asyncRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                throw new AssertionError("must not block");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return route;
            }
        };

        routingModel(asyncRouter)
                .chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .cancel(true);

        assertThat(route).isCancelled();
        assertThat(small.requests()).isEmpty();
        assertThat(large.requests()).isEmpty();
    }

    @Test
    void should_route_asynchronously_with_async_router() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        ChatModelRouter asyncRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                throw new AssertionError("must not block");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return route;
            }
        };

        CompletableFuture<ChatResponse> response = routingModel(asyncRouter)
                .chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build());

        assertThat(response).isNotDone();
        route.complete(ChatModelRoutingResult.route("complex"));
        assertThat(response.join().aiMessage().text()).isEqualTo("answer from large");
    }

    @Test
    void should_fail_async_call_when_routing_fails() {

        CompletableFuture<ChatResponse> response = routingModel(
                        nonBlocking(request -> ChatModelRoutingResult.route("medium")))
                .chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("Hi!")).build());

        assertThat(response)
                .failsWithin(java.time.Duration.ofSeconds(1))
                .withThrowableOfType(java.util.concurrent.ExecutionException.class)
                .withCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_validate_configuration() {

        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .route("simple", small)
                        .route("simple", large)
                        .router(request -> ChatModelRoutingResult.route("simple"))
                        .defaultRoute("simple")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than one route named 'simple'");
        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .route("simple", small)
                        .router(request -> ChatModelRoutingResult.route("simple"))
                        .defaultRoute("complex")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("default route 'complex'");
        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .route("simple", small)
                        .router(request -> ChatModelRoutingResult.route("simple"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("defaultRoute");
        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .route("simple", small)
                        .defaultRoute("simple")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("router");
        assertThatThrownBy(() -> RoutingChatModel.builder()
                        .router(request -> ChatModelRoutingResult.route("x"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("routes");
    }

    // streaming

    final MockStreamingChatModel smallStreaming =
            MockStreamingChatModel.thatResponds(AiMessage.from("answer from small"));
    final MockStreamingChatModel largeStreaming =
            MockStreamingChatModel.thatResponds(AiMessage.from("answer from large"));

    RoutingStreamingChatModel routingStreamingModel(ChatModelRouter router) {
        return RoutingStreamingChatModel.builder()
                .route("simple", "Short questions", smallStreaming)
                .route("complex", "Everything else", largeStreaming)
                .router(router)
                .defaultRoute("complex")
                .build();
    }

    @Test
    void should_route_streaming_requests() {

        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();

        routingStreamingModel(byLength()).chat("Hi!", handler);

        ChatResponse response = handler.get();
        assertThat(response.aiMessage().text()).isEqualTo("answer from small");
        assertThat(response.aiMessage().attributes()).containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "simple");
        assertThat(largeStreaming.requests()).isEmpty();
    }

    @Test
    void should_record_route_and_keep_tool_calling_loop_when_streaming() {

        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        RoutingStreamingChatModel model = routingStreamingModel(request -> ChatModelRoutingResult.route("complex"));

        model.chat(
                ChatRequest.builder()
                        .messages(
                                UserMessage.from("Weather?"),
                                toolCallFrom("simple"),
                                ToolExecutionResultMessage.from(toolCall(), "sunny"))
                        .build(),
                handler);

        assertThat(handler.get().aiMessage().attributes()).containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "simple");
        assertThat(smallStreaming.requests()).hasSize(1);
        assertThat(largeStreaming.requests()).isEmpty();
    }

    @Test
    void should_report_routing_errors_to_streaming_handler() {

        List<Throwable> errors = new ArrayList<>();

        routingStreamingModel(request -> ChatModelRoutingResult.route("medium"))
                .chat("Hi!", new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable error) {
                        errors.add(error);
                    }
                });

        assertThat(errors).singleElement().isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_route_streaming_requests_with_handler_without_async_routing() {

        ChatModelRouter blockingRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                return ChatModelRoutingResult.route("complex");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                throw new AssertionError("streaming to a handler must route on the calling thread");
            }
        };
        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();

        routingStreamingModel(blockingRouter).chat("Hi!", handler);

        assertThat(handler.get().aiMessage().text()).isEqualTo("answer from large");
    }

    @Test
    void should_fail_reactive_stream_when_router_cannot_route_without_blocking() {

        List<Throwable> errors = new ArrayList<>();

        routingStreamingModel(request -> ChatModelRoutingResult.route("simple"))
                .chat(ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ChatModelStreamingEvent item) {}

                    @Override
                    public void onError(Throwable throwable) {
                        errors.add(throwable);
                    }

                    @Override
                    public void onComplete() {}
                });

        assertThat(errors).singleElement().isInstanceOf(AsyncNotSupportedException.class);
        assertThat(smallStreaming.requests()).isEmpty();
    }

    @Test
    void should_pass_demand_to_selected_model_after_async_routing() throws Exception {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        ChatModelRouter asyncRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                throw new AssertionError("must not block");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return route;
            }
        };
        List<ChatModelStreamingEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Thread> streamingThread = new CompletableFuture<>();

        routingStreamingModel(asyncRouter)
                .chat(ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(1);
                    }

                    @Override
                    public void onNext(ChatModelStreamingEvent item) {
                        events.add(item);
                        streamingThread.complete(Thread.currentThread());
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        throw new AssertionError(throwable);
                    }

                    @Override
                    public void onComplete() {}
                });

        assertThat(events).isEmpty();
        route.complete(ChatModelRoutingResult.route("simple"));

        // the mock produces all events on its own thread, but delivers only the requested one
        Thread thread = streamingThread.get(5, SECONDS);
        thread.join(SECONDS.toMillis(5));
        assertThat(thread.isAlive()).isFalse();
        assertThat(events).singleElement().isInstanceOf(PartialResponse.class);
    }

    @Test
    void should_serialize_pending_demand_with_concurrent_requests() throws Exception {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        CountDownLatch firstRequestStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstRequest = new CountDownLatch(1);
        AtomicBoolean firstRequestReleased = new AtomicBoolean();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<Long> requests = new CopyOnWriteArrayList<>();
        Flow.Subscription upstream = mock(Flow.Subscription.class);
        doAnswer(invocation -> {
                    long n = invocation.getArgument(0);
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        requests.add(n);
                        if (n == 1) {
                            firstRequestStarted.countDown();
                            firstRequestReleased.set(releaseFirstRequest.await(5, SECONDS));
                        }
                    } finally {
                        active.decrementAndGet();
                    }
                    return null;
                })
                .when(upstream)
                .request(anyLong());
        Flow.Subscription downstream = subscribe(route, subscriber -> subscriber.onSubscribe(upstream));
        downstream.request(1);

        CompletableFuture<Void> routing =
                CompletableFuture.runAsync(() -> route.complete(ChatModelRoutingResult.route("simple")));
        try {
            assertThat(firstRequestStarted.await(5, SECONDS)).isTrue();
            downstream.request(2);
        } finally {
            releaseFirstRequest.countDown();
        }
        routing.get(5, SECONDS);

        assertThat(firstRequestReleased)
                .as("first request released before timeout")
                .isTrue();
        assertThat(peak).hasValue(1);
        assertThat(requests).containsExactly(1L, 2L);
    }

    @Test
    void should_forward_accumulated_demand_once_and_pass_subsequent_requests_to_upstream() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        Flow.Subscription upstream = mock(Flow.Subscription.class);
        Flow.Subscription downstream = subscribe(route, subscriber -> subscriber.onSubscribe(upstream));

        downstream.request(2);
        downstream.request(3);
        verifyNoInteractions(upstream);
        route.complete(ChatModelRoutingResult.route("simple"));
        verify(upstream).request(5);

        downstream.request(7);
        downstream.request(0);
        verify(upstream).request(7);
        verify(upstream).request(0);
        verifyNoMoreInteractions(upstream);
    }

    @Test
    void should_saturate_pending_demand_on_overflow() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        Flow.Subscription upstream = mock(Flow.Subscription.class);
        Flow.Subscription downstream = subscribe(route, subscriber -> subscriber.onSubscribe(upstream));

        downstream.request(Long.MAX_VALUE - 1);
        downstream.request(2);
        route.complete(ChatModelRoutingResult.route("simple"));

        verify(upstream).request(Long.MAX_VALUE);
        verifyNoMoreInteractions(upstream);
    }

    @Test
    void should_defer_reentrant_cancellation_until_the_upstream_request_returns() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        Flow.Subscription upstream = mock(Flow.Subscription.class);
        Flow.Subscription downstream = subscribe(route, subscriber -> subscriber.onSubscribe(upstream));
        List<String> calls = new ArrayList<>();
        doAnswer(invocation -> {
                    downstream.request(2);
                    downstream.cancel();
                    calls.add("request returned");
                    return null;
                })
                .when(upstream)
                .request(1);
        doAnswer(invocation -> {
                    calls.add("cancel");
                    return null;
                })
                .when(upstream)
                .cancel();

        downstream.request(1);
        route.complete(ChatModelRoutingResult.route("simple"));
        downstream.request(3);

        assertThat(calls).containsExactly("request returned", "cancel");
        verify(upstream).request(1);
        verify(upstream).cancel();
        verifyNoMoreInteractions(upstream);
    }

    @Test
    void should_cancel_a_late_upstream_subscription_without_forwarding_demand() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        AtomicReference<Flow.Subscriber<? super ChatModelStreamingEvent>> selected = new AtomicReference<>();
        Flow.Subscription downstream = subscribe(route, selected::set);
        downstream.request(1);
        route.complete(ChatModelRoutingResult.route("simple"));

        downstream.cancel();
        Flow.Subscription upstream = mock(Flow.Subscription.class);
        selected.get().onSubscribe(upstream);

        verify(upstream).cancel();
        verifyNoMoreInteractions(upstream);
    }

    private static Flow.Subscription subscribe(
            CompletableFuture<ChatModelRoutingResult> route, Flow.Publisher<ChatModelStreamingEvent> publisher) {
        ChatModelRouter router = mock(ChatModelRouter.class);
        doReturn(route).when(router).routeAsync(any());
        StreamingChatModel selected = mock(StreamingChatModel.class);
        doReturn(publisher).when(selected).chat(any(ChatRequest.class));
        Flow.Subscriber<ChatModelStreamingEvent> subscriber = mock();

        RoutingStreamingChatModel.builder()
                .route("simple", selected)
                .router(router)
                .defaultRoute("simple")
                .build()
                .chat(ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .subscribe(subscriber);

        ArgumentCaptor<Flow.Subscription> subscription = ArgumentCaptor.forClass(Flow.Subscription.class);
        verify(subscriber).onSubscribe(subscription.capture());
        return subscription.getValue();
    }

    @Test
    void should_report_a_null_streaming_request_to_the_handler_instead_of_throwing() {

        List<Throwable> errors = new ArrayList<>();

        routingStreamingModel(byLength())
                .chat((ChatRequest) null, ChatRequestOptions.EMPTY, new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable error) {
                        errors.add(error);
                    }
                });

        assertThat(errors)
                .singleElement()
                .isInstanceOf(IllegalArgumentException.class)
                .hasFieldOrPropertyWithValue("message", "request cannot be null");
        assertThat(smallStreaming.requests()).isEmpty();
        assertThat(largeStreaming.requests()).isEmpty();
    }

    @Test
    void should_report_an_error_thrown_by_the_streaming_router_to_the_handler() {

        Error failure = new NoClassDefFoundError("com/example/Missing");
        List<Throwable> errors = new ArrayList<>();

        routingStreamingModel(request -> {
                    throw failure;
                })
                .chat("Hi!", new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable error) {
                        errors.add(error);
                    }
                });

        assertThat(errors).containsExactly(failure);
    }

    @Test
    void should_still_reject_a_null_streaming_handler() {

        assertThatThrownBy(() -> routingStreamingModel(byLength()).chat("Hi!", (StreamingChatResponseHandler) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("handler cannot be null");
    }

    @Test
    void should_signal_a_null_reactive_streaming_request_to_the_subscriber_instead_of_throwing() {

        List<Object> signals = new ArrayList<>();

        routingStreamingModel(byLength())
                .chat((ChatRequest) null)
                .subscribe(new Flow.Subscriber<ChatModelStreamingEvent>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        signals.add("onSubscribe");
                    }

                    @Override
                    public void onNext(ChatModelStreamingEvent item) {
                        signals.add(item);
                    }

                    @Override
                    public void onError(Throwable error) {
                        signals.add(error);
                    }

                    @Override
                    public void onComplete() {
                        signals.add("onComplete");
                    }
                });

        assertThat(signals).hasSize(2);
        assertThat(signals.get(0)).isEqualTo("onSubscribe");
        assertThat((Throwable) signals.get(1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void should_throw_what_the_streaming_handler_on_error_throws_without_reporting_it_twice() {

        MockStreamingChatModel failing = spy(MockStreamingChatModel.thatResponds("Hi"));
        doAnswer(invocation -> {
                    // a model that reports the failure on the calling thread, before chat(...) returns
                    invocation
                            .getArgument(1, StreamingChatResponseHandler.class)
                            .onError(new IllegalArgumentException("unsupported parameter"));
                    return null;
                })
                .when(failing)
                .doChat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        RuntimeException onErrorFailure = new IllegalStateException("onError failed");
        List<Throwable> errors = new ArrayList<>();
        StreamingChatResponseHandler handler = new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {
                errors.add(error);
                throw onErrorFailure;
            }
        };
        RoutingStreamingChatModel model = RoutingStreamingChatModel.builder()
                .route("only", failing)
                .router(request -> ChatModelRoutingResult.route("only"))
                .defaultRoute("only")
                .build();

        assertThatThrownBy(() -> model.chat("Hi!", handler)).isSameAs(onErrorFailure);
        assertThat(errors).singleElement().isInstanceOf(IllegalArgumentException.class);

        errors.clear();
        assertThatThrownBy(() -> routingStreamingModel(request -> ChatModelRoutingResult.route("medium"))
                        .chat("Hi!", handler))
                .isSameAs(onErrorFailure);
        assertThat(errors).singleElement().isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_throw_what_the_streaming_handler_on_error_throws_even_when_the_selected_model_catches_it() {

        IllegalArgumentException failure = new IllegalArgumentException("unsupported parameter");
        ChatModelListener listener = mock(ChatModelListener.class);
        MockStreamingChatModel selected =
                spy(MockStreamingChatModel.thatResponds("Hi").withListeners(listener));
        AtomicReference<Throwable> reachedTheModel = new AtomicReference<>();
        doAnswer(invocation -> {
                    // like a provider: it reports the failure on the calling thread and catches what onError throws
                    StreamingChatResponseHandler handler = invocation.getArgument(1);
                    try {
                        handler.onError(failure);
                    } catch (Exception e) {
                        reachedTheModel.set(e);
                    }
                    return null;
                })
                .when(selected)
                .doChat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        RuntimeException onErrorFailure = new IllegalStateException("onError failed");
        List<Throwable> errors = new ArrayList<>();
        StreamingChatResponseHandler handler = new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {
                errors.add(error);
                throw onErrorFailure;
            }
        };
        RoutingStreamingChatModel model = RoutingStreamingChatModel.builder()
                .route("only", selected)
                .router(request -> ChatModelRoutingResult.route("only"))
                .defaultRoute("only")
                .build();

        assertThatThrownBy(() -> model.chat("Hi!", handler)).isSameAs(onErrorFailure);

        assertThat(reachedTheModel.get()).isNull();
        assertThat(errors).containsExactly(failure);
        verify(listener).onError(any());
    }

    @Test
    void should_only_log_what_the_streaming_handler_on_error_throws_on_another_thread() throws Exception {

        MockStreamingChatModel selected = spy(MockStreamingChatModel.thatResponds("Hi"));
        AtomicReference<StreamingChatResponseHandler> selectedModelHandler = new AtomicReference<>();
        doAnswer(invocation -> {
                    // a model that reports the failure later, on its own thread
                    selectedModelHandler.set(invocation.getArgument(2));
                    return null;
                })
                .when(selected)
                .chat(any(ChatRequest.class), any(ChatRequestOptions.class), any(StreamingChatResponseHandler.class));
        RoutingStreamingChatModel model = RoutingStreamingChatModel.builder()
                .route("only", selected)
                .router(request -> ChatModelRoutingResult.route("only"))
                .defaultRoute("only")
                .build();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        StreamingChatResponseHandler handler = new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {}

            @Override
            public void onError(Throwable error) {
                errors.add(error);
                throw new IllegalStateException("onError failed");
            }
        };
        model.chat("Hi!", handler);
        RuntimeException failure = new IllegalStateException("connection reset");
        AtomicReference<Throwable> reachedTheModel = new AtomicReference<>();

        Thread thread = new Thread(() -> {
            try {
                selectedModelHandler.get().onError(failure);
            } catch (Throwable e) {
                reachedTheModel.set(e);
            }
        });
        thread.start();
        thread.join(5_000);

        assertThat(reachedTheModel.get()).isNull();
        assertThat(errors).containsExactly(failure);
    }

    @Test
    void should_report_error_of_selected_streaming_model_to_handler() throws Exception {

        StreamingChatModel failing =
                MockStreamingChatModel.thatFails(new IllegalArgumentException("unsupported parameter"));
        CompletableFuture<Thread> errorThread = new CompletableFuture<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        RoutingStreamingChatModel.builder()
                .route("only", failing)
                .router(request -> ChatModelRoutingResult.route("only"))
                .defaultRoute("only")
                .build()
                .chat("Hi!", new StreamingChatResponseHandler() {
                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {}

                    @Override
                    public void onError(Throwable throwable) {
                        errors.add(throwable);
                        errorThread.complete(Thread.currentThread());
                    }
                });

        // once the streaming thread has ended, every callback it would make has run
        assertThat(errorThread).succeedsWithin(Duration.ofSeconds(5));
        errorThread.join().join(5_000);
        assertThat(errors).singleElement().isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_signal_error_on_non_positive_demand_before_routing() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        ChatModelRouter asyncRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                throw new AssertionError("must not block");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return route;
            }
        };
        List<Throwable> errors = new ArrayList<>();

        routingStreamingModel(asyncRouter)
                .chat(ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(0);
                    }

                    @Override
                    public void onNext(ChatModelStreamingEvent item) {}

                    @Override
                    public void onError(Throwable throwable) {
                        errors.add(throwable);
                    }

                    @Override
                    public void onComplete() {}
                });
        route.complete(ChatModelRoutingResult.route("simple"));

        assertThat(errors).singleElement().isInstanceOf(IllegalArgumentException.class);
        assertThat(smallStreaming.requests()).isEmpty();
    }

    @Test
    void should_cancel_routing_and_not_call_model_when_cancelled_before_routing() {

        CompletableFuture<ChatModelRoutingResult> route = new CompletableFuture<>();
        ChatModelRouter asyncRouter = new ChatModelRouter() {
            @Override
            public ChatModelRoutingResult route(ChatModelRoutingRequest request) {
                throw new AssertionError("must not block");
            }

            @Override
            public CompletableFuture<ChatModelRoutingResult> routeAsync(ChatModelRoutingRequest request) {
                return route;
            }
        };

        routingStreamingModel(asyncRouter)
                .chat(ChatRequest.builder().messages(UserMessage.from("Hi!")).build())
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(1);
                        subscription.cancel();
                    }

                    @Override
                    public void onNext(ChatModelStreamingEvent item) {}

                    @Override
                    public void onError(Throwable throwable) {}

                    @Override
                    public void onComplete() {}
                });

        assertThat(route).isCancelled();
        assertThat(smallStreaming.requests()).isEmpty();
    }

    @Test
    void should_route_reactive_streaming_requests_on_subscription() {

        List<String> routed = new ArrayList<>();
        Flow.Publisher<ChatModelStreamingEvent> publisher = routingStreamingModel(nonBlocking(request -> {
                    routed.add("asked");
                    return ChatModelRoutingResult.route("complex");
                }))
                .chat(ChatRequest.builder()
                        .messages(UserMessage.from("Please analyze the attached quarterly report"))
                        .build());

        assertThat(routed).isEmpty();

        List<ChatModelStreamingEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ChatModelStreamingEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });

        assertThat(done).succeedsWithin(Duration.ofSeconds(5));
        assertThat(routed).hasSize(1);
        assertThat(events).last().isInstanceOf(CompleteResponse.class);
        assertThat(((CompleteResponse) events.get(events.size() - 1))
                        .chatResponse()
                        .aiMessage()
                        .attributes())
                .containsEntry(RoutingChatModel.ROUTE_ATTRIBUTE, "complex");
        assertThat(largeStreaming.requests()).hasSize(1);
    }
}
