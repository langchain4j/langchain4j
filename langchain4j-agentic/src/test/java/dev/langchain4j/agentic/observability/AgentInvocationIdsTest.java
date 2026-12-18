package dev.langchain4j.agentic.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.AgentListenerSupplier;
import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.ParallelAgent;
import dev.langchain4j.agentic.declarative.ParallelMapperAgent;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every agent invocation reports a unique invocation id, the same on its request and on its response or error, and
 * the id of the planner invocation that triggered it as its parent.
 */
class AgentInvocationIdsTest {

    static class Recorder implements AgentListener {
        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();
        final List<AgentResponse> responses = new CopyOnWriteArrayList<>();
        final List<AgentInvocationError> errors = new CopyOnWriteArrayList<>();
        /** What {@link AgentInvocationContext#current()} returned inside the before callback, by invocation id. */
        final Map<String, Optional<AgentInvocationContext>> currentInBefore = new ConcurrentHashMap<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            currentInBefore.put(agentRequest.invocationId(), Optional.ofNullable(AgentInvocationContext.current()));
            requests.add(agentRequest);
        }

        @Override
        public void afterAgentInvocation(AgentResponse agentResponse) {
            responses.add(agentResponse);
        }

        @Override
        public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
            errors.add(agentInvocationError);
        }

        @Override
        public boolean inheritedBySubagents() {
            return true;
        }

        List<AgentRequest> byName(String name) {
            return requests.stream().filter(r -> r.agentName().equals(name)).toList();
        }

        AgentRequest single(String name) {
            List<AgentRequest> found = byName(name);
            assertThat(found).as("requests of " + name).hasSize(1);
            return found.get(0);
        }
    }

    static Recorder RECORDER;

    @BeforeEach
    void reset() {
        RECORDER = new Recorder();
    }

    // ---- non-AI agents ----

    public static class StepA {
        @Agent(outputKey = "a")
        public static String a() {
            return "A";
        }
    }

    public static class StepB {
        @Agent(outputKey = "b")
        public static String b(@V("a") String a) {
            return a + "B";
        }
    }

    public static class StepC {
        @Agent(outputKey = "c")
        public static String c() {
            return "C";
        }
    }

    public static class Upper {
        @Agent(outputKey = "upper")
        public static String upper(@V("item") String item) {
            return item.toUpperCase();
        }
    }

    public static class Failing {
        @Agent(outputKey = "failed")
        public static String fail() {
            throw new IllegalStateException("boom");
        }
    }

    // ---- agentic systems ----

    public interface Sequence {
        @SequenceAgent(
                outputKey = "b",
                subAgents = {StepA.class, StepB.class})
        String run();

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    public interface InnerSequence {
        @SequenceAgent(
                outputKey = "b",
                subAgents = {StepA.class, StepB.class})
        String inner();
    }

    public interface NestedSequence {
        @SequenceAgent(
                outputKey = "c",
                subAgents = {InnerSequence.class, StepC.class})
        String run();

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    public interface Loop {
        @LoopAgent(
                outputKey = "a",
                maxIterations = 3,
                subAgents = {StepA.class})
        String run();

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    public interface Parallel {
        @ParallelAgent(
                outputKey = "c",
                subAgents = {StepA.class, StepC.class})
        String run();

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    public interface Mapper {
        @ParallelMapperAgent(outputKey = "uppers", subAgent = Upper.class)
        List<String> run(@V("items") List<String> items);

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    public interface FailingSequence {
        @SequenceAgent(
                outputKey = "failed",
                subAgents = {StepA.class, Failing.class})
        String run();

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    @Test
    void sequence_children_point_to_root() {
        AgenticServices.createAgenticSystem(Sequence.class).run();

        AgentRequest root = RECORDER.single("run");
        AgentRequest a = RECORDER.single("a");
        AgentRequest b = RECORDER.single("b");

        assertThat(root.parentInvocationId()).isNull();
        assertThat(a.parentInvocationId()).isEqualTo(root.invocationId());
        assertThat(b.parentInvocationId()).isEqualTo(root.invocationId());
        assertThat(List.of(root.invocationId(), a.invocationId(), b.invocationId()))
                .doesNotHaveDuplicates()
                .doesNotContainNull();
    }

    @Test
    void before_and_after_share_id() {
        AgenticServices.createAgenticSystem(NestedSequence.class).run();

        assertThat(RECORDER.requests).hasSize(5);
        assertThat(RECORDER.responses).hasSize(5);
        for (AgentRequest request : RECORDER.requests) {
            assertThat(RECORDER.responses)
                    .filteredOn(r -> r.invocationId().equals(request.invocationId()))
                    .singleElement()
                    .satisfies(response -> {
                        assertThat(response.agentName()).isEqualTo(request.agentName());
                        assertThat(response.parentInvocationId()).isEqualTo(request.parentInvocationId());
                    });
        }
    }

    @Test
    void nested_sequence_points_to_inner_sequence() {
        AgenticServices.createAgenticSystem(NestedSequence.class).run();

        AgentRequest root = RECORDER.single("run");
        AgentRequest inner = RECORDER.single("inner");
        AgentRequest a = RECORDER.single("a");
        AgentRequest b = RECORDER.single("b");
        AgentRequest c = RECORDER.single("c");

        assertThat(root.parentInvocationId()).isNull();
        assertThat(inner.parentInvocationId()).isEqualTo(root.invocationId());
        assertThat(a.parentInvocationId()).isEqualTo(inner.invocationId());
        assertThat(b.parentInvocationId()).isEqualTo(inner.invocationId());
        assertThat(c.parentInvocationId()).isEqualTo(root.invocationId());
    }

    @Test
    void loop_iterations_get_distinct_ids() {
        AgenticServices.createAgenticSystem(Loop.class).run();

        AgentRequest loop = RECORDER.single("run");
        List<AgentRequest> iterations = RECORDER.byName("a");

        assertThat(iterations).hasSize(3);
        assertThat(iterations).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
        assertThat(iterations)
                .allSatisfy(r -> assertThat(r.parentInvocationId()).isEqualTo(loop.invocationId()));
    }

    @Test
    void parallel_children_point_to_parallel_agent() {
        AgenticServices.createAgenticSystem(Parallel.class).run();

        AgentRequest parallel = RECORDER.single("run");
        AgentRequest a = RECORDER.single("a");
        AgentRequest c = RECORDER.single("c");

        assertThat(a.parentInvocationId()).isEqualTo(parallel.invocationId());
        assertThat(c.parentInvocationId()).isEqualTo(parallel.invocationId());
        assertThat(a.invocationId()).isNotEqualTo(c.invocationId());
    }

    @Test
    void parallel_mapper_items_get_distinct_ids() {
        List<String> result = AgenticServices.createAgenticSystem(Mapper.class).run(List.of("x", "y", "z"));
        assertThat(result).containsExactly("X", "Y", "Z");

        AgentRequest mapper = RECORDER.single("run");
        // each item is invoked by its own instance of the subagent, named after its index
        List<AgentRequest> items = RECORDER.requests.stream()
                .filter(r -> r.agentName().startsWith("upper_"))
                .toList();

        assertThat(items).hasSize(3);
        assertThat(items).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
        assertThat(items).allSatisfy(r -> assertThat(r.parentInvocationId()).isEqualTo(mapper.invocationId()));
        assertThat(RECORDER.responses)
                .filteredOn(r -> r.agentName().startsWith("upper_"))
                .extracting(AgentResponse::invocationId)
                .containsExactlyInAnyOrderElementsOf(
                        items.stream().map(AgentRequest::invocationId).toList());
    }

    @Test
    void error_carries_invocation_id() {
        assertThatThrownBy(
                () -> AgenticServices.createAgenticSystem(FailingSequence.class).run());

        AgentRequest root = RECORDER.single("run");
        AgentRequest failing = RECORDER.single("fail");

        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("fail"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.invocationId()).isEqualTo(failing.invocationId());
                    assertThat(e.parentInvocationId()).isEqualTo(root.invocationId());
                });
        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("run"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.invocationId()).isEqualTo(root.invocationId());
                    assertThat(e.parentInvocationId()).isNull();
                });
    }

    // ---- AI agents ----

    public interface Answerer {
        @UserMessage("{{text}}")
        @Agent(description = "Answers", outputKey = "answer")
        String answer(@V("text") String text);
    }

    @Test
    void standalone_agent_is_root() {
        Answerer answerer = AgenticServices.agentBuilder(Answerer.class)
                .chatModel(MockChatModel.thatResponds("answer"))
                .listener(RECORDER)
                .build();

        answerer.answer("Hello");

        AgentRequest request = RECORDER.single("answer");
        assertThat(request.invocationId()).isNotNull();
        assertThat(request.parentInvocationId()).isNull();
        assertThat(RECORDER.responses)
                .singleElement()
                .satisfies(r -> assertThat(r.invocationId()).isEqualTo(request.invocationId()));
    }

    static class NestedSystemTool {
        @Tool
        String runNestedSystem() {
            return AgenticServices.createAgenticSystem(Sequence.class).run();
        }
    }

    @Test
    void agentic_system_called_from_tool_has_calling_agent_as_parent() {
        Answerer caller = AgenticServices.agentBuilder(Answerer.class)
                .chatModel(callingToolThenAnswering("runNestedSystem"))
                .tools(new NestedSystemTool())
                .build();
        UntypedAgent outer = AgenticServices.sequenceBuilder()
                .name("outer")
                .subAgents(caller)
                .outputKey("answer")
                .listener(RECORDER)
                .build();

        outer.invoke(Map.of("text", "Hello"));

        AgentRequest outerRoot = RECORDER.single("outer");
        AgentRequest callingAgent = RECORDER.single("answer");
        AgentRequest nestedRoot = RECORDER.single("run");

        assertThat(outerRoot.parentInvocationId()).isNull();
        assertThat(callingAgent.parentInvocationId()).isEqualTo(outerRoot.invocationId());
        assertThat(nestedRoot.parentInvocationId()).isEqualTo(callingAgent.invocationId());
        assertThat(RECORDER.single("a").parentInvocationId()).isEqualTo(nestedRoot.invocationId());
        // inside the before callback of the nested root, the current context is the one of the calling agent
        assertThat(RECORDER.currentInBefore.get(nestedRoot.invocationId())).contains(callingAgent.invocationContext());
        assertThat(RECORDER.currentInBefore.get(outerRoot.invocationId())).isEmpty();
    }

    private static ChatModel callingToolThenAnswering(String toolName) {
        return MockChatModel.thatResponds(request -> {
                    List<ChatMessage> messages = request.messages();
                    if (messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage) {
                        return AiMessage.from("answer");
                    }
                    return AiMessage.from(ToolExecutionRequest.builder()
                            .id("1")
                            .name(toolName)
                            .arguments("{}")
                            .build());
                })
                .thenRepeats();
    }

    // ---- async agents, retries, executor-reported errors, suspension ----

    /** Also records the submissions of the asynchronous agents, which only a monitor is notified of. */
    static class SubmissionRecorder extends AgentMonitor {
        final List<AgentRequest> submitted = new CopyOnWriteArrayList<>();
        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public void asyncAgentSubmitted(AgentRequest agentRequest) {
            submitted.add(agentRequest);
            super.asyncAgentSubmitted(agentRequest);
        }

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            requests.add(agentRequest);
            super.beforeAgentInvocation(agentRequest);
        }
    }

    private static AgentRequest singleOf(List<AgentRequest> requests, String name) {
        List<AgentRequest> found =
                requests.stream().filter(r -> r.agentName().equals(name)).toList();
        assertThat(found).as("requests of " + name).hasSize(1);
        return found.get(0);
    }

    private static Object asyncTracker(AtomicInteger attempts, int failingAttempts) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (attempts.incrementAndGet() <= failingAttempts) {
                        throw new IllegalStateException("tracker temporarily down");
                    }
                    return "tracked";
                })
                .name("tracker")
                .inputs(new AgentArgument(String.class, "ticket"))
                .outputKey("status")
                .async(true)
                .build();
    }

    private static Object syncTracker(AtomicInteger attempts, int failingAttempts) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (attempts.incrementAndGet() <= failingAttempts) {
                        throw new IllegalStateException("tracker temporarily down");
                    }
                    return "tracked";
                })
                .name("tracker")
                .inputs(new AgentArgument(String.class, "ticket"))
                .outputKey("status")
                .build();
    }

    private static Object writer() {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> "reply after " + scope.readState("status"))
                .name("writer")
                .inputs(new AgentArgument(String.class, "ticket"))
                .outputKey("reply")
                .build();
    }

    @Test
    void async_submission_and_execution_share_id() {
        SubmissionRecorder recorder = new SubmissionRecorder();
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(asyncTracker(new AtomicInteger(), 0), writer())
                .outputKey("reply")
                .listener(recorder)
                .build();

        Object reply = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> sequence.invoke(Map.of("ticket", "t")));
        assertThat(reply).isEqualTo("reply after tracked");

        AgentRequest submitted = singleOf(recorder.submitted, "tracker");
        AgentRequest executed = singleOf(recorder.requests, "tracker");
        assertThat(submitted.invocationId()).isEqualTo(executed.invocationId());
        assertThat(submitted.parentInvocationId()).isEqualTo(executed.parentInvocationId());
    }

    @Test
    void async_child_points_to_planner() {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(asyncTracker(new AtomicInteger(), 0), writer())
                .outputKey("reply")
                .listener(RECORDER)
                .build();

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> sequence.invoke(Map.of("ticket", "t")));

        AgentRequest root = RECORDER.single("root");
        AgentRequest tracker = RECORDER.single("tracker");
        assertThat(tracker.parentInvocationId()).isEqualTo(root.invocationId());
        assertThat(tracker.invocationId()).isNotEqualTo(root.invocationId());
        assertThat(RECORDER.responses)
                .filteredOn(r -> r.agentName().equals("tracker"))
                .singleElement()
                .satisfies(r -> assertThat(r.invocationId()).isEqualTo(tracker.invocationId()));
    }

    @Test
    void async_retry_gets_new_id_same_parent() {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(asyncTracker(new AtomicInteger(), 1), writer())
                .outputKey("reply")
                .errorHandler(errorContext -> ErrorRecoveryResult.retry())
                .listener(RECORDER)
                .build();

        Object reply = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> sequence.invoke(Map.of("ticket", "t")));
        assertThat(reply).isEqualTo("reply after tracked");

        AgentRequest root = RECORDER.single("root");
        List<AgentRequest> attempts = RECORDER.byName("tracker");
        assertThat(attempts).hasSize(2);
        assertThat(attempts).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
        assertThat(attempts).allSatisfy(r -> assertThat(r.parentInvocationId()).isEqualTo(root.invocationId()));
        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("tracker"))
                .singleElement()
                .satisfies(e ->
                        assertThat(e.invocationId()).isEqualTo(attempts.get(0).invocationId()));
    }

    @Test
    void sync_retry_gets_new_id_same_parent() {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(syncTracker(new AtomicInteger(), 1), writer())
                .outputKey("reply")
                .errorHandler(errorContext -> ErrorRecoveryResult.retry())
                .listener(RECORDER)
                .build();

        assertThat(sequence.invoke(Map.of("ticket", "t"))).isEqualTo("reply after tracked");

        AgentRequest root = RECORDER.single("root");
        List<AgentRequest> attempts = RECORDER.byName("tracker");
        assertThat(attempts).hasSize(2);
        assertThat(attempts).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
        assertThat(attempts).allSatisfy(r -> assertThat(r.parentInvocationId()).isEqualTo(root.invocationId()));
        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("tracker"))
                .singleElement()
                .satisfies(e ->
                        assertThat(e.invocationId()).isEqualTo(attempts.get(0).invocationId()));
    }

    public interface StreamingWriter {
        @UserMessage("Write a story about {{topic}}")
        @Agent(description = "Writes a story", outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    @Test
    void token_stream_failure_keeps_invocation_id() {
        StreamingWriter streamingWriter = AgenticServices.agentBuilder(StreamingWriter.class)
                .streamingChatModel(MockStreamingChatModel.thatFails(new RuntimeException("stream failed")))
                .build();
        // the stream is consumed by the sequence, since the writer is not its last subagent
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(streamingWriter, writer())
                .outputKey("reply")
                .listener(RECORDER)
                .build();

        assertThatThrownBy(() -> sequence.invoke(Map.of("topic", "cats", "ticket", "t")))
                .hasRootCauseMessage("stream failed");

        AgentRequest root = RECORDER.single("root");
        AgentRequest write = RECORDER.single("write");
        // the method of the agent returned the stream, failing only when consumed by the executor
        assertThat(RECORDER.responses)
                .filteredOn(r -> r.agentName().equals("write"))
                .singleElement()
                .satisfies(r -> assertThat(r.invocationId()).isEqualTo(write.invocationId()));
        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("write"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.invocationId()).isEqualTo(write.invocationId());
                    assertThat(e.parentInvocationId()).isEqualTo(root.invocationId());
                });
    }

    @Test
    void activation_condition_failure_points_to_parent() {
        Object guarded = AgenticServices.<Object>nonAiAgentBuilder(scope -> "guarded")
                .name("guarded")
                .outputKey("guarded")
                .activationCondition("always fails", scope -> {
                    throw new IllegalStateException("condition failed");
                })
                .build();
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(guarded)
                .outputKey("guarded")
                .listener(RECORDER)
                .build();

        assertThatThrownBy(() -> sequence.invoke(Map.of())).hasRootCauseMessage("condition failed");

        AgentRequest root = RECORDER.single("root");
        // the agent was never invoked: its failed activation is reported as an invocation of its own
        assertThat(RECORDER.byName("guarded")).isEmpty();
        assertThat(RECORDER.errors)
                .filteredOn(e -> e.agentName().equals("guarded"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.invocationId()).isNotNull().isNotEqualTo(root.invocationId());
                    assertThat(e.parentInvocationId()).isEqualTo(root.invocationId());
                });
    }

    public interface AskName {
        @HumanInTheLoop(description = "Asks the user for the name", outputKey = "name")
        static Object askName() {
            return new SuspendedResponse<String>("name");
        }
    }

    public static class Greet {
        @Agent(description = "Greets the user", outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }
    }

    public interface Greeter {
        @SequenceAgent(
                outputKey = "greeting",
                subAgents = {AskName.class, Greet.class})
        ResultWithAgenticScope<String> greetUser(@MemoryId String id);

        @AgentListenerSupplier
        static AgentListener listener() {
            return RECORDER;
        }
    }

    @Test
    void resume_creates_new_ids() {
        var result = AgenticServices.createAgenticSystem(Greeter.class).greetUser("ids-session");
        assertThat(result.suspended()).isTrue();
        AgentRequest suspendedRoot = RECORDER.single("greetUser");
        AgentRequest askName = RECORDER.single("askName");
        assertThat(askName.parentInvocationId()).isEqualTo(suspendedRoot.invocationId());

        result = result.completePendingResponse("Mario");
        assertThat(result.result()).isEqualTo("Hello Mario");

        List<AgentRequest> roots = RECORDER.byName("greetUser");
        assertThat(roots).hasSize(2);
        AgentRequest resumedRoot = roots.get(1);
        assertThat(resumedRoot.invocationId()).isNotEqualTo(suspendedRoot.invocationId());
        assertThat(resumedRoot.parentInvocationId()).isNull();
        assertThat(RECORDER.single("greet").parentInvocationId()).isEqualTo(resumedRoot.invocationId());
        // nothing is persisted: every invocation after the resume has a new id
        assertThat(RECORDER.requests).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
    }
}
