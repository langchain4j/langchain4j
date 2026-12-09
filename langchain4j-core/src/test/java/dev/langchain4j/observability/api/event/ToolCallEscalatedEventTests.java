package dev.langchain4j.observability.api.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent.EscalatedBy;
import dev.langchain4j.observability.api.listener.ToolCallEscalatedEventListener;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCallEscalatedEventTests {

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
    void holds_what_it_was_built_with() {
        ToolCallEscalatedEvent event = ToolCallEscalatedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .escalatedBy(EscalatedBy.APPROVER)
                .approvalRequiredReason("Amount over 500")
                .attributes(Map.of("score", 0.7))
                .build();

        assertThat(event.invocationContext()).isSameAs(INVOCATION_CONTEXT);
        assertThat(event.toolExecutionRequest()).isSameAs(TOOL_EXECUTION_REQUEST);
        assertThat(event.escalatedBy()).isEqualTo(EscalatedBy.APPROVER);
        assertThat(event.approvalRequiredReason()).isEqualTo("Amount over 500");
        assertThat(event.attributes()).containsExactly(Map.entry("score", 0.7));
        assertThat(event.eventClass()).isEqualTo(ToolCallEscalatedEvent.class);
    }

    @Test
    void has_no_reason_and_no_attributes_by_default_and_copies_the_attributes() {
        Map<String, Object> attributes = new HashMap<>(Map.of("ticket", "OPS-1"));
        ToolCallEscalatedEvent event = ToolCallEscalatedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .escalatedBy(EscalatedBy.POLICY)
                .attributes(attributes)
                .build();
        attributes.put("other", "value");

        assertThat(event.approvalRequiredReason()).isNull();
        assertThat(event.attributes()).containsExactly(Map.entry("ticket", "OPS-1"));
        assertThatThrownBy(() -> event.attributes().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(event.toBuilder().attributes(null).build().attributes()).isEmpty();
    }

    @Test
    void to_builder_round_trips_every_field() {
        ToolCallEscalatedEvent event = ToolCallEscalatedEvent.builder()
                .invocationContext(INVOCATION_CONTEXT)
                .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                .escalatedBy(EscalatedBy.POLICY)
                .approvalRequiredReason("A payment")
                .attributes(Map.of("rule", "payments"))
                .build();

        ToolCallEscalatedEvent copy = event.toBuilder().build();

        assertThat(copy.invocationContext()).isSameAs(INVOCATION_CONTEXT);
        assertThat(copy.toolExecutionRequest()).isSameAs(TOOL_EXECUTION_REQUEST);
        assertThat(copy.escalatedBy()).isEqualTo(EscalatedBy.POLICY);
        assertThat(copy.approvalRequiredReason()).isEqualTo("A payment");
        assertThat(copy.attributes()).containsExactly(Map.entry("rule", "payments"));
    }

    @Test
    void fails_to_build_without_required_fields() {
        assertThatThrownBy(() -> ToolCallEscalatedEvent.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .escalatedBy(EscalatedBy.POLICY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
        assertThatThrownBy(() -> ToolCallEscalatedEvent.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("escalatedBy cannot be null");
        assertThatThrownBy(() -> ToolCallEscalatedEvent.builder()
                        .toolExecutionRequest(TOOL_EXECUTION_REQUEST)
                        .escalatedBy(EscalatedBy.POLICY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("invocationContext cannot be null");
    }

    @Test
    void listener_is_registered_for_this_event() {
        ToolCallEscalatedEventListener listener = event -> {};

        assertThat(listener.getEventClass()).isEqualTo(ToolCallEscalatedEvent.class);
    }
}
