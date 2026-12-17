package dev.langchain4j.agent.tool;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.ChatModel;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Java methods annotated with {@code @Tool} are considered tools/functions that language model can execute/call.
 * Tool/function calling LLM capability (e.g., see <a href="https://platform.openai.com/docs/guides/function-calling">OpenAI function calling documentation</a>)
 * is used under the hood.
 * When used together with {@code AiServices}, a low-level {@link ToolSpecification} will be automatically created
 * from the method signature (e.g. method name, method parameters (names and types), {@code @Tool}
 * and @{@link P} annotations, etc.) and will be sent to the LLM.
 * If the LLM decides to call the tool, the arguments will be parsed, and the method will be called automatically.
 * If the return type of the method annotated with {@code @Tool} is {@link String}, the returned value will be sent to the LLM as-is.
 * If the return type is {@code void}, "Success" string will be sent to the LLM.
 * In all other cases, the returned value will be serialized into a JSON string and sent to the LLM.
 */
@Retention(RUNTIME)
@Target({METHOD})
public @interface Tool {

    /**
     * Name of the tool. If not provided, method name will be used.
     *
     * @return name of the tool.
     */
    String name() default "";

    /**
     * Description of the tool.
     * It should be clear and descriptive to allow the language model to understand the tool's purpose
     * and its intended use. For a description over several lines, use a text block.
     * <p>
     * This is an alias for {@link #value()}. Use either {@code value} or {@code description}, but not both:
     * setting both causes an {@link IllegalArgumentException} when the {@link ToolSpecification} is created.
     * Reads better when other attributes are set too, for example
     * {@code @Tool(name = "get_weather", description = "Returns the weather forecast for a city")}.
     *
     * @return description of the tool.
     * @since 1.25.0
     */
    String description() default "";

    /**
     * Description of the tool.
     * It should be clear and descriptive to allow the language model to understand the tool's purpose
     * and its intended use.
     * Several elements are joined with line breaks.
     * <p>
     * This is an alias for {@link #description()}. Use either {@code value} or {@code description}, but not both:
     * setting both causes an {@link IllegalArgumentException} when the {@link ToolSpecification} is created.
     * Convenient for the shorthand form: {@code @Tool("description here")}.
     *
     * @return description of the tool.
     */
    String[] value() default "";

    /**
     * Return behavior of the tool.
     * See {@link ReturnBehavior}'s javadoc for more details.
     *
     * @return return behavior of the tool.
     */
    @Experimental
    ReturnBehavior returnBehavior() default ReturnBehavior.TO_LLM;

    /**
     * Specifies how this tool participates in tool search.
     * <p>
     * This setting controls whether the tool is searchable via {@code ToolSearchStrategy}
     * or always visible to the LLM.
     * <p>
     * By default, tools are {@link SearchBehavior#SEARCHABLE}, meaning they
     * become visible to the LLM only after being found by the configured {@code ToolSearchStrategy}.
     * <p>
     * NOTE: This setting has effect only when a {@code ToolSearchStrategy} is configured for the AI Service.
     *
     * @return search behavior of the tool.
     * @since 1.12.0
     */
    @Experimental
    SearchBehavior searchBehavior() default SearchBehavior.SEARCHABLE;

    /**
     * Whether the tool is idempotent: it can run again with the same arguments without side effects.
     * <p>
     * An idempotent tool whose result is rejected by a non-fatal tool output guardrail runs again, up to
     * {@code ToolOutputGuardrailsConfig.maxAttempts()} times in total, instead of the failure message going to the LLM
     * right away. Each run gets the same tool call; a tool can read its id with {@link ToolCallId}.
     * <p>
     * Sets {@link ToolSpecification#METADATA_IDEMPOTENT} in {@link ToolSpecification#metadata()}.
     *
     * @return whether the tool is idempotent, {@code false} by default.
     * @since 1.26.0
     */
    @Experimental
    boolean idempotent() default false;

    /**
     * A valid JSON string that contains LLM-provider-specific tool metadata entries.
     * This string is parsed into a {@link ToolSpecification#metadata()} map
     * when {@code @Tool}-annotated method is converted into {@link ToolSpecification}.
     * <p>
     * NOTE: this metadata is not sent to the LLM provider API by default,
     * you must explicitly specify which metadata keys should be sent when creating a {@link ChatModel}.
     * <p>
     * NOTE: Currently, tool metadata is supported only by the {@code langchain4j-anthropic} module.
     *
     * @since 1.10.0
     */
    @Experimental
    String metadata() default "{}";

    /**
     * Whether a call of this tool must be approved before it runs. This is enforced by AI Services built with
     * {@code AiServices}; a framework that builds AI Services with its own tool loop may not support it yet, and then
     * runs the tool without approval: check its documentation.
     * <p>
     * When {@code true}, an AI Service does not run this tool when the LLM calls it, unless the call is approved. If
     * the AI Service has an automatic tool call approver (a {@code ToolCallApprover}), it decides first: it can approve
     * or reject the call on behalf of a person, for example after asking a chat or decision model, without suspending the
     * invocation. Otherwise, or when the approver escalates the call, the AI Service suspends the invocation and hands
     * the pending call to your application, which approves or rejects it (for example after asking a person). The tool
     * runs only after it was approved. A rejected call does not run, and the LLM gets the reason as the tool result.
     * <p>
     * A {@code ToolCallPolicy} configured on the AI Service can require approval for other tools too, or deny calls;
     * a policy that allows the call does not make it run without approval.
     * <p>
     * To mark the tools that are safe instead, and require approval for all others, see {@link #hints()}.
     *
     * @return {@code true} if every call of this tool must be approved before it runs.
     * @since 1.25.0
     */
    @Experimental
    boolean requiresApproval() default false;

    /**
     * Hints about what this tool does, such as {@link ToolHint#READ_ONLY}. Each hint is a claim of the author of the
     * tool that the tool is safe in one way; LangChain4j does not check it. A tool policy can use the hints to decide
     * which calls run without approval, for example {@code ToolCallPolicy.requireApprovalForSideEffects()} of AI
     * Services:
     * <pre>{@code
     * @Tool(description = "Returns the balance of an account", hints = ToolHint.READ_ONLY)
     * double getBalance(String accountId) {
     *     return bank.balance(accountId); // bank: your own service
     * }
     * }</pre>
     * The hints are not sent to the LLM. A tool without hints is treated as the worst case: it may change or delete
     * data and may reach the outside world. See {@link ToolHint}.
     * <p>
     * Hints work the other way round from {@link #requiresApproval()}: {@code requiresApproval} marks a tool whose
     * calls must be approved, and a tool without it runs without approval. Hints mark a tool that is safe, and with a
     * policy that reads them, a tool without them must be approved. Without such a policy, hints change nothing. A
     * tool with {@code requiresApproval = true} must always be approved, whatever its hints say.
     *
     * @return the hints of this tool, none by default.
     * @since 1.26.0
     */
    @Experimental
    ToolHint[] hints() default {};
}
