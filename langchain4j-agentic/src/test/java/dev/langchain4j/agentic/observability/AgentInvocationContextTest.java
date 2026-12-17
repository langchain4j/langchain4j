package dev.langchain4j.agentic.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentInvocationContextTest {

    private static final String UUID_REGEX = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @Test
    void root_has_uuid_and_no_parent() {
        AgentInvocationContext root = AgentInvocationContext.root();

        assertThat(root.invocationId()).matches(UUID_REGEX);
        assertThat(root.parentInvocationId()).isNull();
        assertThat(AgentInvocationContext.root().invocationId()).isNotEqualTo(root.invocationId());
    }

    @Test
    void child_points_to_parent() {
        AgentInvocationContext parent = AgentInvocationContext.root();

        AgentInvocationContext child = AgentInvocationContext.childOf(parent);

        assertThat(child.invocationId()).matches(UUID_REGEX).isNotEqualTo(parent.invocationId());
        assertThat(child.parentInvocationId()).isEqualTo(parent.invocationId());

        AgentInvocationContext orphan = AgentInvocationContext.childOf(null);
        assertThat(orphan.invocationId()).matches(UUID_REGEX);
        assertThat(orphan.parentInvocationId()).isNull();
    }

    @Test
    void current_reads_langchain4j_managed() {
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> previous = LangChain4jManaged.current();
        AgentInvocationContext ctx = AgentInvocationContext.root();
        try {
            LangChain4jManaged.removeCurrent();
            assertThat(AgentInvocationContext.current()).isNull();
            assertThat(AgentInvocationContext.childOfCurrent().parentInvocationId())
                    .isNull();

            LangChain4jManaged.setCurrent(Map.of(AgentInvocationContext.class, ctx));
            assertThat(AgentInvocationContext.current()).isSameAs(ctx);
            assertThat(AgentInvocationContext.childOfCurrent().parentInvocationId())
                    .isEqualTo(ctx.invocationId());
        } finally {
            LangChain4jManaged.restore(previous);
        }
    }

    @Test
    void legacy_constructors_get_fresh_id() {
        AgentInstance agent = mock(AgentInstance.class);

        AgentRequest request = new AgentRequest(null, agent, Map.of());
        assertThat(request.invocationId()).matches(UUID_REGEX);
        assertThat(request.parentInvocationId()).isNull();

        AgentResponse response = new AgentResponse(null, agent, Map.of(), "ok", null, null);
        assertThat(response.invocationId()).matches(UUID_REGEX);
        assertThat(response.parentInvocationId()).isNull();

        AgentInvocationError error = new AgentInvocationError(null, agent, Map.of(), new RuntimeException("boom"));
        assertThat(error.invocationId()).matches(UUID_REGEX);
        assertThat(error.parentInvocationId()).isNull();

        assertThat(new AgentRequest(null, agent, Map.of()).invocationId()).isNotEqualTo(request.invocationId());
    }

    @Test
    void records_expose_context_ids() {
        AgentInstance agent = mock(AgentInstance.class);
        AgentInvocationContext ctx = AgentInvocationContext.childOf(AgentInvocationContext.root());

        AgentRequest request = new AgentRequest(ctx, null, agent, Map.of());
        assertThat(request.invocationContext()).isSameAs(ctx);
        assertThat(request.invocationId()).isEqualTo(ctx.invocationId());
        assertThat(request.parentInvocationId()).isEqualTo(ctx.parentInvocationId());

        AgentResponse response = new AgentResponse(ctx, null, agent, Map.of(), "ok", null, null, null);
        assertThat(response.invocationContext()).isSameAs(ctx);
        assertThat(response.invocationId()).isEqualTo(ctx.invocationId());
        assertThat(response.parentInvocationId()).isEqualTo(ctx.parentInvocationId());

        AgentInvocationError error = new AgentInvocationError(ctx, null, agent, Map.of(), new RuntimeException("boom"));
        assertThat(error.invocationContext()).isSameAs(ctx);
        assertThat(error.invocationId()).isEqualTo(ctx.invocationId());
        assertThat(error.parentInvocationId()).isEqualTo(ctx.parentInvocationId());

        assertThat(new AgentResponse(ctx, null, agent, Map.of()).invocationId()).isEqualTo(ctx.invocationId());
        assertThat(new AgentResponse(ctx, null, agent, Map.of(), "ok").invocationId())
                .isEqualTo(ctx.invocationId());
        assertThat(new AgentResponse(ctx, null, agent, Map.of(), "ok", null).invocationId())
                .isEqualTo(ctx.invocationId());
    }

    @Test
    void records_reject_null_context() {
        AgentInstance agent = mock(AgentInstance.class);

        assertThatThrownBy(() -> new AgentRequest(null, null, agent, Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("invocationContext");
        assertThatThrownBy(() -> new AgentResponse(null, null, agent, Map.of(), "ok", null, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("invocationContext");
        assertThatThrownBy(() -> new AgentInvocationError(null, null, agent, Map.of(), new RuntimeException("boom")))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("invocationContext");
    }
}
