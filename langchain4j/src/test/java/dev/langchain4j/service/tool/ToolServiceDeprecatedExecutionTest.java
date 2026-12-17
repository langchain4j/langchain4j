package dev.langchain4j.service.tool;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;

/**
 * The deprecated {@link ToolService} methods that run a tool from its executors only: they apply the tool guardrails of
 * the tools registered on the service, and the guardrails that apply to every tool to the other tools (fail closed),
 * whose own guardrails are not known there.
 */
@SuppressWarnings("deprecation")
class ToolServiceDeprecatedExecutionTest {

    interface Assistant {}

    private static final InvocationContext CONTEXT = InvocationContext.builder().build();
    private static final Executor SAME_THREAD = Runnable::run;

    private static final ToolOutputGuardrail REJECTING = new ToolOutputGuardrail() {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return failure("rejected");
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    };

    private static ToolExecutor tool() {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return "raw result";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                return CompletableFuture.completedFuture(
                        ToolExecutionResult.builder().resultText("raw result").build());
            }
        };
    }

    private static ToolExecutionRequest call(String toolName) {
        return ToolExecutionRequest.builder()
                .id("1")
                .name(toolName)
                .arguments("{}")
                .build();
    }

    private static ToolService toolService(ToolOutputGuardrail globalGuardrail, AiServiceTool... tools) {
        var toolService = new ToolService();
        toolService.tools(List.<AiServiceTool>of(tools));
        var guardrails = ToolGuardrailService.builder(Assistant.class);
        if (globalGuardrail != null) {
            guardrails.outputGuardrails(globalGuardrail);
        }
        toolService.toolGuardrailService(guardrails.build());
        return toolService;
    }

    private static AiServiceTool registeredTool(String name, ToolOutputGuardrail... guardrails) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor(tool())
                .toolOutputGuardrails(guardrails)
                .build();
    }

    @Test
    void execute_tool_applies_the_guardrails_of_a_registered_tool() {
        var toolService = toolService(null, registeredTool("guarded", REJECTING));
        var executors = toolService.toolExecutors();

        assertThat(toolService.executeTool(CONTEXT, executors, call("guarded"), null, null))
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
    }

    @Test
    void start_tool_applies_the_guardrails_of_a_registered_tool() {
        var toolService = toolService(null, registeredTool("guarded", REJECTING));
        var executors = toolService.toolExecutors();

        assertThat(toolService
                        .startTool(call("guarded"), executors, CONTEXT, null, null, SAME_THREAD)
                        .join())
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
    }

    @Test
    void another_executor_with_the_name_of_a_registered_tool_does_not_get_the_guardrails_of_that_tool() {
        var toolService = toolService(null, registeredTool("guarded", REJECTING));
        // the caller's own executor, which the guardrails of the registered tool were not resolved for
        var executors = Map.of("guarded", tool());

        assertThat(toolService.executeTool(CONTEXT, executors, call("guarded"), null, null))
                .returns(false, ToolExecutionResult::isError)
                .returns("raw result", ToolExecutionResult::resultText);
        assertThat(toolService
                        .startTool(call("guarded"), executors, CONTEXT, null, null, SAME_THREAD)
                        .join())
                .returns(false, ToolExecutionResult::isError)
                .returns("raw result", ToolExecutionResult::resultText);
    }

    @Test
    void another_executor_with_the_name_of_a_registered_tool_gets_the_global_guardrails() {
        var toolService = toolService(REJECTING, registeredTool("guarded"));
        var executors = Map.of("guarded", tool());

        assertThat(toolService.executeTool(CONTEXT, executors, call("guarded"), null, null))
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
        assertThat(toolService
                        .startTool(call("guarded"), executors, CONTEXT, null, null, SAME_THREAD)
                        .join())
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
    }

    @Test
    void execute_tool_applies_the_global_guardrails_to_a_tool_that_is_not_registered() {
        var toolService = toolService(REJECTING);
        // a tool that is not registered, like the tool of a ToolProvider
        var executors = Map.of("provided", tool());

        assertThat(toolService.executeTool(CONTEXT, executors, call("provided"), null, null))
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
    }

    @Test
    void start_tool_applies_the_global_guardrails_to_a_tool_that_is_not_registered() {
        var toolService = toolService(REJECTING);
        var executors = Map.of("provided", tool());

        assertThat(toolService
                        .startTool(call("provided"), executors, CONTEXT, null, null, SAME_THREAD)
                        .join())
                .returns(true, ToolExecutionResult::isError)
                .returns("rejected", ToolExecutionResult::resultText);
    }

    @Test
    void a_tool_without_guardrails_runs_as_is() {
        var toolService = toolService(null, registeredTool("plain"));
        var executors = Map.of("plain", tool());

        assertThat(toolService.executeTool(CONTEXT, executors, call("plain"), null, null))
                .returns(false, ToolExecutionResult::isError)
                .returns("raw result", ToolExecutionResult::resultText);
    }

    @Test
    void without_a_tool_guardrail_service_no_tool_guardrails_run() {
        var toolService = new ToolService();
        var executors = Map.of("plain", tool());

        assertThat(toolService.executeTool(CONTEXT, executors, call("plain"), null, null))
                .returns(false, ToolExecutionResult::isError)
                .returns("raw result", ToolExecutionResult::resultText);
    }

    @Test
    void with_a_tool_call_policy_they_fail_instead_of_skipping_it() {
        ToolService toolService = toolService(null);
        toolService.toolCallPolicy(ToolCallPolicy.limitCalls("search", 1));
        Map<String, ToolExecutor> executors = Map.of("search", tool());

        assertThatThrownBy(() -> toolService.executeTool(CONTEXT, executors, call("search"), null, null))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("decideRound");
        assertThat(toolService.startTool(call("search"), executors, CONTEXT, null, null, SAME_THREAD))
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(UnsupportedFeatureException.class);
    }

    @Test
    void with_a_tool_that_requires_approval_they_fail_instead_of_running_it() {
        AiServiceTool transfer = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("transfer").build())
                .toolExecutor(tool())
                .requiresApproval(true)
                .build();
        ToolService toolService = toolService(null, transfer);

        assertThatThrownBy(() -> toolService.executeTool(
                        CONTEXT, Map.of("transfer", tool()), call("transfer"), null, null))
                .isExactlyInstanceOf(UnsupportedFeatureException.class);
    }

    static class MarkedTools {

        @Tool(requiresApproval = true)
        String transfer() {
            return "transferred";
        }
    }

    @Test
    void with_an_unregistered_executor_of_a_tool_that_requires_approval_they_fail_instead_of_running_it()
            throws NoSuchMethodException {
        Method transfer = MarkedTools.class.getDeclaredMethod("transfer");
        ToolExecutor executor = new DefaultToolExecutor(new MarkedTools(), transfer, transfer);

        assertThatThrownBy(() -> new ToolService()
                        .executeTool(CONTEXT, Map.of("transfer", executor), call("transfer"), null, null))
                .isExactlyInstanceOf(UnsupportedFeatureException.class);
    }

    @Test
    void a_round_with_a_policy_fails_a_call_that_was_not_decided_instead_of_skipping_the_policy() {
        ToolService toolService = toolService(null, registeredTool("search"));
        toolService.toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
        ToolServiceContext context = ToolServiceContext.builder()
                .effectiveTools(List.of(ToolSpecification.builder().name("search").build()))
                .toolExecutors(Map.of("search", tool()))
                .tools(Map.of("search", registeredTool("search")))
                .methodKey("Assistant#chat")
                .build();
        ToolExecutionRound round = toolService.startRound(context, CONTEXT, null);

        assertThatThrownBy(() -> round.executeTool(0, call("search"), null, null))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("decideRound");
        assertThat(round.startTool(1, call("search"), null, null, SAME_THREAD))
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isExactlyInstanceOf(UnsupportedFeatureException.class);
    }

    @Test
    void a_policy_fails_a_tool_context_whose_executors_have_no_tool() {
        ToolService toolService = toolService(null);
        toolService.toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
        ToolServiceContext frameworkContext = ToolServiceContext.builder()
                .effectiveTools(List.of(ToolSpecification.builder().name("search").build()))
                .toolExecutors(Map.of("search", tool()))
                .build();

        assertThatThrownBy(() -> toolService.toolCallPolicy(frameworkContext))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("ToolServiceContext.Builder.tools(..)");
    }
}
