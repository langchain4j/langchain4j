package dev.langchain4j.agentic;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agentic.internal.AgentInvoker;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.internal.MapperAgentInvoker;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentAiServiceEvent;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.observability.AgentInvocationSuspended;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.observability.PlannerModelResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AgentInvocationIdTest {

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

    public interface StreamingWriter {

        @UserMessage("Write about {{topic}}")
        @Agent(outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    public interface Story {

        @Agent
        String run(@V("topic") String topic);
    }

    public interface Echo {

        @UserMessage("{{text}}")
        @Agent(outputKey = "echo")
        String echo(@V("text") String text);
    }

    static Writer inner;

    public static class Outer {

        @Agent(outputKey = "outer")
        public static String outer(@V("topic") String topic) {
            return inner.write(topic);
        }
    }

    public static class Delegation {

        @Tool
        public String delegate() {
            return inner.write("dragons");
        }
    }

    static class DelegatingPlanner implements Planner {

        @Override
        public Action nextAction(PlanningContext planningContext) {
            inner.write("dragons");
            return done();
        }
    }

    public static class Gate {

        @Agent(outputKey = "approval")
        public static String approve(AgenticScope scope) {
            scope.writeState("gate", new SuspendedResponse<>("gate"));
            throw new AgenticSystemSuspendedException(scope);
        }
    }

    public static class Other {

        @Agent(outputKey = "other")
        public static String other() {
            return "other";
        }
    }

    static class Recorder implements AgentListener {

        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();
        final List<AgentResponse> responses = new CopyOnWriteArrayList<>();
        final List<AgentInvocationError> errors = new CopyOnWriteArrayList<>();
        final List<AgentInvocationSuspended> suspensions = new CopyOnWriteArrayList<>();
        final List<AgentAiServiceEvent> aiServiceEvents = new CopyOnWriteArrayList<>();
        final List<PlannerModelResponse> plannerModelResponses = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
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
        public void onAgentInvocationSuspended(AgentInvocationSuspended agentInvocationSuspended) {
            suspensions.add(agentInvocationSuspended);
        }

        @Override
        public void onAgentAiServiceEvent(AgentAiServiceEvent agentAiServiceEvent) {
            aiServiceEvents.add(agentAiServiceEvent);
        }

        @Override
        public void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) {
            plannerModelResponses.add(plannerModelResponse);
        }

        @Override
        public boolean inheritedBySubagents() {
            return true;
        }

        UUID requestId(String agentName) {
            return requests.stream()
                    .filter(request -> request.agentName().equals(agentName))
                    .map(AgentRequest::invocationId)
                    .findFirst()
                    .orElseThrow();
        }
    }

    private final Recorder recorder = new Recorder();

    @Test
    void the_start_end_and_ai_service_events_of_an_invocation_carry_its_id() {
        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer(MockChatModel.thatResponds("a story")))
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        UUID writerId = recorder.requestId("writer");
        UUID novelId = recorder.requestId("novel");
        assertThat(writerId).isNotNull().isNotEqualTo(novelId);
        assertThat(recorder.responses)
                .extracting(AgentResponse::agentName, AgentResponse::invocationId)
                .containsExactlyInAnyOrder(tuple("writer", writerId), tuple("novel", novelId));
        assertThat(recorder.aiServiceEvents)
                .isNotEmpty()
                .extracting(AgentAiServiceEvent::agentInvocationId)
                .containsOnly(writerId);
    }

    @Test
    void a_failed_invocation_carries_the_id_of_its_start() {
        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer(MockChatModel.thatFails(new IllegalStateException("model down"))))
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons")));

        assertThat(recorder.errors)
                .extracting(AgentInvocationError::agentName, AgentInvocationError::invocationId)
                .containsExactlyInAnyOrder(
                        tuple("writer", recorder.requestId("writer")), tuple("novel", recorder.requestId("novel")));
    }

    @Test
    void an_agent_failing_before_being_invoked_reports_an_error_without_id() {
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .activationCondition(scope -> {
                    throw new IllegalStateException("condition failed");
                })
                .build();

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer)
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons")));

        assertThat(recorder.requests).extracting(AgentRequest::agentName).containsExactly("novel");
        assertThat(recorder.errors)
                .filteredOn(error -> error.agentName().equals("writer"))
                .singleElement()
                .extracting(AgentInvocationError::invocationId)
                .isNull();
    }

    @Test
    void an_agent_called_directly_by_another_agent_does_not_report_its_events_under_that_invocation() {
        inner = AgenticServices.agentBuilder(Writer.class)
                .name("inner")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(recorder)
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(Outer.class)
                .listener(recorder)
                .outputKey("outer")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(recorder.aiServiceEvents)
                .isNotEmpty()
                .allSatisfy(event -> assertThat(event.agentInvocationId()).isNull());
        assertThat(recorder.responses)
                .filteredOn(response -> response.agentName().equals("outer"))
                .singleElement()
                .extracting(AgentResponse::invocationId)
                .isEqualTo(recorder.requestId("outer"));
    }

    @Test
    void an_agent_called_directly_by_an_agent_with_the_same_id_does_not_report_its_events_under_that_invocation() {
        inner = AgenticServices.agentBuilder(Writer.class)
                .name("outer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(recorder)
                .build();
        AgenticServices.sequenceBuilder().subAgents(inner).build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(Outer.class)
                .listener(recorder)
                .outputKey("outer")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(recorder.aiServiceEvents).isNotEmpty().allSatisfy(event -> {
            assertThat(event.agentId())
                    .isEqualTo(recorder.requests.get(1).agentId())
                    .isEqualTo("outer$0");
            assertThat(event.agentInvocationId()).isNull();
        });
    }

    @Test
    void an_agent_called_by_a_tool_of_an_agent_with_the_same_id_does_not_report_its_events_under_that_invocation() {
        Recorder innerRecorder = new Recorder();
        inner = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(innerRecorder)
                .build();
        AgenticServices.sequenceBuilder().subAgents(inner).build();
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(toolCall("delegate", Map.of())), AiMessage.from("a story")))
                .tools(new Delegation())
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(writer)
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(innerRecorder.aiServiceEvents).isNotEmpty().allSatisfy(event -> {
            assertThat(event.agentId()).isEqualTo("writer$0");
            assertThat(event.agentInvocationId()).isNull();
        });
        assertThat(recorder.aiServiceEvents)
                .isNotEmpty()
                .allSatisfy(event -> assertThat(event.agentInvocationId()).isEqualTo(recorder.requestId("writer")));
    }

    @Test
    void an_agent_called_by_the_planner_of_a_workflow_does_not_report_its_events_under_that_invocation() {
        inner = AgenticServices.agentBuilder(Writer.class)
                .name("inner")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(recorder)
                .build();
        UntypedAgent pattern = AgenticServices.plannerBuilder()
                .name("pattern")
                .subAgents(Other.class)
                .outputKey("story")
                .planner(DelegatingPlanner::new)
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(pattern)
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(recorder.aiServiceEvents)
                .isNotEmpty()
                .allSatisfy(event -> assertThat(event.agentInvocationId()).isNull());
    }

    @Test
    void an_agent_called_by_the_hook_of_a_workflow_does_not_take_the_id_of_that_workflow() {
        inner = AgenticServices.agentBuilder(Writer.class)
                .name("inner")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(recorder)
                .build();
        UntypedAgent pattern = AgenticServices.plannerBuilder()
                .name("pattern")
                .subAgents(Other.class)
                .beforeCall(agenticScope -> inner.write("dragons"))
                .planner(() -> new PlannerTokenUsageTest.ChatModelPlanner(
                        MockChatModel.thatResponds("go on").thenRepeats()))
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(pattern)
                .listener(recorder)
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(recorder.aiServiceEvents)
                .isNotEmpty()
                .allSatisfy(event -> assertThat(event.agentInvocationId()).isNull());
        assertThat(recorder.plannerModelResponses)
                .isNotEmpty()
                .extracting(PlannerModelResponse::invocationId)
                .containsOnly(recorder.requestId("pattern"));
    }

    @Test
    void an_invoker_wrapping_an_item_of_a_parallel_mapper_returns_the_mapped_agent() throws Exception {
        Method write = Writer.class.getMethod("write", String.class);
        AgentInvoker invoker =
                AgentInvoker.fromMethod((InternalAgent) writer(MockChatModel.thatResponds("a story")), write);
        MapperAgentInvoker item = new MapperAgentInvoker(invoker, "dragons", 0, "story");

        assertThat(AgentInvoker.fromMethod(item, write).mappedAgent()).isSameAs(invoker);
    }

    @Test
    void the_items_of_a_parallel_mapper_have_their_own_ids_and_name_the_mapped_agent() {
        Echo echo = AgenticServices.agentBuilder(Echo.class)
                .name("echo")
                .chatModel(MockChatModel.thatResponds("echoed").thenRepeats())
                .build();

        AgenticServices.parallelMapperBuilder()
                .name("mapper")
                .subAgents(echo)
                .itemsProvider("texts")
                .outputKey("echoes")
                .listener(recorder)
                .build()
                .invoke(Map.of("texts", List.of("a", "b", "c")));

        List<AgentRequest> items = recorder.requests.stream()
                .filter(request -> request.agent().mappedAgent() != null)
                .toList();
        assertThat(items).hasSize(3);
        assertThat(items).extracting(AgentRequest::invocationId).doesNotHaveDuplicates();
        assertThat(items)
                .allSatisfy(
                        item -> assertThat(item.agent().mappedAgent().name()).isEqualTo("echo"));
        assertThat(recorder.aiServiceEvents)
                .extracting(AgentAiServiceEvent::agentInvocationId)
                .hasSameElementsAs(
                        items.stream().map(AgentRequest::invocationId).toList());
    }

    @Test
    void an_agent_suspending_the_system_and_the_workflows_containing_it_end_their_invocations_as_suspended() {
        UntypedAgent review = AgenticServices.sequenceBuilder()
                .name("review")
                .subAgents(Gate.class)
                .outputKey("approval")
                .build();

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                        .name("publication")
                        .subAgents(review)
                        .listener(recorder)
                        .outputKey("approval")
                        .build()
                        .invoke(Map.of()))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        assertThat(recorder.suspensions)
                .extracting(AgentInvocationSuspended::agentName, AgentInvocationSuspended::invocationId)
                .containsExactlyInAnyOrder(
                        tuple("approve", recorder.requestId("approve")),
                        tuple("review", recorder.requestId("review")),
                        tuple("publication", recorder.requestId("publication")));
        assertThat(recorder.responses).isEmpty();
        assertThat(recorder.errors).isEmpty();
    }

    @Test
    void an_agent_suspending_the_system_in_a_parallel_branch_ends_its_invocation() {
        assertThatThrownBy(() -> AgenticServices.parallelBuilder()
                        .name("review")
                        .subAgents(Gate.class, Other.class)
                        .listener(recorder)
                        .build()
                        .invoke(Map.of()))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        assertThat(recorder.suspensions)
                .extracting(AgentInvocationSuspended::agentName)
                .containsExactlyInAnyOrder("approve", "review");
        assertThat(recorder.responses).extracting(AgentResponse::agentName).containsExactly("other");
    }

    @Test
    void a_standalone_agent_without_a_result_ends_its_invocation() {
        Notifier notifier = AgenticServices.agentBuilder(Notifier.class)
                .name("notifier")
                .chatModel(MockChatModel.thatResponds("done"))
                .listener(recorder)
                .build();

        notifier.notify("dragons");

        assertThat(recorder.responses)
                .singleElement()
                .extracting(AgentResponse::invocationId)
                .isEqualTo(recorder.requestId("notifier"));
    }

    @Test
    void a_listener_can_invoke_another_agent_when_a_standalone_agent_ends() {
        Writer critic = AgenticServices.agentBuilder(Writer.class)
                .name("critic")
                .chatModel(MockChatModel.thatResponds("a review"))
                .listener(recorder)
                .build();
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds("a story"))
                .listener(new AgentListener() {
                    @Override
                    public void afterAgentInvocation(AgentResponse agentResponse) {
                        critic.write((String) agentResponse.output());
                    }
                })
                .build();

        writer.write("dragons");

        assertThat(recorder.requests).extracting(AgentRequest::agentName).containsExactly("critic");
        assertThat(recorder.responses).extracting(AgentResponse::agentName).containsExactly("critic");
    }

    @Test
    void the_model_responses_of_a_planner_carry_the_invocation_id_of_its_agent() {
        AgenticServices.plannerBuilder(Story.class)
                .name("pattern")
                .subAgents(writer(MockChatModel.thatResponds("a story")))
                .outputKey("story")
                .planner(() -> new PlannerTokenUsageTest.ChatModelPlanner(
                        MockChatModel.thatResponds("go on").thenRepeats()))
                .listener(recorder)
                .build()
                .run("dragons");

        assertThat(recorder.plannerModelResponses)
                .isNotEmpty()
                .extracting(PlannerModelResponse::invocationId)
                .containsOnly(recorder.requestId("pattern"));
    }

    public interface Approval {

        @Agent
        String approve(@MemoryId String memoryId);
    }

    private static class AnsweredPlanner implements Planner {

        private AgentInstance human;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            human = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(human);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            planningContext.reportChatModelResponse(
                    ChatResponse.builder().aiMessage(AiMessage.from("approved")).build());
            return done("answered " + planningContext.previousAgentInvocation().output());
        }
    }

    @Test
    void the_model_responses_of_a_planner_given_the_answer_of_a_human_carry_the_invocation_id_of_the_resumed_call() {
        Approval approval = AgenticServices.plannerBuilder(Approval.class)
                .name("approval")
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Approves")
                        .outputKey("answer")
                        .responseProvider(scope -> new SuspendedResponse<>("answer"))
                        .build())
                .planner(AnsweredPlanner::new)
                .agenticScopeStore(new JsonInMemoryAgenticScopeStore())
                .listener(recorder)
                .build();
        AgenticSystemSuspendedException suspended =
                catchThrowableOfType(AgenticSystemSuspendedException.class, () -> approval.approve("session"));
        suspended.scope().completePendingResponse("answer", "yes");

        assertThat(approval.approve("session")).isEqualTo("answered yes");

        List<UUID> callIds = recorder.requests.stream()
                .filter(request -> request.agentName().equals("approval"))
                .map(AgentRequest::invocationId)
                .toList();
        assertThat(callIds).hasSize(2).doesNotContainNull();
        assertThat(recorder.plannerModelResponses)
                .extracting(PlannerModelResponse::invocationId)
                .containsExactly(callIds.get(0), callIds.get(1));
    }

    private static class ParallelReportingPlanner implements Planner {

        private List<AgentInstance> agents;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            planningContext.reportChatModelResponse(
                    ChatResponse.builder().aiMessage(AiMessage.from("both")).build());
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done();
        }
    }

    @Test
    void the_model_responses_of_a_planner_going_on_from_an_answer_given_during_the_call_carry_its_invocation_id() {
        CountDownLatch suspended = new CountDownLatch(1);
        Object payment = AgenticServices.sequenceBuilder()
                .subAgents(
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves")
                                .outputKey("answer")
                                .responseProvider(scope -> new SuspendedResponse<>("answer"))
                                .build(),
                        AgenticServices.agentAction(scope -> scope.writeState("paid", true)))
                .listener(new AgentListener() {
                    @Override
                    public void onAgenticSystemSuspended(AgenticScope agenticScope) {
                        suspended.countDown();
                    }
                })
                .build();
        Object answering = AgenticServices.agentAction(scope -> {
            try {
                assertThat(suspended.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            scope.completePendingResponse("answer", "yes");
        });
        Approval checkout = AgenticServices.plannerBuilder(Approval.class)
                .name("checkout")
                .subAgents(payment, answering)
                .planner(ParallelReportingPlanner::new)
                .outputKey("answer")
                .listener(recorder)
                .build();

        assertThat(checkout.approve("session")).isEqualTo("yes");

        // the call went on from the answer with a new planner, which reported its model response again
        assertThat(recorder.plannerModelResponses)
                .hasSize(2)
                .extracting(PlannerModelResponse::invocationId)
                .containsOnly(recorder.requestId("checkout"));
    }

    @Test
    void the_model_responses_of_a_planner_invoked_by_a_workflow_carry_the_invocation_id_of_its_agent() {
        UntypedAgent pattern = AgenticServices.plannerBuilder()
                .name("pattern")
                .subAgents(writer(MockChatModel.thatResponds("a story")))
                .outputKey("story")
                .planner(() -> new PlannerTokenUsageTest.ChatModelPlanner(
                        MockChatModel.thatResponds("go on").thenRepeats()))
                .build();

        AgenticServices.sequenceBuilder()
                .name("novel")
                .subAgents(pattern)
                .listener(recorder)
                .outputKey("story")
                .build()
                .invoke(Map.of("topic", "dragons"));

        assertThat(recorder.plannerModelResponses)
                .isNotEmpty()
                .extracting(PlannerModelResponse::invocationId)
                .containsOnly(recorder.requestId("pattern"));
    }

    @Test
    void a_workflow_without_listeners_has_no_invocation_id() {
        List<UUID> invocationIds = new CopyOnWriteArrayList<>();
        Planner planner = new Planner() {
            @Override
            public Action nextAction(PlanningContext planningContext) {
                if (planningContext.invocationId() != null) {
                    invocationIds.add(planningContext.invocationId());
                }
                return done();
            }
        };

        AgenticServices.plannerBuilder()
                .subAgents(Other.class)
                .planner(() -> planner)
                .build()
                .invoke(Map.of());
        assertThat(invocationIds).isEmpty();

        AgenticServices.plannerBuilder()
                .name("pattern")
                .subAgents(Other.class)
                .planner(() -> planner)
                .listener(recorder)
                .build()
                .invoke(Map.of());
        assertThat(invocationIds).containsExactly(recorder.requestId("pattern"));
    }

    @Test
    void a_stream_failing_while_a_planner_reads_it_reports_the_id_of_its_invocation() {
        StreamingWriter writer = AgenticServices.agentBuilder(StreamingWriter.class)
                .name("writer")
                .streamingChatModel(MockStreamingChatModel.thatFails(new IllegalStateException("stream broken")))
                .build();

        assertThatThrownBy(() -> AgenticServices.plannerBuilder(Story.class)
                .name("pattern")
                .subAgents(writer)
                .outputKey("story")
                .planner(() -> new PlannerTokenUsageTest.ChatModelPlanner(
                        MockChatModel.thatResponds("go on").thenRepeats()))
                .listener(recorder)
                .build()
                .run("dragons"));

        assertThat(recorder.responses)
                .singleElement()
                .extracting(AgentResponse::invocationId)
                .isEqualTo(recorder.requestId("writer"));
        assertThat(recorder.errors)
                .filteredOn(error -> error.agentName().equals("writer"))
                .singleElement()
                .extracting(AgentInvocationError::invocationId)
                .isEqualTo(recorder.requestId("writer"));
    }

    private static Writer writer(MockChatModel model) {
        return AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(model)
                .build();
    }
}
