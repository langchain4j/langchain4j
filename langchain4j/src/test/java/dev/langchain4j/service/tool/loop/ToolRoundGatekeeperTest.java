package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolRoundGatekeeperTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();

    private static ToolRoundGatekeeper responseGatekeeper(
            Function<ToolCallResponse, ToolCallResponseVerdict> decision) {
        return new ToolRoundGatekeeper() {
            @Override
            public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
                return decision.apply(response);
            }
        };
    }

    @Test
    void text_needs_no_budget_and_skips_every_gatekeeper() {
        var config = ToolLoopConfig.builder()
                .maxToolCallingRoundTrips(0)
                .gatekeepers(List.of(responseGatekeeper(input -> {
                    throw new AssertionError("Unexpected check");
                })))
                .build();
        var model = new ScriptedModel(ANSWER);

        var result = runner.run(model.requestBuilder(config, profile).build()).join();

        assertThat(result)
                .isInstanceOf(ToolLoopResult.Completed.class)
                .returns(List.of(), ToolLoopResult::toolExecutions)
                .returns(List.of(), ToolLoopResult::intermediateResponses);
    }

    @Test
    void two_calls_consume_one_round_and_the_final_answer_is_free() {
        var first = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var second = responseWithToolCalls(toolCall("3", "weather"));
        var model = new ScriptedModel(first, second, ANSWER);
        var checked = new ArrayList<ToolCallResponse>();
        var config = ToolLoopConfig.builder()
                .maxToolCallingRoundTrips(2)
                .gatekeepers(List.of(responseGatekeeper(input -> {
                    checked.add(input);
                    return ToolCallResponseVerdict.proceed();
                })))
                .build();

        var result = runner.run(model.requestBuilder(config, profile).build()).join();

        assertThat(result.toolExecutions()).hasSize(3);
        assertThat(checked)
                .allSatisfy(input -> assertThat(input.invocationContext()).isSameAs(model.invocation))
                .extracting(ToolCallResponse::round, ToolCallResponse::response)
                .containsExactly(tuple(1, first), tuple(2, second));
    }

    @Test
    void the_limit_precedes_custom_checks_and_keeps_the_rejected_round_out_of_memory() {
        var allowed = responseWithToolCalls(toolCall("1", "weather"));
        var rejected = responseWithToolCalls(toolCall("2", "weather"));
        var model = new ScriptedModel(allowed, rejected);
        var memory = createMemoryWithUserMessage();
        var checked = new ArrayList<Integer>();
        var executed = new ArrayList<String>();
        var config = ToolLoopConfig.builder()
                .maxToolCallingRoundTrips(1)
                .gatekeepers(List.of(responseGatekeeper(input -> {
                    checked.add(input.round());
                    return ToolCallResponseVerdict.proceed();
                })))
                .build();
        var request = model.requestBuilder(config, profile)
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(ScriptedModel.scriptedTool("weather", (call, id) -> {
                    executed.add(call.id());
                    return "rain";
                })))
                .build();

        assertThatThrownBy(() -> runner.run(request).join())
                .cause()
                .hasMessage("Something is wrong, exceeded 1 tool calling round trips (maxToolCallingRoundTrips)");
        assertThat(checked).containsExactly(1);
        assertThat(executed).containsExactly("1");
        assertThat(memory.messages())
                .hasSize(3)
                .startsWith(USER, allowed.aiMessage())
                .last()
                .isInstanceOf(ToolExecutionResultMessage.class);
    }

    @Test
    void a_zero_limit_cannot_be_removed_with_an_empty_gatekeeper_list() {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var request = model.requestBuilder(
                        ToolLoopConfig.builder()
                                .maxToolCallingRoundTrips(0)
                                .gatekeepers(List.of())
                                .build(),
                        profile)
                .build();

        assertThatThrownBy(() -> runner.run(request).join())
                .cause()
                .hasMessageContaining("exceeded 0 tool calling round trips");
    }

    @Test
    void the_first_failure_stops_checks_before_memory_or_execution_and_retains_its_cause() {
        var failure = new IllegalArgumentException("too many calls");
        var order = new ArrayList<String>();
        var config = ToolLoopConfig.builder()
                .gatekeepers(List.of(
                        responseGatekeeper(input -> {
                            order.add("first");
                            return ToolCallResponseVerdict.proceed();
                        }),
                        responseGatekeeper(input -> {
                            order.add("second");
                            return ToolCallResponseVerdict.fail(failure);
                        }),
                        responseGatekeeper(input -> {
                            throw new AssertionError("Unexpected check");
                        })))
                .build();
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var request = model.requestBuilder(config, profile).chatMemory(memory).build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        assertThat(order).containsExactly("first", "second");
        assertThat(memory.messages()).isEmpty();
    }

    @Test
    void a_failure_verdict_preserves_the_supplied_completion_exception() {
        var failure = new CompletionException("denied", new IllegalArgumentException("too many calls"));
        var config = ToolLoopConfig.builder()
                .gatekeepers(List.of(responseGatekeeper(input -> ToolCallResponseVerdict.fail(failure))))
                .build();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var request = model.requestBuilder(config, profile).build();

        var result = runner.run(request);

        assertThat(result.handle((value, error) -> error).join()).isSameAs(failure);
        assertThatThrownBy(result::join).isSameAs(failure);
    }

    @Test
    void a_completion_exception_thrown_by_a_response_gatekeeper_is_unwrapped() {
        var cause = new IllegalArgumentException("too many calls");
        var config = ToolLoopConfig.builder()
                .gatekeepers(List.of(responseGatekeeper(input -> {
                    throw new CompletionException(cause);
                })))
                .build();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var request = model.requestBuilder(config, profile).build();

        var result = runner.run(request);

        assertThat(result.handle((value, error) -> error).join()).isSameAs(cause);
    }

    @Test
    void a_null_verdict_identifies_the_gatekeeper_and_decision_point() {
        var gatekeeper = responseGatekeeper(input -> null);
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var config = ToolLoopConfig.builder().gatekeepers(List.of(gatekeeper)).build();

        assertThatThrownBy(
                        () -> runner.run(model.requestBuilder(config, profile).build())
                                .join())
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "The gatekeeper %s returned null for decideOnResponse",
                        gatekeeper.getClass().getName());
    }
}
