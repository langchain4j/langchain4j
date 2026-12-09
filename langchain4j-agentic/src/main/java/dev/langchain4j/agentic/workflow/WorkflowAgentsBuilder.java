package dev.langchain4j.agentic.workflow;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.workflow.impl.SequentialAgentServiceImpl;
import java.util.ServiceLoader;

/**
 * Creates the builders of the workflow agents, so that an integration can run them on its own engine. The one found
 * through the {@link ServiceLoader}, or set with
 * {@link AgenticServices#setWorkflowAgentsBuilder}, creates the builders of the programmatic
 * API, like {@code AgenticServices.sequenceBuilder()}, and the ones of the workflow agents of the declarative API,
 * like the interfaces with a {@code @SequenceAgent} method, at every level of nesting.
 * <p>
 * For a declarative agent the method taking the agent type is called, and the builder it returns is then configured
 * from the annotations of the type. When the agent has helper objects, they are applied to that builder through
 * {@link AbstractServiceBuilder#helperObjects}, so it has to extend that class,
 * typically through the default builder of its kind, like
 * {@link SequentialAgentServiceImpl}.
 */
public interface WorkflowAgentsBuilder {
    SequentialAgentService<UntypedAgent> sequenceBuilder();

    <T> SequentialAgentService<T> sequenceBuilder(Class<T> agentServiceClass);

    ParallelAgentService<UntypedAgent> parallelBuilder();

    <T> ParallelAgentService<T> parallelBuilder(Class<T> agentServiceClass);

    LoopAgentService<UntypedAgent> loopBuilder();

    <T> LoopAgentService<T> loopBuilder(Class<T> agentServiceClass);

    ConditionalAgentService<UntypedAgent> conditionalBuilder();

    <T> ConditionalAgentService<T> conditionalBuilder(Class<T> agentServiceClass);

    default ParallelMapperService<UntypedAgent> parallelMapperBuilder() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    default <T> ParallelMapperService<T> parallelMapperBuilder(Class<T> agentServiceClass) {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
