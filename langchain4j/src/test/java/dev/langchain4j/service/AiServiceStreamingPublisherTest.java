package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.RawStreamingEvent;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.AiServiceStartedListener;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.rag.AugmentationRequest;
import dev.langchain4j.rag.AugmentationResult;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServiceStreamingEvent.AfterToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.BeforeToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.IntermediateResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.PartialResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.RawEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.RetrievedContentsEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AiServiceStreamingPublisherTest {

    interface StringStreamer {
        Flow.Publisher<String> chat(String message);
    }

    interface EventStreamer {
        Flow.Publisher<AiServiceStreamingEvent> chat(String message);
    }

    interface BoxStringStreamer {
        ReactiveBox<String> chat(String message);
    }

    interface BoxEventStreamer {
        ReactiveBox<AiServiceStreamingEvent> chat(String message);
    }

    static class Tools {

        @Tool
        String currentTemperature(String city) {
            return "42";
        }
    }

    static class MultipleTools {

        final List<String> invoked = new CopyOnWriteArrayList<>();

        @Tool
        String currentTemperature(String city) {
            invoked.add("currentTemperature");
            return "42";
        }

        @Tool
        String currentHumidity(String city) {
            invoked.add("currentHumidity");
            return "69";
        }
    }

    static class OverlapTrackingTools {

        final List<String> invoked = new CopyOnWriteArrayList<>();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();

        @Tool
        String currentTemperature(String city) {
            return run("currentTemperature", "42", 80);
        }

        @Tool
        String currentHumidity(String city) {
            return run("currentHumidity", "69", 40);
        }

        private String run(String name, String result, int delayMs) {
            invoked.add(name);
            int n = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(n, Math::max);
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } finally {
                inFlight.decrementAndGet();
            }
            return result;
        }
    }

    static class AsyncTools {

        @Tool
        CompletableFuture<String> currentTemperature(String city) {
            return CompletableFuture.supplyAsync(
                    () -> "42", CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
        }
    }

    static class MixedTools {

        @Tool
        String currentTemperature(String city) {
            return "42";
        }

        @Tool
        CompletableFuture<String> currentHumidity(String city) {
            return CompletableFuture.supplyAsync(
                    () -> "69", CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
        }
    }

    static class ThrowingTools {

        @Tool
        String currentTemperature(String city) {
            throw new RuntimeException("boom");
        }
    }

    static class CompensatingTools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String credit(String city) {
            calls.add("credit");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String city) {
            calls.add("uncredit");
        }

        @Tool
        String withdraw(String city) {
            calls.add("withdraw");
            throw new RuntimeException("insufficient funds");
        }
    }

    static class ToolsWithFailingCompensation {

        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");

        @Tool
        String credit(String city) {
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String city) {
            throw uncreditFailure;
        }

        @Tool
        String withdraw(String city) {
            throw new RuntimeException("insufficient funds");
        }
    }

    static class WeatherTool {

        @Tool
        String getWeather(String city) {
            return "sunny";
        }
    }

    static class GatedTool {

        private final CountDownLatch started;

        GatedTool(CountDownLatch started) {
            this.started = started;
        }

        @Tool
        String currentTemperature(String city) {
            started.countDown();
            return "42";
        }
    }

    private static ToolSpecification temperatureSpecification() {
        return ToolSpecification.builder()
                .name("currentTemperature")
                .parameters(JsonObjectSchema.builder().addStringProperty("city").build())
                .build();
    }

    private static ToolExecutionRequest temperatureRequest() {
        return toolRequest("1", "currentTemperature");
    }

    private static ToolExecutionRequest humidityRequest() {
        return toolRequest("2", "currentHumidity");
    }

    private static ToolExecutionRequest toolRequest(String id, String name) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments("{\"city\": \"Berlin\"}")
                .build();
    }

    @Test
    void streams_text_tokens_without_tools() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        StringStreamer assistant = AiServices.builder(StringStreamer.class)
                .streamingChatModel(model)
                .build();

        Collected<String> collected = collect(assistant.chat("Hi"));

        assertThat(collected.error).isNull();
        assertThat(String.join("", collected.items)).isEqualTo("Hello");
    }

    @Test
    void completes_the_text_stream_when_the_subscriber_requests_one_item_at_a_time() throws Exception {
        // The last event is always a FinalResponseEvent, which contributes no string. It must still be drained, or
        // onComplete stays stuck behind it once the subscriber has taken the last string and stops requesting.
        MockStreamingChatModel model = MockStreamingChatModel.thatStreams("Hel", "lo");

        StringStreamer assistant = AiServices.builder(StringStreamer.class)
                .streamingChatModel(model)
                .build();

        List<String> items = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();

        assistant.chat("Hi").subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
            }

            @Override
            public void onNext(String item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable error) {
                completed.countDown();
            }

            @Override
            public void onComplete() {
                completed.countDown();
            }
        });

        // The mock streams one PartialResponse per given token. Request exactly that many, one at a time, and then
        // request no more.
        for (int requested = 1; requested <= 2; requested++) {
            subscription.get().request(1);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (items.size() < requested && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(items).hasSize(requested);
        }

        assertThat(completed.await(5, TimeUnit.SECONDS))
                .as("stream completed without any further demand")
                .isTrue();
        assertThat(String.join("", items)).isEqualTo("Hello");
    }

    @Test
    void streams_events_without_tools() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("Hi"));

        assertThat(collected.error).isNull();

        String partialText = collected.items.stream()
                .filter(e -> e instanceof PartialResponseEvent)
                .map(e -> ((PartialResponseEvent) e).partialResponse().text())
                .reduce("", String::concat);
        assertThat(partialText).isEqualTo("Hello");

        List<FinalResponseEvent> finalResponses = collected.items.stream()
                .filter(e -> e instanceof FinalResponseEvent)
                .map(e -> (FinalResponseEvent) e)
                .toList();
        assertThat(finalResponses).hasSize(1);
        assertThat(finalResponses.get(0).chatResponse().aiMessage().text()).isEqualTo("Hello");

        assertThat(collected.items).noneMatch(e -> e instanceof IntermediateResponseEvent);
        // the FinalResponseEvent is emitted last
        assertThat(collected.items.get(collected.items.size() - 1)).isInstanceOf(FinalResponseEvent.class);
    }

    @Test
    void streams_events_across_tool_rounds_in_order() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new Tools())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();

        // exactly one intermediate (tool-calling) response, and it carries the tool request
        List<IntermediateResponseEvent> intermediates = collected.items.stream()
                .filter(e -> e instanceof IntermediateResponseEvent)
                .map(e -> (IntermediateResponseEvent) e)
                .toList();
        assertThat(intermediates).hasSize(1);
        assertThat(intermediates.get(0).chatResponse().aiMessage().hasToolExecutionRequests())
                .isTrue();

        // before/after tool execution events
        List<BeforeToolExecutionEvent> before = collected.items.stream()
                .filter(e -> e instanceof BeforeToolExecutionEvent)
                .map(e -> (BeforeToolExecutionEvent) e)
                .toList();
        assertThat(before).hasSize(1);
        assertThat(before.get(0).beforeToolExecution().request().name()).isEqualTo("currentTemperature");

        List<AfterToolExecutionEvent> executed = collected.items.stream()
                .filter(e -> e instanceof AfterToolExecutionEvent)
                .map(e -> (AfterToolExecutionEvent) e)
                .toList();
        assertThat(executed).hasSize(1);
        assertThat(executed.get(0).toolExecution().result()).isEqualTo("42");

        // the final answer streams as partial responses of the second round
        String partialText = collected.items.stream()
                .filter(e -> e instanceof PartialResponseEvent)
                .map(e -> ((PartialResponseEvent) e).partialResponse().text())
                .reduce("", String::concat);
        assertThat(partialText).isEqualTo("It is 42 degrees");

        // ordering: BeforeToolExecution -> AfterToolExecution -> partials of the final answer -> final.
        // Tools start eagerly on their CompleteToolCall, so a tool's BeforeToolExecutionEvent may be emitted
        // before the round's IntermediateResponseEvent; that relative order is intentionally not asserted.
        int beforeIndex = indexOfType(collected.items, BeforeToolExecutionEvent.class);
        int executedIndex = indexOfType(collected.items, AfterToolExecutionEvent.class);
        int firstPartialOfFinalAnswer = firstPartialAfter(collected.items, executedIndex);
        assertThat(beforeIndex).isLessThan(executedIndex);
        assertThat(executedIndex).isLessThan(firstPartialOfFinalAnswer);

        // exactly one FinalResponseEvent (the final answer), emitted last
        List<FinalResponseEvent> terminalResponses = collected.items.stream()
                .filter(e -> e instanceof FinalResponseEvent)
                .map(e -> (FinalResponseEvent) e)
                .toList();
        assertThat(terminalResponses).hasSize(1);
        assertThat(terminalResponses.get(0).chatResponse().aiMessage().text()).isEqualTo("It is 42 degrees");
        assertThat(collected.items.get(collected.items.size() - 1)).isInstanceOf(FinalResponseEvent.class);

        // the model received the tool result in the second request
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages())
                .filteredOn(message -> message instanceof ToolExecutionResultMessage)
                .singleElement()
                .satisfies(message -> assertThat(((ToolExecutionResultMessage) message).text())
                        .isEqualTo("42"));
    }

    @Test
    void propagates_raw_provider_events() throws Exception {
        RawStreamingEvent raw = RawStreamingEvent.of("{\"q\":\"berlin\"}");
        StreamingEventChatModelMock model =
                StreamingEventChatModelMock.thatStreams(AiMessage.from("Hello")).withRawEvent(raw);

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("Hi"));

        assertThat(collected.error).isNull();
        List<RawEvent> rawEvents = collected.items.stream()
                .filter(e -> e instanceof RawEvent)
                .map(e -> (RawEvent) e)
                .toList();
        assertThat(rawEvents).hasSize(1);
        assertThat(rawEvents.get(0).rawStreamingEvent()).isSameAs(raw);
        assertThat(rawEvents.get(0).invocationContext()).isNotNull();
    }

    @Test
    void streams_only_final_answer_text_across_tool_rounds() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        StringStreamer assistant = AiServices.builder(StringStreamer.class)
                .streamingChatModel(model)
                .tools(new Tools())
                .build();

        Collected<String> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(String.join("", collected.items)).isEqualTo("It is 42 degrees");
    }

    @Test
    void executes_async_tool() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new AsyncTools())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(afterToolExecutions(collected))
                .singleElement()
                .satisfies(e -> assertThat(e.toolExecution().result()).isEqualTo("42"));
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertToolResultsSentToLlm(model.requests(), 1, "42");
    }

    @Test
    void executes_multiple_tools_in_one_round_sequentially() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest(), humidityRequest()), AiMessage.from("42 degrees, 69 percent"));
        MultipleTools tools = new MultipleTools();

        // A single-threaded executor runs the tools one at a time, in request order (still off the delivery
        // thread) — the recommended way to get sequential tool execution.
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .executeToolsConcurrently(Executors.newSingleThreadExecutor())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        // single-threaded executor -> tools run one after another, in request order
        assertThat(tools.invoked).containsExactly("currentTemperature", "currentHumidity");
        assertThat(afterToolExecutions(collected)).hasSize(2);
        assertThat(finalText(collected)).isEqualTo("42 degrees, 69 percent");
        assertToolResultsSentToLlm(model.requests(), 1, "42", "69");
    }

    @Test
    void starts_tools_eagerly_on_complete_tool_call_by_default() throws Exception {
        // The Publisher path executes tools concurrently by default, starting each on its CompleteToolCall.
        // The model waits for the tool to start before completing the tool-calling round, so this only
        // completes if the tool is started eagerly (on CompleteToolCall) rather than after the model response
        // finishes; otherwise it would deadlock. No executeToolsConcurrently() call -> proves the default.
        CountDownLatch toolStarted = new CountDownLatch(1);
        StreamingEventChatModelMock model = StreamingEventChatModelMock.thatStreams(
                        AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"))
                .withToolRoundCompletionGate(toolStarted);

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new GatedTool(toolStarted))
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertToolResultsSentToLlm(model.requests(), 1, "42");
    }

    @Test
    void executes_multiple_tools_concurrently() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest(), humidityRequest()), AiMessage.from("42 degrees, 69 percent"));
        MultipleTools tools = new MultipleTools();

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .executeToolsConcurrently()
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(tools.invoked).containsExactlyInAnyOrder("currentTemperature", "currentHumidity");
        assertThat(afterToolExecutions(collected)).hasSize(2);
        assertThat(finalText(collected)).isEqualTo("42 degrees, 69 percent");
        assertToolResultsSentToLlm(model.requests(), 1, "42", "69");
    }

    @Test
    void execute_tools_concurrently_false_runs_streaming_tools_sequentially() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest(), humidityRequest()), AiMessage.from("42 degrees, 69 percent"));
        OverlapTrackingTools tools = new OverlapTrackingTools();

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .executeToolsConcurrently(false)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(tools.invoked).containsExactly("currentTemperature", "currentHumidity");
        assertThat(tools.maxInFlight).hasValue(1);
        assertThat(afterToolExecutions(collected)).hasSize(2);
        assertThat(finalText(collected)).isEqualTo("42 degrees, 69 percent");
        assertToolResultsSentToLlm(model.requests(), 1, "42", "69");
    }

    @Test
    void executes_mixed_sync_and_async_tools_in_one_round() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest(), humidityRequest()), AiMessage.from("42 degrees, 69 percent"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new MixedTools())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(afterToolExecutions(collected)).hasSize(2);
        assertThat(finalText(collected)).isEqualTo("42 degrees, 69 percent");
        assertToolResultsSentToLlm(model.requests(), 1, "42", "69");
    }

    @Test
    void executes_two_sequential_tool_rounds() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()),
                AiMessage.from(humidityRequest()),
                AiMessage.from("42 degrees, 69 percent"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new MultipleTools())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(intermediateResponses(collected)).hasSize(2);
        assertThat(afterToolExecutions(collected)).hasSize(2);
        assertThat(model.requests()).hasSize(3);
        assertThat(finalText(collected)).isEqualTo("42 degrees, 69 percent");
        assertThat(collected.items.get(collected.items.size() - 1)).isInstanceOf(FinalResponseEvent.class);
    }

    @Test
    void fails_stream_when_tool_throws_by_default() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("unreachable"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new ThrowingTools())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        // by default (new async modes), a tool execution failure fails the stream; it is NOT sent to the LLM
        assertThat(collected.error).isNotNull().hasMessageContaining("boom");
        assertThat(model.requests()).hasSize(1); // failed before a second model round

        // even though the tool threw, its execution is still reported: every BeforeToolExecutionEvent is balanced
        // by an AfterToolExecutionEvent, flagged as failed, so an observer never sees a dangling "before".
        assertThat(collected.items)
                .filteredOn(e -> e instanceof BeforeToolExecutionEvent)
                .hasSize(1);
        assertThat(afterToolExecutions(collected)).singleElement().satisfies(e -> {
            assertThat(e.toolExecution().request().name()).isEqualTo("currentTemperature");
            assertThat(e.toolExecution().hasFailed()).isTrue();
        });
        assertThat(collected.items).noneMatch(e -> e instanceof FinalResponseEvent);
    }

    @Test
    void works_with_chat_memory_across_a_tool_round() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new Tools())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertToolResultsSentToLlm(model.requests(), 1, "42");
    }

    // --- review fixes: reactive-publisher subscription contract (#1 onSubscribe/cancellation, #2 re-subscription,
    // #3 per-subscription lifecycle events) ---

    @Test
    void reactive_stream_delivers_a_subscription_synchronously_and_is_cancellable_during_the_rag_prologue()
            throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        // A RAG augmentor whose augmentAsync hangs until we release it, simulating an in-flight retrieval.
        CompletableFuture<AugmentationResult> augmentation = new CompletableFuture<>();
        RetrievalAugmentor hangingAugmentor = new RetrievalAugmentor() {
            @Override
            public AugmentationResult augment(AugmentationRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<AugmentationResult> augmentAsync(AugmentationRequest request) {
                return augmentation;
            }
        };

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .retrievalAugmentor(hangingAugmentor)
                .build();

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean();

        assistant.chat("Tell me about Berlin").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
            }

            @Override
            public void onComplete() {
                completed.set(true);
            }
        });

        // #1a: a Subscription is delivered synchronously, even though augmentation is still in flight.
        assertThat(subscription.get())
                .as("onSubscribe must be signalled before the RAG prologue completes")
                .isNotNull();
        assertThat(events).isEmpty();
        assertThat(error.get()).isNull();
        assertThat(completed).isFalse();

        // #1b: cancelling during the prologue, then releasing augmentation, must not let the interaction proceed.
        subscription.get().cancel();
        augmentation.complete(
                new AugmentationResult(dev.langchain4j.data.message.UserMessage.from("Tell me about Berlin"), null));

        Thread.sleep(200);
        assertThat(events).as("no events after cancelling during the prologue").isEmpty();
        assertThat(error.get()).as("no onError after cancel").isNull();
        assertThat(completed).as("no onComplete after cancel").isFalse();
    }

    @Test
    void reactive_stream_with_chat_memory_rejects_a_second_subscription() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .build();

        Flow.Publisher<AiServiceStreamingEvent> publisher = assistant.chat("Hi");

        Collected<AiServiceStreamingEvent> first = collect(publisher);
        assertThat(first.error).isNull();
        int messagesAfterFirst = memory.messages().size();
        assertThat(messagesAfterFirst).isGreaterThanOrEqualTo(2); // user + ai

        // Re-subscribing would re-run the interaction and duplicate the memory: it must fail fast instead.
        Collected<AiServiceStreamingEvent> second = collect(publisher);
        assertThat(second.error).isInstanceOf(IllegalStateException.class);
        assertThat(second.items).isEmpty();
        assertThat(memory.messages())
                .as("memory must not be duplicated by a rejected re-subscription")
                .hasSize(messagesAfterFirst);
    }

    @Test
    void reactive_stream_fires_started_event_per_subscription_not_on_invocation() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));
        AtomicInteger started = new AtomicInteger();

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .registerListener((AiServiceStartedListener) event -> started.incrementAndGet())
                .build();

        Flow.Publisher<AiServiceStreamingEvent> publisher = assistant.chat("Hi");
        assertThat(started)
                .as("no AiServiceStarted event before subscribing to the cold publisher")
                .hasValue(0);

        Collected<AiServiceStreamingEvent> collected = collect(publisher);
        assertThat(collected.error).isNull();
        assertThat(started)
                .as("exactly one AiServiceStarted event after a single subscription")
                .hasValue(1);
    }

    @Test
    void fails_when_max_tool_calling_round_trips_exceeded() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from(temperatureRequest()));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new Tools())
                .maxToolCallingRoundTrips(1)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNotNull();
        assertThat(collected.error).hasMessageContaining("round trips");
    }

    @Test
    void uses_tool_provider_with_async_capable_executor() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        ToolExecutor asyncExecutor = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return "42";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                return CompletableFuture.completedFuture(
                        ToolExecutionResult.builder().resultText("42").build());
            }
        };
        ToolProvider toolProvider = request -> ToolProviderResult.builder()
                .add(temperatureSpecification(), asyncExecutor)
                .build();

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .toolProvider(toolProvider)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(afterToolExecutions(collected))
                .singleElement()
                .satisfies(e -> assertThat(e.toolExecution().result()).isEqualTo("42"));
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertToolResultsSentToLlm(model.requests(), 1, "42");
    }

    @Test
    void fails_when_tool_executor_does_not_support_async_execution() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));

        // a sync-only ToolExecutor (does not override executeAsync) is incompatible with the reactive path
        ToolExecutor syncOnlyExecutor = (request, memoryId) -> "42";
        ToolProvider toolProvider = request -> ToolProviderResult.builder()
                .add(temperatureSpecification(), syncOnlyExecutor)
                .build();

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .toolProvider(toolProvider)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        // the gap is surfaced as a failure of the invocation, not routed to the tool error handler / the LLM
        assertThat(collected.error)
                .isExactlyInstanceOf(AsyncNotSupportedException.class)
                .hasMessageContaining("does not support asynchronous execution");
    }

    @Test
    void recovers_from_tool_argument_parse_error_via_custom_handler() throws Exception {
        ToolExecutionRequest invalidArguments = ToolExecutionRequest.builder()
                .id("1")
                .name("getWeather")
                .arguments("{ invalid json }")
                .build();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(invalidArguments), AiMessage.from("sunny"));

        ToolArgumentsErrorHandler errorHandler =
                (error, context) -> ToolErrorHandlerResult.text("Invalid JSON, try again");

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new WeatherTool())
                .toolArgumentsErrorHandler(errorHandler)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(afterToolExecutions(collected)).singleElement().satisfies(e -> {
            assertThat(e.toolExecution().hasFailed()).isTrue();
            assertThat(e.toolExecution().result()).isEqualTo("Invalid JSON, try again");
        });
        // the customized error text is sent to the LLM so it can retry
        assertToolResultsSentToLlm(model.requests(), 1, "Invalid JSON, try again");
        assertThat(finalText(collected)).isEqualTo("sunny");
    }

    @Test
    void sends_tool_argument_parse_error_to_llm_by_default() throws Exception {
        ToolExecutionRequest invalidArguments = ToolExecutionRequest.builder()
                .id("1")
                .name("getWeather")
                .arguments("{ invalid json }")
                .build();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(invalidArguments), AiMessage.from("sunny"));

        // by default (new async modes), an argument-parse error is sent to the LLM so it can retry
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new WeatherTool())
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the weather in Berlin?"));

        assertThat(collected.error).isNull();
        assertThat(afterToolExecutions(collected))
                .singleElement()
                .satisfies(e -> assertThat(e.toolExecution().hasFailed()).isTrue());
        assertThat(finalText(collected)).isEqualTo("sunny");
        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void fails_stream_when_tool_execution_error_handler_rethrows() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("unreachable"));

        // a handler that rethrows turns a tool failure into a fatal invocation failure (not sent to the LLM)
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new ThrowingTools())
                .toolExecutionErrorHandler((error, context) -> {
                    throw new RuntimeException("fatal: " + error.getMessage());
                })
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isInstanceOf(RuntimeException.class).hasMessageContaining("fatal: boom");
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void compensated_tool_emits_a_tool_compensated_event_in_the_stream() throws Exception {
        CompensatingTools tools = new CompensatingTools();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.builder()
                        .toolExecutionRequests(List.of(toolRequest("1", "credit"), toolRequest("2", "withdraw")))
                        .build(),
                AiMessage.from("unreachable"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .compensateOnToolErrors(true)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("transfer"));

        // the failing withdraw fails the stream (default rethrow handler), but the successful credit is rolled back
        assertThat(collected.error).isNotNull().hasMessageContaining("insufficient funds");
        assertThat(tools.calls).contains("credit", "withdraw", "uncredit");
        // and the rollback is observable inline as a ToolCompensatedEvent
        List<AiServiceStreamingEvent.ToolCompensatedEvent> compensated = collected.items.stream()
                .filter(e -> e instanceof AiServiceStreamingEvent.ToolCompensatedEvent)
                .map(e -> (AiServiceStreamingEvent.ToolCompensatedEvent) e)
                .toList();
        assertThat(compensated).singleElement().satisfies(e -> {
            assertThat(e.toolExecution().request().name()).isEqualTo("credit");
            assertThat(e.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
            assertThat(e.compensationError()).isNull();
        });
    }

    @Test
    void tool_compensated_event_in_the_stream_carries_the_result_the_llm_saw_after_the_tool_output_guardrails()
            throws Exception {
        CompensatingTools tools = new CompensatingTools();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.builder()
                        .toolExecutionRequests(List.of(toolRequest("1", "credit"), toolRequest("2", "withdraw")))
                        .build(),
                AiMessage.from("unreachable"));
        ToolOutputGuardrail sanitizing = new ToolOutputGuardrail() {

            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return request.toolName().equals("credit") ? successWith("credited <redacted>") : success();
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .compensateOnToolErrors(true)
                .toolOutputGuardrails(sanitizing)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("transfer"));

        assertThat(tools.calls).contains("credit", "withdraw", "uncredit");
        assertThat(collected.items)
                .filteredOn(AiServiceStreamingEvent.ToolCompensatedEvent.class::isInstance)
                .map(AiServiceStreamingEvent.ToolCompensatedEvent.class::cast)
                .singleElement()
                .extracting(event -> event.toolExecution().result())
                .isEqualTo("credited <redacted>");
    }

    @Test
    void tool_compensated_event_in_the_stream_carries_the_error_of_a_failed_compensating_action() throws Exception {
        ToolsWithFailingCompensation tools = new ToolsWithFailingCompensation();
        StreamingEventChatModelMock model = StreamingEventChatModelMock.thatStreams(
                AiMessage.builder()
                        .toolExecutionRequests(List.of(toolRequest("1", "credit"), toolRequest("2", "withdraw")))
                        .build(),
                AiMessage.from("unreachable"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(tools)
                .compensateOnToolErrors(true)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("transfer"));

        assertThat(collected.error).isNotNull().hasMessageContaining("insufficient funds");
        List<AiServiceStreamingEvent.ToolCompensatedEvent> compensated = collected.items.stream()
                .filter(e -> e instanceof AiServiceStreamingEvent.ToolCompensatedEvent)
                .map(e -> (AiServiceStreamingEvent.ToolCompensatedEvent) e)
                .toList();
        assertThat(compensated).singleElement().satisfies(e -> {
            assertThat(e.toolExecution().request().name()).isEqualTo("credit");
            assertThat(e.compensationError()).isSameAs(tools.uncreditFailure);
        });
    }

    @Test
    void fails_stream_when_hallucinated_tool_is_requested() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolRequest("1", "nonExistentTool")), AiMessage.from("unreachable"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new Tools()) // only currentTemperature exists; the model "hallucinates" nonExistentTool
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("What is the temperature in Berlin?"));

        assertThat(collected.error).isNotNull();
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void emits_retrieved_contents_event() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        // A genuinely async content retriever (overrides retrieveAsync): the reactive RAG path stays non-blocking
        ContentRetriever asyncRetriever = new ContentRetriever() {
            @Override
            public List<Content> retrieve(Query query) {
                return List.of(Content.from("relevant document"));
            }

            @Override
            public CompletableFuture<List<Content>> retrieveAsync(Query query) {
                return CompletableFuture.completedFuture(retrieve(query));
            }
        };

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .contentRetriever(asyncRetriever)
                .build();

        Collected<AiServiceStreamingEvent> collected = collect(assistant.chat("Hi"));

        assertThat(collected.error).isNull();
        // mirrors TokenStream.onRetrieved: retrieved content is surfaced once, before the response chunks
        assertThat(collected.items)
                .filteredOn(e -> e instanceof RetrievedContentsEvent)
                .singleElement()
                .satisfies(e -> assertThat(((RetrievedContentsEvent) e).contents())
                        .extracting(content -> content.textSegment().text())
                        .contains("relevant document"));
        int retrievedIndex = indexOfType(collected.items, RetrievedContentsEvent.class);
        int firstPartialIndex = indexOfType(collected.items, PartialResponseEvent.class);
        assertThat(retrievedIndex).isGreaterThanOrEqualTo(0).isLessThan(firstPartialIndex);
    }

    @Test
    void adapts_string_stream_via_publisher_adapter() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        BoxStringStreamer assistant = AiServices.builder(BoxStringStreamer.class)
                .streamingChatModel(model)
                .build();

        ReactiveBox<String> box = assistant.chat("Hi");
        assertThat(box).isNotNull();

        Collected<String> collected = collect(box.publisher());
        assertThat(collected.error).isNull();
        assertThat(String.join("", collected.items)).isEqualTo("Hello");
    }

    @Test
    void adapts_event_stream_via_publisher_adapter() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));

        BoxEventStreamer assistant = AiServices.builder(BoxEventStreamer.class)
                .streamingChatModel(model)
                .build();

        ReactiveBox<AiServiceStreamingEvent> box = assistant.chat("Hi");
        assertThat(box).isNotNull();

        Collected<AiServiceStreamingEvent> collected = collect(box.publisher());
        assertThat(collected.error).isNull();
        assertThat(collected.items.get(collected.items.size() - 1)).isInstanceOf(FinalResponseEvent.class);
    }

    @Test
    void runs_already_started_tool_to_completion_and_emits_nothing_after_cancellation() throws Exception {

        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        AtomicBoolean toolFinished = new AtomicBoolean(false);

        class SlowTool {

            @Tool
            String slowTool(String city) {
                toolStarted.countDown();
                try {
                    releaseTool.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                toolFinished.set(true);
                return "42";
            }
        }

        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolRequest("1", "slowTool")), AiMessage.from("unreachable"));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new SlowTool())
                .build();

        List<AiServiceStreamingEvent> items = new CopyOnWriteArrayList<>();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();

        assistant.chat("go").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                items.add(event);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
            }

            @Override
            public void onComplete() {
                completed.set(true);
            }
        });

        assertThat(toolStarted.await(5, TimeUnit.SECONDS))
                .as("the tool is running")
                .isTrue();
        subscription.get().cancel();
        releaseTool.countDown(); // let the already-running tool finish

        Thread.sleep(200);
        // the tool is NOT interrupted; and after cancellation nothing more is emitted and no further round runs
        assertThat(toolFinished)
                .as("an already-started tool is not interrupted by cancellation")
                .isTrue();
        assertThat(model.requests()).hasSize(1);
        assertThat(items).noneMatch(e -> e instanceof FinalResponseEvent);
        assertThat(completed.get()).isFalse();
        assertThat(error.get()).isNull();
    }

    @Test
    void cancelling_the_subscription_rolls_back_compensable_tools_and_fires_a_compensated_event() throws Exception {

        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        List<String> calls = new CopyOnWriteArrayList<>();

        class SlowCompensatingTool {

            @Tool
            String credit(String city) {
                calls.add("credit");
                toolStarted.countDown();
                try {
                    releaseTool.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "credited";
            }

            @CompensateFor("credit")
            void uncredit(String city) {
                calls.add("uncredit");
            }
        }

        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolRequest("1", "credit")), AiMessage.from("unreachable"));

        // A chat memory whose async add can be frozen. Round assembly (which sets inflightRound and wires the
        // cancellation rollback) is reached only *after* getMemory().addAsync(aiMessage); freezing that call parks the
        // publisher exactly between the eager tool start and the round being assembled. That window opens by chance
        // under full-suite load; forcing it here makes the "cancel before the round is assembled" rollback
        // deterministic instead of flaky.
        GatedAsyncMemory memory = new GatedAsyncMemory();

        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(new SlowCompensatingTool())
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        assistant.chat("transfer").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });

        // The compensable tool has started, and the publisher is now parked in getMemory().addAsync(aiMessage) — the
        // round is NOT yet assembled (inflightRound is unset). Cancel in exactly this window.
        assertThat(toolStarted.await(5, TimeUnit.SECONDS))
                .as("the compensable tool is running")
                .isTrue();
        assertThat(memory.addAsyncEntered.await(5, TimeUnit.SECONDS))
                .as("round assembly reached the async memory add")
                .isTrue();
        subscription.get().cancel();
        memory.releaseAddAsync.countDown(); // the aborted round assembly returns at its cancellation gate
        releaseTool.countDown(); // let the already-running tool drain, then it is rolled back

        long deadline = System.currentTimeMillis() + 5_000;
        while (compensatedEvents.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        // drain-then-rollback: the successful credit is compensated even though it was cancelled before its round was
        // assembled (previously it was orphaned and never rolled back — the race this test now forces
        // deterministically).
        assertThat(calls).contains("credit", "uncredit");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
    }

    @Test
    void cancelling_rolls_back_each_of_two_equal_started_tool_calls() throws Exception {

        List<String> calls = new CopyOnWriteArrayList<>();

        class CompensatingTool {

            @Tool
            String credit(String city) {
                calls.add("credit");
                return "credited";
            }

            @CompensateFor("credit")
            void uncredit(String city) {
                calls.add("uncredit");
            }
        }

        // two equal calls, as a provider without tool call ids sends them
        ToolExecutionRequest credit = MockChatModel.toolCall("credit", Map.of("city", "Berlin"));
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                        AiMessage.from(credit, credit), AiMessage.from("unreachable"))
                .withToolCallIdsAsGiven();
        GatedAsyncMemory memory = new GatedAsyncMemory();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(new CompensatingTool())
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        assistant.chat("transfer").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });

        // both calls were started eagerly, and the round is not assembled yet (parked in the memory add)
        assertThat(memory.addAsyncEntered.await(5, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() == 2);
        subscription.get().cancel();
        memory.releaseAddAsync.countDown();

        await().atMost(Duration.ofSeconds(5)).until(() -> compensatedEvents.size() == 2);
        assertThat(calls).containsExactly("credit", "credit", "uncredit", "uncredit");
        assertThat(compensatedEvents)
                .extracting(ToolCompensatedEvent::reason)
                .containsOnly(CompensationReason.INVOCATION_CANCELLED);
    }

    /**
     * A {@link ChatMemory} (backed by an in-memory window) whose {@link #addAsync(List)} blocks until
     * {@link #releaseAddAsync} is counted down, signalling {@link #addAsyncEntered} when entered. Lets a test park the
     * reactive tool loop at the memory-add step that precedes tool-round assembly.
     */
    static class GatedAsyncMemory implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(Integer.MAX_VALUE);
        final CountDownLatch addAsyncEntered = new CountDownLatch(1);
        final CountDownLatch releaseAddAsync = new CountDownLatch(1);

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            // Only gate the round-assembly add (the AiMessage carrying the tool calls, added right before tool-round
            // assembly). The system/user-message adds that precede the model call must pass through, or the model
            // would never stream and no tool would start.
            if (messages.stream().noneMatch(m -> m instanceof AiMessage)) {
                messages.forEach(delegate::add);
                return CompletableFuture.completedFuture(null);
            }
            addAsyncEntered.countDown();
            return CompletableFuture.runAsync(() -> {
                try {
                    releaseAddAsync.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                messages.forEach(delegate::add);
            });
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return CompletableFuture.completedFuture(delegate.messages());
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            delegate.clear();
            messages.forEach(delegate::add);
            return CompletableFuture.completedFuture(null);
        }
    }

    @Test
    void concurrent_cancellation_and_round_completion_never_double_compensate() throws Exception {
        // Regression guard for the accumulator data race: a subscriber cancel and a round's completion touch the
        // shared compensable-tools accumulator on different threads. Credit always succeeds and withdraw always
        // fails, so both the round completion and the cancellation want to roll credit back. Withdraw waits until
        // credit has returned, then meets the canceller at a barrier, so that its failure lands together with the
        // cancel. The compensating action must run exactly once in every iteration (no double refund), whichever
        // path claims the round first, and the accumulator access must not throw.
        Duration timeout = Duration.ofSeconds(10);
        ExecutorService pool = Executors.newCachedThreadPool();
        List<AtomicInteger> uncreditCounts = new ArrayList<>();
        try {
            for (int i = 0; i < 60; i++) {
                AtomicInteger creditCount = new AtomicInteger();
                AtomicInteger uncreditCount = new AtomicInteger();
                uncreditCounts.add(uncreditCount);
                CountDownLatch creditReturned = new CountDownLatch(1);
                CyclicBarrier barrier = new CyclicBarrier(2);
                List<Throwable> gateFailures = new CopyOnWriteArrayList<>();
                List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
                // completed by the compensation listener, which is called once the compensating action has run
                CompletableFuture<ToolCompensatedEvent> rolledBack = new CompletableFuture<>();
                TrackingExecutor toolExecutor = new TrackingExecutor(pool);

                class RacyTools {

                    @Tool
                    String credit(String city) {
                        creditCount.incrementAndGet();
                        creditReturned.countDown();
                        return "credited";
                    }

                    @CompensateFor("credit")
                    void uncredit(String city) {
                        uncreditCount.incrementAndGet();
                    }

                    // fails, so the round-completion path also compensates 'credit' - racing the cancel path on the
                    // same tool
                    @Tool
                    String withdraw(String city) {
                        try {
                            if (!creditReturned.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                                gateFailures.add(new AssertionError("credit did not return"));
                            }
                            barrier.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
                        } catch (Exception e) {
                            gateFailures.add(e);
                        }
                        throw new RuntimeException("insufficient funds");
                    }
                }

                MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                        AiMessage.builder()
                                .toolExecutionRequests(
                                        List.of(toolRequest("1", "credit"), toolRequest("2", "withdraw")))
                                .build(),
                        AiMessage.from("done"));
                EventStreamer assistant = AiServices.builder(EventStreamer.class)
                        .streamingChatModel(model)
                        .tools(new RacyTools())
                        .executeToolsConcurrently(toolExecutor)
                        .compensateOnToolErrors(true)
                        .registerListener((ToolCompensatedEventListener) event -> {
                            compensatedEvents.add(event);
                            rolledBack.complete(event);
                        })
                        .build();

                AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
                assistant.chat("go").subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        subscription.set(s);
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(AiServiceStreamingEvent event) {}

                    @Override
                    public void onError(Throwable throwable) {}

                    @Override
                    public void onComplete() {}
                });

                // cancel exactly as the tool returns, so whenCancelled races the round-completion callback
                barrier.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
                subscription.get().cancel();

                assertThat(rolledBack).succeedsWithin(timeout);
                // both paths have ended: they run on the thread that cancels and on the threads of the tools
                await().atMost(timeout).until(toolExecutor::isIdle);
                assertThat(gateFailures)
                        .as("iteration %d: the tools met the canceller", i)
                        .isEmpty();
                assertThat(creditCount).as("iteration %d: credit runs once", i).hasValue(1);
                assertThat(uncreditCount)
                        .as("iteration %d: a compensable tool that ran is rolled back exactly once", i)
                        .hasValue(1);
                assertThat(compensatedEvents)
                        .as("iteration %d: one rollback is reported", i)
                        .singleElement()
                        .returns("credit", event -> event.request().name());
            }
        } finally {
            pool.shutdownNow();
        }
        // checked again once all iterations ran, so that a second rollback that comes late is seen too
        assertThat(uncreditCounts)
                .allSatisfy(uncreditCount -> assertThat(uncreditCount)
                        .as("a compensable tool that ran is rolled back exactly once")
                        .hasValue(1));
    }

    /** Runs the tasks on a pool, and tells whether a task it was given has not ended yet. */
    private static final class TrackingExecutor implements Executor {

        private final Executor pool;
        private final AtomicInteger unfinishedTasks = new AtomicInteger();

        TrackingExecutor(Executor pool) {
            this.pool = pool;
        }

        @Override
        public void execute(Runnable task) {
            unfinishedTasks.incrementAndGet();
            try {
                pool.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        unfinishedTasks.decrementAndGet();
                    }
                });
            } catch (RuntimeException rejected) {
                unfinishedTasks.decrementAndGet();
                throw rejected;
            }
        }

        boolean isIdle() {
            return unfinishedTasks.get() == 0;
        }
    }

    @Test
    void cancelling_while_a_tool_runs_inline_rolls_that_tool_back() throws Exception {
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        List<String> calls = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(1);

        class CancellingTools {

            @Tool
            String credit(String city) {
                calls.add("credit");
                subscription.get().cancel(); // the call is cancelled while this tool runs
                return "credited";
            }

            @CompensateFor("credit")
            void uncredit(String city) {
                calls.add("uncredit");
                rolledBack.countDown();
            }
        }

        StreamingEventChatModelMock model = StreamingEventChatModelMock.thatStreams(
                AiMessage.builder()
                        .toolExecutionRequests(List.of(toolRequest("1", "credit")))
                        .build(),
                AiMessage.from("done"));
        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .tools(new CancellingTools())
                .executeToolsConcurrently(Runnable::run) // the tool runs on the thread that starts it
                .compensateOnToolErrors(true)
                .build();

        assistant.chat("go").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });

        assertThat(rolledBack.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(calls).containsExactly("credit", "uncredit");
    }

    @Test
    void cancelling_the_subscription_stops_the_model_stream() throws Exception {
        StreamingEventChatModelMock model =
                StreamingEventChatModelMock.thatStreamsSlowly(50, AiMessage.from("0123456789"));

        StringStreamer assistant = AiServices.builder(StringStreamer.class)
                .streamingChatModel(model)
                .build();

        List<String> items = new ArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Boolean> completed = new AtomicReference<>(false);
        CountDownLatch firstItem = new CountDownLatch(1);

        assistant.chat("Hi").subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                items.add(item);
                subscription.cancel();
                firstItem.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
            }

            @Override
            public void onComplete() {
                completed.set(true);
            }
        });

        assertThat(firstItem.await(5, TimeUnit.SECONDS)).isTrue();

        // the cancellation should propagate to the model's reactive stream, which then stops producing
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!model.cancellationObserved() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(model.cancellationObserved())
                .as("model observed cancellation")
                .isTrue();

        assertThat(completed.get())
                .as("stream did not complete after cancellation")
                .isFalse();
        assertThat(error.get()).isNull();
        assertThat(items.size()).isLessThan(10);
    }

    private static String finalText(Collected<AiServiceStreamingEvent> collected) {
        return collected.items.stream()
                .filter(e -> e instanceof FinalResponseEvent)
                .map(e -> ((FinalResponseEvent) e).chatResponse().aiMessage().text())
                .findFirst()
                .orElse(null);
    }

    private static List<AfterToolExecutionEvent> afterToolExecutions(Collected<AiServiceStreamingEvent> collected) {
        return collected.items.stream()
                .filter(e -> e instanceof AfterToolExecutionEvent)
                .map(e -> (AfterToolExecutionEvent) e)
                .toList();
    }

    private static List<IntermediateResponseEvent> intermediateResponses(Collected<AiServiceStreamingEvent> collected) {
        return collected.items.stream()
                .filter(e -> e instanceof IntermediateResponseEvent)
                .map(e -> (IntermediateResponseEvent) e)
                .toList();
    }

    private static void assertToolResultsSentToLlm(
            List<ChatRequest> requests, int requestIndex, String... expectedResultTexts) {
        assertThat(requests.get(requestIndex).messages())
                .filteredOn(message -> message instanceof ToolExecutionResultMessage)
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactlyInAnyOrder(expectedResultTexts);
    }

    private static int indexOfType(List<?> items, Class<?> type) {
        for (int i = 0; i < items.size(); i++) {
            if (type.isInstance(items.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int firstPartialAfter(List<?> items, int afterIndex) {
        for (int i = afterIndex + 1; i < items.size(); i++) {
            if (items.get(i) instanceof PartialResponseEvent) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void streaming_buffer_size_must_be_positive() {
        // Validation happens eagerly at build() time (not in the streamingBufferSize(...) setter).
        assertThatThrownBy(() -> AiServices.builder(EventStreamer.class)
                        .streamingChatModel(MockStreamingChatModel.thatResponds(AiMessage.from("Hi")))
                        .streamingBufferSize(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void small_buffer_overflows_when_the_subscriber_does_not_keep_up() throws Exception {
        // A long response (one PartialResponseEvent per character) + a tiny buffer + a subscriber that requests
        // only once: the bounded back-pressure buffer overflows and the stream fails fast (rather than dropping
        // events or buffering unbounded).
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from("This response is far longer than the buffer."));

        EventStreamer assistant = AiServices.builder(EventStreamer.class)
                .streamingChatModel(model)
                .streamingBufferSize(4)
                .build();

        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        assistant.chat("Hi").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1); // request once and never again, so the buffer fills up
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                latch.countDown();
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }
        });

        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(error.get()).isInstanceOf(IllegalStateException.class);
    }

    interface SystemMessagedStringStreamer {
        @SystemMessage("You are a helpful assistant.")
        Flow.Publisher<String> chat(String message);
    }

    static class SyncOnlyChatMemoryStore implements ChatMemoryStore {

        private List<ChatMessage> messages = List.of();

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            return messages;
        }

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            this.messages = messages;
        }

        @Override
        public void deleteMessages(Object memoryId) {
            this.messages = List.of();
        }
    }

    @Test
    void reactive_stream_signals_onError_when_store_does_not_support_async() throws Exception {
        // With a system message, the (deferred, on-subscribe) message assembly calls the store's async methods
        // synchronously; a store that does not implement them fails synchronously. subscribe() must not throw or
        // hang - the failure must reach the subscriber as onError after onSubscribe, translated to the user-facing
        // UnsupportedFeatureException (consistent with the rest of the async path).
        SystemMessagedStringStreamer assistant = AiServices.builder(SystemMessagedStringStreamer.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(AiMessage.from("Hi")))
                .chatMemory(MessageWindowChatMemory.builder()
                        .maxMessages(10)
                        .chatMemoryStore(new SyncOnlyChatMemoryStore())
                        .build())
                .build();

        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        assistant.chat("Hi").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                latch.countDown();
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }
        });

        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(error.get()).isExactlyInstanceOf(UnsupportedFeatureException.class);
    }

    @Test
    void calls_the_streaming_model_of_its_parameters_for_every_request() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));
        AiServiceContext context = contextWithTools(modelOfTheService);

        Collected<AiServiceStreamingEvent> collected =
                collect(eventPublisher(parametersWithTools(context).streamingChatModel(modelOfTheInvocation)));

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertThat(modelOfTheInvocation.requests()).hasSize(2); // the first one, and the one after the tool ran
        assertThat(modelOfTheService.requests()).isEmpty();
    }

    @Test
    void isolates_models_of_publishers_created_on_the_same_context() throws Exception {
        MockStreamingChatModel firstModel =
                MockStreamingChatModel.thatResponds(AiMessage.from(temperatureRequest()), AiMessage.from("first"));
        MockStreamingChatModel secondModel =
                MockStreamingChatModel.thatResponds(AiMessage.from(temperatureRequest()), AiMessage.from("second"));
        MockStreamingChatModel contextModel = MockStreamingChatModel.thatResponds("context");
        AiServiceContext context = contextWithTools(contextModel);
        UserMessage firstMessage = UserMessage.from("first question");
        UserMessage secondMessage = UserMessage.from("second question");
        UserMessage thirdMessage = UserMessage.from("third question");
        var first = eventPublisher(parametersWithTools(context, firstMessage).streamingChatModel(firstModel));
        var second = eventPublisher(parametersWithTools(context, secondMessage).streamingChatModel(secondModel));
        var third = eventPublisher(parametersWithTools(context, thirdMessage));

        Collected<AiServiceStreamingEvent> firstEvents = collect(first);
        Collected<AiServiceStreamingEvent> secondEvents = collect(second);
        Collected<AiServiceStreamingEvent> thirdEvents = collect(third);

        assertThat(firstEvents.error).isNull();
        assertThat(secondEvents.error).isNull();
        assertThat(thirdEvents.error).isNull();
        assertThat(finalText(firstEvents)).isEqualTo("first");
        assertThat(finalText(secondEvents)).isEqualTo("second");
        assertThat(finalText(thirdEvents)).isEqualTo("context");
        assertThat(firstModel.requests())
                .hasSize(2)
                .allSatisfy(request -> assertThat(request.messages())
                        .contains(firstMessage)
                        .doesNotContain(secondMessage, thirdMessage));
        assertThat(secondModel.requests())
                .hasSize(2)
                .allSatisfy(request -> assertThat(request.messages())
                        .contains(secondMessage)
                        .doesNotContain(firstMessage, thirdMessage));
        assertThat(contextModel.requests())
                .singleElement()
                .satisfies(request -> assertThat(request.messages()).containsExactly(thirdMessage));
    }

    @Test
    void calls_the_streaming_model_of_its_parameters_when_an_output_guardrail_reprompts() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatResponds("not expected");
        // the answer the guardrail rejects, the answer to its reprompt, and the answer after the tool ran
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds(
                AiMessage.from("a bad answer"),
                AiMessage.from(temperatureRequest()),
                AiMessage.from("It is 42 degrees"));
        AiServiceContext context = contextWithTools(modelOfTheService);
        context.guardrailServiceBuilder.outputGuardrails(
                List.of(new AiServiceStreamingPublisherGuardrailTest.RepromptOnBadOutputGuardrail()));

        Collected<AiServiceStreamingEvent> collected =
                collect(eventPublisher(parametersWithTools(context).streamingChatModel(modelOfTheInvocation)));

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("It is 42 degrees");
        assertThat(modelOfTheInvocation.requests()).hasSize(3);
        assertThat(modelOfTheService.requests()).isEmpty();
    }

    @Test
    void calls_the_streaming_model_of_its_parameters_when_resuming_an_approved_tool_call() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds(
                AiMessage.from(temperatureRequest()), AiMessage.from("It is 42 degrees"));
        AiServiceContext context = contextWithTools(modelOfTheService);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        context.initChatMemories(memory);
        context.toolService.toolCallPolicy(ToolCallPolicy.requireApprovalFor("currentTemperature"));
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        ToolServiceContext toolServiceContext =
                parameters.toolServiceContext().toBuilder().methodKey("chat").build();
        memory.add(parameters.messages().get(0));

        Collected<AiServiceStreamingEvent> suspended = collect(eventPublisher(parametersWithTools(context)
                .streamingChatModel(modelOfTheInvocation)
                .toolServiceContext(toolServiceContext)));
        assertThat(suspended.error).isNull();
        ToolApprovalRequest approvalRequest = suspended.items.stream()
                .filter(ToolApprovalRequestedEvent.class::isInstance)
                .map(event -> ((ToolApprovalRequestedEvent) event).toolApprovalRequest())
                .findFirst()
                .orElseThrow();
        Collected<AiServiceStreamingEvent> resumed = collect(eventPublisher(parametersWithTools(context)
                .messages(memory.messages())
                .streamingChatModel(modelOfTheInvocation)
                .toolServiceContext(toolServiceContext)
                .toolApprovalResponse(approvalRequest.approveAll())));

        assertThat(resumed.error).isNull();
        assertThat(finalText(resumed)).isEqualTo("It is 42 degrees");
        assertThat(modelOfTheInvocation.requests()).hasSize(2); // the one that suspended, and the one after approval
        assertThat(modelOfTheService.requests()).isEmpty();
    }

    @Test
    void calls_the_current_streaming_model_of_the_ai_service_when_its_parameters_have_none() throws Exception {
        MockStreamingChatModel modelWhenCreated = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel modelWhenSubscribed = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));
        AiServiceContext context = contextWithTools(modelWhenCreated);
        Flow.Publisher<AiServiceStreamingEvent> publisher = eventPublisher(parametersWithTools(context));

        context.streamingChatModel = modelWhenSubscribed;
        Collected<AiServiceStreamingEvent> collected = collect(publisher);

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("Hello");
        assertThat(modelWhenSubscribed.requests()).hasSize(1);
        assertThat(modelWhenCreated.requests()).isEmpty();
    }

    @Test
    void calls_the_streaming_model_of_its_parameters_when_the_ai_service_has_none() throws Exception {
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds(AiMessage.from("Hello"));
        AiServiceContext context = contextWithTools(null);

        Collected<AiServiceStreamingEvent> collected =
                collect(eventPublisher(parametersWithTools(context).streamingChatModel(modelOfTheInvocation)));

        assertThat(collected.error).isNull();
        assertThat(finalText(collected)).isEqualTo("Hello");
    }

    @Test
    void fails_when_neither_its_parameters_nor_the_ai_service_have_a_streaming_model() throws Exception {
        AiServiceTokenStreamParameters.Builder parameters = parametersWithTools(contextWithTools(null));

        assertThatThrownBy(() -> eventPublisher(parameters))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("streamingChatModel cannot be null");
    }

    private static AiServiceContext contextWithTools(StreamingChatModel modelOfTheService) {
        AiServiceContext context = AiServiceContext.create(EventStreamer.class);
        context.streamingChatModel = modelOfTheService;
        context.toolService.tools(List.of(new Tools()));
        return context;
    }

    // the publisher as an integration builds it, without AiServices
    private static AiServiceTokenStreamParameters.Builder parametersWithTools(AiServiceContext context)
            throws NoSuchMethodException {
        return parametersWithTools(context, UserMessage.from("What is the temperature in Berlin?"));
    }

    private static AiServiceTokenStreamParameters.Builder parametersWithTools(
            AiServiceContext context, UserMessage userMessage) throws NoSuchMethodException {
        List<ChatMessage> messages = List.of(userMessage);
        InvocationContext invocationContext = InvocationContext.builder()
                .interfaceName(EventStreamer.class.getName())
                .methodName("chat")
                .chatMemoryId("default")
                .userMessage(userMessage)
                .build();
        return AiServiceTokenStreamParameters.builder()
                .messages(messages)
                .toolServiceContext(context.toolService.createContext(invocationContext, userMessage, messages))
                .context(context)
                .invocationContext(invocationContext)
                .commonGuardrailParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(invocationContext)
                        .build())
                .methodKey(EventStreamer.class.getMethod("chat", String.class));
    }

    private static Flow.Publisher<AiServiceStreamingEvent> eventPublisher(
            AiServiceTokenStreamParameters.Builder parameters) {
        return new AiServiceStreamingEventPublisher(
                parameters.build(), AiServiceStreamingEventPublisher.DEFAULT_BUFFER_SIZE);
    }

    private static <T> Collected<T> collect(Flow.Publisher<T> publisher) throws InterruptedException {
        List<T> items = new ArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(T item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                latch.countDown();
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }
        });

        assertThat(latch.await(10, TimeUnit.SECONDS))
                .as("stream completed within 10s")
                .isTrue();
        return new Collected<>(items, error.get());
    }

    private record Collected<T>(List<T> items, Throwable error) {}

    @Test
    @SuppressWarnings("removal")
    void tool_compensated_event_from_the_deprecated_constructor_does_not_report_the_compensation_error() {
        InvocationContext invocationContext = InvocationContext.builder()
                .interfaceName("Assistant")
                .methodName("chat")
                .build();
        ToolExecution toolExecution = ToolExecution.builder()
                .request(ToolExecutionRequest.builder()
                        .name("credit")
                        .arguments("{}")
                        .build())
                .result(ToolExecutionResult.builder().resultText("credited").build())
                .invocationContext(invocationContext)
                .build();

        AiServiceStreamingEvent.ToolCompensatedEvent event = new AiServiceStreamingEvent.ToolCompensatedEvent(
                toolExecution, CompensationReason.TOOL_EXECUTION_FAILED, invocationContext);

        assertThatThrownBy(event::compensationError)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("does not report whether the compensating action failed");
    }
}
