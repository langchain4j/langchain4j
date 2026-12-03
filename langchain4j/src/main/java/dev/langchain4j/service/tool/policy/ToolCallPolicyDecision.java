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
 * approval), denied (it does not run, and the LLM gets a text as its result), or it must be approved first (the
 * {@link ToolCallApprover}, if any, and then your application approve or reject it).
 * <p>
 * Create it with {@link #allow()}, {@link #deny(String)}, {@link #requireApproval()} or
 * {@link #requireApproval(String)}.
 * <p>
 * {@link #allow()} is not enough for a tool that requires approval ({@link Tool#requiresApproval()},
 * {@link AiServiceTool#requiresApproval()}): its call still must be approved. A policy cannot approve a call: approving
 * is what a {@link ToolCallApprover} and your application do.
 * <p>
 * A decision can carry two different texts, for two different readers:
 * <ul>
 *     <li>{@link #resultText()}: for a denied call, the text the LLM gets as the tool's result;</li>
 *     <li>{@link #approvalReason()}: for a call that must be approved, why. It goes to whoever approves the call
 *     (the approver, your application, or a person it asks) and is never sent to the LLM.</li>
 * </ul>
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

    private enum Kind {
        ALLOW,
        DENY,
        REQUIRE_APPROVAL,
        // only set by the AI Service, for what the ToolCallApprover decided
        APPROVED_BY_APPROVER,
        REJECTED_BY_APPROVER
    }

    private final Kind kind;
    private final @Nullable String resultText;
    private final @Nullable String approvalReason;
    private final Map<String, Object> attributes;

    private ToolCallPolicyDecision(
            Kind kind,
            @Nullable String resultText,
            @Nullable String approvalReason,
            @Nullable Map<String, Object> attributes) {
        this.kind = kind;
        this.resultText = resultText;
        this.approvalReason = approvalReason;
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
     * The call does not run. The LLM gets {@code resultText} as the tool's result (a normal result, not an error), so
     * it can react, for example by explaining to the user why it could not do it.
     *
     * @param resultText the text the LLM gets as the result of this call, instead of the tool's result; must not be
     *                   blank. Do not put anything in it that the LLM must not see.
     */
    public static ToolCallPolicyDecision deny(String resultText) {
        return new ToolCallPolicyDecision(Kind.DENY, ensureNotBlank(resultText, "resultText"), null, Map.of());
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
     * @param approvalReason why the call must be approved; must not be blank. It goes to whoever approves the call
     *                       (for example, it can be shown to the person who approves) and is never sent to the LLM.
     */
    public static ToolCallPolicyDecision requireApproval(String approvalReason) {
        return new ToolCallPolicyDecision(
                Kind.REQUIRE_APPROVAL, null, ensureNotBlank(approvalReason, "approvalReason"), Map.of());
    }

    /**
     * @return {@code true} if the call runs because it needs no approval (see {@link #allow()}).
     */
    public boolean isAllowed() {
        return kind == Kind.ALLOW;
    }

    /**
     * What the {@link ToolCallApprover} decided, as the AI Service records it.
     */
    static ToolCallPolicyDecision approvedByApprover(Map<String, Object> attributes) {
        return new ToolCallPolicyDecision(Kind.APPROVED_BY_APPROVER, null, null, attributes);
    }

    static ToolCallPolicyDecision rejectedByApprover(String resultText, Map<String, Object> attributes) {
        return new ToolCallPolicyDecision(Kind.REJECTED_BY_APPROVER, resultText, null, attributes);
    }

    boolean isApprovedByApprover() {
        return kind == Kind.APPROVED_BY_APPROVER;
    }

    boolean isRejectedByApprover() {
        return kind == Kind.REJECTED_BY_APPROVER;
    }

    /**
     * @return {@code true} if the policy denied the call: it does not run.
     */
    public boolean isDenied() {
        return kind == Kind.DENY;
    }

    /**
     * @return {@code true} if the call must be approved before it runs.
     */
    public boolean isApprovalRequired() {
        return kind == Kind.REQUIRE_APPROVAL;
    }

    /**
     * @return for a denied call, the text the LLM gets as the result of the call; {@code null} if the call is not
     * denied.
     */
    public @Nullable String resultText() {
        return resultText;
    }

    /**
     * @return for a call that must be approved, why; it goes to whoever approves the call and is never sent to the
     * LLM. {@code null} if the call does not need approval or no reason was given.
     */
    public @Nullable String approvalReason() {
        return approvalReason;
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
     * carries them; the attributes of a decision that requires approval are not kept while the invocation waits.
     * <pre>{@code
     * return ToolCallPolicyDecision.deny("Not allowed").withAttributes(Map.of("rule", "no admin accounts"));
     * }</pre>
     *
     * @param attributes the attributes; {@code null} means none. They are never sent to the LLM.
     * @return a new decision.
     */
    public ToolCallPolicyDecision withAttributes(@Nullable Map<String, Object> attributes) {
        return new ToolCallPolicyDecision(kind, resultText, approvalReason, attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallPolicyDecision that)) return false;
        return kind == that.kind
                && Objects.equals(resultText, that.resultText)
                && Objects.equals(approvalReason, that.approvalReason)
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, resultText, approvalReason, attributes);
    }

    @Override
    public String toString() {
        String decision = switch (kind) {
            case ALLOW -> "ToolCallPolicyDecision.allow()";
            case APPROVED_BY_APPROVER -> "approved by the ToolCallApprover";
            case REJECTED_BY_APPROVER -> "rejected by the ToolCallApprover (\"" + resultText + "\")";
            case DENY -> "ToolCallPolicyDecision.deny(\"" + resultText + "\")";
            case REQUIRE_APPROVAL ->
                approvalReason == null
                        ? "ToolCallPolicyDecision.requireApproval()"
                        : "ToolCallPolicyDecision.requireApproval(\"" + approvalReason + "\")";
        };
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
