package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.declarative.ChatModelSupplier;
import dev.langchain4j.agentic.declarative.DeclarativeUtil;
import dev.langchain4j.agentic.declarative.SupplierParameterResolver;
import dev.langchain4j.agentic.internal.Context;
import dev.langchain4j.agentic.internal.PlannerBasedInvocationHandler;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.service.IllegalConfigurationException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SupervisorAgentServiceImplTest {

    @AfterEach
    void clearResolvers() {
        DeclarativeUtil.getSupplierParameterResolvers().clear();
    }

    @Test
    void summarizer_should_be_shared_by_planners_created_for_separate_invocations() throws Exception {
        Method supervisorMethod = SupervisorAgent.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<SupervisorAgent> service = new SupervisorAgentServiceImpl<>(
                        SupervisorAgent.class, supervisorMethod, mock(ChatModel.class))
                .contextGenerationStrategy(SupervisorContextStrategy.SUMMARIZATION);

        SupervisorAgent supervisor = service.build();
        SupervisorPlanner firstPlanner =
                (SupervisorPlanner) plannerSupplier(supervisor).get();
        SupervisorPlanner secondPlanner =
                (SupervisorPlanner) plannerSupplier(supervisor).get();

        assertThat(firstPlanner).isNotSameAs(secondPlanner);
        assertThat(summarizer(firstPlanner)).isSameAs(summarizer(secondPlanner));
    }

    @Test
    void each_build_of_the_same_service_should_summarize_with_the_chat_model_it_was_built_with() throws Exception {
        Method supervisorMethod = SupervisorAgent.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<SupervisorAgent> service = new SupervisorAgentServiceImpl<>(
                        SupervisorAgent.class, supervisorMethod, MockChatModel.thatResponds("first summary"))
                .contextGenerationStrategy(SupervisorContextStrategy.SUMMARIZATION);

        SupervisorAgent firstSupervisor = service.build();
        SupervisorAgent secondSupervisor =
                service.chatModel(MockChatModel.thatResponds("second summary")).build();

        assertThat(summarizer((SupervisorPlanner) plannerSupplier(firstSupervisor).get())
                        .summarize("a conversation"))
                .isEqualTo("first summary");
        assertThat(summarizer((SupervisorPlanner) plannerSupplier(secondSupervisor).get())
                        .summarize("a conversation"))
                .isEqualTo("second summary");
    }

    @Test
    void output_function_of_a_supervisor_is_applied_once() {
        AtomicInteger applied = new AtomicInteger();
        SupervisorAgent supervisor = AgenticServices.supervisorBuilder(SupervisorAgent.class)
                .chatModel(MockChatModel.thatResponds(
                        "{\"agentName\": \"done\", \"arguments\": {\"response\": \"over\"}}"))
                .subAgents(AgenticServices.agentAction(() -> {}))
                .output(scope -> "output " + applied.incrementAndGet())
                .build();

        assertThat(supervisor.invoke("request")).isEqualTo("output 1");
        assertThat(applied).hasValue(1);
    }

    @Test
    void chat_memory_strategy_should_not_create_a_summarizer() throws Exception {
        Method supervisorMethod = SupervisorAgent.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<SupervisorAgent> service =
                new SupervisorAgentServiceImpl<>(SupervisorAgent.class, supervisorMethod, mock(ChatModel.class));

        SupervisorAgent supervisor = service.build();

        assertThat(summarizer((SupervisorPlanner) plannerSupplier(supervisor).get()))
                .isNull();
    }

    @Test
    void summarization_strategy_without_a_chat_model_should_fail_with_a_configuration_exception() throws Exception {
        Method supervisorMethod = SupervisorAgent.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<SupervisorAgent> service = new SupervisorAgentServiceImpl<>(
                        SupervisorAgent.class, supervisorMethod)
                .contextGenerationStrategy(SupervisorContextStrategy.SUMMARIZATION);

        assertThatExceptionOfType(IllegalConfigurationException.class)
                .isThrownBy(service::build)
                .withMessage("A ChatModel is required to summarize context for a supervisor agent.");
    }

    @Test
    void zero_param_chat_model_supplier_is_used_on_supervisor() throws Exception {
        Method supervisorMethod = AgentWithZeroParamSupplier.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<AgentWithZeroParamSupplier> service =
                new SupervisorAgentServiceImpl<>(AgentWithZeroParamSupplier.class, supervisorMethod);

        AgentWithZeroParamSupplier proxy = service.build();
        SupervisorPlanner planner = (SupervisorPlanner) plannerSupplier(proxy).get();

        assertThat(chatModel(planner)).isSameAs(AgentWithZeroParamSupplier.SUPPLIED_MODEL);
    }

    @Test
    void parameterized_chat_model_supplier_is_used_on_supervisor() throws Exception {
        ChatModel resolved = mock(ChatModel.class);
        DeclarativeUtil.addSupplierParameterResolver(new SupplierParameterResolver() {
            @Override
            public boolean supports(SupplierParameterResolver.Context context) {
                return context.parameter().getType() == ChatModel.class;
            }

            @Override
            public Object resolve(SupplierParameterResolver.Context context) {
                return resolved;
            }
        });

        Method supervisorMethod = AgentWithParameterizedSupplier.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<AgentWithParameterizedSupplier> service =
                new SupervisorAgentServiceImpl<>(AgentWithParameterizedSupplier.class, supervisorMethod);

        AgentWithParameterizedSupplier proxy = service.build();
        SupervisorPlanner planner = (SupervisorPlanner) plannerSupplier(proxy).get();

        assertThat(chatModel(planner)).isSameAs(resolved);
    }

    public interface AgentWithChatModelSubtypeSupplier extends SupervisorAgent {
        MockChatModel SUPPLIED_MODEL = MockChatModel.thatResponds("done");

        @ChatModelSupplier
        static MockChatModel chatModel() {
            return SUPPLIED_MODEL;
        }
    }

    @Test
    void chat_model_supplier_returning_a_subtype_is_used_on_supervisor() throws Exception {
        Method supervisorMethod = AgentWithChatModelSubtypeSupplier.class.getMethod("invoke", String.class);
        SupervisorAgentServiceImpl<AgentWithChatModelSubtypeSupplier> service = new SupervisorAgentServiceImpl<>(
                AgentWithChatModelSubtypeSupplier.class, supervisorMethod, mock(ChatModel.class));

        SupervisorPlanner planner =
                (SupervisorPlanner) plannerSupplier(service.build()).get();

        assertThat(chatModel(planner)).isSameAs(AgentWithChatModelSubtypeSupplier.SUPPLIED_MODEL);
    }

    @Test
    void parameterized_chat_model_supplier_without_resolver_fails_on_supervisor() throws Exception {
        Method supervisorMethod = AgentWithParameterizedSupplier.class.getMethod("invoke", String.class);

        assertThatExceptionOfType(AgenticSystemConfigurationException.class)
                .isThrownBy(
                        () -> new SupervisorAgentServiceImpl<>(AgentWithParameterizedSupplier.class, supervisorMethod))
                .withMessageContaining("@ChatModelSupplier method");
    }

    @SuppressWarnings("unchecked")
    private static Supplier<Planner> plannerSupplier(SupervisorAgent supervisor) throws Exception {
        PlannerBasedInvocationHandler handler = (PlannerBasedInvocationHandler) Proxy.getInvocationHandler(supervisor);
        Field plannerSupplierField = PlannerBasedInvocationHandler.class.getDeclaredField("plannerSupplier");
        plannerSupplierField.setAccessible(true);
        return (Supplier<Planner>) plannerSupplierField.get(handler);
    }

    private static Context.ContextSummarizer summarizer(SupervisorPlanner planner) throws Exception {
        Field summarizerField = SupervisorPlanner.class.getDeclaredField("contextSummarizer");
        summarizerField.setAccessible(true);
        return (Context.ContextSummarizer) summarizerField.get(planner);
    }

    private static ChatModel chatModel(SupervisorPlanner planner) throws Exception {
        Field chatModelField = SupervisorPlanner.class.getDeclaredField("chatModel");
        chatModelField.setAccessible(true);
        return (ChatModel) chatModelField.get(planner);
    }
}
