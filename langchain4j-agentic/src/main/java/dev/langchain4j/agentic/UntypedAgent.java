package dev.langchain4j.agentic;

import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.V;

import java.util.Map;

public interface UntypedAgent extends AgenticScopeAccess {

    /**
     * The key of the input map under which an untyped agent is given its memory id, as a parameter annotated with
     * {@code @MemoryId} gives it to a typed one:
     * <pre>{@code
     * agent.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, userId, "request", request));
     * }</pre>
     * For an untyped agentic system, like a workflow built without an interface, it is the memory id of the
     * {@code AgenticScope} that the call works on: the scope is kept for the next call with the same id, while a call
     * without this entry works on a new scope, discarded when it ends. An untyped agentic system whose scopes are
     * saved in an {@code AgenticScopeStore} needs a name of its own, set on its builder, since its name is what
     * identifies its scopes in the store.
     * <p>
     * For an untyped agent backed by a model and configured with a {@code chatMemoryProvider} it is the id of the
     * chat memory of the invocation. When that agent is a subagent of an agentic system, the framework sets this
     * entry itself, to the memory id of the scope when the invocation of the system has one, and leaves it out
     * otherwise. Without this entry the agent uses the chat memory shared by all its invocations without a memory
     * id.
     * <p>
     * An entry with a {@code null} value is refused with an {@link IllegalArgumentException}, as a {@code null}
     * argument of a {@code @MemoryId} parameter is: an invocation without a memory id leaves the entry out.
     * <p>
     * The entry selects the scope and the chat memory of a user, so its value must be set by the application, for
     * instance from the authenticated user, and never taken from the data that a user sends: when the input map is
     * built from a request, remove or overwrite this entry before invoking the agent.
     */
    String MEMORY_ID_KEY = "@MemoryId";

    /**
     * Invokes this agent with the given input, whose entry under {@link #MEMORY_ID_KEY}, if any, is the memory id
     * of the invocation.
     */
    @Agent
    Object invoke(@V("input") Map<String, Object> input);

    /**
     * Invokes this agentic system, like a workflow, as {@link #invoke(Map)} does, returning the
     * {@code AgenticScope} of the invocation with its result.
     */
    ResultWithAgenticScope<String> invokeWithAgenticScope(Map<String, Object> input);
}
