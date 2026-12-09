package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import dev.langchain4j.service.AiServices;
import org.jspecify.annotations.Nullable;

/**
 * Represents a tool managed by an AI Service, combining:
 * <ul>
 *     <li>{@link ToolSpecification} — what is sent to the LLM</li>
 *     <li>{@link ToolExecutor} — what is called when the LLM invokes the tool</li>
 *     <li>Metadata that controls how the AI Service handles this tool (e.g., {@link ReturnBehavior})</li>
 * </ul>
 *
 * @since 1.13.0
 */
public class AiServiceTool {

    private final ToolSpecification toolSpecification;
    private final ToolExecutor toolExecutor;
    private final ReturnBehavior returnBehavior;
    private final ToolSource toolSource;
    private final @Nullable ToolSource explicitToolSource;
    private final List<ToolInputGuardrail> toolInputGuardrails;
    private final List<ToolOutputGuardrail> toolOutputGuardrails;
    private final boolean requiresApproval;
    private final @Nullable ToolCompensatingAction compensatingAction;

    private AiServiceTool(Builder builder) {
        this.toolSpecification = ensureNotNull(builder.toolSpecification, "toolSpecification");
        this.toolExecutor = ensureNotNull(builder.toolExecutor, "toolExecutor");
        this.returnBehavior = getOrDefault(builder.returnBehavior, ReturnBehavior.TO_LLM);
        this.toolSource = Optional.ofNullable(builder.toolSource).orElseGet(() -> defaultToolSource(builder.toolExecutor));
        this.explicitToolSource = builder.toolSource;
        this.toolInputGuardrails = copy(builder.toolInputGuardrails);
        this.toolOutputGuardrails = copy(builder.toolOutputGuardrails);
        this.requiresApproval = builder.requiresApproval || annotatedAsRequiringApproval(builder.toolExecutor);
        this.compensatingAction = builder.compensatingAction;
    }

    /**
     * Whether the tool runs a {@code @Tool} method that requires approval, whatever the way it was registered: a
     * framework can register a proxied {@code @Tool} bean through {@code tools(Map)}, with a {@link DefaultToolExecutor}
     * that knows the original method. The annotation cannot be weakened by the builder.
     */
    static boolean annotatedAsRequiringApproval(ToolExecutor toolExecutor) {
        if (!(toolExecutor instanceof DefaultToolExecutor defaultToolExecutor)) {
            return false;
        }
        Tool tool = defaultToolExecutor.originalMethod().getAnnotation(Tool.class);
        return tool != null && tool.requiresApproval();
    }

    public String name() {
        return toolSpecification.name();
    }

    public ToolSpecification toolSpecification() {
        return toolSpecification;
    }

    public ToolExecutor toolExecutor() {
        return toolExecutor;
    }

    /**
     * @since 1.14.0
     */
    public ReturnBehavior returnBehavior() {
        return returnBehavior;
    }

    /**
     * The source of a tool registered without one: a tool backed by a {@link DefaultToolExecutor} runs a local
     * method, whatever the way it was registered (a framework can register a proxied {@code @Tool} bean through
     * {@code tools(Map)}), so it is {@link ToolSource#local(Method) local}, with the original method
     * of the executor, which is declared by the class of the application, not by a proxy. Any other tool is
     * {@link ToolSource#programmatic() programmatic}.
     */
    private static ToolSource defaultToolSource(ToolExecutor toolExecutor) {
        return (toolExecutor instanceof DefaultToolExecutor defaultToolExecutor)
                ? ToolSource.local(defaultToolExecutor.originalMethod())
                : ToolSource.programmatic();
    }

    /**
     * Returns where this tool comes from. It is trusted information, set by the framework or by the application,
     * and exposed to tool guardrails. Without an explicit source, a tool backed by a {@link DefaultToolExecutor} is
     * {@link ToolSource#local(Method) local} (the original method of the executor), and any other
     * tool is {@link ToolSource#programmatic() programmatic}.
     *
     * @return where this tool comes from
     * @since 1.25.0
     */
    @Experimental
    public ToolSource toolSource() {
        return toolSource;
    }

    /**
     * Returns the {@link ToolInputGuardrail}s of this tool. They run after the guardrails set on the
     * {@link AiServices} builder, after the guardrails of the class annotation and
     * after the ones of the method annotation, if any.
     *
     * @return the tool input guardrails of this tool, empty if it has none
     * @since 1.25.0
     */
    @Experimental
    public List<ToolInputGuardrail> toolInputGuardrails() {
        return toolInputGuardrails;
    }

    /**
     * Returns the {@link ToolOutputGuardrail}s of this tool. They run first, before the guardrails of the method
     * annotation, the ones of the class annotation, if any, and the guardrails set on the {@link AiServices} builder,
     * which run last.
     *
     * @return the tool output guardrails of this tool, empty if it has none
     * @since 1.25.0
     */
    @Experimental
    public List<ToolOutputGuardrail> toolOutputGuardrails() {
        return toolOutputGuardrails;
    }

    /**
     * Whether every call of this tool must be approved before it runs, as with
     * {@link Tool#requiresApproval()}: the AI Service runs the tool only after the call was approved. The automatic
     * tool call approver ({@link ToolCallApprover}), if the AI Service has one, can approve or reject the call on behalf
     * of a person, without suspending; otherwise, or when it escalates the call, the AI Service suspends the invocation
     * and your application approves or rejects it. When a {@link ToolCallPolicy} allows the call, it still must be
     * approved.
     *
     * @return {@code true} if every call of this tool must be approved before it runs.
     * @since 1.25.0
     */
    @Experimental
    public boolean requiresApproval() {
        return requiresApproval;
    }

    /**
     * Returns the action that undoes one successful execution of this tool.
     * <p>
     * The action has an effect only when the AI Service is built with
     * {@link AiServices#compensateOnToolErrors(boolean) compensateOnToolErrors(true)} (then it runs when another
     * tool fails or the invocation is cancelled), or when the tool belongs to an agent configured with
     * {@code compensateOnError} in langchain4j-agentic (cross-agent compensation).
     * Otherwise it is never called.
     * <p>
     * A {@link Tool @Tool} method declares its compensating action with a {@link CompensateFor @CompensateFor}
     * method instead. When the tool has both, the {@link CompensateFor @CompensateFor} method is used and this
     * action is ignored. See {@link ToolCompensatingAction} for how the action must behave.
     *
     * @return the compensating action, or {@code null} if this tool has none
     * @since 1.25.0
     */
    @Experimental
    public @Nullable ToolCompensatingAction compensatingAction() {
        return compensatingAction;
    }

    /**
     * @deprecated use {@link #returnBehavior()} instead
     */
    @Deprecated(since = "1.14.0")
    public boolean immediateReturn() {
        return returnBehavior == ReturnBehavior.IMMEDIATE;
    }

    @Override
    public boolean equals(final Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        AiServiceTool that = (AiServiceTool) o;
        return Objects.equals(toolSpecification, that.toolSpecification)
                && Objects.equals(toolExecutor, that.toolExecutor)
                && returnBehavior == that.returnBehavior
                && Objects.equals(toolSource, that.toolSource)
                && Objects.equals(toolInputGuardrails, that.toolInputGuardrails)
                && Objects.equals(toolOutputGuardrails, that.toolOutputGuardrails)
                && requiresApproval == that.requiresApproval
                && Objects.equals(compensatingAction, that.compensatingAction);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                toolSpecification,
                toolExecutor,
                returnBehavior,
                toolSource,
                toolInputGuardrails,
                toolOutputGuardrails,
                requiresApproval,
                compensatingAction);
    }

    /**
     * The guardrails and the compensating action are shown by their class names, not by their own {@code toString},
     * which may print what they hold (a token, an API key).
     */
    @Override
    public String toString() {
        return ("AiServiceTool{toolSpecification=%s, toolExecutor=%s, returnBehavior=%s, toolSource=%s, "
                        + "toolInputGuardrails=%s, toolOutputGuardrails=%s, requiresApproval=%s, "
                        + "compensatingAction=%s}")
                .formatted(
                        toolSpecification,
                        toolExecutor,
                        returnBehavior,
                        toolSource,
                        classNames(toolInputGuardrails),
                        classNames(toolOutputGuardrails),
                        requiresApproval,
                        compensatingAction == null ? null : compensatingAction.getClass().getName());
    }

    private static List<String> classNames(List<?> guardrails) {
        return guardrails.stream()
                .map(guardrail -> guardrail.getClass().getName())
                .toList();
    }

    public Builder toBuilder() {
        return builder()
                .toolSpecification(toolSpecification)
                .toolExecutor(toolExecutor)
                .returnBehavior(returnBehavior)
                .toolSource(explicitToolSource)
                .toolInputGuardrails(toolInputGuardrails)
                .toolOutputGuardrails(toolOutputGuardrails)
                .requiresApproval(requiresApproval)
                .compensatingAction(compensatingAction);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private ToolSpecification toolSpecification;
        private ToolExecutor toolExecutor;
        private ReturnBehavior returnBehavior;
        private ToolSource toolSource;
        private List<ToolInputGuardrail> toolInputGuardrails;
        private List<ToolOutputGuardrail> toolOutputGuardrails;
        private boolean requiresApproval;
        private @Nullable ToolCompensatingAction compensatingAction;

        public Builder toolSpecification(ToolSpecification toolSpecification) {
            this.toolSpecification = toolSpecification;
            return this;
        }

        public Builder toolExecutor(ToolExecutor toolExecutor) {
            this.toolExecutor = toolExecutor;
            return this;
        }

        /**
         * @since 1.14.0
         */
        public Builder returnBehavior(ReturnBehavior returnBehavior) {
            this.returnBehavior = returnBehavior;
            return this;
        }

        /**
         * Sets where this tool comes from. It is exposed to tool guardrails as trusted information, so it must be set
         * by the application, never derived from remote data. When it is not set, a tool backed by a
         * {@link DefaultToolExecutor} is {@link ToolSource#local(Method) local} (the original method
         * of the executor), and any other tool is {@link ToolSource#programmatic() programmatic}.
         *
         * @param toolSource where this tool comes from; {@code null} means the default above
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder toolSource(@Nullable ToolSource toolSource) {
            this.toolSource = toolSource;
            return this;
        }

        /**
         * Sets the {@link ToolInputGuardrail}s of this tool, which run in the order given, after the guardrails set
         * on the {@link AiServices} builder, after the ones of the class
         * annotation and after the ones of the method annotation, if any. {@code null} means none.
         *
         * @param toolInputGuardrails the tool input guardrails of this tool, or {@code null} for none
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder toolInputGuardrails(@Nullable List<? extends ToolInputGuardrail> toolInputGuardrails) {
            this.toolInputGuardrails = withoutNullEntries(toolInputGuardrails, "toolInputGuardrails");
            return this;
        }

        /**
         * Sets the {@link ToolInputGuardrail}s of this tool.
         *
         * @see #toolInputGuardrails(List)
         * @param toolInputGuardrails the tool input guardrails of this tool
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder toolInputGuardrails(ToolInputGuardrail... toolInputGuardrails) {
            return toolInputGuardrails((toolInputGuardrails != null) ? Arrays.asList(toolInputGuardrails) : null);
        }

        /**
         * Sets the {@link ToolOutputGuardrail}s of this tool, which run in the order given, first: before the ones of
         * the method annotation, of the class annotation and the guardrails set on the {@link AiServices} builder, if
         * any. {@code null} means none.
         *
         * @param toolOutputGuardrails the tool output guardrails of this tool, or {@code null} for none
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder toolOutputGuardrails(@Nullable List<? extends ToolOutputGuardrail> toolOutputGuardrails) {
            this.toolOutputGuardrails = withoutNullEntries(toolOutputGuardrails, "toolOutputGuardrails");
            return this;
        }

        /**
         * Sets the {@link ToolOutputGuardrail}s of this tool.
         *
         * @see #toolOutputGuardrails(List)
         * @param toolOutputGuardrails the tool output guardrails of this tool
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder toolOutputGuardrails(ToolOutputGuardrail... toolOutputGuardrails) {
            return toolOutputGuardrails((toolOutputGuardrails != null) ? Arrays.asList(toolOutputGuardrails) : null);
        }

        /**
         * Sets whether every call of the tool must be approved before it runs (see
         * {@link AiServiceTool#requiresApproval()}). Default: {@code false}.
         * <p>
         * A tool whose {@code @Tool} method has {@code requiresApproval = true} always requires approval, whatever is
         * set here.
         * <p>
         * For a tool that a tool provider returns, the AI Service must also be able to suspend: it needs a
         * {@link ToolCallPolicy} that can require approval (for example {@code ToolCallPolicy.requireApprovalFor(...)}),
         * a {@link ToolCallApprover}, or one of its own tools (not from a tool provider) that requires approval.
         * Otherwise, the invocation fails with an {@code IllegalConfigurationException} as soon as the tool provider
         * returns this tool.
         *
         * @param requiresApproval {@code true} if every call of the tool must be approved before it runs.
         * @return This builder.
         * @since 1.25.0
         */
        @Experimental
        public Builder requiresApproval(boolean requiresApproval) {
            this.requiresApproval = requiresApproval;
            return this;
        }

        /**
         * Sets the action that undoes a successful execution of this tool. Default: none.
         * <p>
         * It has an effect only with {@link AiServices#compensateOnToolErrors(boolean)
         * compensateOnToolErrors(true)}, or with cross-agent compensation in langchain4j-agentic.
         * A {@link CompensateFor @CompensateFor} method of the tool takes precedence over it.
         * See {@link AiServiceTool#compensatingAction()}.
         *
         * @param compensatingAction the compensating action; {@code null} means none
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public Builder compensatingAction(@Nullable ToolCompensatingAction compensatingAction) {
            this.compensatingAction = compensatingAction;
            return this;
        }

        /**
         * @deprecated use {@link #returnBehavior(ReturnBehavior)} instead
         */
        @Deprecated(since = "1.14.0")
        public Builder immediateReturn(boolean immediateReturn) {
            if (immediateReturn) {
                this.returnBehavior = ReturnBehavior.IMMEDIATE;
            }
            return this;
        }

        public AiServiceTool build() {
            return new AiServiceTool(this);
        }

        private static <T> @Nullable List<T> withoutNullEntries(@Nullable List<? extends T> entries, String setting) {
            return (entries == null) ? null : List.copyOf(ensureNoNullElements(entries, setting));
        }
    }
}
