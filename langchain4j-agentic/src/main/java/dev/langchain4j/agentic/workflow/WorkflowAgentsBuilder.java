package dev.langchain4j.agentic.workflow;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.workflow.impl.ParallelMapperServiceImpl;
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
 * from the annotations of the type. The helper objects, the agent instance factory and the default memory id
 * supplier of an {@link AgenticServices.AgentConfigurator}, when there are any, are applied to that builder through
 * {@link AbstractServiceBuilder}, like {@link AbstractServiceBuilder#helperObjects}, so it has to extend that class,
 * typically through the default builder of its kind, like {@link SequentialAgentServiceImpl}, which applies the
 * static helper methods of the agent type in its constructor and the ones of the helper objects in
 * {@code applyHelperObjects}. A builder extending {@link AbstractServiceBuilder} directly has to do both itself.
 * <p>
 * The two methods creating the builder of a parallel mapper agent are optional. An integration that does not
 * override them gets the builder of the default implementation, so its parallel mapper agents run on the default
 * engine, as the supervisor and planner agents always do, since they have no method here. An integration overrides
 * them to run these agents on its own engine, or to reject them.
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

    /**
     * @return the builder of the default implementation, unless overridden
     */
    default ParallelMapperService<UntypedAgent> parallelMapperBuilder() {
        return ParallelMapperServiceImpl.builder();
    }

    /**
     * @return the builder of the default implementation, unless overridden
     */
    default <T> ParallelMapperService<T> parallelMapperBuilder(Class<T> agentServiceClass) {
        return ParallelMapperServiceImpl.builder(agentServiceClass);
    }
}
