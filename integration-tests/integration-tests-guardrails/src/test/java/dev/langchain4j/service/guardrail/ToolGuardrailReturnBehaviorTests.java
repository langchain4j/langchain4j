package dev.langchain4j.service.guardrail;

import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.REWRITTEN_ARGUMENTS;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.TEMPLATE;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.TOPIC;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.callingSearchThenAnswering;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.input;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.inputFailure;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.output;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.outputFailure;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.registerTool;
import static dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.run;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.Mode;
import dev.langchain4j.service.guardrail.ToolGuardrailTestSupport.SearchTool;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tool guardrails and tools that return immediately ({@link ReturnBehavior#IMMEDIATE}): the guarded result is what the
 * AI service returns in a {@code Result}, and a rejected tool does not return immediately, in every mode of the AI
 * service. A plain return type gets the object the tool returned, which a rewrite drops.
 */
class ToolGuardrailReturnBehaviorTests extends BaseGuardrailTests {

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_rewritten_immediate_tool_returns_immediately_with_the_rewritten_contents(Mode mode) {
        var tool = SearchTool.returning("secret");

        var run = run(
                mode,
                services -> registerTool(
                        services,
                        tool,
                        builder -> builder.returnBehavior(ReturnBehavior.IMMEDIATE)
                                .toolOutputGuardrails(
                                        output(request -> ToolOutputGuardrailResult.successWith("[removed]")))));

        // the LLM is not asked again
        assertThat(run.modelRequests()).hasSize(1);
        assertThat(run.afterToolExecutions).singleElement().returns("[removed]", ToolExecution::result);
        assertThat(run.toolEvents).singleElement().returns("[removed]", ToolExecutedEvent::resultText);
        switch (mode) {
            case SYNC -> {
                // as without guardrails, an immediate return has no content: the result is in the tool executions
                assertThat(run.result.content()).isNull();
                assertThat(run.result.toolExecutions())
                        .singleElement()
                        .returns("[removed]", ToolExecution::result)
                        // the raw result belongs to the original, so it is dropped when the contents are rewritten
                        .returns(null, ToolExecution::resultObject);
            }
            // a String method gets the guarded text, not the object the tool returned
            case COMPLETABLE_FUTURE -> assertThat(run.answerText()).isEqualTo("[removed]");
            // the final response carries the tool call, with no text of the LLM
            case TOKEN_STREAM, REACTIVE -> assertThat(run.answerText()).isNull();
        }
    }

    @Test
    void a_rewritten_immediate_tool_returns_the_guarded_text_to_a_string_method() {
        // without guardrails, the AI service returns the object the @Tool method returned
        assertThat(plainAssistant(services -> {}).chat(TOPIC)).isEqualTo("secret");

        // a rewrite drops that object, which would bypass the rewrite, so a String method gets the guarded text
        assertThat(plainAssistant(services -> services.toolOutputGuardrails(
                                output(request -> ToolOutputGuardrailResult.successWith("[removed]"))))
                        .chat(TOPIC))
                .isEqualTo("[removed]");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_tool_whose_input_is_rewritten_returns_what_the_tool_made_of_the_rewritten_arguments(Mode mode) {
        var tool = SearchTool.echoing();

        var run = run(
                mode,
                services -> registerTool(
                        services,
                        tool,
                        builder -> builder.returnBehavior(ReturnBehavior.IMMEDIATE)
                                .toolInputGuardrails(
                                        input(request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS)))));

        assertThat(run.modelRequests()).hasSize(1);
        assertThat(tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        assertThat(run.afterToolExecutions)
                .singleElement()
                .returns(REWRITTEN_ARGUMENTS, execution -> execution.request().arguments())
                .returns("found " + REWRITTEN_ARGUMENTS, ToolExecution::result);
        if (mode == Mode.SYNC) {
            assertThat(run.result.toolExecutions())
                    .singleElement()
                    .returns("found " + REWRITTEN_ARGUMENTS, ToolExecution::result);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_tool_rejected_by_an_input_guardrail_does_not_return_immediately(Mode mode) {
        var tool = SearchTool.echoing();

        var run = run(
                mode,
                services -> registerTool(
                        services,
                        tool,
                        builder -> builder.returnBehavior(ReturnBehavior.IMMEDIATE)
                                .toolInputGuardrails(input(request -> inputFailure("denied")))));

        // the failure goes back to the LLM, which answers
        assertThat(tool.receivedArguments).isEmpty();
        assertThat(run.modelRequests()).hasSize(2);
        assertThat(run.answerText()).isEqualTo("done");
        assertThat(run.toolResultMessageOfSecondRequest("search").text()).isEqualTo("denied");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_tool_rejected_by_an_output_guardrail_does_not_return_immediately(Mode mode) {
        var run = run(
                mode,
                services -> registerTool(
                        services,
                        SearchTool.returning("injected"),
                        builder -> builder.returnBehavior(ReturnBehavior.IMMEDIATE)
                                .toolOutputGuardrails(output(request -> outputFailure("blocked")))));

        assertThat(run.modelRequests()).hasSize(2);
        assertThat(run.answerText()).isEqualTo("done");
        assertThat(run.toolResultMessageOfSecondRequest("search").text()).isEqualTo("blocked");
        assertThat(run.everythingTheLlmReceived()).doesNotContain("injected");
    }

    private static PlainAssistant plainAssistant(Consumer<AiServices<PlainAssistant>> configuration) {
        var services = AiServices.builder(PlainAssistant.class)
                .chatModel(MockChatModel.thatResponds(callingSearchThenAnswering()))
                .tools(new ImmediateSearch());
        configuration.accept(services);
        return services.build();
    }

    interface PlainAssistant {

        @UserMessage(TEMPLATE)
        String chat(@V("topic") String topic);
    }

    public static class ImmediateSearch {

        @Tool(value = "Searches", returnBehavior = ReturnBehavior.IMMEDIATE)
        public String search(@P(name = "q") String q) {
            return "secret";
        }
    }
}
