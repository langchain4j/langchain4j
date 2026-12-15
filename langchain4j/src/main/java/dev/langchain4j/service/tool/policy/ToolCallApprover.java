package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallApprover;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallApprover;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * An automatic approver: your code or a model approves or rejects the tool calls that must be approved, without a
 * person and without suspending the AI Service, or escalates them to your application. Only a call that it escalates
 * goes to your application, and then the AI Service suspends.
 * <p>
 * The calls of an LLM response go through these steps, always in this order:
 * <ol>
 *     <li>the tool input guardrails;</li>
 *     <li>the {@link ToolCallPolicy}: it allows a call, denies it, or decides that it must be approved;</li>
 *     <li>the {@code ToolCallApprover}: it sees every call of the LLM response with what was decided about it so far,
 *     and decides only about the calls that must be approved (also the calls of tools that require approval): it
 *     approves each one, rejects it, or escalates it to a person. It does not decide about a call that the policy
 *     leaves to your application alone ({@link ToolCallPolicyDecision#requireApplicationApproval()}): that call goes
 *     to your application as if the approver had escalated it;</li>
 *     <li>your application: if a call was escalated, the AI Service suspends, and your application approves or rejects
 *     the call, for example by asking a person (see {@link ToolApprovalRequest}).</li>
 * </ol>
 * An approver cannot let through a call that the policy denied, and the policy cannot approve a call: approving is
 * what the approver and the person do.
 * <p>
 * For example, to approve small transfers without asking anyone:
 * <pre>{@code
 * MyAssistant assistant = AiServices.builder(MyAssistant.class)
 *         .chatModel(chatModel)
 *         .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
 *         .tools(new BankTools())
 *         .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
 *         .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) ->
 *                 call.toolArgumentsAsMap().get("amount") instanceof Number amount && amount.doubleValue() <= 50
 *                         ? ToolCallApproverDecision.approve()
 *                         : ToolCallApproverDecision.escalate("Transfer over 50 EUR, or of an unknown amount")))
 *         .build();
 * }</pre>
 * Because a call that is escalated suspends the AI Service, {@code MyAssistant} needs the chat memory above and methods
 * that can return a suspension, for example {@code Result<String> chat(String message)}, and a method that resumes the
 * suspended invocation, such as {@code Result<String> resume(ToolApprovalResponse response)}.
 * <p>
 * {@link DecisionModelToolCallApprover} and {@link ChatModelToolCallApprover} let a model approve calls.
 * <p>
 * The arguments come from the LLM, so approve only what you could read: a missing amount, or one that is not a number,
 * goes to a person. If the LLM wrote arguments that are not a JSON object, {@link ToolCallWithStatus#toolArgumentsAsMap()}
 * throws a {@code ToolArgumentsException}, and an approver that throws fails the invocation.
 * <p>
 * One approver instance is shared by every invocation of the AI Service and can be called by several invocations at
 * the same time: implementations must be thread-safe.
 *
 * @since 1.25.0
 */
@Experimental
@FunctionalInterface
public interface ToolCallApprover {

    /**
     * Decides about the calls of one LLM response that must be approved.
     *
     * @param request the calls to decide about, the other calls of the LLM response, the tools and the conversation.
     * @return one decision per call, in the same order as {@link ToolCallApproverRequest#pendingToolCalls()}. If
     * this method throws, returns {@code null} or returns a different number of decisions, no call of the LLM response
     * runs and the AI Service invocation fails.
     */
    ToolCallApproverResult decide(ToolCallApproverRequest request);

    /**
     * Decides about the calls of one LLM response that must be approved, without blocking. Used by asynchronous
     * ({@code CompletableFuture}), streaming ({@code TokenStream}) and reactive ({@code Flow.Publisher}) AI Services.
     * <p>
     * By default, it returns a future failed with an {@code AsyncNotSupportedException}, so such an AI Service fails
     * instead of blocking. Override it to use the approver there. An implementation must not throw and must not return
     * {@code null}: every failure completes the returned future exceptionally.
     *
     * @param request the calls to decide about, the other calls of the LLM response, the tools and the conversation.
     * @return a future that completes with one decision per call, in the same order as
     * {@link ToolCallApproverRequest#pendingToolCalls()}.
     */
    default CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
        return AsyncNotSupported.failedFuture(getClass().getName()
                + " does not implement decideAsync(). To use this tool call approver with an asynchronous"
                + " (CompletableFuture), streaming (TokenStream) or reactive (Flow.Publisher) AI Service, override"
                + " decideAsync(). If the approver does not perform blocking I/O, return"
                + " CompletableFuture.completedFuture(decide(request)), or CompletableFuture.failedFuture(e) if"
                + " decide(request) throws.");
    }

    /**
     * Creates an approver that decides about each call on its own, with a function of the call and of the request
     * (the other calls of the LLM response, the tools, the conversation and the invocation context).
     * <p>
     * The approver works with every kind of AI Service, including asynchronous, streaming and reactive ones: it calls
     * the function on the thread that decides, so the function must not block (no I/O, no waiting). For a decision
     * that needs I/O, implement {@link #decideAsync(ToolCallApproverRequest)} in your own approver.
     *
     * @param decision the decision for a call; must not return {@code null}.
     * @return the approver.
     */
    static ToolCallApprover forEachToolCall(
            BiFunction<? super PendingToolCall, ? super ToolCallApproverRequest, ? extends ToolCallApproverDecision>
                    decision) {
        return new PerCallApprover(decision);
    }
}
