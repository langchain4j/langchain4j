package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallApprover;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallApprover;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Decides, for the tool calls of one LLM response, which calls may run, which do not run, and which must be approved
 * first. It is called once per round, after the tool input guardrails and before any call of the round runs. The
 * calls that must be approved go to the {@link ToolCallApprover}, if the AI Service has one, and then, if it does not
 * approve or reject them, the AI Service suspends and hands them to your application.
 * <p>
 * The most common policy requires approval for some tools by name:
 * <pre>{@code
 * ToolCallPolicy policy = ToolCallPolicy.requireApprovalFor("transferMoney", "deleteAccount");
 * }</pre>
 * Your own policy can look at each call (its {@link RequestedToolCall#toolArgumentsAsMap() arguments}; never search the
 * JSON string), the tools and the conversation:
 * <pre>{@code
 * ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> isAdminAccount(call.toolArgumentsAsMap())
 *         ? ToolCallPolicyDecision.deny("Changing admin accounts is not allowed.")
 *         : ToolCallPolicyDecision.allow());
 * }</pre>
 * A policy can also decide about all calls of a round at once, by implementing {@link #decide(ToolCallPolicyRequest)}
 * (and {@link #decideAsync(ToolCallPolicyRequest)}, see there).
 * Combine several policies with {@link #strictest(ToolCallPolicy...)}.
 * <p>
 * One policy instance is shared by every invocation of the AI Service and can be called by several invocations at the
 * same time: implementations must be thread-safe.
 * <p>
 * A policy decides about the tool calls the AI Service runs: {@code @Tool} methods, tools of tool providers (also MCP
 * tools) and programmatic tools. Tools that the model provider runs on its own servers (for example a web search
 * built into the provider's API) run before the AI Service gets the response, so no policy can suspend them. The calls
 * of a tool search strategy's own search tool are not decided either; the tools it finds are.
 *
 * @since 1.25.0
 */
@Experimental
@FunctionalInterface
public interface ToolCallPolicy {

    /**
     * Decides about the tool calls of one round.
     *
     * @param request the calls of the round, the tools and the conversation.
     * @return one decision per call, in the same order as {@link ToolCallPolicyRequest#toolCalls()}.
     * If this method throws, returns {@code null} or returns a different number of decisions, no call of the round
     * runs and the AI Service invocation fails.
     */
    ToolCallPolicyResult decide(ToolCallPolicyRequest request);

    /**
     * Decides about the tool calls of one round, without blocking. Used by asynchronous ({@code CompletableFuture}),
     * streaming ({@code TokenStream}) and reactive ({@code Flow.Publisher}) AI Services.
     * <p>
     * By default, it returns a future failed with an {@code AsyncNotSupportedException}, so such an AI Service fails
     * instead of blocking. Override it to use the policy there. A policy that does no blocking I/O can return the
     * result of {@link #decide(ToolCallPolicyRequest)}, and report any failure through the future:
     * <pre>{@code
     * try {
     *     return CompletableFuture.completedFuture(decide(request));
     * } catch (Throwable e) {
     *     return CompletableFuture.failedFuture(e);
     * }
     * }</pre>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @param request the calls of the round, the tools and the conversation.
     * @return a future that completes with one decision per call, in the same order as
     * {@link ToolCallPolicyRequest#toolCalls()}.
     */
    default CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return AsyncNotSupported.failedFuture(getClass().getName()
                + " does not implement decideAsync(). To use this tool call policy with an asynchronous"
                + " (CompletableFuture), streaming (TokenStream) or reactive (Flow.Publisher) AI Service, override"
                + " decideAsync(). If the policy does not perform blocking I/O, return"
                + " CompletableFuture.completedFuture(decide(request)), or CompletableFuture.failedFuture(e) if"
                + " decide(request) throws, or create the policy with ToolCallPolicy.forEachToolCall(..).");
    }

    /**
     * Whether this policy can ever decide that a call must be approved
     * ({@link ToolCallPolicyDecision#requireApproval()} or {@link ToolCallPolicyDecision#requireApplicationApproval()}).
     * An AI Service needs a chat memory, return types that can carry
     * a suspension, a resume method (a method that takes a {@link ToolApprovalResponse}) and, for a {@code TokenStream}, an
     * {@code onToolApprovalRequested} handler only when an invocation can suspend: when its policy can require approval,
     * or when it has a tool that requires approval.
     * <p>
     * Returns {@code true} by default. Return {@code false} from a policy that only allows or denies calls,
     * for example a call limit, so that it works with any AI Service. If such a policy still requires approval for a
     * call, the invocation fails.
     *
     * @return {@code true} if this policy can require approval for a call.
     */
    default boolean canRequireApproval() {
        return true;
    }

    /**
     * Creates a policy that decides about each call on its own, with a function of the call (a
     * {@link RequestedToolCall}) and of the request (the other calls of the round, the tools, the conversation and the
     * invocation context). For example, to ask before large transfers, and before a transfer whose amount cannot be
     * read:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) ->
     *         call.toolName().equals("transferMoney")
     *                         && !(call.toolArgumentsAsMap().get("amount") instanceof Number amount
     *                                 && amount.doubleValue() <= 1_000)
     *                 ? ToolCallPolicyDecision.requireApproval("Large transfer")
     *                 : ToolCallPolicyDecision.allow());
     * }</pre>
     * The arguments come from the LLM, so never assume that one is there or has the type you expect. If the LLM wrote
     * arguments that are not a JSON object, {@link RequestedToolCall#toolArgumentsAsMap()} throws a
     * {@code ToolArgumentsException}, and a function that throws fails the invocation.
     * The policy works with every kind of AI Service, including asynchronous, streaming and reactive ones: it calls the
     * function on the thread that decides, so the function must not block (no I/O, no waiting). For a decision that
     * needs I/O, implement {@link #decideAsync(ToolCallPolicyRequest)} in your own policy.
     * <p>
     * It counts as a policy that can require approval ({@link #canRequireApproval()}), so the AI Service needs what a
     * suspension needs, such as a resume method, also when the function only allows or denies calls. For such a policy,
     * implement {@code ToolCallPolicy} and return {@code false} from {@link #canRequireApproval()}.
     *
     * @param decision the decision for a call; must not return {@code null}.
     * @return the policy.
     */
    static ToolCallPolicy forEachToolCall(
            BiFunction<? super RequestedToolCall, ? super ToolCallPolicyRequest, ? extends ToolCallPolicyDecision>
                    decision) {
        return new PerCallPolicy(decision);
    }

    /**
     * Creates a policy under which every call of the given tools must be approved, and every other call is allowed.
     * It works with every kind of AI Service, including asynchronous, streaming and reactive ones.
     * <p>
     * An AI Service without a tool provider fails when it is built if it has no tool with one of these names, also
     * when this policy is inside {@link #strictest(ToolCallPolicy...)}.
     *
     * @param toolNames the names of the tools whose calls must be approved; at least one, none blank.
     * @return the policy.
     */
    static ToolCallPolicy requireApprovalFor(String... toolNames) {
        return new RequireApprovalForToolsPolicy(false, toolNames);
    }

    /**
     * Creates a policy under which every call of the given tools must be approved by your application, and every other
     * call is allowed. Use it for tools that only your application, or a person it asks, may decide, when a
     * {@link ToolCallApprover} reviews the other calls: the approver does not decide about these calls. See
     * {@link ToolCallPolicyDecision#requireApplicationApproval()}. For example, a reviewing LLM decides about transfers,
     * and a person always decides about deleting an account:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.strictest(
     *         ToolCallPolicy.requireApprovalFor("transferMoney"),
     *         ToolCallPolicy.requireApplicationApprovalFor("deleteAccount"));
     * }</pre>
     * Without a tool call approver, it works like {@link #requireApprovalFor(String...)}. It works with every kind of AI
     * Service, including asynchronous, streaming and reactive ones.
     * <p>
     * An AI Service without a tool provider fails when it is built if it has no tool with one of these names, also
     * when this policy is inside {@link #strictest(ToolCallPolicy...)}.
     *
     * @param toolNames the names of the tools whose calls must be approved by your application; at least one, none
     *                  blank.
     * @return the policy.
     */
    static ToolCallPolicy requireApplicationApprovalFor(String... toolNames) {
        return new RequireApprovalForToolsPolicy(true, toolNames);
    }

    /**
     * Creates a policy under which every call must be approved. On its own, it makes a person approve every call. With
     * a {@link ToolCallApprover}, for example {@link DecisionModelToolCallApprover} or
     * {@link ChatModelToolCallApprover}, the approver judges every call. It works with every kind of AI Service,
     * including asynchronous, streaming and reactive ones.
     *
     * @return the policy.
     */
    static ToolCallPolicy requireApprovalForAll() {
        return RequireApprovalForAllPolicy.INSTANCE;
    }

    /**
     * Creates a policy that lets the calls of tools without side effects to approve run, and requires approval for
     * every other call. The {@link AiServiceTool#hints() hints} of the tool decide. A call runs without approval when
     * its tool is:
     * <ul>
     *     <li>{@link ToolHint#READ_ONLY}, whatever its other hints are, or</li>
     *     <li>both {@link ToolHint#NON_DESTRUCTIVE} and {@link ToolHint#CLOSED_WORLD}.</li>
     * </ul>
     * This follows the meaning of the MCP tool annotations that the hints come from: a read-only tool changes nothing,
     * and a non-destructive tool of a closed world only adds to data inside its own domain. Every other call must be
     * approved, also the call of a tool without hints:
     * <table>
     *     <caption>Decisions of requireApprovalForSideEffects()</caption>
     *     <tr><th>Hints of the tool</th><th>Decision</th></tr>
     *     <tr><td>{@code READ_ONLY} (with any other hints)</td><td>allow</td></tr>
     *     <tr><td>{@code NON_DESTRUCTIVE} and {@code CLOSED_WORLD}</td><td>allow</td></tr>
     *     <tr><td>{@code NON_DESTRUCTIVE} only</td><td>require approval</td></tr>
     *     <tr><td>{@code CLOSED_WORLD} only</td><td>require approval</td></tr>
     *     <tr><td>none</td><td>require approval</td></tr>
     * </table>
     * The {@link ToolCallPolicyDecision#approvalRequiredReason() approval reason} says what the tool may do, for
     * example "The tool may change data (no READ_ONLY hint) and may reach the outside world (no CLOSED_WORLD hint)."
     * <p>
     * For example, with these tools, {@code getBalance} and {@code addNote} run without approval, and every call of
     * {@code transferMoney} must be approved:
     * <pre>{@code
     * class BankTools {
     *
     *     private final BankService bank; // your own service
     *
     *     BankTools(BankService bank) {
     *         this.bank = bank;
     *     }
     *
     *     @Tool(description = "Returns the balance of an account", hints = {ToolHint.READ_ONLY, ToolHint.CLOSED_WORLD})
     *     double getBalance(String accountId) {
     *         return bank.balance(accountId);
     *     }
     *
     *     @Tool(description = "Adds a note to an account", hints = {ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD})
     *     void addNote(String accountId, String note) {
     *         bank.addNote(accountId, note);
     *     }
     *
     *     @Tool("Transfers money between two accounts")
     *     void transferMoney(String fromAccountId, String toAccountId, double amount) {
     *         bank.transfer(fromAccountId, toAccountId, amount);
     *     }
     * }
     *
     * ToolCallPolicy policy = ToolCallPolicy.requireApprovalForSideEffects();
     * }</pre>
     * The tools of an {@code McpToolProvider} have hints only when their MCP client trusts the hints of its server, so
     * every call of a tool that an untrusted MCP server offers must be approved. The synthetic tools that present MCP
     * resources are the exception: their hints come from the application, not from a server.
     * <p>
     * Hints only let this policy allow a call. A tool that requires approval ({@code @Tool(requiresApproval = true)} or
     * {@link AiServiceTool.Builder#requiresApproval(boolean)}) waits for approval whatever its hints are.
     * <p>
     * <b>Warning:</b> the hints are claims of whoever describes the tool; LangChain4j does not check them. A read-only
     * tool runs without approval also when it reaches the outside world, such as a web search or fetching a URL: it
     * changes nothing, but its arguments can carry data from the conversation to a third party, and what it returns
     * can contain instructions for the LLM. To require approval for these calls too, use the stricter
     * {@link #requireApprovalUnlessAll(ToolHint...)}:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.requireApprovalUnlessAll(ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD);
     * }</pre>
     * Or combine this policy with one that names tools, with {@link #strictest(ToolCallPolicy...)}:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.strictest(
     *         ToolCallPolicy.requireApprovalForSideEffects(),
     *         ToolCallPolicy.requireApprovalFor("searchWeb"));
     * }</pre>
     * A call of a tool that the AI Service does not know ({@link RequestedToolCall#tool()} is {@code null}) is allowed:
     * there is no tool to run, so the AI Service handles it as every call of an unknown tool (see
     * {@link AiServices#hallucinatedToolNameStrategy(Function)}). If that strategy runs a tool itself, no policy
     * judges that call. The policy works with every kind of AI Service, including asynchronous, streaming and reactive
     * ones.
     *
     * @return the policy.
     * @since 1.26.0
     */
    static ToolCallPolicy requireApprovalForSideEffects() {
        return RequireApprovalForSideEffectsPolicy.INSTANCE;
    }

    /**
     * Whether a call of the tool must be approved under {@link #requireApprovalForSideEffects()}: {@code false} when
     * the {@link AiServiceTool#hints() hints} of the tool contain {@link ToolHint#READ_ONLY}, or both
     * {@link ToolHint#NON_DESTRUCTIVE} and {@link ToolHint#CLOSED_WORLD}, and {@code true} otherwise.
     * <p>
     * For code that runs tool calls itself, outside an AI Service, and wants the same rule as the policy. Like the
     * policy, it reads only the hints: it does not check whether the tool
     * {@link AiServiceTool#requiresApproval() requires approval}, so check that too, as AI Services do. For example,
     * with the tools of an {@code McpToolProvider}:
     * <pre>{@code
     * for (ToolExecutionRequest request : aiMessage.toolExecutionRequests()) {
     *     AiServiceTool tool = toolsByName.get(request.name());
     *     if (tool == null) {
     *         continue; // the LLM asked for a tool that does not exist
     *     }
     *     boolean approvalRequired = tool.requiresApproval() || ToolCallPolicy.hasSideEffectsToApprove(tool);
     *     if (approvalRequired && !userApproves(request)) {
     *         continue; // userApproves: your own code that asks the user
     *     }
     *     ToolExecutionResult result = tool.toolExecutor().executeWithContext(request, invocationContext);
     * }
     * }</pre>
     *
     * @param tool the tool; not {@code null}.
     * @return {@code true} if a call of the tool must be approved under {@link #requireApprovalForSideEffects()}.
     * @throws IllegalArgumentException if {@code tool} is {@code null}
     * @since 1.26.0
     */
    static boolean hasSideEffectsToApprove(AiServiceTool tool) {
        return RequireApprovalForSideEffectsPolicy.hasSideEffectsToApprove(tool);
    }

    /**
     * Creates a policy under which a call runs without approval only when its tool has <b>all</b> the given
     * {@link AiServiceTool#hints() hints}. Every other call must be approved. For example, to let only the tools that
     * read and stay inside the application run without approval:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.requireApprovalUnlessAll(ToolHint.READ_ONLY, ToolHint.CLOSED_WORLD);
     * }</pre>
     * With this policy, a web search marked {@link ToolHint#READ_ONLY} must be approved, because it is not
     * {@link ToolHint#CLOSED_WORLD}. Removing a hint from the list lets more calls run without approval, not fewer.
     * <p>
     * The {@link ToolCallPolicyDecision#approvalRequiredReason() approval reason} says what the tool may do because it
     * does not have a hint, for example "The tool may reach the outside world (no CLOSED_WORLD hint)." For the common
     * rule, see {@link #requireApprovalForSideEffects()}.
     * <p>
     * The hints are claims of whoever describes the tool; LangChain4j does not check them. A call of a tool that the
     * AI Service does not know ({@link RequestedToolCall#tool()} is {@code null}) is allowed, as with
     * {@link #requireApprovalForSideEffects()}. The policy works with every kind of AI Service, including
     * asynchronous, streaming and reactive ones.
     *
     * @param hints the hints a tool must all have for its calls to run without approval; at least one, none
     *              {@code null}.
     * @return the policy.
     * @throws IllegalArgumentException if {@code hints} is {@code null} or empty, or one of them is {@code null}
     * @since 1.26.0
     */
    static ToolCallPolicy requireApprovalUnlessAll(ToolHint... hints) {
        return new RequireApprovalUnlessAllPolicy(hints);
    }

    /**
     * Creates a policy that lets the LLM call the given tool at most {@code maxCalls} times per user message, and
     * allows every other call. Calls since the last {@link UserMessage} count even if the memory window evicts
     * them during the invocation or a provider returns no tools. On resume, only earlier calls still in memory
     * can be counted. Denied and rejected calls count too. A call over the limit does not run. The LLM gets a
     * result text that names the tool and the limit, so it can answer without the tool.
     * <p>
     * For example, to let the LLM search the web at most 3 times per question:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.limitCalls("searchWeb", 3);
     * }</pre>
     * Combine several limits, or a limit with other policies, with {@link #strictest(ToolCallPolicy...)}. It works with
     * every kind of AI Service, including asynchronous, streaming and reactive ones.
     * <p>
     * An AI Service without a tool provider fails when it is built if it has no tool with this name, also when this
     * policy is inside {@link #strictest(ToolCallPolicy...)}.
     *
     * @param toolName the name of the tool; not blank.
     * @param maxCalls the maximum number of calls per user message; greater than zero.
     * @return the policy.
     * @see #limitCalls(String, int, String)
     */
    static ToolCallPolicy limitCalls(String toolName, int maxCalls) {
        return limitCalls(toolName, maxCalls, LimitCallsPolicy.defaultToolResultText(toolName, maxCalls));
    }

    /**
     * Like {@link #limitCalls(String, int)}, with your own text as the tool result of each call over the limit.
     *
     * @param toolName   the name of the tool; not blank.
     * @param maxCalls   the maximum number of calls per user message; greater than zero.
     * @param toolResultText the text the LLM gets as the tool result of a call over the limit, instead of running it; not
     *                       blank.
     * @return the policy.
     */
    static ToolCallPolicy limitCalls(String toolName, int maxCalls, String toolResultText) {
        return new LimitCallsPolicy(toolName, maxCalls, toolResultText);
    }

    /**
     * Combines policies: for each call, the strictest decision of all policies wins. A deny is stricter than an
     * approval that only your application may give ({@link ToolCallPolicyDecision#requireApplicationApproval()}),
     * which is stricter than a required approval ({@link ToolCallPolicyDecision#requireApproval()}), which is stricter
     * than an allow. When several policies give the strictest decision for a
     * call, the one from the first of them (in the order given here) is used, with its
     * {@link ToolCallPolicyDecision#toolResultText() tool result text} or
     * {@link ToolCallPolicyDecision#approvalRequiredReason() approval reason}.
     * <p>
     * It works with asynchronous, streaming and reactive AI Services when all the combined policies do: it asks all of
     * them at once and does not block.
     *
     * @param policies the policies to combine; at least one, none {@code null}.
     * @return the combined policy.
     */
    static ToolCallPolicy strictest(ToolCallPolicy... policies) {
        return new StrictestToolCallPolicy(policies);
    }
}
