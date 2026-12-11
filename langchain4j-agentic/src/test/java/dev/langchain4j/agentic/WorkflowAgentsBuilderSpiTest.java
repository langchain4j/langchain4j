package dev.langchain4j.agentic;

import static dev.langchain4j.agentic.internal.AgentUtil.validateAgentClass;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.declarative.BeforeCall;
import dev.langchain4j.agentic.declarative.ConditionalAgent;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.Output;
import dev.langchain4j.agentic.declarative.ParallelAgent;
import dev.langchain4j.agentic.declarative.ParallelMapperAgent;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.workflow.ConditionalAgentService;
import dev.langchain4j.agentic.workflow.LoopAgentService;
import dev.langchain4j.agentic.workflow.ParallelAgentService;
import dev.langchain4j.agentic.workflow.SequentialAgentService;
import dev.langchain4j.agentic.workflow.WorkflowAgentsBuilder;
import dev.langchain4j.agentic.workflow.impl.SequentialAgentServiceImpl;
import dev.langchain4j.agentic.workflow.impl.WorkflowAgentsBuilderImpl;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * The {@link WorkflowAgentsBuilder} registered with {@link AgenticServices#setWorkflowAgentsBuilder} builds the
 * workflow agents of a declarative agentic system, at every level of nesting, as it builds those of the programmatic
 * API, so that an integration can run them on its own engine. The helper objects of the agents still apply.
 */
class WorkflowAgentsBuilderSpiTest {

    static final List<Class<?>> CUSTOM_BUILDS = new CopyOnWriteArrayList<>();

    /** A builder delegating to the default one, whose calls are verified. */
    WorkflowAgentsBuilder builder;

    @BeforeEach
    void registerBuilder() {
        CUSTOM_BUILDS.clear();
        builder = mock(WorkflowAgentsBuilder.class, delegatesTo(WorkflowAgentsBuilderImpl.INSTANCE));
        AgenticServices.setWorkflowAgentsBuilder(builder);
    }

    @AfterEach
    void restoreDefaultBuilder() {
        AgenticServices.setWorkflowAgentsBuilder(WorkflowAgentsBuilderImpl.INSTANCE);
    }

    /**
     * Shaped like the sequential builder of an integration running the agents on its own engine: its
     * {@code build()} replaces the default one.
     */
    static class CustomSequentialAgentService<T> extends SequentialAgentServiceImpl<T> {

        CustomSequentialAgentService(Class<T> agentServiceClass, Method agenticMethod) {
            super(agentServiceClass, agenticMethod);
        }

        @Override
        public T build() {
            CUSTOM_BUILDS.add(agentServiceClass);
            return super.build();
        }
    }

    /** Makes the registered builder return a {@link CustomSequentialAgentService} for the given agent type. */
    <T> void returnCustomSequentialBuilder(Class<T> agentServiceClass) {
        doAnswer(invocation -> new CustomSequentialAgentService<>(
                        agentServiceClass, validateAgentClass(agentServiceClass, false, SequenceAgent.class)))
                .when(builder)
                .sequenceBuilder(agentServiceClass);
    }

    // ── Non-AI subagents ──

    public static class Upper {

        @Agent(outputKey = "upper")
        public static String upper(@V("text") String text) {
            return text.toUpperCase();
        }
    }

    public static class Lower {

        @Agent(outputKey = "lower")
        public static String lower(@V("text") String text) {
            return text.toLowerCase();
        }
    }

    public static class Exclaimer {

        @Agent(outputKey = "exclaimed")
        public static String exclaim(@V("upper") String upper) {
            return upper + "!";
        }
    }

    public static class Counter {

        @Agent(outputKey = "count")
        public static int increment(@V("count") int count) {
            return count + 1;
        }
    }

    public static class Shouter {

        @Agent(outputKey = "routed")
        public static String shout(@V("text") String text) {
            return text.toUpperCase();
        }
    }

    public static class Whisperer {

        @Agent(outputKey = "routed")
        public static String whisper(@V("text") String text) {
            return text.toLowerCase();
        }
    }

    // ── Declarative workflow agents ──

    public interface TextSequence {

        @SequenceAgent(
                outputKey = "exclaimed",
                subAgents = {Upper.class, Exclaimer.class})
        String run(@V("text") String text);
    }

    public interface TextParallel {

        @ParallelAgent(
                outputKey = "both",
                subAgents = {Upper.class, Lower.class})
        String run(@V("text") String text);

        @Output
        static String both(@V("upper") String upper, @V("lower") String lower) {
            return upper + "/" + lower;
        }
    }

    public interface CountingLoop {

        @LoopAgent(outputKey = "count", maxIterations = 3, subAgents = Counter.class)
        int count(@V("count") int count);
    }

    public interface TextRouter {

        @ConditionalAgent(
                outputKey = "routed",
                subAgents = {Shouter.class, Whisperer.class})
        String route(@V("text") String text, @V("loud") boolean loud);

        @ActivationCondition(Shouter.class)
        static boolean loud(@V("loud") boolean loud) {
            return loud;
        }

        @ActivationCondition(Whisperer.class)
        static boolean quiet(@V("loud") boolean loud) {
            return !loud;
        }
    }

    public interface TextMapper {

        @ParallelMapperAgent(outputKey = "uppers", subAgent = Upper.class)
        List<String> map(@V("texts") List<String> texts);
    }

    public interface SequenceOfParallel {

        @SequenceAgent(
                outputKey = "exclaimed",
                subAgents = {TextParallel.class, Exclaimer.class})
        String run(@V("text") String text);
    }

    /** Helper objects of {@link TextSequence}, as an integration would provide them. */
    public static class TextSequenceHelpers {

        @BeforeCall
        void prefix(AgenticScope agenticScope) {
            agenticScope.writeState("text", "hi " + agenticScope.readState("text"));
        }

        @Output
        String output(@V("exclaimed") String exclaimed) {
            return "<" + exclaimed + ">";
        }
    }

    static AgentConfigurator textSequenceHelpers() {
        return AgentConfigurator.builder()
                .helperObjectsResolver(
                        type -> type == TextSequence.class ? List.of(new TextSequenceHelpers()) : List.of())
                .build();
    }

    // ── Declarative agents go through the registered builder ──

    @Test
    void sequence_agent_is_built_through_the_registered_builder() {
        TextSequence agent = AgenticServices.createAgenticSystem(TextSequence.class);

        assertThat(agent.run("hello")).isEqualTo("HELLO!");
        verify(builder).sequenceBuilder(TextSequence.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void parallel_agent_is_built_through_the_registered_builder() {
        TextParallel agent = AgenticServices.createAgenticSystem(TextParallel.class);

        assertThat(agent.run("Hello")).isEqualTo("HELLO/hello");
        verify(builder).parallelBuilder(TextParallel.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void loop_agent_is_built_through_the_registered_builder() {
        CountingLoop agent = AgenticServices.createAgenticSystem(CountingLoop.class);

        assertThat(agent.count(0)).isEqualTo(3);
        verify(builder).loopBuilder(CountingLoop.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void conditional_agent_is_built_through_the_registered_builder() {
        TextRouter agent = AgenticServices.createAgenticSystem(TextRouter.class);

        assertThat(agent.route("Hello", true)).isEqualTo("HELLO");
        assertThat(agent.route("Hello", false)).isEqualTo("hello");
        verify(builder).conditionalBuilder(TextRouter.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void parallel_mapper_agent_is_built_through_the_registered_builder() {
        TextMapper agent = AgenticServices.createAgenticSystem(TextMapper.class);

        assertThat(agent.map(List.of("a", "b"))).containsExactly("A", "B");
        verify(builder).parallelMapperBuilder(TextMapper.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void nested_declarative_agents_are_built_through_the_registered_builder() {
        SequenceOfParallel agent = AgenticServices.createAgenticSystem(SequenceOfParallel.class);

        assertThat(agent.run("Hello")).isEqualTo("HELLO!");
        // the builder of an agent is obtained before its subagents are built
        InOrder inOrder = inOrder(builder);
        inOrder.verify(builder).sequenceBuilder(SequenceOfParallel.class);
        inOrder.verify(builder).parallelBuilder(TextParallel.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void declarative_agent_passed_as_subagent_class_to_the_programmatic_api_is_built_through_the_registered_builder() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(TextParallel.class)
                .outputKey("both")
                .build();

        assertThat(agent.invoke(Map.of("text", "Hello"))).isEqualTo("HELLO/hello");
        InOrder inOrder = inOrder(builder);
        inOrder.verify(builder).sequenceBuilder();
        inOrder.verify(builder).parallelBuilder(TextParallel.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void builder_returned_by_the_registered_builder_is_the_one_used() {
        returnCustomSequentialBuilder(TextSequence.class);

        TextSequence agent = AgenticServices.createAgenticSystem(TextSequence.class);

        assertThat(agent.run("hello")).isEqualTo("HELLO!");
        assertThat(CUSTOM_BUILDS).containsExactly(TextSequence.class);
    }

    @Test
    void helper_objects_apply_to_an_agent_built_by_the_registered_builder() {
        returnCustomSequentialBuilder(TextSequence.class);

        TextSequence agent = AgenticServices.createAgenticSystem(TextSequence.class, textSequenceHelpers());

        assertThat(agent.run("hello")).isEqualTo("<HI HELLO!>");
        assertThat(CUSTOM_BUILDS).containsExactly(TextSequence.class);
    }

    // ── Unchanged behavior ──

    @Test
    void default_builder_builds_declarative_agents_with_their_helper_objects() {
        AgenticServices.setWorkflowAgentsBuilder(WorkflowAgentsBuilderImpl.INSTANCE);

        TextSequence sequence = AgenticServices.createAgenticSystem(TextSequence.class, textSequenceHelpers());
        SequenceOfParallel nested = AgenticServices.createAgenticSystem(SequenceOfParallel.class);

        assertThat(sequence.run("hello")).isEqualTo("<HI HELLO!>");
        assertThat(nested.run("Hello")).isEqualTo("HELLO!");
        verifyNoInteractions(builder);
    }

    @Test
    void programmatic_api_is_built_through_the_registered_builder() {
        TextSequence typed = AgenticServices.sequenceBuilder(TextSequence.class)
                .subAgents(Upper.class, Exclaimer.class)
                .outputKey("exclaimed")
                .build();
        UntypedAgent untyped = AgenticServices.parallelBuilder()
                .subAgents(Upper.class, Lower.class)
                .output(scope -> scope.readState("upper") + "/" + scope.readState("lower"))
                .build();

        assertThat(typed.run("hello")).isEqualTo("HELLO!");
        assertThat(untyped.invoke(Map.of("text", "Hello"))).isEqualTo("HELLO/hello");
        InOrder inOrder = inOrder(builder);
        inOrder.verify(builder).sequenceBuilder(TextSequence.class);
        inOrder.verify(builder).parallelBuilder();
        verifyNoMoreInteractions(builder);
    }

    // ── Helper objects and order ──

    /** Helper objects of {@link TextMapper}, as an integration would provide them. */
    public static class TextMapperHelpers {

        @BeforeCall
        void addText(AgenticScope agenticScope) {
            List<String> texts = new ArrayList<>(agenticScope.readState("texts", List.<String>of()));
            texts.add("c");
            agenticScope.writeState("texts", texts);
        }
    }

    @Test
    void helper_objects_apply_to_a_parallel_mapper_agent_built_by_the_registered_builder() {
        TextMapper agent = AgenticServices.createAgenticSystem(
                TextMapper.class,
                AgentConfigurator.builder()
                        .helperObjectsResolver(
                                type -> type == TextMapper.class ? List.of(new TextMapperHelpers()) : List.of())
                        .build());

        assertThat(agent.map(List.of("a", "b"))).containsExactly("A", "B", "C");
        verify(builder).parallelMapperBuilder(TextMapper.class);
    }

    @Test
    void helper_objects_of_a_workflow_agent_are_resolved_before_the_ones_of_its_subagents() {
        List<Class<?>> resolvedTypes = new CopyOnWriteArrayList<>();
        AgentConfigurator configurator = AgentConfigurator.builder()
                .helperObjectsResolver(type -> {
                    resolvedTypes.add(type);
                    return List.of();
                })
                .build();

        AgenticServices.createAgenticSystem(
                SequenceOfParallel.class, MockChatModel.thatResponds("unused"), configurator);

        assertThat(resolvedTypes).startsWith(SequenceOfParallel.class, TextParallel.class);
    }

    @Test
    void builder_of_the_registered_builder_not_extending_abstract_service_builder_is_rejected_clearly() {
        @SuppressWarnings("unchecked")
        SequentialAgentService<TextSequence> foreignBuilder = mock(SequentialAgentService.class, RETURNS_SELF);
        doReturn(foreignBuilder).when(builder).sequenceBuilder(TextSequence.class);

        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(TextSequence.class, textSequenceHelpers()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining(foreignBuilder.getClass().getName())
                .hasMessageContaining("cannot get the helper objects of the agent")
                .hasMessageContaining(AbstractServiceBuilder.class.getName());
    }

    // ── A registered builder without the parallel mapper methods ──

    /**
     * Shaped like the builder of an integration that does not run the parallel mapper agents on its own engine: it
     * implements only the methods without a default, here delegating to the verified builder.
     */
    class WithoutParallelMapper implements WorkflowAgentsBuilder {

        @Override
        public SequentialAgentService<UntypedAgent> sequenceBuilder() {
            return builder.sequenceBuilder();
        }

        @Override
        public <T> SequentialAgentService<T> sequenceBuilder(Class<T> agentServiceClass) {
            return builder.sequenceBuilder(agentServiceClass);
        }

        @Override
        public ParallelAgentService<UntypedAgent> parallelBuilder() {
            return builder.parallelBuilder();
        }

        @Override
        public <T> ParallelAgentService<T> parallelBuilder(Class<T> agentServiceClass) {
            return builder.parallelBuilder(agentServiceClass);
        }

        @Override
        public LoopAgentService<UntypedAgent> loopBuilder() {
            return builder.loopBuilder();
        }

        @Override
        public <T> LoopAgentService<T> loopBuilder(Class<T> agentServiceClass) {
            return builder.loopBuilder(agentServiceClass);
        }

        @Override
        public ConditionalAgentService<UntypedAgent> conditionalBuilder() {
            return builder.conditionalBuilder();
        }

        @Override
        public <T> ConditionalAgentService<T> conditionalBuilder(Class<T> agentServiceClass) {
            return builder.conditionalBuilder(agentServiceClass);
        }
    }

    public interface SequenceOfMapper {

        @SequenceAgent(outputKey = "uppers", subAgents = TextMapper.class)
        List<String> run(@V("texts") List<String> texts);
    }

    @Test
    void declarative_parallel_mapper_agent_gets_the_default_builder_when_the_registered_builder_has_none() {
        AgenticServices.setWorkflowAgentsBuilder(new WithoutParallelMapper());

        TextMapper agent = AgenticServices.createAgenticSystem(TextMapper.class);

        assertThat(agent.map(List.of("a", "b"))).containsExactly("A", "B");
        verifyNoInteractions(builder);
    }

    @Test
    void parallel_mapper_agent_of_the_default_builder_is_a_subagent_of_a_workflow_of_the_registered_builder() {
        returnCustomSequentialBuilder(SequenceOfMapper.class);
        AgenticServices.setWorkflowAgentsBuilder(new WithoutParallelMapper());

        SequenceOfMapper agent = AgenticServices.createAgenticSystem(SequenceOfMapper.class);

        assertThat(agent.run(List.of("a", "b"))).containsExactly("A", "B");
        assertThat(CUSTOM_BUILDS).containsExactly(SequenceOfMapper.class);
        verify(builder).sequenceBuilder(SequenceOfMapper.class);
        verifyNoMoreInteractions(builder);
    }

    @Test
    void programmatic_parallel_mapper_gets_the_default_builder_when_the_registered_builder_has_none() {
        AgenticServices.setWorkflowAgentsBuilder(new WithoutParallelMapper());

        TextMapper typed = AgenticServices.parallelMapperBuilder(TextMapper.class)
                .subAgents(Upper.class)
                .outputKey("uppers")
                .build();
        UntypedAgent untyped = AgenticServices.parallelMapperBuilder()
                .subAgents(Upper.class)
                .itemsProvider("texts")
                .outputKey("uppers")
                .build();

        assertThat(typed.map(List.of("a", "b"))).containsExactly("A", "B");
        assertThat(untyped.invoke(Map.of("texts", List.of("a", "b")))).isEqualTo(List.of("A", "B"));
        verifyNoInteractions(builder);
    }
}
