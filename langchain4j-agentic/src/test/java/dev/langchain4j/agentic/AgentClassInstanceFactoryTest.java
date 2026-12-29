package dev.langchain4j.agentic;

import static dev.langchain4j.test.mock.MockChatModel.thatResponds;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.declarative.ChatModelSupplier;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.guardrail.InputGuardrails;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentClassInstanceFactoryTest {

    static class Blocking implements InputGuardrail {
        final String tag;

        Blocking(String tag) {
            this.tag = tag;
        }

        @Override
        public InputGuardrailResult validate(InputGuardrailRequest r) {
            return fatal("blocked by " + tag);
        }
    }

    static class ToolBlocking implements ToolInputGuardrail {
        final String tag;

        ToolBlocking(String tag) {
            this.tag = tag;
        }

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest r) {
            return fatal("tool blocked by " + tag);
        }
    }

    static class Tools {
        @Tool
        @ToolInputGuardrails(ToolBlocking.class)
        public String ping() {
            return "pong";
        }
    }

    static class PlainTools {
        @Tool
        public String ping() {
            return "pong";
        }
    }

    public interface Guarded {
        @InputGuardrails(Blocking.class)
        @UserMessage("{{request}}")
        @Agent(outputKey = "answer")
        String answer(@V("request") String request);

        @ChatModelSupplier
        static ChatModel model() {
            return thatResponds(AiMessage.from("ok"));
        }
    }

    public interface Free {
        @UserMessage("{{request}}")
        @Agent(outputKey = "answer")
        String answer(@V("request") String request);
    }

    public interface Sequence {
        @SequenceAgent(outputKey = "answer", subAgents = Guarded.class)
        String run(@V("request") String request);
    }

    static ClassInstanceFactory factory(String tag) {
        return new ClassInstanceFactory() {
            @SuppressWarnings("unchecked")
            @Override
            public <T> T getInstanceOfClass(Class<T> c) {
                return (T) (c == Blocking.class ? new Blocking(tag) : new ToolBlocking(tag));
            }
        };
    }

    @Test
    void creates_the_guardrails_of_the_annotations_of_an_agent() {
        for (String tag : new String[] {"A", "B"}) {
            Guarded agent = AgenticServices.agentBuilder(Guarded.class)
                    .chatModel(Guarded.model())
                    .guardrailClassInstanceFactory(factory(tag))
                    .build();
            assertThatThrownBy(() -> agent.answer("hi")).hasStackTraceContaining("blocked by " + tag);
        }
    }

    @Test
    void creates_the_tool_guardrails_of_an_agent() {
        Free agent = AgenticServices.agentBuilder(Free.class)
                .tools(new Tools())
                .guardrailClassInstanceFactory(factory("A"))
                .chatModel(thatResponds(AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("ping")
                        .arguments("{}")
                        .build())))
                .build();
        assertThatThrownBy(() -> agent.answer("hi")).hasStackTraceContaining("tool blocked by A");
    }

    @Test
    void can_be_set_on_the_sub_agents_of_a_declarative_system() {
        Sequence system = AgenticServices.createAgenticSystem(
                Sequence.class,
                AgenticServices.AgentConfigurator.builder()
                        .configurator(ctx -> {
                            if (ctx.agentBuilder() != null) {
                                ctx.agentBuilder().guardrailClassInstanceFactory(factory("A"));
                            }
                        })
                        .build());
        assertThatThrownBy(() -> system.run("hi")).hasStackTraceContaining("blocked by A");
    }

    @Test
    void creates_the_guardrail_classes_of_the_builder_of_an_agent() {
        Free inputGuarded = AgenticServices.agentBuilder(Free.class)
                .chatModel(Guarded.model())
                .inputGuardrailClasses(Blocking.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();
        Free toolGuarded = AgenticServices.agentBuilder(Free.class)
                .chatModel(thatResponds(AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("ping")
                        .arguments("{}")
                        .build())))
                .tools(new PlainTools())
                .toolInputGuardrailClasses(ToolBlocking.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> inputGuarded.answer("hi")).hasStackTraceContaining("blocked by A");
        assertThatThrownBy(() -> toolGuarded.answer("hi")).hasStackTraceContaining("tool blocked by A");
    }

    @Test
    void creates_the_guardrail_classes_of_the_builder_of_an_untyped_agent() {
        UntypedAgent agent = AgenticServices.agentBuilder()
                .chatModel(Guarded.model())
                .userMessage("{{request}}")
                .inputs(new AgentArgument(String.class, "request"))
                .inputGuardrailClasses(Blocking.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> agent.invoke(Map.of("request", "hi"))).hasStackTraceContaining("blocked by A");
    }
}
