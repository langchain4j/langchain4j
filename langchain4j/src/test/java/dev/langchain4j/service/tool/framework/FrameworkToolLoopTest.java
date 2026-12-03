package dev.langchain4j.service.tool.framework;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A framework that runs its own tool loop decides, runs and resumes rounds with the public steps of {@link ToolService},
 * with tools that it gives per invocation in a {@link ToolServiceContext} and never registers on the service.
 */
class FrameworkToolLoopTest {

    private static final InvocationContext INVOCATION = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .chatMemoryId("conversation-1")
            .build();

    private static final ToolExecutionRequest LOOKUP_CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("lookup")
            .arguments("{}")
            .build();

    private static final ToolExecutionRequest TRANSFER_CALL = ToolExecutionRequest.builder()
            .id("2")
            .name("transfer")
            .arguments("{\"to\":\"Bob\"}")
            .build();

    private final List<String> executedTools = new CopyOnWriteArrayList<>();

    @Test
    void the_configured_policy_is_returned_also_when_it_cannot_require_approval() {
        ToolService toolService = new ToolService();
        assertThat(toolService.toolCallPolicy()).isEmpty();

        ToolCallPolicy limit = ToolCallPolicy.limitCalls("transfer", 1);
        toolService.toolCallPolicy(limit);

        assertThat(toolService.toolCallPolicy()).containsSame(limit);
        assertThat(toolService.isToolApprovalEnabled()).isFalse();
    }

    @Test
    void a_tool_of_the_context_that_requires_approval_fails_the_round_when_tool_approval_is_not_enabled() {
        ToolService toolService = new ToolService();
        ToolServiceContext context = context(false, true);

        assertThat(toolService.isToolApprovalEnabled()).isFalse();
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        assertThatThrownBy(() -> decide(toolService, round, policy, context, TRANSFER_CALL))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'transfer' requires approval");
    }

    @Test
    void a_framework_that_enables_tool_approval_can_suspend_for_a_tool_of_its_context() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolServiceContext context = context(false, true);

        assertThat(toolService.isToolApprovalEnabled()).isTrue();
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        List<PendingToolCall> decided = decide(toolService, round, policy, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(decided)
                .extracting(PendingToolCall::outcome)
                .containsExactly(PendingToolCall.Outcome.ALLOWED, PendingToolCall.Outcome.APPROVAL_REQUIRED);
        assertThat(ToolService.toolApprovalRequest(decided, context)).isPresent();
        assertThat(executedTools).isEmpty();
    }

    @Test
    void a_call_the_policy_denies_does_not_run() {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachCall(
                (call, request) -> ToolCallPolicyDecision.deny("Transfers are not allowed.")));
        ToolServiceContext context = context(false, false);
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        decide(toolService, round, toolService.toolCallPolicy(context).orElseThrow(), context, TRANSFER_CALL);

        assertThat(round.isNotRun(TRANSFER_CALL)).isTrue();
        assertThat(round.executeTool(TRANSFER_CALL, null, null).result().resultText())
                .isEqualTo("Transfers are not allowed.");
        assertThat(executedTools).isEmpty();
    }

    @Test
    void a_call_the_application_rejects_does_not_run_and_an_approved_one_runs() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ToolApprovalResponse response = request.decide(call -> ToolApprovalDecision.reject("The user said no."));

        ToolServiceContext resumeContext = context(false, true);
        ToolExecutionRound round = toolService.startRound(resumeContext, INVOCATION, null);
        toolService.applyApprovals(round, List.of(LOOKUP_CALL, TRANSFER_CALL), response, INVOCATION, null);

        assertThat(round.isNotRun(LOOKUP_CALL)).isFalse();
        assertThat(round.isNotRun(TRANSFER_CALL)).isTrue();
        assertThat(round.executeTool(LOOKUP_CALL, null, null).result().resultText())
                .isEqualTo("lookup done");
        assertThat(round.executeTool(TRANSFER_CALL, null, null).result().resultText())
                .isEqualTo("The user said no.");
        assertThat(executedTools).containsExactly("lookup");
    }

    @Test
    void an_allowed_call_whose_tool_changed_since_it_was_decided_does_not_run() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));

        // lookup was allowed without approval when the invocation suspended, but requires approval now
        ToolServiceContext resumeContext = context(true, true);
        ToolExecutionRound round = toolService.startRound(resumeContext, INVOCATION, null);
        toolService.applyApprovals(
                round, List.of(LOOKUP_CALL, TRANSFER_CALL), request.approveAll(), INVOCATION, null);

        assertThat(round.isNotRun(LOOKUP_CALL)).isTrue();
        assertThat(round.isNotRun(TRANSFER_CALL)).isFalse();
        assertThat(round.executeTool(LOOKUP_CALL, null, null).result().resultText())
                .contains("changed since the call was decided");
        round.executeTool(TRANSFER_CALL, null, null);
        assertThat(executedTools).containsExactly("transfer");
    }

    private ToolApprovalRequest suspend(ToolService toolService, ToolServiceContext context) {
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        List<PendingToolCall> decided = decide(
                toolService, round, toolService.toolCallPolicy(context).orElseThrow(), context, LOOKUP_CALL, TRANSFER_CALL);
        return ToolService.toolApprovalRequest(decided, context).orElseThrow();
    }

    private static List<PendingToolCall> decide(
            ToolService toolService,
            ToolExecutionRound round,
            ToolCallPolicy policy,
            ToolServiceContext context,
            ToolExecutionRequest... calls) {
        return toolService.decideRound(
                round,
                policy,
                AiMessage.from(List.of(calls)),
                List.of(UserMessage.from("Look it up and send Bob the money")),
                context,
                INVOCATION,
                null);
    }

    /**
     * The tools a framework gives one invocation, without registering them on the {@link ToolService}.
     */
    private ToolServiceContext context(boolean lookupRequiresApproval, boolean transferRequiresApproval) {
        Map<String, AiServiceTool> tools = new LinkedHashMap<>();
        tools.put("lookup", tool("lookup", lookupRequiresApproval));
        tools.put("transfer", tool("transfer", transferRequiresApproval));
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        tools.forEach((name, tool) -> executors.put(name, tool.toolExecutor()));
        return ToolServiceContext.builder()
                .effectiveTools(tools.values().stream()
                        .map(AiServiceTool::toolSpecification)
                        .toList())
                .toolExecutors(executors)
                .tools(tools)
                .methodKey("Assistant#chat")
                .build();
    }

    private AiServiceTool tool(String name, boolean requiresApproval) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor(executor(name))
                .requiresApproval(requiresApproval)
                .build();
    }

    private ToolExecutor executor(String name) {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                executedTools.add(name);
                return name + " done";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                executedTools.add(name);
                return CompletableFuture.completedFuture(
                        ToolExecutionResult.builder().resultText(name + " done").build());
            }
        };
    }
}
