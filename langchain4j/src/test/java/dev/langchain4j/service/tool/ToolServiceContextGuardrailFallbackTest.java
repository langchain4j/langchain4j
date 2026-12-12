package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A {@link ToolServiceContext} built without a tool guardrail service (by a framework, with the public constructor, or
 * with the builder) gets the tool guardrail service of the {@link ToolService} that starts the round: the tool
 * guardrails configured on the AI service run whoever built the context.
 */
class ToolServiceContextGuardrailFallbackTest {

    interface Assistant {}

    private static final InvocationContext INVOCATION = InvocationContext.builder().build();
    private static final ToolSpecification LOOKUP =
            ToolSpecification.builder().name("lookup").build();
    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("lookup")
            .arguments("{}")
            .build();

    /** Records which guardrails ran, in both the blocking and the non-blocking way. */
    private final List<String> ranGuardrails = new CopyOnWriteArrayList<>();

    private ToolInputGuardrail recording(String name) {
        return new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                ranGuardrails.add(name);
                return success();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    /** A tool executor that also runs without blocking. */
    private static final class LookupTool implements ToolExecutor {

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return "found";
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(
                    ToolExecutionResult.builder().resultText("found").build());
        }
    }

    /**
     * A tool service with the {@code lookup} tool and its own guardrail registered, and a tool guardrail service with
     * a guardrail for every tool.
     */
    private ToolService toolServiceWith(ToolExecutor registeredExecutor) {
        var toolService = new ToolService();
        toolService.tools(List.<AiServiceTool>of(AiServiceTool.builder()
                .toolSpecification(LOOKUP)
                .toolExecutor(registeredExecutor)
                .toolInputGuardrails(recording("own"))
                .build()));
        toolService.toolGuardrailService(ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(recording("global"))
                .build());
        return toolService;
    }

    @Test
    void a_context_built_with_the_public_constructor_gets_the_guardrails_of_the_tool_service() {
        var executor = new LookupTool();
        var toolService = toolServiceWith(executor);
        var context = new ToolServiceContext(List.of(LOOKUP), Map.of("lookup", executor));

        var execution = toolService.startRound(context, INVOCATION, null).executeTool(0, CALL, null, null);

        assertThat(execution.result().resultText()).isEqualTo("found");
        // the registered executor keeps the guardrails it was registered with
        assertThat(ranGuardrails).containsExactly("global", "own");
    }

    @Test
    void a_context_built_without_a_guardrail_service_gets_the_guardrails_of_the_tool_service() {
        var executor = new LookupTool();
        var toolService = toolServiceWith(executor);
        var context = ToolServiceContext.builder()
                .effectiveTools(List.of(LOOKUP))
                .toolExecutors(Map.of("lookup", executor))
                .build();

        toolService.startRound(context, INVOCATION, null).executeTool(0, CALL, null, null);

        assertThat(ranGuardrails).containsExactly("global", "own");
    }

    @Test
    void another_executor_under_the_name_of_a_registered_tool_gets_the_guardrails_for_every_tool() {
        var toolService = toolServiceWith(new LookupTool());
        var context = ToolServiceContext.builder()
                .effectiveTools(List.of(LOOKUP))
                .toolExecutors(Map.of("lookup", new LookupTool()))
                .build();

        toolService.startRound(context, INVOCATION, null).executeTool(0, CALL, null, null);

        assertThat(ranGuardrails).containsExactly("global");
    }

    @Test
    void a_context_without_a_guardrail_service_gets_the_guardrails_of_the_tool_service_without_blocking() {
        var executor = new LookupTool();
        var toolService = toolServiceWith(executor);
        var context = new ToolServiceContext(List.of(LOOKUP), Map.of("lookup", executor));

        var started = toolService.startRound(context, INVOCATION, null).startTool(0, CALL, null, null, Runnable::run);

        assertThat(started)
                .succeedsWithin(Duration.ofSeconds(5))
                .returns("found", ToolExecutionResult::resultText);
        assertThat(ranGuardrails).containsExactly("global", "own");
    }

    @Test
    void a_context_without_a_guardrail_service_gets_the_guardrails_of_the_tool_service_on_an_executor() {
        var executor = new LookupTool();
        var toolService = toolServiceWith(executor);
        var context = new ToolServiceContext(List.of(LOOKUP), Map.of("lookup", executor));

        var executed =
                toolService.startRound(context, INVOCATION, null).executeToolAsync(0, CALL, null, null, Runnable::run);

        assertThat(executed).succeedsWithin(Duration.ofSeconds(5));
        assertThat(ranGuardrails).containsExactly("global", "own");
    }

    @Test
    void a_context_with_its_own_guardrail_service_keeps_it() {
        var executor = new LookupTool();
        var toolService = toolServiceWith(executor);
        var ownService = ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(recording("of the context"))
                .build();
        var context = ToolServiceContext.builder()
                .effectiveTools(List.of(LOOKUP))
                .toolExecutors(Map.of("lookup", executor))
                .toolGuardrailService(ownService)
                .build();

        toolService.startRound(context, INVOCATION, null).executeTool(0, CALL, null, null);

        assertThat(ranGuardrails).containsExactly("of the context");
    }

    @Test
    void a_tool_service_without_a_guardrail_service_runs_the_tools_of_such_a_context_without_guardrails() {
        var executor = new LookupTool();
        var context = new ToolServiceContext(List.of(LOOKUP), Map.of("lookup", executor));

        var execution = new ToolService().startRound(context, INVOCATION, null).executeTool(0, CALL, null, null);

        assertThat(execution.result().resultText()).isEqualTo("found");
        assertThat(ranGuardrails).isEmpty();
    }
}
