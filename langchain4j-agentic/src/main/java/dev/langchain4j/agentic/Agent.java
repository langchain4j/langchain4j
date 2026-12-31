package dev.langchain4j.agentic;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.observability.AgentListener;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Java methods annotated with {@code @Agent} are considered agents that other agents can invoke.
 */
@Retention(RUNTIME)
@Target({METHOD})
public @interface Agent {

    /**
     * Name of the agent. If not provided, method name will be used.
     *
     * @return name of the agent.
     */
    String name() default "";

    /**
     * Description of the agent. This is an alias of the {@code description} attribute, and it is possible to use either.
     * It should be clear and descriptive to allow language model to understand the agent's purpose and its intended use.
     *
     * @return description of the agent.
     */
    String value() default "";

    /**
     * Description of the agent. This is an alias of the {@code value} attribute, and it is possible to use either.
     * It should be clear and descriptive to allow language model to understand the agent's purpose and its intended use.
     *
     * @return description of the agent.
     */
    String description() default "";

    /**
     * Key of the output variable that will be used to store the result of the agent's invocation.
     *
     * @return name of the output variable.
     */
    String outputKey() default "";

    /**
     * Strongly typed key of the output variable that will be used to store
     * the result of this agent's invocation in the {@link dev.langchain4j.agentic.scope.AgenticScope}.
     * <p>
     * This attribute provides a type-safe alternative to {@link #outputKey()}.
     * Instead of identifying the output variable using a {@link String},
     * the output is identified by a class implementing {@link TypedKey}.
     * </p>
     *
     * <p>
     * The generic type declared by the {@link TypedKey} represents the type
     * of value associated with the output variable.
     * </p>
     *
     * <p>
     * For example:
     * </p>
     *
     * <pre>{@code
     * public class Category implements TypedKey<RequestCategory> {
     * }
     *
     * @Agent(
     *         name = "categoryRouter",
     *         typedOutputKey = Category.class
     * )
     * RequestCategory classify(String request);
     * }</pre>
     *
     * <p>
     * When the agent completes successfully, its returned
     * {@code RequestCategory} value is stored in the agentic scope using
     * {@code Category.class} as the typed state key.
     * </p>
     *
     * <p>
     * The value can later be retrieved without using a string key and
     * without requiring an explicit type cast:
     * </p>
     *
     * <pre>{@code
     * RequestCategory category =
     *         scope.readState(Category.class);
     * }</pre>
     *
     * <p>
     * This is particularly useful in multi-agent workflows where the output
     * of one agent becomes the input of another agent. The typed key acts as
     * both:
     * </p>
     *
     * <ul>
     *     <li>the identity of the state variable, and</li>
     *     <li>the declaration of the Java type associated with that variable.</li>
     * </ul>
     *
     * <p>
     * Multiple typed keys may use the same Java value type while still
     * representing different state variables. For example:
     * </p>
     *
     * <pre>{@code
     * public class InitialCategory
     *         implements TypedKey<RequestCategory> {
     * }
     *
     * public class ValidatedCategory
     *         implements TypedKey<RequestCategory> {
     * }
     * }</pre>
     *
     * <p>
     * Even though both keys contain {@code RequestCategory} values,
     * {@code InitialCategory.class} and {@code ValidatedCategory.class}
     * identify two independent variables in the agentic scope.
     * </p>
     *
     * <p>
     * {@code typedOutputKey} and {@link #outputKey()} are alternative ways
     * of defining the output variable. Only one of them should be configured
     * for an agent:
     * </p>
     *
     * <ul>
     *     <li>
     *         {@link #outputKey()} identifies the output using a
     *         {@link String}.
     *     </li>
     *     <li>
     *         {@code typedOutputKey} identifies the output using a
     *         {@link TypedKey} implementation and preserves its associated
     *         Java type.
     *     </li>
     * </ul>
     *
     *
     * @return the {@link TypedKey} class identifying the strongly typed
     *         output variable where the result of this agent invocation
     *         will be stored
     *
     * @see TypedKey
     * @see #outputKey()
     */
    Class<? extends TypedKey<?>> typedOutputKey() default NoTypedKey.class;

    /**
     * If true, the agent will be invoked in an asynchronous manner, allowing the workflow to continue without waiting for the agent's result.
     * The result is awaited only where it is read: by another agent taking it as an argument, by the output
     * function or output key of the agentic system, or by a planner that needs it to decide, like the supervisor
     * and the voting one. The thread that reads it waits for the agent, so it must not be one that the agent needs
     * in order to run, as it can be when the default executor of LangChain4j is replaced by one with a limited
     * number of threads.
     * <p>
     * When nothing reads the result, the call to the agentic system returns while the agent is still running, and
     * the result or the failure of the agent is then reported only to its {@link AgentListener}. The next call on
     * the same memory id waits for these agents to complete before it starts.
     * <p>
     * When the result of the agent is a response that suspends the agentic system until somebody completes it, like
     * the question of a human-in-the-loop step, the system suspends once that response is there, and at the latest
     * where the result is read: the agents that do not read it can still be invoked before.
     * <p>
     * When the agent itself reads from the scope such a response, left by another agent and still to be completed,
     * it is interrupted, and the next call on the same memory id invokes it again.
     *
     * @return true if the agent should be invoked in an asynchronous manner, false otherwise.
     */
    boolean async() default false;

    /**
     * If true, the agent's execution will be silently skipped when any of its arguments is missing in the agentic scope,
     * instead of making the agentic system's execution fail.
     *
     * @return true if the agent is optional, false otherwise.
     */
    boolean optional() default false;

    /**
     * If true, all previously successful tool invocations with a compensating action (a {@code @CompensateFor} method
     * or one set on the tool's {@code AiServiceTool}) will be
     * compensated in reverse order when any tool in this agent fails.
     *
     * @return true if cross-agent compensation should be enabled, false otherwise.
     */
    boolean compensateOnError() default false;

    /**
     * Names of other agents participating in the definition of the context of this agent.
     * Their outputs are summarized by an additional, blocking call to this agent's model, made before the agent's
     * own request. If the agent uses a {@code StreamingChatModel}, the summary is fully generated before the agent
     * starts streaming its response. The summary is reused as long as those outputs and the model instance
     * are the same: an agent that calls tools, whose request is sent again after each of them, makes that call once.
     *
     * @return array of names of other agents participating in the definition of the context of this agent.
     */
    String[] summarizedContext() default {};

    class NoTypedKey implements TypedKey<Void> {}
}
