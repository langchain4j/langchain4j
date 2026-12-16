package dev.langchain4j.agentic.supervisor;

import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.AgenticScopeStoreSupplier;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpointStore;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import java.util.Collection;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

public interface SupervisorAgentService<T> {

    T build();

    SupervisorAgentService<T> chatModel(ChatModel chatModel);

    /**
     * Sets the provider of the chat memory in which the supervisor keeps its planning conversation, in place of the
     * default one, which keeps its messages in memory.
     * <p>
     * This also decides what a supervisor resumed after a restart remembers of the steps it already did. With the
     * default chat memory the supervisor saves its conversation with its execution state, in its
     * {@link AgenticScope}. With a provider set here it does not: the provider is what has to keep the messages, so
     * it should return chat memories backed by a persistent {@code ChatMemoryStore} if the supervisor has to be
     * resumed after a restart.
     *
     * @param chatMemoryProvider the provider of the chat memory of the supervisor
     * @return this builder
     */
    SupervisorAgentService<T> chatMemoryProvider(ChatMemoryProvider chatMemoryProvider);

    SupervisorAgentService<T> name(String name);

    SupervisorAgentService<T> description(String description);

    SupervisorAgentService<T> outputKey(String outputKey);

    SupervisorAgentService<T> requestGenerator(Function<AgenticScope, String> requestGenerator);

    SupervisorAgentService<T> contextGenerationStrategy(SupervisorContextStrategy contextStrategy);

    SupervisorAgentService<T> responseStrategy(SupervisorResponseStrategy responseStrategy);

    SupervisorAgentService<T> supervisorContext(String supervisorContext);

    SupervisorAgentService<T> subAgents(Object... agents);

    SupervisorAgentService<T> subAgents(Collection<?> agents);

    SupervisorAgentService<T> maxAgentsInvocations(int maxAgentsInvocations);

    SupervisorAgentService<T> output(Function<AgenticScope, Object> output);

    SupervisorAgentService<T> errorHandler(Function<ErrorContext, ErrorRecoveryResult> errorHandler);

    SupervisorAgentService<T> listener(AgentListener agentListener);

    SupervisorAgentService<T> beforeCall(Consumer<AgenticScope> beforeCall);

    SupervisorAgentService<T> compensateOnError(boolean compensateOnError);

    SupervisorAgentService<T> activationCondition(Predicate<AgenticScope> activationCondition);

    SupervisorAgentService<T> activationCondition(String description, Predicate<AgenticScope> activationCondition);

    /**
     * Sets the store where the {@link AgenticScope}s of this supervisor are persisted, in place of the one set
     * globally through {@link AgenticScopePersister}. When it is not set, or set to {@code null}, the global
     * store is used, if there is one. Only the scopes of the invocations with a memory ID, like the one of a
     * {@code @MemoryId} parameter of the agent method, are kept in the store: the scope of a stateless invocation
     * is discarded when the invocation ends.
     * <p>
     * The store is used when this supervisor is invoked directly. When it runs as a subagent of another agentic
     * system it works on the scope of that system, persisted in the store of the root one, and the store set here
     * is not used.
     * <p>
     * The scope is saved after each agent that the supervisor invokes, so the store is called once for each of them,
     * with the whole scope. A store that keeps those copies, which is an {@link AgenticScopeCheckpointStore} like the
     * {@link InMemoryAgenticScopeStore}, gives the scopes a history: {@link AgenticScope#checkpoints()} lists it, and a
     * scope can be rolled back to one of its checkpoints or forked from one. Such a store is also called once for each
     * agent of the agentic systems that the supervisor invokes, at any depth, and its scopes also record the chat
     * memory of the planner agent of the supervisor and the ones of its agents, so that these follow a rollback or a
     * fork.
     * <p>
     * In the declarative API it is the store returned by a method annotated with {@link AgenticScopeStoreSupplier}.
     *
     * @param agenticScopeStore the store of the scopes of this supervisor
     * @return this builder for fluent chaining
     */
    SupervisorAgentService<T> agenticScopeStore(@Nullable AgenticScopeStore agenticScopeStore);
}
