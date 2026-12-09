package dev.langchain4j.observability.api.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent.DecidedBy;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent.Outcome;
import dev.langchain4j.observability.api.listener.ToolCallDecidedEventListener;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCallDecidedEventTests {

    private static final InvocationContext INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("SomeInterface")
            .methodName("someMethod")
            .build();

    private static final ToolExecutionRequest TOOL_EXECUTION_REQUEST = ToolExecutionRequest.builder()
            .id("1")
            .name("transferMoney")
            .arguments("{\"amount\": 1000}")
            .build();

    @Test
    void has_only_final_outcomes() {
        assertThat(Outcome.values())
                .containsExactly(Outcome.ALLOWED, Outcome.DENIED, Outcome.APPROVED, Outcome.REJECTED);
    }

    @Test
    void holds_what_it_was_built_with() {
        ToolCallDecidedEvent event = ToolCallDecidedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .outcome(Outcome.APPROVED)
                .approvalRequiredReason("Amount over 500")
                .decidedBy(DecidedBy.APPLICATION)
                .attributes(Map.of("approvedBy", "alice"))
                .build();

        assertThat(event.invocationContext()).isSameAs(INVOCATION_CONTEXT);
        assertThat(event.toolExecutionRequest()).isSameAs(TOOL_EXECUTION_REQUEST);
        assertThat(event.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(event.approvalRequiredReason()).isEqualTo("Amount over 500");
        assertThat(event.toolResultText()).isNull();
        assertThat(event.decidedBy()).isEqualTo(DecidedBy.APPLICATION);
        assertThat(event.attributes()).containsExactly(Map.entry("approvedBy", "alice"));
        assertThat(event.eventClass()).isEqualTo(ToolCallDecidedEvent.class);
    }

    @Test
    void attributes_are_empty_by_default_and_copied() {
        Map<String, Object> attributes = new HashMap<>(Map.of("ticket", "OPS-1"));
        ToolCallDecidedEvent event = ToolCallDecidedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .outcome(Outcome.ALLOWED)
                .decidedBy(DecidedBy.POLICY)
                .attributes(attributes)
                .build();
        attributes.put("other", "value");

        assertThat(event.attributes()).containsExactly(Map.entry("ticket", "OPS-1"));
        assertThatThrownBy(() -> event.attributes().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(event.toBuilder().attributes(null).build().attributes()).isEmpty();
    }

    @Test
    void to_builder_round_trips_every_field() {
        ToolCallDecidedEvent event = ToolCallDecidedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .outcome(Outcome.REJECTED)
                .toolResultText("The user said no.")
                .approvalRequiredReason("Amount over 500")
                .decidedBy(DecidedBy.APPLICATION)
                .attributes(Map.of("rejectedBy", "bob"))
                .build();

        ToolCallDecidedEvent copy = event.toBuilder().build();

        assertThat(copy.invocationContext()).isSameAs(INVOCATION_CONTEXT);
        assertThat(copy.toolExecutionRequest()).isSameAs(TOOL_EXECUTION_REQUEST);
        assertThat(copy.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(copy.toolResultText()).isEqualTo("The user said no.");
        assertThat(copy.approvalRequiredReason()).isEqualTo("Amount over 500");
        assertThat(copy.decidedBy()).isEqualTo(DecidedBy.APPLICATION);
        assertThat(copy.attributes()).containsExactly(Map.entry("rejectedBy", "bob"));
    }

    @Test
    void fails_to_build_without_required_fields() {
        assertThatThrownBy(() -> ToolCallDecidedEvent.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .outcome(Outcome.ALLOWED)
                        .decidedBy(DecidedBy.POLICY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
        assertThatThrownBy(() -> ToolCallDecidedEvent.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                        .decidedBy(DecidedBy.POLICY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("outcome cannot be null");
        assertThatThrownBy(() -> ToolCallDecidedEvent.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                        .outcome(Outcome.ALLOWED)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decidedBy cannot be null");
        assertThatThrownBy(() -> ToolCallDecidedEvent.builder()
                        .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                        .outcome(Outcome.ALLOWED)
                        .decidedBy(DecidedBy.POLICY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("invocationContext cannot be null");
    }

    @Test
    void listener_is_registered_for_this_event() {
        ToolCallDecidedEventListener listener = event -> {};

        assertThat(listener.getEventClass()).isEqualTo(ToolCallDecidedEvent.class);
    }
}
