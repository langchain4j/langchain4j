package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ToolCallPolicy} decides about one tool call the LLM made: the call is allowed (it runs, it needs no
 * approval), denied (it does not run, and the LLM gets a text as its result), or it must be approved first. There are
 * two ways to require approval: the automatic {@link ToolCallApprover}, if any, and then your application approve or
 * reject the call ({@link #requireApproval()}), or only your application approves or rejects it
 * ({@link #requireApplicationApproval()}).
 * <p>
 * Create it with {@link #allow()}, {@link #deny(String)}, {@link #requireApproval()},
 * {@link #requireApproval(String)}, {@link #requireApplicationApproval()} or
 * {@link #requireApplicationApproval(String)}.
 * <p>
 * {@link #allow()} is not enough for a tool that requires approval ({@link Tool#requiresApproval()},
 * {@link AiServiceTool#requiresApproval()}): its call still must be approved. A policy cannot approve a call: approving
 * is what a {@link ToolCallApprover} and your application do.
 * <p>
 * A decision can carry two different texts, for two different readers:
 * <ul>
 *     <li>{@link #toolResultText()}: for a denied call, the text the LLM gets as the tool result of the call, instead of running it;</li>
 *     <li>{@link #approvalRequiredReason()}: for a call that must be approved, why. It goes to whoever approves the call
 *     (the approver, your application, or a person it asks) and is never sent to the LLM.</li>
 * </ul>
 * <p>
 * The predicates {@link #isAllowed()}, {@link #isDenied()}, {@link #isApprovalRequired()} and
 * {@link #isApplicationApprovalRequired()} exclude each other: exactly one of them is {@code true}.
 * <p>
 * For audits, a decision can also carry {@link #attributes()} (see {@link #withAttributes(Map)}), for example the
 * rule that decided or a model's probability. The {@code ToolCallDecidedEvent} of an allowed or denied call carries
 * them.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallPolicyDecision {

    private static final ToolCallPolicyDecision ALLOW = new ToolCallPolicyDecision(Kind.ALLOW, null, null, Map.of());
    private static final ToolCallPolicyDecision REQUIRE_APPROVAL =
            new ToolCallPolicyDecision(Kind.REQUIRE_APPROVAL, null, null, Map.of());

    private static final ToolCallPolicyDecision REQUIRE_APPLICATION_APPROVAL =
            new ToolCallPolicyDecision(Kind.REQUIRE_APPLICATION_APPROVAL, null, null, Map.of());

    private enum Kind {
        ALLOW,
        DENY,
        REQUIRE_APPROVAL,
        REQUIRE_APPLICATION_APPROVAL
    }

    private final Kind kind;
    private final @Nullable String toolResultText;
    private final @Nullable String approvalRequiredReason;
    private final Map<String, Object> attributes;

    private ToolCallPolicyDecision(
            Kind kind,
            @Nullable String toolResultText,
            @Nullable String approvalRequiredReason,
            @Nullable Map<String, Object> attributes) {
        this.kind = kind;
        this.toolResultText = toolResultText;
        this.approvalRequiredReason = approvalRequiredReason;
        this.attributes = copy(attributes);
    }

    /**
     * The call runs: it needs no approval. For a tool that requires approval ({@link Tool#requiresApproval()}), this
     * is not enough: its call still must be approved.
     */
    public static ToolCallPolicyDecision allow() {
        return ALLOW;
    }

    /**
     * The call does not run. The LLM gets {@code toolResultText} as the tool
     * result of the call, instead of running it (a normal result, not an error), so it can react, for example by
     * explaining to the user why it could not do it.
     *
     * @param toolResultText the text the LLM gets as the tool result of the call, instead of running it; must not be
     *                       blank. Do not put anything in it that the LLM must not see.
     */
    public static ToolCallPolicyDecision deny(String toolResultText) {
        return new ToolCallPolicyDecision(Kind.DENY, ensureNotBlank(toolResultText, "toolResultText"), null, Map.of());
    }

    /**
     * The call must be approved before it runs: the {@link ToolCallApprover}, if any, decides about it first; if it
     * does not approve or reject the call, the AI Service suspends and hands the call to your application.
     */
    public static ToolCallPolicyDecision requireApproval() {
        return REQUIRE_APPROVAL;
    }

    /**
     * The call must be approved before it runs, for the given reason: as {@link #requireApproval()}, and the reason
     * goes with the call to the {@link ToolCallApprover} and to your application.
     *
     * @param approvalRequiredReason why the call must be approved; must not be blank. It goes to whoever approves the call
     *                       (for example, it can be shown to the person who approves) and is never sent to the LLM.
     */
    public static ToolCallPolicyDecision requireApproval(String approvalRequiredReason) {
        return new ToolCallPolicyDecision(
                Kind.REQUIRE_APPROVAL, null, ensureNotBlank(approvalRequiredReason, "approvalRequiredReason"), Map.of());
    }

    /**
     * The call must be approved by your application before it runs, and the automatic {@link ToolCallApprover}, if the
     * AI Service has one, does not decide about it: the AI Service suspends the invocation and hands the call to your
     * application, as it does for a call that the approver escalates. Use it for calls that only your application, or
     * a person it asks, may decide, even when an approver reviews the other calls.
     * <p>
     * The approver still sees the call in {@link ToolCallApproverRequest#toolCalls()}, as a {@link PendingToolCall},
     * but the call is not in
     * {@link ToolCallApproverRequest#pendingToolCalls()}, so the approver gives no decision for it.
     * <p>
     * An AI Service without a tool call approver treats it like {@link #requireApproval()}.
     * <p>
     * The calls of a tool that requires approval ({@link Tool#requiresApproval()}) can be decided by the approver, unless
     * the policy decides this for the call: then only your application decides.
     */
    public static ToolCallPolicyDecision requireApplicationApproval() {
        return REQUIRE_APPLICATION_APPROVAL;
    }

    /**
     * The call must be approved by your application before it runs, for the given reason: as
     * {@link #requireApplicationApproval()}, and the reason goes with the call to your application.
     *
     * @param approvalRequiredReason why the call must be approved; must not be blank. It goes to whoever approves the
     *                               call (for example, it can be shown to the person who approves), and also to the
     *                               {@link ToolCallApprover}, which sees the call but does not decide about it. It is
     *                               never sent to the LLM.
     */
    public static ToolCallPolicyDecision requireApplicationApproval(String approvalRequiredReason) {
        return new ToolCallPolicyDecision(
                Kind.REQUIRE_APPLICATION_APPROVAL,
                null,
                ensureNotBlank(approvalRequiredReason, "approvalRequiredReason"),
                Map.of());
    }

    /**
     * @return {@code true} if the call runs because it needs no approval (see {@link #allow()}).
     */
    public boolean isAllowed() {
        return kind == Kind.ALLOW;
    }

    /**
     * @return {@code true} if the policy denied the call: it does not run.
     */
    public boolean isDenied() {
        return kind == Kind.DENY;
    }

    /**
     * @return {@code true} if the call must be approved before it runs, and the {@link ToolCallApprover}, if any, may
     * decide about it (see {@link #requireApproval()}). It is {@code false} for a call that only your application may
     * approve (see {@link #isApplicationApprovalRequired()}).
     */
    public boolean isApprovalRequired() {
        return kind == Kind.REQUIRE_APPROVAL;
    }

    /**
     * @return {@code true} if the call must be approved by your application, without a decision of the
     * {@link ToolCallApprover} (see {@link #requireApplicationApproval()}). It is {@code false} for a call that the
     * approver may decide about (see {@link #isApprovalRequired()}).
     */
    public boolean isApplicationApprovalRequired() {
        return kind == Kind.REQUIRE_APPLICATION_APPROVAL;
    }

    /**
     * @return for a decision made with {@link #deny(String)}, the text the LLM gets as the tool result of the call,
     * instead of running it; {@code null} for an allowed call, and for a call that must be approved.
     */
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    /**
     * @return for a decision made with {@link #requireApproval(String)} or {@link #requireApplicationApproval(String)},
     * why the call must be approved; it goes to whoever approves the call and is never sent to the LLM. {@code null} for
     * an allowed or a denied call, and for a decision made with {@link #requireApproval()} or
     * {@link #requireApplicationApproval()}, which give no reason.
     */
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    /**
     * @return the attributes of this decision (see {@link #withAttributes(Map)}); empty when it has none.
     */
    public Map<String, Object> attributes() {
        return attributes;
    }

    /**
     * Returns the same decision with the given attributes instead of the current ones, for audits: for example the
     * rule that decided or a model's probability. The {@code ToolCallDecidedEvent} of an allowed or denied call
     * carries them, and the {@code ToolCallEscalatedEvent} of a decision that requires approval. They are not kept
     * while the invocation waits for approval.
     * <pre>{@code
     * return ToolCallPolicyDecision.deny("Not allowed").withAttributes(Map.of("rule", "no admin accounts"));
     * }</pre>
     *
     * @param attributes the attributes; {@code null} means none. They are never sent to the LLM.
     * @return a new decision.
     */
    public ToolCallPolicyDecision withAttributes(@Nullable Map<String, Object> attributes) {
        return new ToolCallPolicyDecision(kind, toolResultText, approvalRequiredReason, attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallPolicyDecision that)) return false;
        return kind == that.kind
                && Objects.equals(toolResultText, that.toolResultText)
                && Objects.equals(approvalRequiredReason, that.approvalRequiredReason)
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, toolResultText, approvalRequiredReason, attributes);
    }

    @Override
    public String toString() {
        String decision = switch (kind) {
            case ALLOW -> "ToolCallPolicyDecision.allow()";
            case DENY -> "ToolCallPolicyDecision.deny(\"" + toolResultText + "\")";
            case REQUIRE_APPROVAL ->
                approvalRequiredReason == null
                        ? "ToolCallPolicyDecision.requireApproval()"
                        : "ToolCallPolicyDecision.requireApproval(\"" + approvalRequiredReason + "\")";
            case REQUIRE_APPLICATION_APPROVAL ->
                approvalRequiredReason == null
                        ? "ToolCallPolicyDecision.requireApplicationApproval()"
                        : "ToolCallPolicyDecision.requireApplicationApproval(\"" + approvalRequiredReason + "\")";
        };
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
