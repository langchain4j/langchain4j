package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An agentic system suspended by a human step goes on from the answer, wherever that step is: the question is asked
 * once, and the planner of the system decides what comes next when the answer is there.
 */
// on a thread of their own, since the one waiting for a human cannot be interrupted
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HumanStepResumeTest {

    private static final String MEMORY_ID = "human-step";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    private final JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();

    /** What the agents did, in the order they did it, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    private Object step(String name) {
        return AgenticServices.agentAction(scope -> invoked.add(name));
    }

    private Object human() {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Approves the draft")
                .outputKey("answer")
                .responseProvider(scope -> {
                    invoked.add("ask");
                    return new SuspendedResponse<>("question " + invoked.size());
                })
                .build();
    }

    private Object human(String outputKey, String responseId) {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Asks the " + responseId)
                .outputKey(outputKey)
                .responseProvider(scope -> {
                    invoked.add("ask " + responseId);
                    return new SuspendedResponse<>(responseId);
                })
                .build();
    }

    /**
     * A human step that asks its question on another thread, so the planner goes on before the question is there.
     *
     * @param slow whether the step is still running when the planner goes on, which then finds the question only
     *        where something reads the answer. Otherwise the question can be there before or after that, and the
     *        outcome has to be the same in any order
     */
    private Object asynchronousHuman(boolean slow) {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Approves the draft")
                .outputKey("answer")
                .async(true)
                .responseProvider(scope -> {
                    if (slow) {
                        sleep(100);
                    }
                    invoked.add("ask");
                    return new SuspendedResponse<>("question " + invoked.size());
                })
                .build();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Workflow sequence(Object... subagents) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(subagents)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
    }

    /**
     * Runs the system until it completes, giving the next answer each time it is suspended, and either on the same
     * instance of the system or on a new one, as after a restart.
     */
    private String run(Supplier<Workflow> system, boolean restarted, String... answers) {
        Workflow workflow = system.get();
        for (String answer : answers) {
            Workflow suspended = workflow;
            assertThatThrownBy(() -> suspended.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
            workflow = restarted ? system.get() : suspended;
            AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
            assertThat(scope.pendingResponseIds()).hasSize(1);
            scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), answer);
            invoked.add(answer);
        }
        return workflow.run(MEMORY_ID, "in");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void followed_by_another_agent(boolean restarted) {
        assertThat(run(() -> sequence(step("a"), human(), step("b")), restarted, "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes", "b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_sequence(boolean restarted) {
        assertThat(run(() -> sequence(step("a"), human()), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void alone(boolean restarted) {
        assertThat(run(() -> sequence(human()), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_nested_sequence(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                step("a"),
                                AgenticServices.sequenceBuilder()
                                        .subAgents(step("nested"), human())
                                        .outputKey("answer")
                                        .build(),
                                step("b")),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "nested", "ask", "yes", "b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void in_a_conditional(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                step("a"),
                                AgenticServices.conditionalBuilder()
                                        .subAgents(scope -> true, human())
                                        .build()),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_loop_whose_exit_condition_reads_the_answer(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                AgenticServices.loopBuilder()
                                        .subAgents(step("draft"), human())
                                        .maxIterations(5)
                                        .exitCondition(scope -> "ok".equals(scope.readState("answer")))
                                        .build(),
                                step("publish")),
                        restarted,
                        "shorter",
                        "ok"))
                .isEqualTo("ok");
        assertThat(invoked).containsExactly("draft", "ask", "shorter", "draft", "ask", "ok", "publish");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void first_of_a_loop_whose_exit_condition_reads_the_answer(boolean restarted) {
        assertThat(run(
                        () -> sequence(AgenticServices.loopBuilder()
                                .subAgents(human(), step("revise"))
                                .maxIterations(5)
                                .exitCondition(scope -> "ok".equals(scope.readState("answer")))
                                .build()),
                        restarted,
                        "shorter",
                        "ok"))
                .isEqualTo("ok");
        assertThat(invoked).containsExactly("ask", "shorter", "revise", "ask", "ok");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_loop_that_reaches_its_last_iteration(boolean restarted) {
        assertThat(run(
                        () -> sequence(AgenticServices.loopBuilder()
                                .subAgents(step("draft"), human())
                                .maxIterations(2)
                                .build()),
                        restarted,
                        "one",
                        "two"))
                .isEqualTo("two");
        assertThat(invoked).containsExactly("draft", "ask", "one", "draft", "ask", "two");
    }

    public static class Reader {

        private final List<String> invoked;

        Reader(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "reader", outputKey = "read")
        public String read(@V("answer") String answer) {
            invoked.add("read " + answer);
            return answer;
        }
    }

    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_alone(boolean restarted, boolean slow) {
        assertThat(run(() -> sequence(asynchronousHuman(slow)), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    /** The question is in the store also when it was left once the nested system of its agent had completed. */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_in_a_nested_sequence(boolean restarted, boolean slow) {
        assertThat(run(
                        () -> sequence(AgenticServices.sequenceBuilder()
                                .subAgents(asynchronousHuman(slow))
                                .build()),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_taking_the_answer_as_argument(boolean restarted, boolean slow) {
        assertThat(run(() -> sequence(asynchronousHuman(slow), new Reader(invoked)), restarted, "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "read yes");
    }

    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_reading_the_answer_from_the_scope(boolean restarted, boolean slow) {
        assertThat(run(
                        () -> sequence(
                                asynchronousHuman(slow),
                                AgenticServices.agentAction(
                                        scope -> invoked.add("read " + scope.readState("answer")))),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "read yes");
    }

    /** The agent that completed while the question was still to be left is not invoked again by the resumed call. */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_that_does_not_read_the_answer(boolean restarted, boolean slow) {
        assertThat(run(() -> sequence(asynchronousHuman(slow), step("b")), restarted, "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactlyInAnyOrder("ask", "yes", "b");
    }

    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_in_a_loop_whose_exit_condition_reads_the_answer(boolean restarted, boolean slow) {
        assertThat(run(
                        () -> AgenticServices.loopBuilder(Workflow.class)
                                .subAgents(asynchronousHuman(slow))
                                .maxIterations(5)
                                .exitCondition(scope -> "ok".equals(scope.readState("answer")))
                                .outputKey("answer")
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "shorter",
                        "ok"))
                .isEqualTo("ok");
        assertThat(invoked).containsExactly("ask", "shorter", "ask", "ok");
    }

    /** An activation condition that reads the answer before it is there suspends the system, instead of failing. */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_whose_activation_condition_reads_the_answer(
            boolean restarted, boolean slow) {
        assertThat(run(
                        () -> sequence(
                                asynchronousHuman(slow),
                                AgenticServices.nonAiAgentBuilder(scope -> invoked.add("approved"))
                                        .name("approved")
                                        .outputKey("approved")
                                        .activationCondition(
                                                "approved", scope -> "yes".equals(scope.readState("answer")))
                                        .build()),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "approved");
    }

    /** What the declarative agents did, which are created from their class and cannot get the list of a test. */
    private static final List<String> DECLARATIVE_INVOKED = new CopyOnWriteArrayList<>();

    public static class ApprovedIfYes {

        @Agent(outputKey = "approved")
        public static String approved() {
            DECLARATIVE_INVOKED.add("approved");
            return "approved";
        }

        @ActivationCondition(description = "the answer is yes")
        public static boolean yes(AgenticScope scope) {
            return "yes".equals(scope.readState("answer"));
        }
    }

    /** The same holds for a declarative activation condition, which is invoked by reflection. */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_whose_declarative_activation_condition_reads_the_answer(
            boolean restarted, boolean slow) {
        DECLARATIVE_INVOKED.clear();
        assertThat(run(() -> sequence(asynchronousHuman(slow), ApprovedIfYes.class), restarted, "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
        assertThat(DECLARATIVE_INVOKED).containsExactly("approved");
    }

    /** A streaming agent that reads the answer before it is there suspends the system, instead of failing. */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_a_streaming_agent_reading_the_answer(boolean restarted, boolean slow) {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds("summary").thenRepeats();
        assertThat(run(
                        () -> sequence(
                                asynchronousHuman(slow),
                                AgenticServices.agentBuilder(StreamingSummarizer.class)
                                        .streamingChatModel(model)
                                        .context(scope -> "The answer is " + scope.readState("answer"))
                                        .outputKey("summary")
                                        .build(),
                                step("after")),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "after");
        assertThat(model.requests()).hasSize(1);
    }

    public interface StreamingSummarizer {

        @UserMessage("Summarize {{input}}")
        @Agent
        TokenStream summarize(@V("input") String input);
    }

    public interface AnswerChecker {

        @UserMessage("Check the answer to {{input}}")
        @Agent(outputKey = "checked")
        String check(@V("input") String input);
    }

    public static class AnswerTool {

        @Tool("Returns what the human answered")
        public String answer(InvocationContext invocationContext) {
            AgenticScope scope = (AgenticScope) invocationContext.managedParameters().get(AgenticScope.class);
            return (String) scope.readState("answer");
        }
    }

    /**
     * A tool that reads the answer before it is there suspends the system: this is no failure of the tool to tell
     * the model about, with the default handling of the errors of the tools and with a handler that hides them.
     */
    @ParameterizedTest(name = "restarted: {0}, handler: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void asynchronous_followed_by_an_agent_whose_tool_reads_the_answer(boolean restarted, boolean handler) {
        MockChatModel model = MockChatModel.thatResponds(request -> {
                    List<ChatMessage> messages = request.messages();
                    if (messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage) {
                        return AiMessage.from("checked");
                    }
                    return AiMessage.from(ToolExecutionRequest.builder()
                            .id("1")
                            .name("answer")
                            .arguments("{}")
                            .build());
                })
                .thenRepeats();
        Supplier<Workflow> system = () -> {
            var checker = AgenticServices.agentBuilder(AnswerChecker.class)
                    .chatModel(model)
                    .tools(new AnswerTool());
            if (handler) {
                checker.toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text("the tool failed"));
            }
            return sequence(asynchronousHuman(true), checker.build());
        };

        assertThat(run(system, restarted, "yes")).isEqualTo("yes");

        // what the model was told by the tool, over all its calls
        List<String> toolResults = model.requests().stream()
                .flatMap(request -> request.messages().stream())
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
        assertThat(toolResults).containsExactly("yes");
    }

    public interface FutureChecker {

        @UserMessage("Check the answer to {{input}}")
        @Agent(outputKey = "checked")
        CompletableFuture<String> check(@V("input") String input);
    }

    public static class FailingTool {

        @Tool("Returns what the human answered")
        public String answer() {
            throw new IllegalStateException("secret internal detail");
        }
    }

    /**
     * Suspending for a tool that reads the answer leaves the other failures of the tools to the handler that the
     * agent would have without it. With none configured, that is the default one of the kind of method it has: for
     * a method returning a future the failure of a tool fails the invocation, and is not sent to the model as it
     * is for a blocking one.
     */
    @Test
    void tool_failure_of_an_agent_returning_a_future_fails_the_invocation_by_default() {
        MockChatModel model = MockChatModel.thatResponds(request -> {
                    List<ChatMessage> messages = request.messages();
                    if (messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage) {
                        return AiMessage.from("checked");
                    }
                    return AiMessage.from(ToolExecutionRequest.builder()
                            .id("1")
                            .name("answer")
                            .arguments("{}")
                            .build());
                })
                .thenRepeats();
        FutureChecker checker = AgenticServices.agentBuilder(FutureChecker.class)
                .chatModel(model)
                .tools(new FailingTool())
                .build();

        assertThatThrownBy(() -> checker.check("in").get(10, SECONDS)).hasRootCauseMessage("secret internal detail");
        assertThat(model.requests()).as("the model is not told").hasSize(1);
    }

    /**
     * An asynchronous agent that reads the answer before it is there, also once the call returned suspended, is
     * invoked again by the call that resumes the system, as an agent interrupted on the calling thread is.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asynchronous_agent_reading_the_answer_is_invoked_again_once_it_is_there(boolean restarted)
            throws InterruptedException {
        CountDownLatch interrupted = new CountDownLatch(1);
        AgentMonitor monitor = new AgentMonitor();
        Supplier<Workflow> system = () -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.nonAiAgentBuilder(scope -> {
                                    while (!scope.hasState("answer")) {
                                        sleep(10);
                                    }
                                    try {
                                        String read = "read " + scope.readState("answer");
                                        invoked.add(read);
                                        return read;
                                    } catch (AgenticSystemSuspendedException e) {
                                        interrupted.countDown();
                                        throw e;
                                    }
                                })
                                .name("reader")
                                .outputKey("read")
                                .async(true)
                                .build(),
                        human())
                .outputKey("read")
                .agenticScopeStore(store)
                .listener(monitor)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(interrupted.await(10, SECONDS)).isTrue();

        Workflow resumed = restarted ? system.get() : workflow;
        resumed.getAgenticScope(MEMORY_ID).completePendingResponse("yes");

        assertThat(resumed.run(MEMORY_ID, "in")).isEqualTo("read yes");
        assertThat(invoked).containsExactly("ask", "read yes");
        // the invocation that was interrupted is no failure of the execution, which goes on when it is resumed
        assertThat(monitor.failedExecutions()).isEmpty();
        assertThat(monitor.ongoingExecutions()).isEmpty();
        assertThat(monitor.successfulExecutions()).hasSize(1);
    }

    /** A branch that reads the answer of another branch before it is there is invoked again once it is there. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void branch_of_a_parallel_workflow_reading_the_answer_of_another_branch(boolean restarted) {
        Object reader = AgenticServices.agentAction(scope -> {
            while (!scope.hasState("answer")) {
                sleep(10);
            }
            invoked.add("read " + scope.readState("answer"));
        });
        assertThat(run(
                        () -> sequence(AgenticServices.parallelBuilder()
                                .subAgents(human(), reader)
                                .build()),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "read yes");
    }

    /**
     * A branch whose last agent completes while the question of another branch is awaited is suspended with its
     * work done: the resumed call does not invoke that agent again.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void branch_of_a_parallel_workflow_completing_while_the_question_of_another_branch_is_awaited(boolean restarted) {
        CountDownLatch lastAgentStarted = new CountDownLatch(1);
        Supplier<Workflow> system = () -> {
            Object asking = AgenticServices.sequenceBuilder()
                    .subAgents(AgenticServices.humanInTheLoopBuilder()
                            .description("Approves the draft")
                            .outputKey("answer")
                            .responseProvider(scope -> {
                                try {
                                    assertThat(lastAgentStarted.await(10, SECONDS)).isTrue();
                                } catch (InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                                invoked.add("ask");
                                return new SuspendedResponse<>("question");
                            })
                            .build())
                    .build();
            Object working = AgenticServices.sequenceBuilder()
                    .subAgents(step("a"), AgenticServices.agentAction(scope -> {
                        lastAgentStarted.countDown();
                        while (!scope.hasState("answer")) {
                            sleep(10);
                        }
                        invoked.add("b");
                    }))
                    .build();
            return sequence(
                    AgenticServices.parallelBuilder().subAgents(asking, working).build());
        };

        assertThat(run(system, restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "b", "yes");
    }

    /** The cause chain of a failure is searched for a suspension, and a chain with a cycle fails the call too. */
    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void agent_failing_with_a_cyclic_cause_chain() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);
        Workflow workflow = sequence(AgenticServices.agentAction(scope -> {
            throw first;
        }));

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "input"))
                .isInstanceOf(AgentInvocationException.class);
    }

    public interface Approvals extends AgenticScopeAccess {

        @Agent
        List<String> approve(@MemoryId String memoryId, @V("orders") List<String> orders);
    }

    /** Asks whether its order is approved. */
    public static class Approver {

        private final List<String> invoked;

        Approver(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "approver", outputKey = "approval")
        public Object approve(@V("order") String order) {
            invoked.add("ask " + order);
            return new SuspendedResponse<>("approval of " + order);
        }
    }

    /** A mapper whose agent asks a question for each item returns the answers, in the order of the items. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void agent_of_a_parallel_mapper(boolean restarted) {
        Supplier<Approvals> system = () -> AgenticServices.parallelMapperBuilder(Approvals.class)
                .subAgents(new Approver(invoked))
                .itemsProvider("orders")
                .agenticScopeStore(store)
                .build();
        List<String> orders = List.of("a", "b", "c");
        Approvals approvals = system.get();
        assertThatThrownBy(() -> approvals.approve(MEMORY_ID, orders))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = approvals.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds())
                .containsExactlyInAnyOrder("approval of a", "approval of b", "approval of c");

        // a call made when only some of the answers are there suspends again, and asks nothing
        scope.completePendingResponse("approval of b", "b approved");
        assertThatThrownBy(() -> approvals.approve(MEMORY_ID, orders))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        Approvals resumed = restarted ? system.get() : approvals;
        AgenticScope resumedScope = resumed.getAgenticScope(MEMORY_ID);
        assertThat(resumedScope.pendingResponseIds()).containsExactlyInAnyOrder("approval of a", "approval of c");
        resumedScope.completePendingResponse("approval of c", "c approved");
        resumedScope.completePendingResponse("approval of a", "a approved");

        assertThat(resumed.approve(MEMORY_ID, orders)).containsExactly("a approved", "b approved", "c approved");
        assertThat(invoked).containsExactlyInAnyOrder("ask a", "ask b", "ask c");
    }

    /**
     * The results of a mapper are kept by the position of their items. So a call cannot go on from where the
     * suspended one was with another number of items: it fails, and the next call maps its own items.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapper_resumed_with_another_number_of_items_fails(boolean restarted) {
        Supplier<Approvals> system = () -> AgenticServices.parallelMapperBuilder(Approvals.class)
                .subAgents(new Approver(invoked))
                .itemsProvider("orders")
                .agenticScopeStore(store)
                .build();
        Approvals approvals = system.get();
        assertThatThrownBy(() -> approvals.approve(MEMORY_ID, List.of("a", "b", "c")))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = approvals.getAgenticScope(MEMORY_ID);
        scope.pendingResponseIds().forEach(id -> scope.completePendingResponse(id, id + " given"));

        Approvals resumed = restarted ? system.get() : approvals;
        assertThatThrownBy(() -> resumed.approve(MEMORY_ID, List.of("x", "y")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2 items")
                .hasMessageContaining("3 items");

        // the call that failed is over: the next one is a new call
        assertThatThrownBy(() -> resumed.approve(MEMORY_ID, List.of("x", "y")))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope newScope = resumed.getAgenticScope(MEMORY_ID);
        assertThat(newScope.pendingResponseIds()).containsExactlyInAnyOrder("approval of x", "approval of y");
        newScope.pendingResponseIds().forEach(id -> newScope.completePendingResponse(id, id + " given"));
        assertThat(resumed.approve(MEMORY_ID, List.of("x", "y")))
                .containsExactly("approval of x given", "approval of y given");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void human_step_as_the_agent_of_a_parallel_mapper(boolean restarted) {
        AtomicInteger questions = new AtomicInteger();
        Supplier<Approvals> system = () -> AgenticServices.parallelMapperBuilder(Approvals.class)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Approves an order")
                        .outputKey("approval")
                        .responseProvider(scope -> {
                            invoked.add("ask");
                            return new SuspendedResponse<>("question " + questions.incrementAndGet());
                        })
                        .build())
                .itemsProvider("orders")
                .agenticScopeStore(store)
                .build();
        List<String> orders = List.of("a", "b");
        Approvals approvals = system.get();
        assertThatThrownBy(() -> approvals.approve(MEMORY_ID, orders))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        Approvals resumed = restarted ? system.get() : approvals;
        AgenticScope scope = resumed.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactlyInAnyOrder("question 1", "question 2");
        scope.completePendingResponse("question 1", "answer to question 1");
        scope.completePendingResponse("question 2", "answer to question 2");

        assertThat(resumed.approve(MEMORY_ID, orders))
                .containsExactlyInAnyOrder("answer to question 1", "answer to question 2");
        assertThat(invoked).containsExactly("ask", "ask");
    }

    /** An answer is in the store as soon as it is given, without waiting for the call that resumes the system. */
    @Test
    void answer_given_before_a_restart_is_not_lost() {
        Supplier<Workflow> system = () -> sequence(step("a"), human(), step("b"));
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        workflow.getAgenticScope(MEMORY_ID).completePendingResponse("yes");

        Workflow restarted = system.get();
        assertThat(restarted.getAgenticScope(MEMORY_ID).pendingResponseIds()).isEmpty();
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "b");
    }

    /**
     * With two questions, the call made after the first answer suspends again at once, without invoking any agent:
     * that answer is in the store anyway.
     */
    @Test
    void answer_given_while_another_one_is_awaited_is_not_lost_by_a_restart() {
        Supplier<Workflow> system = () -> sequence(
                AgenticServices.parallelBuilder()
                        .subAgents(human("first", "first question"), human("second", "second question"))
                        .build(),
                AgenticServices.agentAction(scope ->
                        scope.writeState("answer", scope.readState("first") + " and " + scope.readState("second"))));
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        workflow.getAgenticScope(MEMORY_ID).completePendingResponse("first question", "one");
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow restarted = system.get();
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactly("second question");
        assertThat(scope.readState("first")).isEqualTo("one");
        scope.completePendingResponse("second question", "two");

        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("one and two");
        assertThat(invoked).containsExactlyInAnyOrder("ask first question", "ask second question");
    }

    public interface AnswerWorkflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("answer") String answer);
    }

    /**
     * A call refused because one of its arguments would answer the question does not start, so it drops nothing from
     * the scope, like the failure of an asynchronous agent, which stays there until the next call starts.
     */
    @Test
    void refused_call_leaves_the_scope_as_it_found_it() {
        AnswerWorkflow workflow = AgenticServices.sequenceBuilder(AnswerWorkflow.class)
                .subAgents(
                        AgenticServices.nonAiAgentBuilder(scope -> {
                                    throw new IllegalStateException("risk check failed");
                                })
                                .name("risk")
                                .outputKey("risk")
                                .async(true)
                                .build(),
                        human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        // waits for the asynchronous agent, and finds its failure
        assertThatThrownBy(() -> scope.readState("risk")).hasRootCauseMessage("risk check failed");

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "mine"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("completePendingResponse");

        assertThatThrownBy(() -> scope.readState("risk")).hasRootCauseMessage("risk check failed");
        assertThat(scope.pendingResponseIds()).hasSize(1);
        // the call made after the answer resumes: the question is not asked again
        scope.completePendingResponse("yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("in");
        assertThat(invoked).containsExactly("ask");
    }

    /** Returns a question about its input. */
    public static class Asker {

        @Agent(name = "asker", outputKey = "answer")
        public Object ask(@V("input") String input) {
            return new SuspendedResponse<>("question about " + input);
        }
    }

    /**
     * A planner that reads the answers to choose what comes next, and lets out the suspension thrown by reading one
     * that is still awaited.
     */
    private static class AnswersPlanner implements Planner {

        private final List<String> answerKeys;
        private List<AgentInstance> agents;

        AnswersPlanner(String... answerKeys) {
            this.answerKeys = List.of(answerKeys);
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            AgenticScope scope = planningContext.agenticScope();
            return done(answerKeys.stream()
                    .map(key -> String.valueOf(scope.readState(key)))
                    .collect(Collectors.joining(" and ")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_letting_the_suspension_out_is_told_of_its_agent_again_when_resumed(boolean restarted) {
        assertThat(run(
                        () -> AgenticServices.plannerBuilder(Workflow.class)
                                .subAgents(human())
                                .planner(() -> new AnswersPlanner("answer"))
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        // the agent that had completed is not invoked again: the planner is told of it again, with the answer
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_letting_the_suspension_out_is_told_of_its_parallel_agents_again_when_resumed(boolean restarted) {
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(human("first", "first question"), human("second", "second question"))
                .planner(() -> new AnswersPlanner("first", "second"))
                .agenticScopeStore(store)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow resumed = restarted ? system.get() : workflow;
        AgenticScope scope = resumed.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactlyInAnyOrder("first question", "second question");
        scope.completePendingResponse("first question", "yes");

        // one answer is still awaited: the planner is not asked, and nobody is invoked
        assertThatThrownBy(() -> resumed.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        scope.completePendingResponse("second question", "no");

        assertThat(resumed.run(MEMORY_ID, "in")).isEqualTo("yes and no");
        assertThat(invoked).containsExactlyInAnyOrder("ask first question", "ask second question");
    }

    /** Invokes its agent and records the input of each invocation that it is told of. */
    private static class InputPlanner implements Planner {

        private final List<Map<String, Object>> inputs;
        private AgentInstance agent;

        InputPlanner(List<Map<String, Object>> inputs) {
            this.inputs = inputs;
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agent = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agent);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            inputs.add(planningContext.previousAgentInvocation().input());
            return done();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_is_given_the_input_of_the_answered_agent(boolean restarted) {
        List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        assertThat(run(
                        () -> AgenticServices.plannerBuilder(Workflow.class)
                                .subAgents(new Asker())
                                .planner(() -> new InputPlanner(inputs))
                                .outputKey("answer")
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        // when the agent left its question, and when the planner was resumed with the answer
        assertThat(inputs).containsExactly(Map.of("input", "in"), Map.of("input", "in"));
    }

    /** Invokes its agent, and returns what it answered as its result, without reading the scope. */
    private static class AnswerPlanner implements Planner {

        private AgentInstance agent;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agent = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agent);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done("answered " + planningContext.previousAgentInvocation().output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_is_given_the_answer(boolean restarted) {
        assertThat(run(
                        () -> AgenticServices.plannerBuilder(Workflow.class)
                                .subAgents(human())
                                .planner(AnswerPlanner::new)
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "yes"))
                .isEqualTo("answered yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_made_before_the_answer_does_not_ask_again(boolean restarted) {
        Workflow workflow = sequence(step("a"), human());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow calledAgain = restarted ? sequence(step("a"), human()) : workflow;
        assertThatThrownBy(() -> calledAgain.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("a", "ask");

        AgenticScope scope = calledAgain.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactly("question 2");
        scope.completePendingResponse("question 2", "yes");
        assertThat(calledAgain.run(MEMORY_ID, "in")).isEqualTo("yes");
    }

    /**
     * A parallel workflow with a branch that asks a human and then pays, and another one that answers the question
     * once the first is suspended, as a human who answers while the rest of the workflow is still running.
     */
    private Object parallelAnsweredWhileRunning() {
        CountDownLatch branchSuspended = new CountDownLatch(1);
        Object payment = AgenticServices.sequenceBuilder()
                .subAgents(human(), step("pay"))
                .listener(new AgentListener() {
                    @Override
                    public void onAgenticSystemSuspended(AgenticScope scope) {
                        branchSuspended.countDown();
                    }
                })
                .build();
        Object answering = AgenticServices.agentAction(scope -> {
            try {
                assertThat(branchSuspended.await(10, SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), "yes");
            invoked.add("yes");
        });
        return AgenticServices.parallelBuilder()
                .subAgents(payment, answering)
                .outputKey("paid")
                .build();
    }

    /**
     * The branch that asked is suspended until the other one completes, and nothing is left to answer by then: the
     * call goes on from the answer, in place of returning suspended to a caller that would find nothing to answer.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void answered_while_another_parallel_branch_is_running(boolean monitored) {
        AgentMonitor monitor = new AgentMonitor();
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(parallelAnsweredWhileRunning(), step("ship"))
                .outputKey("answer")
                .agenticScopeStore(store);
        if (monitored) {
            builder.listener(monitor);
        }
        Workflow workflow = builder.build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("yes");

        assertThat(invoked).containsExactly("ask", "yes", "pay", "ship");
        assertThat(workflow.getAgenticScope(MEMORY_ID).pendingResponseIds()).isEmpty();
        if (monitored) {
            assertThat(monitor.successfulExecutions()).hasSize(1);
            assertThat(monitor.ongoingExecutions()).isEmpty();
            assertThat(monitor.failedExecutions()).isEmpty();
        }
    }

    /**
     * Invokes its agent and then suspends by itself, with nothing for anybody to answer, as a planner that hands
     * control back to its caller between two steps: it goes on when it is called again.
     */
    public static class YieldingPlanner implements Planner {

        private AgentInstance agent;
        private boolean yielded;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agent = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return yielded ? done() : call(agent);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            yielded = true;
            return suspend();
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("yielded", yielded);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            yielded = Boolean.TRUE.equals(state.get("yielded"));
        }
    }

    /** Only a question that was answered in the meantime makes a suspended call go on by itself. */
    @Test
    void planner_that_suspends_by_itself_still_returns_to_its_caller() {
        Object yielding = AgenticServices.plannerBuilder()
                .subAgents(step("a"))
                .planner(YieldingPlanner::new)
                .build();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(yielding, step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("a");

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("done");
        assertThat(invoked).containsExactly("a", "b");
    }

    public interface Revision extends AgenticScopeAccess {

        @Agent
        String revise(@MemoryId String memoryId, @V("answer") String draft);
    }

    /**
     * An argument of the call with the name of the key that a human has still to answer under would be taken for
     * the answer, and an approval given by calling the agent again.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_with_an_argument_named_as_the_awaited_answer_is_refused(boolean restarted) {
        Supplier<Revision> system = () -> AgenticServices.sequenceBuilder(Revision.class)
                .subAgents(step("a"), human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
        Revision workflow = system.get();
        assertThatThrownBy(() -> workflow.revise(MEMORY_ID, "draft")).isInstanceOf(AgenticSystemSuspendedException.class);

        Revision calledAgain = restarted ? system.get() : workflow;
        assertThatThrownBy(() -> calledAgain.revise(MEMORY_ID, "approved by myself"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the argument 'answer'")
                .hasMessageContaining("pending response 'question 2'")
                .hasMessageContaining("completePendingResponse");

        AgenticScope scope = calledAgain.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).as("still to be answered").containsExactly("question 2");
        assertThat(invoked).containsExactly("a", "ask");
        scope.completePendingResponse("question 2", "yes");
        assertThat(scope.readState("answer")).isEqualTo("yes");
    }

    /**
     * The question can also be left by an asynchronous agent of the previous call, still running when the new call
     * is made: that call waits for the agent before it starts, and is refused then.
     */
    @Test
    void call_with_an_argument_named_as_the_answer_awaited_in_the_meantime_is_refused() {
        AtomicBoolean calledAgain = new AtomicBoolean();
        Revision workflow = AgenticServices.sequenceBuilder(Revision.class)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Approves the draft")
                        .outputKey("answer")
                        .async(true)
                        .responseProvider(scope -> {
                            while (!calledAgain.get()) {
                                sleep(10);
                            }
                            // the second call is waiting for this agent by now: when it is not there yet it finds
                            // the question before it starts, and is refused as well
                            sleep(100);
                            invoked.add("ask");
                            return new SuspendedResponse<>("question");
                        })
                        .build())
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
        // the call ends without waiting for the agent, whose response nothing read
        assertThat(workflow.revise(MEMORY_ID, "draft")).isEqualTo("done");

        calledAgain.set(true);
        assertThatThrownBy(() -> workflow.revise(MEMORY_ID, "approved by myself"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the argument 'answer'")
                .hasMessageContaining("pending response 'question'");

        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).as("still to be answered").containsExactly("question");
        assertThat(invoked).containsExactly("ask");
    }

    public interface WorkflowWithoutMemoryId {

        @Agent
        String run(@V("input") String input);
    }

    /**
     * A call without a memory id works on a scope of its own, which no later call can find to resume it: when the
     * call suspends that scope is discarded, as when it ends, instead of staying in memory and in the store.
     */
    @Test
    void scope_of_a_call_without_memory_id_is_discarded_when_the_call_suspends() {
        List<Object> destroyed = new CopyOnWriteArrayList<>();
        WorkflowWithoutMemoryId workflow = AgenticServices.sequenceBuilder(WorkflowWithoutMemoryId.class)
                .subAgents(step("a"), human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .listener(new AgentListener() {
                    @Override
                    public void beforeAgenticScopeDestroyed(AgenticScope scope) {
                        destroyed.add(scope.memoryId());
                    }
                })
                .build();

        assertThatThrownBy(() -> workflow.run("in"))
                .isInstanceOfSatisfying(AgenticSystemSuspendedException.class, suspension -> {
                    // the caller is still given the scope, with the question
                    assertThat(suspension.scope().pendingResponseIds()).containsExactly("question 2");
                    assertThat(destroyed).containsExactly(suspension.scope().memoryId());
                });
        assertThat(store.getAllKeys()).isEmpty();
    }

    public interface WorkflowWithScope {

        @Agent
        ResultWithAgenticScope<String> run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void answer_given_to_the_suspended_result() {
        WorkflowWithScope workflow = AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(step("a"), human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();

        ResultWithAgenticScope<String> suspended = workflow.run(MEMORY_ID, "in");
        assertThat(suspended.suspended()).isTrue();
        ResultWithAgenticScope<String> completed = suspended.completePendingResponse("yes");

        assertThat(completed.suspended()).isFalse();
        assertThat(completed.result()).isEqualTo("yes");

        // the next call is a new one, and asks its own question
        assertThat(workflow.run(MEMORY_ID, "in").suspended()).isTrue();
        assertThat(invoked).containsExactly("a", "ask", "a", "ask");
    }

    /**
     * A call made before the answer is suspended also when its {@code beforeCall} function reads the answer: its
     * caller gets a suspended result, and the listeners are told of the suspension, as for any other call.
     */
    @Test
    void call_made_before_the_answer_whose_before_call_function_reads_it() {
        AtomicInteger suspensions = new AtomicInteger();
        WorkflowWithScope workflow = AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(step("a"), human())
                .beforeCall(scope -> scope.readState("answer"))
                .outputKey("answer")
                .listener(new AgentListener() {
                    @Override
                    public void onAgenticSystemSuspended(AgenticScope scope) {
                        suspensions.incrementAndGet();
                    }
                })
                .agenticScopeStore(store)
                .build();
        assertThat(workflow.run(MEMORY_ID, "in").suspended()).isTrue();

        ResultWithAgenticScope<String> calledAgain = workflow.run(MEMORY_ID, "in");

        assertThat(calledAgain.suspended()).isTrue();
        assertThat(suspensions).hasValue(2);
        assertThat(calledAgain.completePendingResponse("yes").result()).isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask");
    }
}
