package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.K;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.agentic.supervisor.SupervisorAgent;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DeclarativeHumanInTheLoopTest {

    public static class Approval implements TypedKey<String> {}

    public interface PendingApproval {

        @HumanInTheLoop(description = "Asks to approve the payment", typedOutputKey = Approval.class)
        static Object ask() {
            return new SuspendedResponse<String>("approval");
        }
    }

    public static class Payer {

        private final AtomicInteger calls = new AtomicInteger();

        @Agent(description = "Sends the payment", outputKey = "receipt")
        public String pay() {
            calls.incrementAndGet();
            return "paid";
        }

        int calls() {
            return calls.get();
        }
    }

    public interface Checkout {

        @Agent
        ResultWithAgenticScope<String> pay(@MemoryId String orderId);
    }

    @Test
    void a_step_with_a_typed_output_key_waits_for_the_answer_before_the_next_agent_runs() {
        Payer payer = new Payer();
        Checkout checkout = AgenticServices.sequenceBuilder(Checkout.class)
                .subAgents(PendingApproval.class, payer)
                .outputKey("receipt")
                .build();

        ResultWithAgenticScope<String> result = checkout.pay("order-1");

        assertThat(payer.calls()).isZero();
        assertThat(result.suspended()).isTrue();
        assertThat(result.agenticScope().pendingResponseIds()).containsExactly("approval");

        result = result.completePendingResponse("yes");

        assertThat(result.suspended()).isFalse();
        assertThat(result.result()).isEqualTo("paid");
        assertThat(result.agenticScope().readState(Approval.class)).isEqualTo("yes");
        assertThat(payer.calls()).isEqualTo(1);
    }

    public static class StaticRecorder {

        @Agent(description = "Records the answer", outputKey = "record")
        public static String record(@K(Approval.class) String approval) {
            return "approved: " + approval;
        }
    }

    public interface DeclarativeCheckout {

        @SequenceAgent(
                outputKey = "record",
                subAgents = {PendingApproval.class, StaticRecorder.class})
        ResultWithAgenticScope<String> pay(@MemoryId String orderId);
    }

    @Test
    void a_declarative_sequence_with_a_typed_human_step_suspends_and_passes_the_answer_to_the_next_agent() {
        DeclarativeCheckout checkout = AgenticServices.createAgenticSystem(DeclarativeCheckout.class);

        ResultWithAgenticScope<String> result = checkout.pay("order-2");

        assertThat(result.suspended()).isTrue();
        assertThat(result.agenticScope().pendingResponseIds()).containsExactly("approval");

        result = result.completePendingResponse("yes");

        assertThat(result.suspended()).isFalse();
        assertThat(result.result()).isEqualTo("approved: yes");
        assertThat(result.agenticScope().readState(Approval.class)).isEqualTo("yes");
    }

    public interface GivenApproval {

        @HumanInTheLoop(description = "Asks to approve the payment", typedOutputKey = Approval.class)
        static String ask() {
            return "yes";
        }
    }

    public static class GivenApprovalInstance {

        @HumanInTheLoop(description = "Asks to approve the payment", typedOutputKey = Approval.class)
        public String ask() {
            return "yes";
        }
    }

    public static class Recorder {

        @Agent(description = "Records the answer", outputKey = "record")
        public String record(@K(Approval.class) String approval) {
            return "approved: " + approval;
        }
    }

    @Test
    void the_answer_of_a_step_with_a_typed_output_key_is_read_by_the_next_agent() {
        assertThat(recordAfter(GivenApproval.class)).isEqualTo("approved: yes");
        assertThat(recordAfter(new GivenApprovalInstance())).isEqualTo("approved: yes");
    }

    private static Object recordAfter(Object approval) {
        return AgenticServices.sequenceBuilder()
                .subAgents(approval, new Recorder())
                .outputKey("record")
                .build()
                .invoke(Map.of());
    }

    public interface DescribedByValue {

        @HumanInTheLoop(value = "Asks for the sign", outputKey = "sign")
        static String ask() {
            return "pisces";
        }
    }

    public static class DescribedByValueInstance {

        @HumanInTheLoop(value = "Asks for the sign", outputKey = "sign")
        public String ask() {
            return "pisces";
        }
    }

    public interface DescribedByValueWithBlankDescription {

        @HumanInTheLoop(value = "Asks for the sign", description = "   ", outputKey = "sign")
        static String ask() {
            return "pisces";
        }
    }

    public interface DescribedByBoth {

        @HumanInTheLoop(value = "Not used", description = "Asks for the sign", outputKey = "sign")
        static String ask() {
            return "pisces";
        }
    }

    @Test
    void the_value_of_the_annotation_is_the_description_unless_there_is_one() {
        assertThat(descriptionOf(DescribedByValue.class)).isEqualTo("Asks for the sign");
        assertThat(descriptionOf(new DescribedByValueInstance())).isEqualTo("Asks for the sign");
        assertThat(descriptionOf(DescribedByValueWithBlankDescription.class)).isEqualTo("Asks for the sign");
        assertThat(descriptionOf(DescribedByBoth.class)).isEqualTo("Asks for the sign");
    }

    private static String descriptionOf(Object step) {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .subAgents(step)
                .outputKey("sign")
                .build();
        return ((AgentInstance) sequence).subagents().get(0).description();
    }

    @Test
    void a_supervisor_sends_the_value_description_of_a_human_step_to_its_model() {
        MockChatModel plannerModel = MockChatModel.thatResponds("""
                {"agentName": "done", "arguments": {"response": "done"}}
                """);
        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.SUMMARY)
                .subAgents(DescribedByValue.class)
                .build();

        assertThat(supervisor.invoke("What is my horoscope?")).isEqualTo("done");
        String systemMessage = plannerModel.requests().get(0).messages().stream()
                .filter(SystemMessage.class::isInstance)
                .map(message -> ((SystemMessage) message).text())
                .findFirst()
                .orElseThrow();
        assertThat(systemMessage).contains("'ask$0', 'Asks for the sign'").doesNotContain("no description provided");
    }

    public interface TwoKeys {

        @HumanInTheLoop(description = "Asks", outputKey = "approval", typedOutputKey = Approval.class)
        static String ask() {
            return "yes";
        }
    }

    public static class TwoKeysInstance {

        @HumanInTheLoop(description = "Asks", outputKey = "approval", typedOutputKey = Approval.class)
        public String ask() {
            return "yes";
        }
    }

    @Test
    void a_step_with_both_an_output_key_and_a_typed_output_key_is_rejected() {
        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                        .subAgents(TwoKeys.class)
                        .build())
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("Both outputKey and typedOutputKey are set");

        assertThatThrownBy(() -> AgenticServices.sequenceBuilder()
                        .subAgents(new TwoKeysInstance())
                        .build())
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("Both outputKey and typedOutputKey are set");
    }

    public interface KeylessText {

        @HumanInTheLoop("Shows the terms")
        static String ask() {
            return "read";
        }
    }

    public interface KeylessNumber {

        @HumanInTheLoop("Shows the price")
        static Integer ask() {
            return 42;
        }
    }

    @Test
    void steps_without_an_output_key_can_return_different_types() {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .subAgents(KeylessText.class, KeylessNumber.class, new Payer())
                .outputKey("receipt")
                .build();

        assertThat(((AgentInstance) sequence).subagents().get(0).outputKey()).isNull();
        assertThat(((AgentInstance) sequence).subagents().get(1).outputKey()).isNull();
        assertThat(sequence.invoke(Map.of())).isEqualTo("paid");
    }
}
