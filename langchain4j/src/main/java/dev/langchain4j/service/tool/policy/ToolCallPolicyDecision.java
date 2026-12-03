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
 * approval), approved (it runs, approved by the policy as a person would approve it), denied (it does not run, and the
 * LLM gets a text as its result), or it must be approved first (the AI Service suspends and your application approves or
 * rejects it).
 * <p>
 * Create it with {@link #allow()}, {@link #approve()}, {@link #deny(String)}, {@link #requireApproval()} or
 * {@link #requireApproval(String)}.
 * <p>
 * {@link #allow()} and {@link #approve()} both let the call run. They differ for a tool that requires approval
 * ({@link Tool#requiresApproval()}, {@link AiServiceTool#requiresApproval()}): its call runs only when a policy
 * approves it; when the policy only allows it, the call still waits for approval.
 * <p>
 * A decision can carry two different texts, for two different readers:
 * <ul>
 *     <li>{@link #resultText()}: for a denied call, the text the LLM gets as the tool's result;</li>
 *     <li>{@link #approvalReason()}: for a call that must be approved, why. It goes to whoever approves the call
 *     (your application, or a person it asks) and is never sent to the LLM.</li>
 * </ul>
 * <p>
 * For audits, a decision can also carry {@link #attributes()} (see {@link #withAttributes(Map)}), for example the
 * rule that decided or a model's probability. The {@code ToolCallDecidedEvent} of an allowed, approved or denied call
 * carries them.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallPolicyDecision {

    private static final ToolCallPolicyDecision ALLOW = new ToolCallPolicyDecision(Kind.ALLOW, null, null, Map.of());
    private static final ToolCallPolicyDecision APPROVE =
            new ToolCallPolicyDecision(Kind.APPROVE, null, null, Map.of());
    private static final ToolCallPolicyDecision REQUIRE_APPROVAL =
            new ToolCallPolicyDecision(Kind.REQUIRE_APPROVAL, null, null, Map.of());

    private enum Kind {
        ALLOW,
        APPROVE,
        DENY,
        REQUIRE_APPROVAL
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
     * is not enough: its call still waits for approval, unless a policy {@link #approve() approves} it.
     */
    public static ToolCallPolicyDecision allow() {
        return ALLOW;
    }

    /**
     * The call is approved, as a person would approve it, and runs without suspending. Unlike {@link #allow()}, it also
     * approves a call of a tool that requires approval ({@link Tool#requiresApproval()},
     * {@link AiServiceTool#requiresApproval()}). Return it from a policy that approves calls on behalf of a person, for
     * example one that asks a decision model, or a rule of your application such as "transfers up to 50 EUR are
     * approved".
     */
    public static ToolCallPolicyDecision approve() {
        return APPROVE;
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
     * The call must be approved before it runs: the AI Service suspends and hands the call to your application.
     */
    public static ToolCallPolicyDecision requireApproval() {
        return REQUIRE_APPROVAL;
    }

    /**
     * The call must be approved before it runs, for the given reason: the AI Service suspends and hands the call, with
     * this reason, to your application.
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
     * @return {@code true} if the call is approved by the policy and runs (see {@link #approve()}).
     */
    public boolean isApproved() {
        return kind == Kind.APPROVE;
    }

    /**
     * @return {@code true} if the call does not run.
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
     * rule that decided or a model's probability. The {@code ToolCallDecidedEvent} of an allowed, approved or denied
     * call carries them; the attributes of a decision that requires approval are not kept while the invocation waits.
     * <pre>{@code
     * return ToolCallPolicyDecision.approve().withAttributes(Map.of("rule", "transfers up to 50 EUR"));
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
            case APPROVE -> "ToolCallPolicyDecision.approve()";
            case DENY -> "ToolCallPolicyDecision.deny(\"" + resultText + "\")";
            case REQUIRE_APPROVAL ->
                approvalReason == null
                        ? "ToolCallPolicyDecision.requireApproval()"
                        : "ToolCallPolicyDecision.requireApproval(\"" + approvalReason + "\")";
        };
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
