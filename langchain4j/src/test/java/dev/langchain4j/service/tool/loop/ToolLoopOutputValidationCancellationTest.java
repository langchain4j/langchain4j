package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopOutputValidationCancellationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String RAW = "private account number";
    private static final String INTERRUPTED =
            "The invocation was canceled after this tool was executed, before its result was validated";

    private final ToolExecutionRequest call = toolCall("1", "credit");
    private final ChatResponse calls = responseWithToolCalls(call);
    private final MessageWindowChatMemory memory = createMemoryWithUserMessage();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder().toolExecutor(Runnable::run);
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
    private final CompletableFuture<ToolOutputGuardrailResult> validation = new CompletableFuture<>();
    private final CompletableFuture<ToolCompensatedEvent> compensation = new CompletableFuture<>();
    private final CompletableFuture<CompensatedToolExecution> reported = new CompletableFuture<>();
    private final CompletableFuture<List<ChatMessage>> beforeUndo = new CompletableFuture<>();
    private final List<String> undoInputs = new CopyOnWriteArrayList<>();
    private ToolLoopModelRequest streaming;

    @Test
    void interrupted_async_validation_stores_only_the_interruption_message() {
        var result = startValidationRun(ToolLoopExecutionProfile.async());
        response.complete(calls);
        interruptAsyncValidation(result);

        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(3));
        assertStoredResult(memory.messages(), INTERRUPTED, true);
        assertNoCompensation();
    }

    @Test
    void interrupted_async_validation_exposes_raw_output_only_to_the_undo_action() {
        config.compensateOnToolErrors(true);
        var result = startValidationRun(ToolLoopExecutionProfile.async());
        response.complete(calls);
        interruptAsyncValidation(result);

        assertCompensationReports(INTERRUPTED);
        assertStoredResult(beforeUndo.join(), INTERRUPTED, true);
        assertStoredResult(memory.messages(), INTERRUPTED, true);
    }

    @Test
    void interrupting_async_validation_before_the_response_leaves_memory_untouched() {
        var result = startValidationRun(ToolLoopExecutionProfile.async());
        streaming.announce(0, call);
        streaming.announce(1, toolCall("held", "credit"));
        interruptAsyncValidation(result);

        assertThat(memory.messages()).containsExactly(USER);
        assertNoCompensation();
    }

    @Test
    void interrupted_eager_async_validation_reports_the_interruption_without_storing_a_response() {
        config.compensateOnToolErrors(true);
        var result = startValidationRun(ToolLoopExecutionProfile.async());
        streaming.announce(0, call);
        streaming.announce(1, toolCall("held", "credit"));
        interruptAsyncValidation(result);

        assertCompensationReports(INTERRUPTED);
        assertThat(memory.messages()).containsExactly(USER);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void synchronous_validation_finishes_and_stores_the_redacted_result(ToolLoopExecutionProfile profile) {
        var result = startValidationRun(profile);
        response.complete(calls);

        assertCanceled(result);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(3));
        assertStoredResult(memory.messages(), "redacted", false);
        assertNoCompensation();
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void synchronous_validation_redacts_the_result_before_rollback(ToolLoopExecutionProfile profile) {
        config.compensateOnToolErrors(true);
        var result = startValidationRun(profile);
        response.complete(calls);

        assertCanceled(result);
        assertCompensationReports("redacted");
        assertStoredResult(beforeUndo.join(), "redacted", false);
        assertStoredResult(
                memory.messages(),
                "Tool 'credit' was executed successfully but was rolled back because the invocation was cancelled",
                true);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void canceling_eager_synchronous_validation_leaves_memory_untouched(ToolLoopExecutionProfile profile) {
        var result = startValidationRun(profile);
        streaming.announce(0, call);
        streaming.announce(1, toolCall("held", "credit"));

        assertCanceled(result);
        assertThat(memory.messages()).containsExactly(USER);
        assertNoCompensation();
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void eager_synchronous_validation_reports_the_redacted_result_without_storing_a_response(
            ToolLoopExecutionProfile profile) {
        config.compensateOnToolErrors(true);
        var result = startValidationRun(profile);
        streaming.announce(0, call);
        streaming.announce(1, toolCall("held", "credit"));

        assertCanceled(result);
        assertCompensationReports("redacted");
        assertThat(memory.messages()).containsExactly(USER);
    }

    private CompletableFuture<ToolLoopResult> startValidationRun(ToolLoopExecutionProfile profile) {
        var guardrail = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                cancellation.cancel(false);
                return successWith("redacted");
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return validation;
            }
        };
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolCompensatedEventListener) compensation::complete);
        config.eventListenerRegistrar(registrar)
                .toolGuardrailService(ToolGuardrailService.builder(ToolLoopOutputValidationCancellationTest.class)
                        .build());
        var credit = scriptedTool("credit", (request, id) -> RAW).toBuilder()
                .toolOutputGuardrails(guardrail)
                .compensatingAction(ToolCompensatingAction.from(execution -> {
                    undoInputs.add(execution.result());
                    beforeUndo.complete(memory.messages());
                }))
                .build();
        var request = new ScriptedModel()
                .requestBuilder(config.build(), profile)
                .cancellation(cancellation)
                .staticToolResolver(() -> List.of(credit))
                .modelInvoker(input -> {
                    streaming = input;
                    return response;
                })
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();
        return ToolLoopRunner.instance().run(request);
    }

    private void interruptAsyncValidation(CompletableFuture<ToolLoopResult> result) {
        assertThat(result).isNotDone();
        cancellation.cancel(false);
        assertThat(validation).isCancelled();
        assertCanceled(result);
    }

    private static void assertCanceled(CompletableFuture<ToolLoopResult> result) {
        assertThat(result).isCancelled();
        assertThatThrownBy(result::join)
                .isInstanceOf(CancellationException.class)
                .hasNoSuppressedExceptions();
    }

    private void assertStoredResult(List<ChatMessage> messages, String text, boolean error) {
        assertThat(messages)
                .containsExactly(
                        USER,
                        calls.aiMessage(),
                        ToolExecutionResultMessage.from(call, text).toBuilder()
                                .isError(error)
                                .build());
    }

    private void assertCompensationReports(String expected) {
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason)
                .returns(expected, report -> report.toolExecution().result());
        assertThat(compensation).succeedsWithin(TIMEOUT).returns(expected, ToolCompensatedEvent::resultText);
        assertThat(undoInputs).containsExactly(RAW);
    }

    private void assertNoCompensation() {
        assertThat(undoInputs).isEmpty();
        assertThat(compensation).isNotDone();
        assertThat(reported).isNotDone();
    }
}
