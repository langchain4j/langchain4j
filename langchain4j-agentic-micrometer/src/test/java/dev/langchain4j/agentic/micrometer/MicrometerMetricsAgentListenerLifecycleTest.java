package dev.langchain4j.agentic.micrometer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.spi.services.CompletableFutureAdapter;
import dev.langchain4j.spi.services.PublisherAdapter;
import dev.langchain4j.spi.services.TokenStreamAdapter;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class MicrometerMetricsAgentListenerLifecycleTest {

    public interface Writer {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        String write(@V("topic") String topic);
    }

    public interface Notifier {

        @UserMessage("Notify about {{topic}}")
        @Agent
        void notify(@V("topic") String topic);
    }

    public interface Novel {

        @Agent(outputKey = "story")
        String write(@V("topic") String topic);
    }

    public interface ReactiveNovel {

        @Agent(outputKey = "story")
        Flow.Publisher<String> write(@V("topic") String topic);
    }

    public interface ReactiveLibrary {

        @Agent(outputKey = "story")
        ResultWithAgenticScope<Flow.Publisher<String>> write(@V("topic") String topic);
    }

    public record ReactiveBox<T>(Flow.Publisher<T> publisher) {}

    public static class ReactiveBoxAdapter implements PublisherAdapter {

        @Override
        public boolean canAdapt(Type type) {
            return type instanceof ParameterizedType parameterized && parameterized.getRawType() == ReactiveBox.class;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object fromPublisher(Type type, Flow.Publisher<?> publisher) {
            return new ReactiveBox<>((Flow.Publisher<Object>) publisher);
        }
    }

    public interface BoxWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        ReactiveBox<String> write(@V("topic") String topic);
    }

    public interface BoxNovel {

        @Agent(outputKey = "story")
        ReactiveBox<String> write(@V("topic") String topic);
    }

    public interface BoxLibrary {

        @Agent(outputKey = "story")
        ResultWithAgenticScope<ReactiveBox<String>> write(@V("topic") String topic);
    }

    public interface FutureWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        CompletableFuture<String> write(@V("topic") String topic);
    }

    public interface FutureNovel {

        @Agent(outputKey = "story")
        CompletableFuture<String> write(@V("topic") String topic);
    }

    public record FutureBox<T>(CompletableFuture<T> future) {}

    public static class FutureBoxAdapter implements CompletableFutureAdapter {

        @Override
        public boolean canAdapt(Type type) {
            return type instanceof ParameterizedType parameterized && parameterized.getRawType() == FutureBox.class;
        }

        @Override
        public CompletableFuture<?> toCompletableFuture(Object asyncValue) {
            return ((FutureBox<?>) asyncValue).future();
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object fromCompletableFuture(Type type, CompletableFuture<?> future) {
            return new FutureBox<>((CompletableFuture<Object>) future);
        }
    }

    public interface FutureBoxWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        FutureBox<String> write(@V("topic") String topic);
    }

    public interface FutureBoxNovel {

        @Agent(outputKey = "story")
        FutureBox<String> write(@V("topic") String topic);
    }

    public interface ScopedReactiveNovel {

        @Agent(outputKey = "story")
        ResultWithAgenticScope<Flow.Publisher<String>> write(@V("topic") String topic);
    }

    public record TokenStreamBox(TokenStream tokenStream) {}

    public static class TokenStreamBoxAdapter implements TokenStreamAdapter {

        @Override
        public boolean canAdaptTokenStreamTo(Type type) {
            return type == TokenStreamBox.class;
        }

        @Override
        public Object adapt(TokenStream tokenStream) {
            return new TokenStreamBox(tokenStream);
        }
    }

    public interface TokenStreamBoxWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        TokenStreamBox write(@V("topic") String topic);
    }

    public interface TokenStreamBoxNovel {

        @Agent(outputKey = "story")
        TokenStreamBox write(@V("topic") String topic);
    }

    public interface StreamingWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    public interface ReactiveWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        Flow.Publisher<String> write(@V("topic") String topic);
    }

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerMetricsAgentListener listener = new MicrometerMetricsAgentListener(registry);

    @Test
    void records_a_reactive_agent_once_per_subscription_and_not_when_it_returns_its_stream() throws Exception {
        ReactiveWriter writer = AgenticServices.agentBuilder(ReactiveWriter.class)
                .name("writer")
                .streamingChatModel(
                        MockStreamingChatModel.thatStreams("a", "story").thenRepeats())
                .listener(listener)
                .build();

        Flow.Publisher<String> stream = writer.write("dragons");

        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();

        consume(stream);
        consume(stream);

        await().untilAsserted(() -> assertThat(
                        registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(Timer::count)
                .containsExactly(2L));
        Timer duration = registry.get("gen_ai.invoke_agent.duration").timer();
        assertThat(duration.getId().getTag("outcome")).isEqualTo("SUCCESS");
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_nothing_for_a_reactive_stream_that_is_never_subscribed_to() {
        ReactiveWriter writer = AgenticServices.agentBuilder(ReactiveWriter.class)
                .name("writer")
                .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                .listener(listener)
                .build();

        writer.write("dragons");

        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_the_agent_whose_reactive_stream_a_workflow_returns_and_no_duration_of_that_workflow()
            throws Exception {
        ReactiveWriter writer = AgenticServices.agentBuilder(ReactiveWriter.class)
                .name("writer")
                .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                .build();
        ReactiveNovel novel = AgenticServices.sequenceBuilder(ReactiveNovel.class)
                .name("novel")
                .subAgents(writer)
                .listener(listener)
                .outputKey("story")
                .build();

        Flow.Publisher<String> stream = novel.write("dragons");

        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
        assertThat(activeInvocations()).isZero();

        consume(stream);

        await().untilAsserted(() -> assertThat(
                        registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(timer -> timer.getId().getTag("gen_ai.agent.name"), Timer::count)
                .containsExactly(tuple("writer", 1L)));
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_the_agent_and_no_workflow_returning_its_stream_as_the_type_of_a_reactive_library() throws Exception {
        BoxWriter writer = AgenticServices.agentBuilder(BoxWriter.class)
                .name("writer")
                .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                .build();
        BoxNovel novel = AgenticServices.sequenceBuilder(BoxNovel.class)
                .name("novel")
                .subAgents(writer)
                .outputKey("story")
                .build();
        BoxLibrary library = AgenticServices.sequenceBuilder(BoxLibrary.class)
                .name("library")
                .subAgents(novel)
                .listener(listener)
                .outputKey("story")
                .build();

        consume(library.write("dragons").result().publisher());

        await().untilAsserted(() -> assertThat(
                        registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(timer -> timer.getId().getTag("gen_ai.agent.name"), Timer::count)
                .containsExactly(tuple("writer", 1L)));
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_no_success_of_a_workflow_returning_a_future_that_fails() {
        MockChatModel failing = MockChatModel.thatFails(new IllegalStateException("model down"));
        FutureNovel novel = AgenticServices.sequenceBuilder(FutureNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(FutureWriter.class)
                        .name("writer")
                        .chatModel(failing)
                        .build())
                .listener(listener)
                .outputKey("story")
                .build();

        assertThat(novel.write("dragons")).failsWithin(5, SECONDS);

        assertOnlyTheWriterFailed();
    }

    @Test
    void records_no_success_of_a_workflow_returning_a_future_as_the_type_of_a_reactive_library() {
        MockChatModel failing = MockChatModel.thatFails(new IllegalStateException("model down"));
        FutureBoxNovel novel = AgenticServices.sequenceBuilder(FutureBoxNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(FutureBoxWriter.class)
                        .name("writer")
                        .chatModel(failing)
                        .build())
                .listener(listener)
                .outputKey("story")
                .build();

        assertThat(novel.write("dragons").future()).failsWithin(5, SECONDS);

        assertOnlyTheWriterFailed();
    }

    @Test
    void records_no_duration_of_a_nested_workflow_returning_a_stream_with_its_scope() {
        ScopedReactiveNovel novel = AgenticServices.sequenceBuilder(ScopedReactiveNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(ReactiveWriter.class)
                        .name("writer")
                        .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                        .build())
                .outputKey("story")
                .build();

        AgenticServices.sequenceBuilder()
                .name("library")
                .subAgents(novel)
                .listener(listener)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(registry.find("gen_ai.invoke_agent.duration")
                        .tag("gen_ai.agent.name", "novel")
                        .timers())
                .isEmpty();
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_no_duration_of_a_workflow_returning_a_stream_adapted_from_a_token_stream() {
        TokenStreamBoxNovel novel = AgenticServices.sequenceBuilder(TokenStreamBoxNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(TokenStreamBoxWriter.class)
                        .name("writer")
                        .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                        .build())
                .listener(listener)
                .outputKey("story")
                .build();

        assertThat(novel.write("dragons")).isInstanceOf(TokenStreamBox.class);

        assertThat(registry.find("gen_ai.invoke_agent.duration")
                        .tag("gen_ai.agent.name", "novel")
                        .timers())
                .isEmpty();
    }

    @Test
    void records_the_success_of_a_workflow_declared_to_return_a_stream_that_returns_none() {
        BoxNovel novel = AgenticServices.sequenceBuilder(BoxNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(BoxWriter.class)
                        .name("writer")
                        .streamingChatModel(MockStreamingChatModel.thatStreams("a", "story"))
                        .activationCondition(agenticScope -> false)
                        .build())
                .listener(listener)
                .outputKey("story")
                .build();

        assertThat(novel.write("dragons")).isNull();

        assertThat(registry.get("gen_ai.invoke_agent.duration")
                        .tag("gen_ai.agent.name", "novel")
                        .tag("outcome", "SUCCESS")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(activeInvocations()).isZero();
    }

    @Test
    void counts_the_failure_of_an_agent_returning_a_future_that_fails_before_its_ai_service_starts() {
        FutureNovel novel = AgenticServices.sequenceBuilder(FutureNovel.class)
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(FutureWriter.class)
                        .name("writer")
                        .chatModel(MockChatModel.thatResponds("a story"))
                        .chatMemoryProvider(memoryId -> {
                            throw new IllegalStateException("no memory");
                        })
                        .build())
                .listener(listener)
                .outputKey("story")
                .build();

        assertThat(novel.write("dragons")).failsWithin(5, SECONDS);

        assertThat(registry.find("langchain4j.agent.invocations").counters())
                .extracting(
                        counter -> counter.getId().getTag("gen_ai.agent.name"),
                        counter -> counter.getId().getTag("outcome"),
                        Counter::count)
                .containsExactly(tuple("writer", "ERROR", 1.0));
        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void records_no_success_of_workflows_returning_a_reactive_stream_that_fails_after_its_subscription()
            throws Exception {
        ReactiveWriter writer = AgenticServices.agentBuilder(ReactiveWriter.class)
                .name("writer")
                .streamingChatModel(
                        MockStreamingChatModel.thatStreams("a").andFails(new IllegalStateException("model down")))
                .build();
        ReactiveNovel novel = AgenticServices.sequenceBuilder(ReactiveNovel.class)
                .name("novel")
                .subAgents(writer)
                .outputKey("story")
                .build();
        ReactiveLibrary library = AgenticServices.sequenceBuilder(ReactiveLibrary.class)
                .name("library")
                .subAgents(novel)
                .listener(listener)
                .outputKey("story")
                .build();

        consume(library.write("dragons").result());

        assertOnlyTheWriterFailed();
    }

    @Test
    void keeps_nothing_for_the_completed_invocations_of_an_agent_without_a_result() throws Exception {
        Notifier notifier = AgenticServices.agentBuilder(Notifier.class)
                .name("notifier")
                .chatModel(MockChatModel.thatResponds("done").thenRepeats())
                .listener(listener)
                .build();

        for (int i = 0; i < 10; i++) {
            notifier.notify("dragons");
        }
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            CompletableFuture.allOf(IntStream.range(0, 10)
                            .mapToObj(i -> CompletableFuture.runAsync(() -> notifier.notify("dragons"), executor))
                            .toArray(CompletableFuture[]::new))
                    .get(5, SECONDS);
        } finally {
            executor.shutdown();
        }

        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().count()).isEqualTo(20);
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void keeps_nothing_for_the_invocations_of_an_agent_without_a_result_whose_tags_cannot_be_computed() {
        MicrometerMetricsAgentListener taggingListener = MicrometerMetricsAgentListener.builder()
                .meterRegistry(registry)
                .tags(agenticScope -> {
                    throw new IllegalStateException("no tenant");
                })
                .build();
        Notifier notifier = AgenticServices.agentBuilder(Notifier.class)
                .name("notifier")
                .chatModel(MockChatModel.thatResponds("done").thenRepeats())
                .listener(taggingListener)
                .build();

        for (int i = 0; i < 10; i++) {
            notifier.notify("dragons");
        }

        assertThat(registry.getMeters()).isEmpty();
        assertThat(taggingListener.pendingInvocations()).isZero();
    }

    @Test
    void records_the_workflow_and_not_its_agent_whose_tags_cannot_be_computed() {
        AtomicInteger calls = new AtomicInteger();
        MicrometerMetricsAgentListener taggingListener = MicrometerMetricsAgentListener.builder()
                .meterRegistry(registry)
                .tags(agenticScope -> {
                    if (calls.incrementAndGet() == 2) {
                        throw new IllegalStateException("no tenant");
                    }
                    return Tags.of("tenant", "acme");
                })
                .build();
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer)
                .listener(taggingListener)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(calls).hasValue(2);
        assertThat(registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(timer -> timer.getId().getTag("gen_ai.agent.name"), Timer::count)
                .containsExactly(tuple("novel", 1L));
        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().getId().getTag("tenant"))
                .isEqualTo("acme");
        assertThat(registry.getMeters())
                .allSatisfy(meter ->
                        assertThat(meter.getId().getTag("gen_ai.agent.name")).isNotEqualTo("writer"));
        assertThat(taggingListener.pendingInvocations()).isZero();
    }

    @Test
    void records_the_agent_and_not_its_workflow_whose_tags_cannot_be_computed() {
        AtomicInteger calls = new AtomicInteger();
        MicrometerMetricsAgentListener taggingListener = MicrometerMetricsAgentListener.builder()
                .meterRegistry(registry)
                .tags(agenticScope -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new IllegalStateException("no tenant");
                    }
                    return Tags.of("tenant", "acme");
                })
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(AgenticServices.agentBuilder(Writer.class)
                        .name("writer")
                        .chatModel(MockChatModel.thatResponds("a story"))
                        .build())
                .listener(taggingListener)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(timer -> timer.getId().getTag("gen_ai.agent.name"), Timer::count)
                .containsExactly(tuple("writer", 1L));
        assertThat(taggingListener.pendingInvocations()).isZero();
    }

    @Test
    void records_nothing_for_a_suspended_workflow_whose_tags_cannot_be_computed() {
        AtomicInteger calls = new AtomicInteger();
        MicrometerMetricsAgentListener taggingListener = MicrometerMetricsAgentListener.builder()
                .meterRegistry(registry)
                .tags(agenticScope -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new IllegalStateException("no tenant");
                    }
                    return Tags.of("tenant", "acme");
                })
                .build();

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                        .name("review")
                        .subAgents(AgenticServices.humanInTheLoopBuilder()
                                .description("Human approval")
                                .outputKey("approval")
                                .responseProvider(agenticScope -> new SuspendedResponse<>("approval"))
                                .build())
                        .listener(taggingListener)
                        .outputKey("approval")
                        .build()
                        .invoke(Map.of("topic", "dragons")))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        assertThat(registry.find("gen_ai.invoke_agent.duration")
                        .tag("gen_ai.agent.name", "review")
                        .timers())
                .isEmpty();
        assertThat(taggingListener.pendingInvocations()).isZero();
    }

    @Test
    void records_nothing_for_an_agent_whose_tags_cannot_be_computed_and_computes_them_once() {
        AtomicInteger calls = new AtomicInteger();
        MicrometerMetricsAgentListener taggingListener = MicrometerMetricsAgentListener.builder()
                .meterRegistry(registry)
                .tags(agenticScope -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new IllegalStateException("no tenant");
                    }
                    return Tags.of("tenant", "acme");
                })
                .build();
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(taggingListener)
                .build();

        writer.write("dragons");

        assertThat(calls).hasValue(1);
        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
        assertThat(taggingListener.pendingInvocations()).isZero();
    }

    @Test
    void counts_once_the_failure_of_an_agent_whose_activation_condition_throws() {
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .activationCondition(agenticScope -> {
                    throw new IllegalStateException("no condition");
                })
                .build();

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer)
                .listener(listener)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons")));

        assertThat(registry.find("langchain4j.agent.invocations").counters())
                .extracting(
                        counter -> counter.getId().getTag("gen_ai.agent.name"),
                        counter -> counter.getId().getTag("langchain4j.agent.parent.name"),
                        counter -> counter.getId().getTag("outcome"),
                        Counter::count)
                .containsExactly(tuple("writer", "novel", "ERROR", 1.0));
        assertThat(registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(timer -> timer.getId().getTag("gen_ai.agent.name"))
                .containsExactly("novel");
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    @Test
    void counts_once_the_failure_of_an_agent_whose_stream_fails_while_its_workflow_reads_it() {
        StreamingWriter writer = AgenticServices.agentBuilder(StreamingWriter.class)
                .name("writer")
                .streamingChatModel(MockStreamingChatModel.thatFails(new IllegalStateException("model down")))
                .build();

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder(Novel.class)
                .name("novel")
                .subAgents(writer)
                .listener(listener)
                .outputKey("story")
                .build()
                .write("dragons"));

        await().atMost(5, SECONDS).until(() -> listener.pendingInvocations() == 0);
        assertThat(registry.find("langchain4j.agent.invocations").counters())
                .extracting(
                        counter -> counter.getId().getTag("gen_ai.agent.name"),
                        counter -> counter.getId().getTag("outcome"),
                        Counter::count)
                .containsExactly(tuple("writer", "ERROR", 1.0));
    }

    @Test
    void counts_the_failure_of_an_agent_that_failed_before_being_invoked() {
        AgenticScope agenticScope = mock(AgenticScope.class);
        AgentInstance parent = mock(AgentInstance.class);
        when(parent.name()).thenReturn("novel");
        AgentInstance mcpAgent = mock(AgentInstance.class);
        when(mcpAgent.name()).thenReturn("lookup");
        when(mcpAgent.topology()).thenReturn(AgenticSystemTopology.NON_AI_AGENT);
        when(mcpAgent.parent()).thenReturn(parent);

        listener.onAgentInvocationError(new AgentInvocationError(
                agenticScope, mcpAgent, Map.of(), new AgentInvocationException("no tool", new RuntimeException())));

        assertThat(registry.get("langchain4j.agent.invocations")
                        .tags(
                                "gen_ai.agent.name",
                                "lookup",
                                "langchain4j.agent.parent.name",
                                "novel",
                                "outcome",
                                "ERROR")
                        .counter()
                        .count())
                .isEqualTo(1);
        assertThat(registry.find("gen_ai.invoke_agent.duration").timers()).isEmpty();
    }

    @Test
    void registers_again_the_meters_removed_from_the_registry() {
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story").thenRepeats())
                .listener(listener)
                .build();
        writer.write("dragons");
        Meter duration = registry.get("gen_ai.invoke_agent.duration").timer();

        registry.remove(duration);
        writer.write("dragons");

        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().count()).isEqualTo(1);

        registry.clear();
        writer.write("dragons");

        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("gen_ai.invoke_agent.inference_calls").summary().count())
                .isEqualTo(1);
    }

    @Test
    void records_on_registered_meters_after_meters_were_removed_while_being_recorded() throws Exception {
        Writer writer = writer("writer", listener);
        AtomicBoolean recording = new AtomicBoolean(true);
        Thread removing = new Thread(() -> {
            while (recording.get()) {
                registry.clear();
            }
        });
        removing.start();
        for (int i = 0; i < 2_000; i++) {
            writer.write("dragons");
        }
        recording.set(false);
        removing.join();
        registry.clear();

        writer.write("dragons");

        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("gen_ai.invoke_agent.inference_calls").summary().count())
                .isEqualTo(1);
        assertThat(registry.find("langchain4j.agent.invocations.active").longTaskTimers())
                .hasSize(1);
    }

    @Test
    void registers_again_a_removed_meter_that_several_agents_share_through_a_meter_filter() {
        registry.config().meterFilter(MeterFilter.ignoreTags("gen_ai.agent.name"));
        MicrometerMetricsAgentListener sharingListener = new MicrometerMetricsAgentListener(registry);
        Writer first = writer("first", sharingListener);
        Writer second = writer("second", sharingListener);
        first.write("dragons");
        second.write("dragons");

        registry.clear();
        first.write("dragons");
        second.write("dragons");

        assertThat(registry.get("gen_ai.invoke_agent.duration").timer().count()).isEqualTo(2);
    }

    private static Writer writer(String name, MicrometerMetricsAgentListener listener) {
        return AgenticServices.agentBuilder(Writer.class)
                .name(name)
                .chatModel(MockChatModel.thatResponds("a story").thenRepeats())
                .listener(listener)
                .build();
    }

    private void assertOnlyTheWriterFailed() {
        await().untilAsserted(() -> assertThat(
                        registry.find("gen_ai.invoke_agent.duration").timers())
                .extracting(
                        timer -> timer.getId().getTag("gen_ai.agent.name"),
                        timer -> timer.getId().getTag("outcome"),
                        Timer::count)
                .containsExactly(tuple("writer", "ERROR", 1L)));
        await().untilAsserted(() -> assertThat(
                        registry.find("langchain4j.agent.invocations").counters())
                .extracting(
                        counter -> counter.getId().getTag("gen_ai.agent.name"),
                        counter -> counter.getId().getTag("outcome"),
                        Counter::count)
                .containsExactly(tuple("writer", "ERROR", 1.0)));
        assertThat(activeInvocations()).isZero();
        assertThat(listener.pendingInvocations()).isZero();
    }

    private long activeInvocations() {
        return registry.find("langchain4j.agent.invocations.active").longTaskTimers().stream()
                .mapToLong(LongTaskTimer::activeTasks)
                .sum();
    }

    static void consume(Flow.Publisher<String> stream) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        stream.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable error) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        assertThat(done.await(5, SECONDS)).isTrue();
    }
}
