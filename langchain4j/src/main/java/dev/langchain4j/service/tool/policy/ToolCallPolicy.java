package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallApprover;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallApprover;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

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
     * Creates a policy that lets the LLM call the given tool at most {@code maxCalls} times per user message, and
     * allows every other call. The calls are counted from the last {@link UserMessage} in
     * the chat memory, across all rounds of the invocation, also across a suspension for approval. Every call the LLM made
     * counts, also a call that was denied or rejected. A call over the limit does not run: the LLM gets a result text
     * that names the tool and the limit, so it can answer without the tool.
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
