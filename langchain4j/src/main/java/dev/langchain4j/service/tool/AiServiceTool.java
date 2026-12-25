package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    private final Set<ToolHint> hints;
    private final @Nullable Collection<ToolHint> explicitHints;
    private final @Nullable ToolCompensatingAction compensatingAction;

    private AiServiceTool(Builder builder) {
        this.toolSpecification = ensureNotNull(builder.toolSpecification, "toolSpecification");
        this.toolExecutor = ensureNotNull(builder.toolExecutor, "toolExecutor");
        this.returnBehavior = getOrDefault(builder.returnBehavior, ReturnBehavior.TO_LLM);
        this.toolSource =
                Optional.ofNullable(builder.toolSource).orElseGet(() -> defaultToolSource(builder.toolExecutor));
        this.explicitToolSource = builder.toolSource;
        this.toolInputGuardrails = copy(builder.toolInputGuardrails);
        this.toolOutputGuardrails = copy(builder.toolOutputGuardrails);
        this.requiresApproval = builder.requiresApproval || annotatedAsRequiringApproval(builder.toolExecutor);
        Collection<ToolHint> givenHints = builder.hints != null
                ? builder.hints
                : builder.toolExecutor == builder.copiedHintsToolExecutor ? builder.copiedHints : null;
        this.hints = withImpliedHints(givenHints != null ? givenHints : annotatedHints(builder.toolExecutor));
        this.explicitHints = givenHints;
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

    /**
     * The hints of the {@code @Tool} method that the tool runs, whatever the way it was registered, as for
     * {@link #annotatedAsRequiringApproval(ToolExecutor)}.
     */
    private static Collection<ToolHint> annotatedHints(ToolExecutor toolExecutor) {
        if (!(toolExecutor instanceof DefaultToolExecutor defaultToolExecutor)) {
            return List.of();
        }
        Tool tool = defaultToolExecutor.originalMethod().getAnnotation(Tool.class);
        return tool == null ? List.of() : Arrays.asList(tool.hints());
    }

    /**
     * The only place where hints imply other hints: a tool that does not modify its environment does not delete or
     * overwrite anything either, and has no effect that a second call could repeat.
     */
    private static Set<ToolHint> withImpliedHints(Collection<ToolHint> hints) {
        if (hints.isEmpty()) {
            return Set.of();
        }
        EnumSet<ToolHint> result = EnumSet.copyOf(hints);
        if (result.contains(ToolHint.READ_ONLY)) {
            result.add(ToolHint.NON_DESTRUCTIVE);
            result.add(ToolHint.IDEMPOTENT);
        }
        return Collections.unmodifiableSet(result);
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
     * Returns the hints about what this tool does, such as {@link ToolHint#READ_ONLY}. A {@link ToolCallPolicy} can
     * use them to decide which calls run without approval, for example
     * {@link ToolCallPolicy#requireApprovalForSideEffects()}.
     * <p>
     * They are the hints set with {@link Builder#hints(Collection)} or {@link Builder#hints(ToolHint...)}. When none
     * were set there, they are the {@link Tool#hints() hints} of the {@code @Tool} method that the tool runs through
     * a {@link DefaultToolExecutor}, whatever the way the tool was registered. A framework that runs {@code @Tool}
     * methods with its own executors passes their hints with {@link Builder#hints(ToolHint...)}. A tool of an
     * {@code McpToolProvider} has the hints that a trusted MCP server gives in its tool annotations.
     * <p>
     * A tool with {@link ToolHint#READ_ONLY} also has {@link ToolHint#NON_DESTRUCTIVE} and {@link ToolHint#IDEMPOTENT},
     * even when they were not given: a tool that does not modify its environment does not delete or overwrite anything
     * either, and has no effect that a second call could repeat.
     * <p>
     * Each hint is a claim of whoever describes the tool; LangChain4j does not check it. An empty set means that
     * nothing is claimed, so the tool is treated as the worst case: it may change or delete data and may reach the
     * outside world.
     * <p>
     * Hints work the other way round from {@link #requiresApproval()}: {@code requiresApproval} marks a tool whose
     * calls must be approved, and hints mark a tool that is safe. With a policy that reads hints, such as
     * {@code ToolCallPolicy.requireApprovalForSideEffects()}, a tool without hints must be approved. Without such a
     * policy, hints change nothing. Hints only let a policy allow a call: a tool that
     * {@link #requiresApproval() requires approval} waits for approval whatever its hints are.
     *
     * @return the hints of this tool, in the order of {@link ToolHint}; never {@code null} and cannot be modified.
     * @since 1.26.0
     */
    @Experimental
    public Set<ToolHint> hints() {
        return hints;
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
                && Objects.equals(hints, that.hints)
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
                hints,
                compensatingAction);
    }

    /**
     * The guardrails and the compensating action are shown by their class names, not by their own {@code toString},
     * which may print what they hold (a token, an API key).
     */
    @Override
    public String toString() {
        return ("AiServiceTool{toolSpecification=%s, toolExecutor=%s, returnBehavior=%s, toolSource=%s, "
                        + "toolInputGuardrails=%s, toolOutputGuardrails=%s, requiresApproval=%s, hints=%s, "
                        + "compensatingAction=%s}")
                .formatted(
                        toolSpecification,
                        toolExecutor,
                        returnBehavior,
                        toolSource,
                        classNames(toolInputGuardrails),
                        classNames(toolOutputGuardrails),
                        requiresApproval,
                        hints,
                        compensatingAction == null
                                ? null
                                : compensatingAction.getClass().getName());
    }

    private static List<String> classNames(List<?> guardrails) {
        return guardrails.stream()
                .map(guardrail -> guardrail.getClass().getName())
                .toList();
    }

    /**
     * Returns a builder with the values of this tool, to build a changed copy of it.
     * <p>
     * The copy keeps the hints set with {@link Builder#hints(ToolHint...)} only while its tool executor stays the
     * same. With another executor, it has the hints of the {@code @Tool} method of that executor, if any (see
     * {@link Builder#hints(ToolHint...)}).
     *
     * @return a builder with the values of this tool
     */
    public Builder toBuilder() {
        Builder builder = builder()
                .toolSpecification(toolSpecification)
                .toolExecutor(toolExecutor)
                .returnBehavior(returnBehavior)
                .toolSource(explicitToolSource)
                .toolInputGuardrails(toolInputGuardrails)
                .toolOutputGuardrails(toolOutputGuardrails)
                .requiresApproval(requiresApproval)
                .compensatingAction(compensatingAction);
        builder.copiedHints = explicitHints;
        builder.copiedHintsToolExecutor = toolExecutor;
        return builder;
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
        private @Nullable Collection<ToolHint> hints;
        private @Nullable Collection<ToolHint> copiedHints;
        private @Nullable ToolExecutor copiedHintsToolExecutor;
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
         * Sets the hints about what the tool does (see {@link AiServiceTool#hints()}). For example, for a tool that
         * only reads:
         * <pre>{@code
         * AiServiceTool tool = AiServiceTool.builder()
         *         .toolSpecification(toolSpecification)
         *         .toolExecutor(toolExecutor)
         *         .hints(ToolHint.READ_ONLY)
         *         .build();
         * }</pre>
         * The hints set here replace the {@link Tool#hints() hints} of the {@code @Tool} method that the tool runs,
         * also when none are set: {@code hints()} with no arguments makes a tool without hints. When this method is not
         * called, the tool has the hints of its {@code @Tool} method, if any.
         * <p>
         * {@link AiServiceTool#toBuilder()} keeps the hints set here only as long as the tool executor stays the same.
         * The hints describe what the executor does, so a tool built with another executor does not keep them: it has
         * the hints of its own {@code @Tool} method, if any, or no hints. A copy with the same executor keeps them, also
         * when it has another name: if your executor runs different operations depending on the tool name, set the
         * hints of each tool yourself. To keep the hints when you wrap the executor, set them again:
         * <pre>{@code
         * AiServiceTool logged = tool.toBuilder()
         *         .toolExecutor(new LoggingToolExecutor(tool.toolExecutor())) // your own wrapper
         *         .hints(tool.hints())
         *         .build();
         * }</pre>
         *
         * @param hints the hints of the tool; not {@code null} and none {@code null}.
         * @return this builder
         * @throws IllegalArgumentException if {@code hints} or one of them is {@code null}
         * @since 1.26.0
         */
        @Experimental
        public Builder hints(ToolHint... hints) {
            return hints(Arrays.asList(ensureNotNull(hints, "hints")));
        }

        /**
         * Sets the hints about what the tool does (see {@link AiServiceTool#hints()}).
         * <p>
         * The hints set here replace the {@link Tool#hints() hints} of the {@code @Tool} method that the tool runs,
         * also when the collection is empty. When this method is not called, the tool has the hints of its
         * {@code @Tool} method, if any. {@link AiServiceTool#toBuilder()} keeps the hints set here only as long as the
         * tool executor stays the same (see {@link #hints(ToolHint...)}).
         *
         * @param hints the hints of the tool; not {@code null} and none {@code null}.
         * @return this builder
         * @throws IllegalArgumentException if {@code hints} or one of them is {@code null}
         * @since 1.26.0
         */
        @Experimental
        public Builder hints(Collection<ToolHint> hints) {
            this.hints = List.copyOf(ensureNoNullElements(ensureNotNull(hints, "hints"), "hints"));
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
