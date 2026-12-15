package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.Models.baseModel;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.agentsOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.described;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.first;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * A change of decision: an order waits for the approval of a manager, is approved and confirmed. The approval is
 * then overruled: the scope is rolled back to the checkpoint of its suspension, where it waits for the answer again,
 * and this time the answer is a rejection. The assessment of the order, made before the approval, is not made again.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class ChangeOfDecisionIT {

    private static final String ORDER = "500 laptops for the ACME company, to be paid 90 days after the delivery";

    public interface OrderAssessor {

        @UserMessage("""
                You are a sales analyst. Assess in one sentence the risk of accepting the following order.
                The order is: {{order}}.
                """)
        @Agent(description = "Assesses the risk of an order", outputKey = "assessment")
        String assess(@V("order") String order);
    }

    public interface FulfilmentAgent {

        @UserMessage("""
                Write a confirmation of two sentences to the customer of the following order, which was approved.
                Start your reply with the word CONFIRMED.
                The order is: {{order}}.
                """)
        @Agent(description = "Confirms an approved order to the customer", outputKey = "letter")
        String confirm(@V("order") String order);
    }

    public interface RejectionAgent {

        @UserMessage("""
                Write a letter of two sentences telling the customer that the following order cannot be accepted.
                Start your reply with the word REJECTED.
                The order is: {{order}}.
                Our assessment of it was: {{assessment}}.
                """)
        @Agent(description = "Tells the customer that an order was rejected", outputKey = "letter")
        String reject(@V("order") String order, @V("assessment") String assessment);
    }

    public interface OrderWorkflow extends AgenticScopeAccess {

        @Agent
        String process(@MemoryId String orderId, @V("order") String order);
    }

    @Test
    void go_back_to_the_approval_and_decide_otherwise() {
        AgentMonitor monitor = new AgentMonitor();

        OrderAssessor assessor = AgenticServices.agentBuilder(OrderAssessor.class)
                .chatModel(baseModel())
                .name("assessor")
                .outputKey("assessment")
                .build();
        HumanInTheLoop manager = AgenticServices.humanInTheLoopBuilder()
                .description("Asks a manager whether the order is approved")
                .outputKey("decision")
                .responseProvider(scope -> new SuspendedResponse<>("decision-of-the-manager"))
                .build();
        FulfilmentAgent fulfilment = AgenticServices.agentBuilder(FulfilmentAgent.class)
                .chatModel(baseModel())
                .name("fulfilment")
                .outputKey("letter")
                .build();
        RejectionAgent rejection = AgenticServices.agentBuilder(RejectionAgent.class)
                .chatModel(baseModel())
                .name("rejection")
                .outputKey("letter")
                .build();
        UntypedAgent outcome = AgenticServices.conditionalBuilder()
                .subAgents(scope -> "approved".equals(scope.readState("decision")), fulfilment)
                .subAgents(scope -> !"approved".equals(scope.readState("decision")), rejection)
                .build();

        OrderWorkflow orders = AgenticServices.sequenceBuilder(OrderWorkflow.class)
                .subAgents(assessor, manager, outcome)
                .outputKey("letter")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(monitor)
                .build();

        // the order is assessed, then waits for the manager, who approves it
        assertThatThrownBy(() -> orders.process("order-42", ORDER)).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = orders.getAgenticScope("order-42");
        String assessment = scope.readState("assessment", "");
        scope.completePendingResponse("approved");
        String confirmation = orders.process("order-42", ORDER);
        System.out.println("Confirmation: " + confirmation);
        assertThat(confirmation).containsIgnoringCase("confirmed");

        // the approval is overruled: back to where the workflow was waiting for it
        AgenticScopeCheckpoint suspension = first(scope, Event.SUSPENDED);
        scope.rollback(suspension.id());

        assertThat(scope.pendingResponseIds()).containsExactly("decision-of-the-manager");
        assertThat(scope.hasState("letter")).isFalse();
        assertThat(scope.readState("assessment", "")).isEqualTo(assessment);

        scope.completePendingResponse("rejected");
        String rejectionLetter = orders.process("order-42", ORDER);
        System.out.println("Rejection: " + rejectionLetter);

        assertThat(rejectionLetter).containsIgnoringCase("rejected");
        List<MonitoredExecution> executions = monitor.successfulExecutionsFor("order-42");
        assertThat(executions).hasSize(2);
        assertThat(agentsOf(executions.get(0))).contains("assessor", "fulfilment").doesNotContain("rejection");
        assertThat(agentsOf(executions.get(1))).contains("rejection").doesNotContain("assessor", "fulfilment");

        // the history has both decisions, the first one before the rollback
        List<AgenticScopeCheckpoint> history = scope.checkpoints();
        System.out.println("History: " + described(history));
        AgenticScopeCheckpoint rollback = first(scope, Event.ROLLED_BACK);
        assertThat(rollback.source()).isEqualTo(AgenticScopeCheckpoint.Source.from("order-42", suspension.id()));
        int rolledBackAt = history.indexOf(rollback);
        assertThat(history.subList(0, rolledBackAt))
                .extracting(AgenticScopeCheckpoint::agentName)
                .contains("assessor", "fulfilment")
                .doesNotContain("rejection");
        assertThat(history.subList(rolledBackAt, history.size()))
                .extracting(AgenticScopeCheckpoint::agentName)
                .contains("rejection")
                .doesNotContain("assessor", "fulfilment");
    }
}
