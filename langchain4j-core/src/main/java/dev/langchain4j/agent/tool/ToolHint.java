package dev.langchain4j.agent.tool;

import dev.langchain4j.Experimental;

/**
 * A hint about what a tool does, given by the author of the tool. A tool policy can use the hints to decide which
 * calls run without approval, for example {@code ToolCallPolicy.requireApprovalForSideEffects()} of AI Services.
 * Hints mark the tools that are safe; this is the other way round from {@link Tool#requiresApproval()}, which marks
 * the tools that must be approved (see {@link Tool#hints()}).
 * <p>
 * Each hint is a claim by the author of the tool that the tool is safe in one way. LangChain4j does not check the
 * claim: a tool marked {@link #READ_ONLY} that deletes data still deletes it. Give a hint only when it is true for
 * every call of the tool, whatever its arguments.
 * <p>
 * Every hint is a safe claim, never a warning: a tool without hints is treated as the worst case, a tool that may
 * change or delete data and may interact with an open world of external entities. So a forgotten hint can only lead
 * to more approvals, never to fewer. More hints may be added in later versions; each of them is meant to be a
 * safe claim too. So do not {@code switch} over this enum without a {@code default} branch: check whether a set of
 * hints contains a hint instead.
 * <p>
 * Give hints with {@link Tool#hints()}:
 * <pre>{@code
 * @Tool(description = "Returns the balance of an account", hints = ToolHint.READ_ONLY)
 * double getBalance(String accountId) {
 *     return bank.balance(accountId); // bank: your own service
 * }
 *
 * @Tool(description = "Adds a note to a customer", hints = {ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD})
 * void addNote(String customerId, String note) {
 *     bank.addNote(customerId, note);
 * }
 * }</pre>
 * or with {@code AiServiceTool.builder().hints(..)} for a tool that is not a {@code @Tool} method.
 * <p>
 * The hints are the safe side of the tool annotations of the Model Context Protocol (MCP). In MCP, a missing
 * annotation also means the worst case:
 * <table>
 *     <caption>ToolHint and MCP tool annotations</caption>
 *     <tr><th>{@code ToolHint}</th><th>MCP tool annotation</th><th>MCP default</th></tr>
 *     <tr><td>{@link #READ_ONLY}</td><td>{@code readOnlyHint: true}</td><td>{@code false}</td></tr>
 *     <tr><td>{@link #NON_DESTRUCTIVE}</td><td>{@code destructiveHint: false}</td><td>{@code true}</td></tr>
 *     <tr><td>{@link #CLOSED_WORLD}</td><td>{@code openWorldHint: false}</td><td>{@code true}</td></tr>
 *     <tr><td>{@link #IDEMPOTENT}</td><td>{@code idempotentHint: true}</td><td>{@code false}</td></tr>
 * </table>
 *
 * @since 1.26.0
 */
@Experimental
public enum ToolHint {

    /**
     * The tool does not modify its environment: it only reads or computes. For example, a tool that returns the
     * balance of an account, or that searches the web. Same as {@code readOnlyHint: true} in MCP.
     * <p>
     * A read-only tool does not delete or overwrite anything either, so a tool marked {@code READ_ONLY} is also
     * {@link #NON_DESTRUCTIVE}: AI Services add {@link #NON_DESTRUCTIVE} to its hints (in MCP, {@code destructiveHint}
     * only has a meaning when {@code readOnlyHint} is {@code false}).
     * <p>
     * A read-only tool can still interact with an open world, unless it is also {@link #CLOSED_WORLD}: its arguments
     * can carry data from the conversation to a third party, as with a web search or fetching a URL.
     */
    READ_ONLY,

    /**
     * The tool performs only additive updates: it may add data, but it never deletes or overwrites anything. For
     * example, a tool that adds a note to a customer or creates a draft. Same as {@code destructiveHint: false} in MCP.
     * <p>
     * An overwrite is destructive, also when it changes only one value: a tool that sets the status of a ticket,
     * changes an address or updates a record is not {@code NON_DESTRUCTIVE}, and neither is a tool that deletes a file.
     * <p>
     * Non-destructive does not mean harmless: sharing a document, granting a role or placing an order only adds data.
     */
    NON_DESTRUCTIVE,

    /**
     * The tool's domain of interaction is closed: it does not interact with an open world of external entities. For
     * example, the world of a web search tool is open, whereas that of a memory tool is not. Same as
     * {@code openWorldHint: false} in MCP.
     */
    CLOSED_WORLD,

    /**
     * Calling the tool again with the same arguments has no additional effect on its environment. For example, a
     * tool that sets the status of a ticket to a given value. Same as {@code idempotentHint: true} in MCP.
     * <p>
     * A tool that sends an email or appends a row each time it runs is not {@code IDEMPOTENT}. An idempotent tool can
     * still be destructive: setting a status overwrites the old one.
     * <p>
     * A read-only tool has no effect to repeat, so a tool marked {@link #READ_ONLY} is also {@code IDEMPOTENT}:
     * AI Services add {@code IDEMPOTENT} to its hints (in MCP, {@code idempotentHint} only has a meaning when
     * {@code readOnlyHint} is {@code false}).
     * <p>
     * AI Services run an idempotent tool again when a non-fatal tool output guardrail rejects its result, up to
     * {@code ToolOutputGuardrailsConfig.maxAttempts()} runs, before the failure message goes to the LLM. Each run gets
     * the same tool call, so the tool can use its id ({@link ToolCallId}) as an idempotency key.
     * {@code ToolCallPolicy.requireApprovalForSideEffects()} does not read this hint.
     *
     * @since 1.26.0
     */
    IDEMPOTENT
}
