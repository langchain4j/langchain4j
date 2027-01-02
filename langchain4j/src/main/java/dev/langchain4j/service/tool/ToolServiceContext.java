package dev.langchain4j.service.tool;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.guardrail.ToolGuardrailService.ToolKey;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;

import static dev.langchain4j.internal.Utils.copy;
import static java.util.stream.Collectors.toSet;

@Internal
public class ToolServiceContext {

    private final List<ToolSpecification> effectiveTools;
    private final List<ToolSpecification> availableTools;
    private final Map<String, ToolExecutor> toolExecutors;
    private final Map<String, ReturnBehavior> returnBehaviors;
    private final List<ToolProvider> dynamicToolProviders;
    private final Map<String, ToolKey> toolGuardrailKeys;
    private final ToolGuardrailService toolGuardrailService;
    private final GuardrailRequestParams guardrailRequestParams;
    private final Map<String, AiServiceTool> tools;
    private final Map<String, ToolCompensatingAction> registeredCompensatingActions;
    private final String methodKey;
    private final UserMessage userMessageForReview;
    private final List<String> retrievedTextsForReview;
    private final List<ToolExecutionRequest> callsOfTheTurn;
    private final ChatRequestParameters requestParametersAfterTools;

    public ToolServiceContext(Builder builder) {
        this.effectiveTools = copy(builder.effectiveTools);
        this.availableTools = copy(builder.availableTools);
        this.toolExecutors = copy(builder.toolExecutors);
        this.returnBehaviors = copy(builder.returnBehaviors);
        this.dynamicToolProviders = copy(builder.dynamicToolProviders);
        this.toolGuardrailKeys = copy(builder.toolGuardrailKeys);
        this.toolGuardrailService = builder.toolGuardrailService;
        this.guardrailRequestParams = builder.guardrailRequestParams;
        this.tools = copy(builder.tools);
        this.registeredCompensatingActions = Map.copyOf(builder.registeredCompensatingActions);
        this.methodKey = builder.methodKey;
        this.userMessageForReview = builder.userMessageForReview;
        this.retrievedTextsForReview = copy(builder.retrievedTextsForReview);
        this.callsOfTheTurn =
                builder.callsOfTheTurn != null ? builder.callsOfTheTurn : new CopyOnWriteArrayList<>();
        this.requestParametersAfterTools = builder.requestParametersAfterTools;
    }

    /**
     * @deprecated use {@link #ToolServiceContext(Builder)} instead
     */
    @Deprecated(since = "1.12.0")
    public ToolServiceContext(List<ToolSpecification> toolSpecifications, Map<String, ToolExecutor> toolExecutors) {
        this.effectiveTools = copy(toolSpecifications);
        this.availableTools = copy(toolSpecifications);
        this.toolExecutors = copy(toolExecutors);
        this.returnBehaviors = Map.of();
        this.dynamicToolProviders = List.of();
        this.toolGuardrailKeys = Map.of();
        this.toolGuardrailService = null;
        this.guardrailRequestParams = null;
        this.tools = Map.of();
        this.registeredCompensatingActions = Map.of();
        this.methodKey = null;
        this.userMessageForReview = null;
        this.retrievedTextsForReview = List.of();
        this.callsOfTheTurn = List.of();
        this.requestParametersAfterTools = null;
    }

    /**
     * Returns <b>effective</b> tool specifications that should be included in the next {@link ChatRequest}.
     *
     * @see #availableTools()
     */
    public List<ToolSpecification> effectiveTools() {
        return effectiveTools;
    }

    /**
     * Returns <b>effective</b> tool specifications that should be included in the next {@link ChatRequest}.
     *
     * @see #availableTools()
     * @deprecated use {@link #effectiveTools()} instead
     */
    @Deprecated(since = "1.12.0")
    public List<ToolSpecification> toolSpecifications() {
        return effectiveTools;
    }

    /**
     * Returns <b>all available</b> tool specifications configured for AI service.
     * These tool specifications can be discovered/found by the LLM (see {@link ToolSearchStrategy})
     * and included in the next {@link ChatRequest}.
     *
     * @see #effectiveTools()
     * @since 1.12.0
     */
    public List<ToolSpecification> availableTools() {
        return availableTools;
    }

    public Map<String, ToolExecutor> toolExecutors() {
        return toolExecutors;
    }

    /**
     * @since 1.14.0
     */
    public Map<String, ReturnBehavior> returnBehaviors() {
        return returnBehaviors;
    }

    /**
     * Returns the effective {@link ReturnBehavior} for the given tool. If the tool is unknown
     * or has no explicitly configured behavior, {@link ReturnBehavior#TO_LLM} is returned.
     *
     * @since 1.14.0
     */
    public ReturnBehavior returnBehavior(String toolName) {
        return returnBehaviors.getOrDefault(toolName, ReturnBehavior.TO_LLM);
    }

    /**
     * @deprecated use {@link #returnBehavior(String)} instead
     */
    @Deprecated(since = "1.14.0")
    public Set<String> immediateReturnTools() {
        return returnBehaviors.entrySet().stream()
                .filter(entry -> entry.getValue() == ReturnBehavior.IMMEDIATE)
                .map(Map.Entry::getKey)
                .collect(toSet());
    }

    /**
     * Returns dynamic tool providers that are re-evaluated before each LLM call.
     *
     * @since 1.13.0
     */
    public List<ToolProvider> dynamicToolProviders() {
        return dynamicToolProviders;
    }

    /**
     * Returns the key that {@link ToolGuardrailService#bind(AiServiceTool)} of the
     * {@linkplain #toolGuardrailService() tool guardrail service} returned for each tool, by tool name. The key carries
     * the specification and the source of the tool, and the guardrails that apply to it.
     * <p>
     *     A tool without a key is bound on demand by the tool guardrail service when it is called, with its
     *     specification and executor from this context, so it gets at least the guardrails that apply to every tool:
     *     no tool skips the tool guardrails because it was not bound beforehand. A context without a tool guardrail
     *     service gets the one of the {@link ToolService} that runs its tools, if it has one, and these keys are not
     *     used. A key from another tool guardrail service fails the call with an
     *     {@link IllegalArgumentException}.
     * </p>
     *
     * @since 1.25.0
     */
    public Map<String, ToolKey> toolGuardrailKeys() {
        return toolGuardrailKeys;
    }

    /**
     * Returns the service that executes the tool guardrails, and binds the tools that have no
     * {@linkplain #toolGuardrailKeys() key} (the tools that are provided while the invocation runs, or a framework
     * did not bind), if one is set.
     *
     * @since 1.25.0
     */
    public Optional<ToolGuardrailService> toolGuardrailService() {
        return Optional.ofNullable(toolGuardrailService);
    }

    /**
     * Returns the {@link GuardrailRequestParams} of the AI service invocation, which the tool guardrails receive in
     * their requests (so they see the same context as the AI service guardrails, and their events reach the listeners
     * registered for the invocation), if the invocation has any.
     * <p>
     *     It is absent when the context is not created by an AI service invocation. The tool guardrails then
     *     run with minimal parameters (an empty user message template and no variables).
     * </p>
     *
     * @since 1.25.0
     */
    public Optional<GuardrailRequestParams> guardrailRequestParams() {
        return Optional.ofNullable(guardrailRequestParams);
    }

    /**
     * The tools of the context as {@link AiServiceTool}s, by name: the tools of the AI service (also the ones given
     * as a specification and an executor) and of its tool providers. The tool of a tool search strategy is not in it.
     *
     * @return the tools, never {@code null}
     * @since 1.25.0
     */
    public Map<String, AiServiceTool> tools() {
        return tools;
    }

    Map<String, ToolCompensatingAction> registeredCompensatingActions() {
        return registeredCompensatingActions;
    }

    /**
     * The key of the AI service method of the invocation, which a suspended invocation reports as
     * {@code ToolApprovalRequest.suspendedMethodKey()}.
     *
     * @return the key, or {@code null} when the context was not created for an AI service method
     * @since 1.25.0
     */
    public @Nullable String methodKey() {
        return methodKey;
    }

    /**
     * The user message of the invocation as the model-based tool call policies review it, when it differs from the
     * stored one: the message as the user wrote it, before retrieved content was added (see
     * {@link #retrievedTextsForReview()}).
     *
     * @return the message, or {@code null} when the policies review the stored user message
     * @since 1.25.0
     */
    public @Nullable UserMessage userMessageForReview() {
        return userMessageForReview;
    }

    /**
     * The texts retrieved for the user message, which the model-based tool call policies review marked as not written
     * by the user, after {@link #userMessageForReview()}.
     *
     * @return the texts; empty when nothing was retrieved or the policies review the stored user message
     * @since 1.25.0
     */
    public List<String> retrievedTextsForReview() {
        return retrievedTextsForReview;
    }

    /**
     * The tool calls the LLM made in the current turn (since the user message) before the current round, as the tool
     * loop saw them, so that a tool call policy can count them even when the chat memory no longer holds them all.
     * Shared by the contexts of all rounds of an invocation; the tool loop adds the calls of each round.
     *
     * @return the calls; never {@code null}
     * @since 1.25.0
     */
    public List<ToolExecutionRequest> callsOfTheTurn() {
        return callsOfTheTurn;
    }

    /**
     * The parameters that the requests sent to the LLM after a round of tools default to, in every AI service mode.
     * The parameters of the invocation override them, and they override the default parameters of the model. For
     * example a tool choice of {@code AUTO}, for a model whose default parameters force a tool call
     * ({@code ToolChoice.REQUIRED}): the first request then forces the LLM to call a tool, and the requests that
     * follow let it answer.
     *
     * @return the parameters, or {@code null} when the requests after a round of tools get nothing more than the
     *         parameters of the invocation
     * @since 1.26.0
     */
    public @Nullable ChatRequestParameters requestParametersAfterTools() {
        return requestParametersAfterTools;
    }

    public Builder toBuilder() {
        return builder()
                .effectiveTools(effectiveTools)
                .availableTools(availableTools)
                .toolExecutors(toolExecutors)
                .returnBehaviors(returnBehaviors)
                .dynamicToolProviders(dynamicToolProviders)
                .toolGuardrailKeys(toolGuardrailKeys)
                .toolGuardrailService(toolGuardrailService)
                .guardrailRequestParams(guardrailRequestParams)
                .tools(tools)
                .registeredCompensatingActions(registeredCompensatingActions)
                .methodKey(methodKey)
                .userMessageForReview(userMessageForReview)
                .retrievedTextsForReview(retrievedTextsForReview)
                .callsOfTheTurn(callsOfTheTurn)
                .requestParametersAfterTools(requestParametersAfterTools);
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        ToolServiceContext that = (ToolServiceContext) o;
        return Objects.equals(effectiveTools, that.effectiveTools)
                && Objects.equals(availableTools, that.availableTools)
                && Objects.equals(toolExecutors, that.toolExecutors)
                && Objects.equals(returnBehaviors, that.returnBehaviors)
                && Objects.equals(dynamicToolProviders, that.dynamicToolProviders)
                && Objects.equals(toolGuardrailKeys, that.toolGuardrailKeys)
                && (toolGuardrailService == that.toolGuardrailService)
                && Objects.equals(guardrailRequestParams, that.guardrailRequestParams)
                && Objects.equals(tools, that.tools)
                && Objects.equals(methodKey, that.methodKey)
                && Objects.equals(userMessageForReview, that.userMessageForReview)
                && Objects.equals(requestParametersAfterTools, that.requestParametersAfterTools);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                effectiveTools,
                availableTools,
                toolExecutors,
                returnBehaviors,
                dynamicToolProviders,
                toolGuardrailKeys);
    }

    @Override
    public String toString() {
        return "ToolServiceContext{" + "effectiveTools="
                + effectiveTools + ", availableTools="
                + availableTools + ", toolExecutors="
                + toolExecutors + ", returnBehaviorByName="
                + returnBehaviors + ", dynamicToolProviders="
                + dynamicToolProviders + ", toolGuardrailKeys="
                + toolGuardrailKeys + ", toolGuardrailService="
                + toolGuardrailService + ", guardrailRequestParams="
                + guardrailRequestParams + ", tools="
                + tools.keySet() + ", methodKey="
                + methodKey + ", requestParametersAfterTools="
                + requestParametersAfterTools + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private List<ToolSpecification> effectiveTools;
        private List<ToolSpecification> availableTools;
        private Map<String, ToolExecutor> toolExecutors;
        private Map<String, ReturnBehavior> returnBehaviors = new HashMap<>();
        private List<ToolProvider> dynamicToolProviders;
        private Map<String, ToolKey> toolGuardrailKeys;
        private ToolGuardrailService toolGuardrailService;
        private GuardrailRequestParams guardrailRequestParams;
        private Map<String, AiServiceTool> tools;
        private Map<String, ToolCompensatingAction> registeredCompensatingActions = Map.of();
        private String methodKey;
        private UserMessage userMessageForReview;
        private List<String> retrievedTextsForReview;
        private List<ToolExecutionRequest> callsOfTheTurn;
        private ChatRequestParameters requestParametersAfterTools;

        /**
         * Sets <b>effective</b> tool specifications that should be included in the next {@link ChatRequest}.
         *
         * @see #availableTools()
         */
        public Builder effectiveTools(List<ToolSpecification> effectiveTools) {
            this.effectiveTools = effectiveTools;
            return this;
        }

        /**
         * Sets <b>effective</b> tool specifications that should be included in the next {@link ChatRequest}.
         *
         * @see #availableTools()
         * @deprecated use {@link #effectiveTools(List)} instead
         */
        @Deprecated(since = "1.12.0")
        public Builder toolSpecifications(List<ToolSpecification> toolSpecifications) {
            this.effectiveTools = toolSpecifications;
            return this;
        }

        /**
         * Sets <b>all available</b> tool specifications configured for AI service.
         * These tool specifications can be discovered/found by the LLM (see {@link ToolSearchStrategy})
         * and included in the next {@link ChatRequest}.
         *
         * @see #effectiveTools(List)
         * @since 1.12.0
         */
        public Builder availableTools(List<ToolSpecification> availableTools) {
            this.availableTools = availableTools;
            return this;
        }

        public Builder toolExecutors(Map<String, ToolExecutor> toolExecutors) {
            this.toolExecutors = toolExecutors;
            return this;
        }

        /**
         * @deprecated use {@link #returnBehaviors(Map)} instead
         */
        @Deprecated(since = "1.14.0")
        public Builder immediateReturnTools(Set<String> immediateReturnTools) {
            if (immediateReturnTools != null) {
                immediateReturnTools.forEach(name -> this.returnBehaviors.put(name, ReturnBehavior.IMMEDIATE));
            }
            return this;
        }

        /**
         * @since 1.14.0
         */
        public Builder returnBehaviors(Map<String, ReturnBehavior> returnBehaviorByName) {
            if (returnBehaviorByName != null) {
                this.returnBehaviors.putAll(returnBehaviorByName);
            }
            return this;
        }

        /**
         * @since 1.13.0
         */
        public Builder dynamicToolProviders(List<ToolProvider> dynamicToolProviders) {
            this.dynamicToolProviders = dynamicToolProviders;
            return this;
        }

        /**
         * Sets the key that {@link ToolGuardrailService#bind(AiServiceTool)} of the
         * {@linkplain #toolGuardrailService(ToolGuardrailService) tool guardrail service} returned for each tool, by
         * tool name. A tool without a key is bound on demand when it is called.
         *
         * @param toolGuardrailKeys the keys of the tools, by tool name
         * @return this builder
         * @since 1.25.0
         */
        public Builder toolGuardrailKeys(Map<String, ToolKey> toolGuardrailKeys) {
            this.toolGuardrailKeys = toolGuardrailKeys;
            return this;
        }

        /**
         * Sets the service that executes the tool guardrails, and binds on demand the tools that have no
         * {@linkplain #toolGuardrailKeys(Map) key}.
         *
         * @param toolGuardrailService the tool guardrail service, or {@code null} (the default) for the one of the
         *                             {@link ToolService} that runs the tools of the context, if it has one; the keys
         *                             are then not used
         * @return this builder
         * @since 1.25.0
         */
        public Builder toolGuardrailService(@Nullable ToolGuardrailService toolGuardrailService) {
            this.toolGuardrailService = toolGuardrailService;
            return this;
        }

        /**
         * Sets the {@link GuardrailRequestParams} of the AI service invocation, which the tool guardrails receive in
         * their requests, so they see the same context as the AI service guardrails and their events reach the
         * listeners registered for the invocation.
         *
         * @param guardrailRequestParams the parameters, or {@code null} (the default) when the context is not created
         *                               by an AI service invocation: the tool guardrails then run with minimal
         *                               parameters (an empty user message template and no variables)
         * @return this builder
         * @since 1.25.0
         */
        public Builder guardrailRequestParams(@Nullable GuardrailRequestParams guardrailRequestParams) {
            this.guardrailRequestParams = guardrailRequestParams;
            return this;
        }

        /**
         * Sets the tools of the context as {@link AiServiceTool}s, by name (see {@link ToolServiceContext#tools()}).
         * <p>
         * The tool loop reads the settings of a tool from its {@link AiServiceTool}: whether its calls need approval
         * ({@link AiServiceTool#requiresApproval()}), and the compensating action that undoes an execution
         * ({@link AiServiceTool#compensatingAction()}). An integration that builds the context itself must put every
         * tool of the invocation here, with the same names as in {@link #toolExecutors(Map)}:
         * <ul>
         *     <li>with a tool call policy or tool approval, a tool with an executor but no {@link AiServiceTool}
         *     fails the invocation;</li>
         *     <li>without them, such a tool has no compensating action: only a
         *     {@link CompensateFor @CompensateFor} method can undo its executions.</li>
         * </ul>
         *
         * @param tools the tools; {@code null} means no tool
         * @return this builder
         * @since 1.25.0
         */
        public Builder tools(@Nullable Map<String, AiServiceTool> tools) {
            this.tools = tools;
            return this;
        }

        Builder registeredCompensatingActions(Map<String, ToolCompensatingAction> actions) {
            this.registeredCompensatingActions = actions;
            return this;
        }

        /**
         * Sets the key of the AI service method of the invocation (see {@link ToolServiceContext#methodKey()}).
         * Required when tool approval is on ({@code ToolService.isToolApprovalEnabled()}): without it,
         * {@code ToolService.toolCallPolicy(ToolServiceContext)} fails in every round.
         *
         * @param methodKey the key; may be {@code null} when tool approval is off
         * @return this builder
         * @since 1.25.0
         */
        public Builder methodKey(@Nullable String methodKey) {
            this.methodKey = methodKey;
            return this;
        }

        /**
         * Sets the user message as the model-based tool call policies review it (see
         * {@link ToolServiceContext#userMessageForReview()}).
         *
         * @param userMessageForReview the message; {@code null} when the policies review the stored user message
         * @return this builder
         * @since 1.25.0
         */
        public Builder userMessageForReview(@Nullable UserMessage userMessageForReview) {
            this.userMessageForReview = userMessageForReview;
            return this;
        }

        /**
         * Sets the texts retrieved for the user message (see {@link ToolServiceContext#retrievedTextsForReview()}).
         *
         * @param retrievedTextsForReview the texts; {@code null} for none
         * @return this builder
         * @since 1.25.0
         */
        public Builder retrievedTextsForReview(@Nullable List<String> retrievedTextsForReview) {
            this.retrievedTextsForReview = retrievedTextsForReview;
            return this;
        }

        /**
         * Sets the list of the tool calls of the current turn (see {@link ToolServiceContext#callsOfTheTurn()}): the
         * same mutable list, shared with the context it comes from. A new context gets a new list when not set.
         *
         * @param callsOfTheTurn the list; {@code null} for a new one
         * @return this builder
         * @since 1.25.0
         */
        public Builder callsOfTheTurn(@Nullable List<ToolExecutionRequest> callsOfTheTurn) {
            this.callsOfTheTurn = callsOfTheTurn;
            return this;
        }

        /**
         * Sets the parameters that the requests after a round of tools default to (see
         * {@link ToolServiceContext#requestParametersAfterTools()}).
         *
         * @param requestParametersAfterTools the parameters; {@code null} for none
         * @return this builder
         * @since 1.26.0
         */
        public Builder requestParametersAfterTools(@Nullable ChatRequestParameters requestParametersAfterTools) {
            this.requestParametersAfterTools = requestParametersAfterTools;
            return this;
        }

        public ToolServiceContext build() {
            return new ToolServiceContext(this);
        }
    }

    public static class Empty extends ToolServiceContext {

        public static final Empty INSTANCE = new Empty();

        private Empty() {
            super(List.of(), Map.of());
        }
    }
}
