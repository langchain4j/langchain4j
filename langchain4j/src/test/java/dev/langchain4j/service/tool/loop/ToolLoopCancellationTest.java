package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.NOT_COMPLETED;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedApprover;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedInput;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopCancellationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Parameter
    ToolLoopExecutionProfile profile;

    private final MessageWindowChatMemory memory = createMemoryWithUserMessage();
    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder().compensateOnToolErrors(true);
    private final ScriptedModel model = new ScriptedModel(ANSWER);
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private final CompletableFuture<ToolLoopModelRequest> streaming = new CompletableFuture<>();
    private final CompletableFuture<CompensatedToolExecution> reported = new CompletableFuture<>();
    private final List<String> events = new CopyOnWriteArrayList<>();

    private ToolLoopRequest.Builder cancelableRequestBuilder(ScriptedModel.ScriptedTool action) {
        var credit = scriptedTool("credit", action).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution ->
                        events.add("undo %s".formatted(execution.request().id()))))
                .build();
        return cancelableRequestBuilder(credit);
    }

    private ToolLoopRequest.Builder cancelableRequestBuilder(AiServiceTool credit) {
        return model.requestBuilder(config.build(), profile)
                .cancellation(cancellation)
                .staticToolResolver(() -> List.of(credit))
                .modelInvoker(input -> streaming.complete(input) ? response : model.invoke(input))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                });
    }

    private static void assertRunCanceled(CompletableFuture<ToolLoopResult> result) {
        assertThat(result).isCancelled();
        assertThatThrownBy(result::join)
                .isInstanceOf(CancellationException.class)
                .hasNoSuppressedExceptions();
    }

    @Test
    void canceling_during_approval_stops_the_run_and_cancels_the_pending_approver_future() {
        var approval = new CompletableFuture<ToolCallApproverResult>();
        var approver = new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                cancellation.cancel(true);
                return ToolCallApproverResult.from(ToolCallApproverDecision.approve());
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                events.add("approver");
                return approval;
            }
        };
        config.toolCallPolicy(ToolCallPolicy.requireApprovalFor("credit"));
        config.toolCallApprover(approver);
        var request = cancelableRequestBuilder((call, id) -> {
                    throw new AssertionError("The canceled call must not run");
                })
                .methodKey("credit")
                .build();

        var result = runner.run(request);
        response.complete(responseWithToolCalls(toolCall("1", "credit")));
        cancellation.cancel(true);

        var isAsync = profile != ToolLoopExecutionProfile.sync();
        assertThat(events).containsExactlyElementsOf(isAsync ? List.of("approver") : List.of());
        assertThat(approval.isCancelled()).isEqualTo(isAsync);
        assertRunCanceled(result);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void canceling_the_returned_future_alone_does_not_stop_the_run() {
        config.toolExecutor(Runnable::run);
        var request = cancelableRequestBuilder((call, id) -> {
                    events.add(call.id());
                    return "credited";
                })
                .build();
        var result = runner.run(request);
        result.cancel(false);
        response.complete(responseWithToolCalls(toolCall("1", "credit")));

        assertRunCanceled(result);
        assertThat(cancellation).isNotDone();
        assertThat(events).containsExactly("1");
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void cancellation_matches_eager_results_to_the_stored_calls_even_when_the_provider_changes_ids() {
        config.toolExecutor(Runnable::run);
        var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(ToolCompensatingAction.from(
                        execution -> events.add(execution.request().id())))
                .build();
        var request = model.requestBuilder(config.build(), profile)
                .cancellation(cancellation)
                .chatMemory(memory)
                .modelInvoker(input -> {
                    streaming.complete(input);
                    return response;
                })
                .staticToolResolver(() -> List.of(credit))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        cancellation.cancel(false);
                    }

                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();
        var result = runner.run(request);
        var first = toolCall("1", "credit");
        var second = toolCall("2", "credit");
        streaming.join().announce(1, toolCall("early", "credit"));
        response.complete(responseWithToolCalls(first, second));

        assertRunCanceled(result);
        assertThat(reported).succeedsWithin(TIMEOUT);
        assertThat(events).containsExactly("early");
        assertThat(memory.messages())
                .hasSize(4)
                .containsSequence(ToolService.cancelledResultMessage(first))
                .last()
                .isInstanceOfSatisfying(ToolExecutionResultMessage.class, message -> {
                    assertThat(message.id()).isEqualTo("2");
                    assertThat(message.text()).contains("rolled back");
                });
        assertThat(model.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellation_repair_needs_the_original_user_message_when_the_model_gets_an_augmented_one(boolean hasOriginal) {
        var previous = UserMessage.from("Earlier");
        var augmented = UserMessage.from("Weather? [forecast]");
        var history = MessageWindowChatMemory.withMaxMessages(10);
        history.add(previous, ANSWER.aiMessage(), USER);
        config.toolExecutor(Runnable::run);
        var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution ->
                        events.add("undo %s".formatted(execution.request().id()))))
                .build();
        var invocation = hasOriginal
                ? model.invocation.toBuilder().originalUserMessage(USER).build()
                : model.invocation;
        var request = model.requestBuilder(config.build(), profile)
                .invocationContext(invocation)
                .cancellation(cancellation)
                .chatMemory(history)
                .userMessageForModel(augmented)
                .firstRequest(ChatRequest.builder()
                        .messages(previous, ANSWER.aiMessage(), augmented)
                        .build())
                .modelInvoker(input -> {
                    streaming.complete(input);
                    return response;
                })
                .staticToolResolver(() -> List.of(credit))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        cancellation.cancel(false);
                    }
                })
                .build();
        var result = runner.run(request);
        var call = toolCall("1", "credit");
        streaming.join().announce(0, call);
        response.complete(responseWithToolCalls(call));

        assertRunCanceled(result);
        // The tool is rolled back either way. Only the repair of the stored turn needs the original message.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(events).containsExactly("undo 1"));
        if (hasOriginal) {
            await().atMost(TIMEOUT)
                    .untilAsserted(() -> assertThat(history.messages())
                            .hasSize(5)
                            .last()
                            .isInstanceOfSatisfying(
                                    ToolExecutionResultMessage.class,
                                    message -> assertThat(message.id()).isEqualTo("1")));
        } else {
            await().during(Duration.ofMillis(300))
                    .atMost(TIMEOUT)
                    .untilAsserted(() -> assertThat(history.messages())
                            .hasSize(4)
                            .doesNotHaveAnyElementsOfTypes(ToolExecutionResultMessage.class));
        }
    }

    @Test
    void cancellation_answers_a_call_whose_result_cannot_be_converted_and_still_rolls_back() {
        config.toolExecutor(Runnable::run);
        var unconvertible = new ScriptedModel.ScriptedTool() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new AssertionError("executeWithContext is overridden");
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder()
                        .resultTextSupplier(() -> {
                            throw new IllegalStateException("The result cannot be serialized");
                        })
                        .build();
            }
        };
        var credit = scriptedTool("credit", unconvertible).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution ->
                        events.add("undo %s".formatted(execution.request().id()))))
                .build();
        var request = model.requestBuilder(config.build(), profile)
                .cancellation(cancellation)
                .chatMemory(memory)
                .modelInvoker(input -> {
                    streaming.complete(input);
                    return response;
                })
                .staticToolResolver(() -> List.of(credit))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        cancellation.cancel(false);
                    }

                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();
        var result = runner.run(request);
        var call = toolCall("1", "credit");
        streaming.join().announce(0, call);
        response.complete(responseWithToolCalls(call));

        assertRunCanceled(result);
        assertThat(reported).succeedsWithin(TIMEOUT);
        assertThat(events).containsExactly("undo 1");
        assertThat(memory.messages())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.id()).isEqualTo("1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellation_repairs_the_retained_turn_when_a_full_window_returns_copies(boolean eager) {
        var history = List.<ChatMessage>of(UserMessage.from("earlier"), AiMessage.from("old answer"), USER);
        var window = MessageWindowChatMemory.withMaxMessages(3);
        window.add(history);
        var copies = copyingMemory(window);
        config.toolExecutor(Runnable::run);
        var request = cancelableRequestBuilder((call, id) -> "credit")
                .firstRequest(ChatRequest.builder().messages(history).build())
                .chatMemory(copies)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        cancellation.cancel(false);
                    }
                })
                .build();
        var result = runner.run(request);
        var call = toolCall("1", "credit");
        if (eager) {
            streaming.orTimeout(5, TimeUnit.SECONDS).join().announce(0, call);
        }
        response.complete(responseWithToolCalls(call));
        assertRunCanceled(result);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(copies.messages())
                    .hasSize(3)
                    .startsWith(USER)
                    .last()
                    .isInstanceOfSatisfying(ToolExecutionResultMessage.class, message -> {
                        if (eager) {
                            assertThat(message.text()).contains("rolled back");
                        } else {
                            assertThat(message).isEqualTo(ToolService.cancelledResultMessage(call));
                        }
                    });
        });
        assertThat(events).containsExactlyElementsOf(eager ? List.of("undo 1") : List.of());
    }

    @Test
    void a_repeated_copied_turn_after_eviction_is_ambiguous() {
        var earlier = List.<ChatMessage>of(UserMessage.from("older"), AiMessage.from("answer"), USER);
        var reply = AiMessage.from(toolCall("1", "credit"));
        var user = USER.toBuilder().build();
        memory.set(List.of(user, reply, user, reply));
        var view = new ToolTurnMemory(
                memory, earlier, Optional.of(reply.toBuilder().build()));
        assertThat(view.messages()).isEmpty();
        assertThat(view.storedReplyPosition()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void delayed_rollback_after_window_eviction_rewrites_only_an_identifiable_turn(boolean returnsCopies) {
        var window = MessageWindowChatMemory.withMaxMessages(6);
        var history = returnsCopies ? copyingMemory(window) : window;
        var call = toolCall("1", "credit");
        var calls = responseWithToolCalls(call);
        var credited = ToolExecutionResultMessage.from(call, "credited").toBuilder()
                .isError(false)
                .build();
        var canceledUser = UserMessage.from("Credit");
        window.add(UserMessage.from("Credit"), AiMessage.from(call), credited, canceledUser);
        var undoStarted = new CompletableFuture<Void>();
        var finishUndo = new CompletableFuture<Void>();
        var credit = scriptedTool("credit", (request, id) -> "credited").toBuilder()
                .compensatingAction(execution -> {
                    events.add("undo");
                    undoStarted.complete(null);
                    return finishUndo.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                })
                .build();
        config.toolExecutor(Runnable::run);
        var request = cancelableRequestBuilder(credit)
                .firstRequest(null)
                .firstResponse(calls)
                .messages(history.messages())
                .chatMemory(history)
                .build();

        var result = runner.run(request);
        assertThat(streaming).succeedsWithin(TIMEOUT);
        cancellation.cancel(false);
        assertRunCanceled(result);
        assertThat(undoStarted).succeedsWithin(TIMEOUT);
        var beforeEviction = window.messages();
        var laterUser = UserMessage.from("Credit");
        window.add(laterUser, AiMessage.from(call), credited);
        assertThat(window.messages())
                .containsExactlyElementsOf(beforeEviction)
                .first()
                .isSameAs(canceledUser);
        finishUndo.complete(null);

        assertThat(reported).succeedsWithin(TIMEOUT);
        assertThat(events).containsExactly("undo");
        if (returnsCopies) {
            assertThat(window.messages()).containsExactlyElementsOf(beforeEviction);
        } else {
            assertThat(window.messages())
                    .hasSize(6)
                    .endsWith(laterUser, calls.aiMessage(), credited)
                    .element(2)
                    .isInstanceOfSatisfying(
                            ToolExecutionResultMessage.class,
                            message -> assertThat(message.text()).contains("rolled back"));
        }
    }

    @Test
    void a_unique_reply_identifies_the_turn_when_the_same_user_object_is_reused() {
        var reply = AiMessage.from(toolCall("1", "credit"));
        var earlier = List.<ChatMessage>of(USER, reply.toBuilder().build(), USER);
        memory.set(List.of(USER, reply, USER, reply.toBuilder().build()));
        var view = new ToolTurnMemory(memory, earlier, Optional.of(reply));

        assertThat(view.messages()).hasSize(2).last().isSameAs(reply);
        assertThat(view.storedReplyPosition()).hasValue(1);
    }

    @Test
    void the_same_user_object_identifies_the_turn_when_an_equal_earlier_prefix_exists() {
        var reply = AiMessage.from(toolCall("1", "credit"));
        var equalEarlierUser = USER.toBuilder().build();
        // The stored reply is an equal copy, so only the user message can identify the turn by identity.
        // Without that, the equal earlier prefix makes the copied turn ambiguous.
        var stored = List.<ChatMessage>of(
                equalEarlierUser,
                reply.toBuilder().build(),
                USER,
                reply.toBuilder().build());
        memory.set(stored);
        var view = new ToolTurnMemory(memory, stored.subList(0, 3), Optional.of(reply));

        assertThat(view.messages()).hasSize(2).first().isSameAs(USER);
        assertThat(view.storedReplyPosition()).hasValue(1);
        var note = AiMessage.from("rolled back");
        view.set(List.of(USER, note));
        assertThat(memory.messages()).hasSize(4).first().isEqualTo(equalEarlierUser);
        assertThat(memory.messages()).element(1).isEqualTo(reply);
        assertThat(memory.messages()).element(2).isSameAs(USER);
        assertThat(memory.messages()).element(3).isEqualTo(note);
    }

    @Test
    void a_missing_reply_in_copied_history_cannot_be_repaired_using_an_earlier_equal_reply() {
        var reply = AiMessage.from(toolCall("1", "credit"));
        var preceding = List.<ChatMessage>of(USER, reply, USER);
        memory.set(preceding);
        var view = new ToolTurnMemory(copyingMemory(memory), preceding, Optional.of(reply));

        assertThat(view.messages()).isEmpty();
        assertThat(view.storedReplyPosition()).isEmpty();
    }

    @Test
    void a_retained_user_message_does_not_identify_a_replaced_reply() {
        var reply = AiMessage.from(toolCall("1", "credit"));
        memory.add(AiMessage.from(toolCall("2", "credit")));
        var view = new ToolTurnMemory(memory, List.of(USER), Optional.of(reply));

        assertThat(view.messages()).isEmpty();
        assertThat(view.storedReplyPosition()).isEmpty();
    }

    @Test
    void cancellation_before_the_run_skips_resolution_and_invocation() {
        cancellation.cancel(false);
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> {
                    throw new AssertionError("Unexpected resolution");
                })
                .cancellation(cancellation)
                .build();
        assertRunCanceled(runner.run(request));
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_by_a_request_listener_prevents_the_model_call() {
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((AiServiceRequestIssuedListener) event -> cancellation.cancel(false));
        var request = model.requestBuilder(
                        config.eventListenerRegistrar(registrar).build(), profile)
                .cancellation(cancellation)
                .build();
        assertRunCanceled(runner.run(request));
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_before_registration_prevents_dispatch_and_ignores_the_response() {
        var queue = new ArrayList<Runnable>();
        config.toolExecutor(queue::add);
        var result = runner.run(cancelableRequestBuilder((call, id) -> "credit").build());
        cancellation.cancel(false);
        var call = toolCall("1", "credit");
        streaming.join().announce(0, call);
        assertRunCanceled(result);
        response.complete(responseWithToolCalls(call));
        assertThat(queue).isEmpty();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void registering_before_dispatch_covers_an_inline_tool_that_cancels_its_own_invocation() {
        config.toolExecutor(Runnable::run);
        var request = cancelableRequestBuilder((call, id) -> {
                    cancellation.cancel(false);
                    events.add("credit");
                    return "credited";
                })
                .build();
        var result = runner.run(request);
        streaming.join().announce(0, toolCall("1", "credit"));
        streaming.join().announce(1, toolCall("held", "credit"));

        assertRunCanceled(result);
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(events).containsExactly("credit", "undo 1");
        assertThat(response).isNotDone();
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_drains_running_calls_without_waiting_for_queued_calls_or_the_model() {
        cancelWithRunningAndQueuedCalls(() -> {});

        assertThat(response).isNotDone();
        response.complete(responseWithToolCalls(toolCall("1", "credit"), toolCall("2", "credit")));
        assertThat(events).containsExactly("1", "undo 1");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_takes_over_while_a_model_failure_waits_for_running_calls() {
        cancelWithRunningAndQueuedCalls(() -> response.completeExceptionally(new IllegalStateException("model")));

        assertThat(response).isCompletedExceptionally();
        assertThat(events).containsExactly("1", "undo 1");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_takes_over_while_a_response_listener_failure_waits_for_running_calls() {
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.shouldThrowExceptionOnEventError(true);
        registrar.register((AiServiceResponseReceivedListener) event -> {
            throw new IllegalArgumentException("listener failed");
        });
        config.eventListenerRegistrar(registrar);
        cancelWithRunningAndQueuedCalls(
                () -> response.complete(responseWithToolCalls(toolCall("1", "credit"), toolCall("2", "credit"))));
        assertThat(events).containsExactly("1", "undo 1");
        assertThat(model.requests).isEmpty();
    }

    private void cancelWithRunningAndQueuedCalls(Runnable beforeCancellation) {
        var queue = new ArrayList<Runnable>();
        config.toolExecutor(queue::add);
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        var result = runner.run(cancelableRequestBuilder((call, id) -> {
                    events.add(call.id());
                    started.complete(null);
                    release.join();
                    return "credited";
                })
                .chatMemory(memory)
                .build());
        streaming.join().announce(0, toolCall("1", "credit"));
        streaming.join().announce(1, toolCall("2", "credit"));
        streaming.join().announce(2, toolCall("held", "credit"));
        assertThat(queue).hasSize(2);
        var reportThread = reported.thenApply(ignored -> Thread.currentThread());
        var running = CompletableFuture.supplyAsync(
                () -> {
                    queue.get(0).run();
                    // A single worker can run cleanup while the canceled second dispatch is still queued.
                    assertThat(queue).hasSize(3);
                    queue.get(2).run();
                    return Thread.currentThread();
                },
                task -> new Thread(task).start());
        assertThat(started).succeedsWithin(TIMEOUT);
        beforeCancellation.run();
        assertThat(result).isNotDone();
        cancellation.cancel(false);
        assertRunCanceled(result);
        assertThat(reported).isNotDone();
        release.complete(null);
        assertThat(running).succeedsWithin(TIMEOUT);
        assertThat(reportThread).succeedsWithin(TIMEOUT).isSameAs(running.join());
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(memory.messages()).containsExactly(USER);
        queue.get(1).run();
        assertRunCanceled(result);
    }

    @Test
    void cancellation_in_the_first_tool_stops_the_round_for_an_already_completed_model_call() {
        response.complete(buildCreditResponse());
        var result = startRunThatCancelsOnFirstCredit();

        assertOnlyFirstCreditRanAndWasUndone(result);
    }

    @Test
    void cancellation_in_the_first_tool_stops_the_round_for_a_pending_model_call() {
        var result = startRunThatCancelsOnFirstCredit();
        assertThat(result).isNotDone();

        response.complete(buildCreditResponse());

        assertOnlyFirstCreditRanAndWasUndone(result);
    }

    private CompletableFuture<ToolLoopResult> startRunThatCancelsOnFirstCredit() {
        config.toolExecutor(Runnable::run);
        var request = cancelableRequestBuilder((call, id) -> {
                    events.add(call.id());
                    cancellation.cancel(false);
                    return "credited";
                })
                .build();
        return runner.run(request);
    }

    private void assertOnlyFirstCreditRanAndWasUndone(CompletableFuture<ToolLoopResult> result) {
        assertRunCanceled(result);
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(events).containsExactly("1", "undo 1");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_without_compensation_keeps_the_real_and_skipped_results_in_order() {
        config.compensateOnToolErrors(false);
        var beforeRollback = cancelDuringFirstCredit();

        await().atMost(TIMEOUT)
                .untilAsserted(
                        () -> assertThat(memory.messages()).containsExactlyElementsOf(buildExpectedCreditHistory()));
        assertThat(events).containsExactly("1");
        assertThat(beforeRollback).isNotDone();
        assertThat(reported).isNotDone();
    }

    @Test
    void cancellation_stores_the_real_and_skipped_results_before_rollback_rewrites_the_success() {
        var beforeRollback = cancelDuringFirstCredit();

        assertThat(beforeRollback).succeedsWithin(TIMEOUT).isEqualTo(buildExpectedCreditHistory());
        assertThat(reported).succeedsWithin(TIMEOUT);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, buildCreditResponse().aiMessage())
                .endsWith(ToolService.cancelledResultMessage(toolCall("2", "credit")))
                .element(2)
                .isInstanceOfSatisfying(ToolExecutionResultMessage.class, message -> {
                    assertThat(message.id()).isEqualTo("1");
                    assertThat(message.text()).contains("rolled back");
                });
        assertThat(events).containsExactly("1", "undo");
    }

    private CompletableFuture<List<ChatMessage>> cancelDuringFirstCredit() {
        config.toolExecutor(Runnable::run);
        var beforeRollback = new CompletableFuture<List<ChatMessage>>();
        var credit = scriptedTool("credit", (call, id) -> {
                    events.add(call.id());
                    cancellation.cancel(false);
                    return "credited";
                })
                .toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> {
                    beforeRollback.complete(memory.messages());
                    events.add("undo");
                }))
                .build();
        var result =
                runner.run(cancelableRequestBuilder(credit).chatMemory(memory).build());
        response.complete(buildCreditResponse());
        assertRunCanceled(result);
        return beforeRollback;
    }

    private static ChatResponse buildCreditResponse() {
        return responseWithToolCalls(toolCall("1", "credit"), toolCall("2", "credit"));
    }

    private static List<ChatMessage> buildExpectedCreditHistory() {
        return List.of(
                USER,
                buildCreditResponse().aiMessage(),
                ToolExecutionResultMessage.from(toolCall("1", "credit"), "credited").toBuilder()
                        .isError(false)
                        .build(),
                ToolService.cancelledResultMessage(toolCall("2", "credit")));
    }

    private enum RecordedResult {
        DENIED,
        REJECTED,
        UNKNOWN,
        INPUT_GUARDRAIL_BLOCK,
        HANDLED_ARGUMENTS_ERROR
    }

    @ParameterizedTest
    @EnumSource
    void cancellation_during_an_allowed_call_preserves_the_previous_result(RecordedResult recorded) {
        config.toolExecutor(Runnable::run).compensateOnToolErrors(false);
        var reason = "original %s result".formatted(recorded);
        var creditBuilder = scriptedTool("credit", (call, id) -> {
                    events.add(call.id());
                    cancellation.cancel(false);
                    return "credited";
                })
                .toBuilder();
        switch (recorded) {
            case DENIED ->
                config.toolCallPolicy((ScriptedPolicy) input ->
                        ToolCallPolicyResult.from(ToolCallPolicyDecision.deny(reason), ToolCallPolicyDecision.allow()));
            case REJECTED ->
                config.toolCallPolicy((ScriptedPolicy) input -> ToolCallPolicyResult.from(
                                ToolCallPolicyDecision.requireApproval(), ToolCallPolicyDecision.allow()))
                        .toolCallApprover((ScriptedApprover)
                                input -> ToolCallApproverResult.from(ToolCallApproverDecision.reject(reason)));
            case UNKNOWN -> config.unknownToolHandler(call -> ToolExecutionResultMessage.from(call, reason));
            case INPUT_GUARDRAIL_BLOCK -> {
                config.toolGuardrailService(createToolGuardrailService());
                creditBuilder.toolInputGuardrails(new ScriptedInput() {
                    @Override
                    public ToolInputGuardrailResult validate(ToolInputGuardrailRequest input) {
                        return "1".equals(input.toolExecutionRequest().id()) ? failure(reason) : success();
                    }
                });
            }
            case HANDLED_ARGUMENTS_ERROR -> {
                config.toolGuardrailService(createToolGuardrailService())
                        .argumentsErrorHandler((error, context) -> ToolErrorHandlerResult.text(reason));
                creditBuilder.toolInputGuardrails((ScriptedInput) input -> {
                    // Parse before execution so the handled error must survive even though the tool never ran.
                    input.toolArgumentsAsMap();
                    return ToolInputGuardrailResult.success();
                });
            }
        }
        var first =
                switch (recorded) {
                    case UNKNOWN -> toolCall("1", "missing");
                    case HANDLED_ARGUMENTS_ERROR ->
                        toolCall("1", "credit").toBuilder().arguments("{").build();
                    default -> toolCall("1", "credit");
                };
        var second = toolCall("2", "credit");
        var calls = responseWithToolCalls(first, second);
        var request = cancelableRequestBuilder(creditBuilder.build())
                .methodKey("credit")
                .chatMemory(memory)
                .build();
        var result = runner.run(request);
        response.complete(calls);

        assertRunCanceled(result);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(4));
        assertThat(events).containsExactly("2");
        assertThat(memory.messages())
                .startsWith(USER, calls.aiMessage())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", reason), tuple("2", "credited"));
    }

    private static ToolGuardrailService createToolGuardrailService() {
        return ToolGuardrailService.builder(ToolLoopCancellationTest.class).build();
    }

    @Test
    void cancellation_before_delivery_ends_the_suspension_and_answers_each_call() {
        var request = createSuspendingCreditRequestBuilder()
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        assertThat(ToolApprovalMarker.suspendedRound(memory.messages()))
                                .isPresent();
                        cancellation.cancel(false);
                    }
                })
                .build();
        var result = runner.run(request);
        response.complete(buildCreditResponse());

        assertRunCanceled(result);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(4));
        assertStoredCreditCalls();
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", NOT_COMPLETED), tuple("2", NOT_COMPLETED));
    }

    @Test
    void cancellation_after_delivery_leaves_the_suspension_resumable() {
        var result = runner.run(createSuspendingCreditRequestBuilder().build());
        response.complete(buildCreditResponse());
        assertThat(result).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Suspended.class);

        cancellation.cancel(false);

        assertThat(result.join()).isInstanceOf(ToolLoopResult.Suspended.class);
        assertStoredCreditCalls();
        assertThat(memory.messages()).hasSize(2);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isPresent();
    }

    private ToolLoopRequest.Builder createSuspendingCreditRequestBuilder() {
        config.compensateOnToolErrors(false)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("credit"))
                .toolCallApprover((ScriptedApprover) input -> ToolCallApproverResult.from(
                        ToolCallApproverDecision.escalate(), ToolCallApproverDecision.escalate()));
        return cancelableRequestBuilder((call, id) -> {
                    throw new AssertionError("Suspended tool ran");
                })
                .methodKey("credit")
                .chatMemory(memory);
    }

    private void assertStoredCreditCalls() {
        assertThat(memory.messages())
                .startsWith(USER)
                .element(1)
                .isInstanceOfSatisfying(
                        AiMessage.class,
                        message -> assertThat(message.toolExecutionRequests())
                                .containsExactlyElementsOf(
                                        buildCreditResponse().aiMessage().toolExecutionRequests()));
    }

    private String expectedMemoryWriteMethod() {
        // Both failure scenarios have the same rollback contract. Only the profile's memory method differs.
        return (profile == ToolLoopExecutionProfile.async()) ? "addAsync" : "add";
    }

    /** A chat memory that returns fresh, equal copies of its messages, as a store that deserializes does. */
    private static ChatMemory copyingMemory(ChatMemory window) {
        return new ChatMemory() {
            @Override
            public Object id() {
                return window.id();
            }

            @Override
            public List<ChatMessage> messages() {
                return window.messages().stream().map(this::copyMessage).toList();
            }

            private ChatMessage copyMessage(ChatMessage message) {
                if (message instanceof AiMessage ai) {
                    return ai.toBuilder().build();
                } else if (message instanceof UserMessage user) {
                    return user.toBuilder().build();
                } else {
                    return ((ToolExecutionResultMessage) message).toBuilder().build();
                }
            }

            @Override
            public CompletableFuture<List<ChatMessage>> messagesAsync() {
                return CompletableFuture.completedFuture(messages());
            }

            @Override
            public void add(ChatMessage message) {
                window.add(message);
            }

            @Override
            public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
                return window.addAsync(messages);
            }

            @Override
            public void set(Iterable<ChatMessage> messages) {
                window.set(messages);
            }

            @Override
            public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
                return window.setAsync(messages);
            }

            @Override
            public void clear() {
                window.clear();
            }
        };
    }

    private ChatMemory failingCancellationMemory(Consumer<String> onCanceledWrite) {
        return failingCancellationMemory(onCanceledWrite, null);
    }

    private ChatMemory failingCancellationMemory(
            Consumer<String> onCanceledWrite, @Nullable VirtualMachineError fatalWriteError) {
        return new ChatMemory() {
            private void recordCanceledWrite(String method) {
                onCanceledWrite.accept(method);
                if (fatalWriteError != null) {
                    throw fatalWriteError;
                }
            }

            @Override
            public Object id() {
                return memory.id();
            }

            @Override
            public void add(ChatMessage message) {
                if (cancellation.isCancelled()) {
                    recordCanceledWrite("add");
                    throw new IllegalStateException("write failed");
                }
                memory.add(message);
            }

            @Override
            public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
                if (cancellation.isCancelled()) {
                    recordCanceledWrite("addAsync");
                    return CompletableFuture.failedFuture(new IllegalStateException("write failed"));
                } else {
                    return memory.addAsync(messages);
                }
            }

            @Override
            public List<ChatMessage> messages() {
                return memory.messages();
            }

            @Override
            public CompletableFuture<List<ChatMessage>> messagesAsync() {
                return memory.messagesAsync();
            }

            @Override
            public void set(Iterable<ChatMessage> messages) {
                memory.set(messages);
            }

            @Override
            public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
                return memory.setAsync(messages);
            }

            @Override
            public void clear() {
                memory.clear();
            }
        };
    }

    @Test
    void virtual_machine_errors_during_cancellation_do_not_prevent_rollback_or_later_reports() {
        config.toolExecutor(Runnable::run);
        var attempted = new CompletableFuture<String>();
        // A failed write future reaches the same store.exceptionally handler as this synchronous throw.
        var broken = failingCancellationMemory(attempted::complete, new StackOverflowError("cancellation write"));
        var reports = new CopyOnWriteArrayList<String>();
        var request = cancelableRequestBuilder((call, id) -> {
                    if ("2".equals(call.id())) {
                        cancellation.cancel(false);
                    }
                    return "credited";
                })
                .chatMemory(broken)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reports.add(execution.toolExecution().request().id());
                        if (reports.size() == 1) {
                            throw new StackOverflowError("first cancellation report");
                        }
                        reported.complete(execution);
                    }
                })
                .build();

        var result = runner.run(request);
        response.complete(buildCreditResponse());

        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(attempted).isCompletedWithValue(expectedMemoryWriteMethod());
        assertThat(events).containsExactly("undo 2", "undo 1");
        assertThat(reports).containsExactly("1", "2");
        assertRunCanceled(result);
    }

    @Test
    void a_failed_suspension_result_write_still_rolls_back_the_previous_round() {
        var attempted = new CompletableFuture<String>();
        var first = responseWithToolCalls(toolCall("1", "credit"));
        var pending = responseWithToolCalls(toolCall("2", "publish"));
        var script = new ScriptedModel(first, pending);
        var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> events.add("undo")))
                .build();
        var publish = scriptedTool("publish", (call, id) -> {
            throw new AssertionError("Suspended tool ran");
        });
        config.toolCallPolicy(ToolCallPolicy.requireApprovalFor("publish")).toolCallApprover((ScriptedApprover)
                input -> ToolCallApproverResult.from(ToolCallApproverDecision.escalate()));
        var request = script.requestBuilder(config.build(), profile)
                .methodKey("credit")
                .staticToolResolver(() -> List.of(credit, publish))
                .cancellation(cancellation)
                .chatMemory(failingCancellationMemory(attempted::complete))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        if (value == pending) {
                            cancellation.cancel(false);
                        }
                    }

                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();

        var result = runner.run(request);

        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(attempted).isCompletedWithValue(expectedMemoryWriteMethod());
        assertThat(events).containsExactly("undo");
        assertRunCanceled(result);
    }

    @Test
    void a_failed_result_write_does_not_prevent_cancellation_compensation() {
        var attempted = new CompletableFuture<String>();
        var request = cancelableRequestBuilder((call, id) -> {
                    cancellation.cancel(false);
                    return "credited";
                })
                .chatMemory(failingCancellationMemory(attempted::complete))
                .build();
        var result = runner.run(request);
        response.complete(responseWithToolCalls(toolCall("1", "credit")));
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(attempted).isCompletedWithValue(expectedMemoryWriteMethod());
        assertThat(events).containsExactly("undo 1");
        assertRunCanceled(result);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellation_in_the_first_before_callback_stores_two_canceled_results(boolean configuredExecutor) {
        if (configuredExecutor) {
            config.toolExecutor(Runnable::run);
        }
        var first = toolCall("1", "credit");
        var second = toolCall("2", "credit");
        var calls = responseWithToolCalls(first, second);
        var firstCallback = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        var request = cancelableRequestBuilder((call, id) -> {
                    events.add("unexpected execution");
                    return "credited";
                })
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onBeforeToolExecution(BeforeToolExecution execution) {
                        if (first.equals(execution.request())) {
                            cancellation.cancel(false);
                            firstCallback.complete(null);
                        } else {
                            // The default async executor can deliver the second callback first.
                            firstCallback.join();
                        }
                    }
                })
                .build();
        var result = runner.run(request);
        response.complete(calls);

        assertThat(firstCallback).succeedsWithin(TIMEOUT);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(4));
        assertRunCanceled(result);
        assertThat(events).isEmpty();
        assertThat(memory.messages())
                .containsExactly(
                        USER,
                        calls.aiMessage(),
                        ToolService.cancelledResultMessage(first),
                        ToolService.cancelledResultMessage(second));
    }

    @Test
    void cancellation_during_input_validation_prevents_tool_execution_and_the_follow_up() {
        config.toolExecutor(Runnable::run)
                .compensateOnToolErrors(false)
                .toolGuardrailService(createToolGuardrailService());
        var credit = scriptedTool("credit", (call, id) -> {
                    events.add("credit");
                    return "credited";
                })
                .toBuilder()
                .toolInputGuardrails((ScriptedInput) input -> {
                    events.add("validate");
                    cancellation.cancel(false);
                    return ToolInputGuardrailResult.success();
                })
                .build();
        var request = cancelableRequestBuilder(credit).chatMemory(memory).build();
        var call = toolCall("1", "credit");
        var calls = responseWithToolCalls(call);

        var result = runner.run(request);
        response.complete(calls);

        assertRunCanceled(result);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(3));
        assertThat(events).containsExactly("validate");
        assertThat(memory.messages())
                .containsExactly(USER, calls.aiMessage(), ToolService.cancelledResultMessage(call));
        assertThat(model.requests).isEmpty();
    }

    private enum CancellationExceptionHandling {
        SEND_TO_MODEL(ToolExecutionErrorHandler.sendExceptionMessageToLlm(), "credit declined"),
        FAIL_INVOCATION(ToolExecutionErrorHandler.failInvocation(), "Tool 'credit' failed, so the request was stopped");

        private final ToolExecutionErrorHandler handler;
        private final String expectedResultText;

        CancellationExceptionHandling(ToolExecutionErrorHandler handler, String expectedResultText) {
            this.handler = handler;
            this.expectedResultText = expectedResultText;
        }
    }

    @ParameterizedTest
    @EnumSource
    void a_tool_that_throws_cancellation_exception_keeps_its_error_result(CancellationExceptionHandling handling) {
        config.executionErrorHandler(handling.handler);
        var request = cancelableRequestBuilder((call, id) -> {
                    events.add(call.id());
                    cancellation.cancel(false);
                    throw new CancellationException("credit declined");
                })
                .chatMemory(memory)
                .build();
        var result = runner.run(request);
        var calls = responseWithToolCalls(toolCall("1", "credit"));
        response.complete(calls);

        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(3));
        assertRunCanceled(result);
        assertThat(events).containsExactly("1");
        assertThat(memory.messages())
                .startsWith(USER, calls.aiMessage())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message)
                                .returns("1", ToolExecutionResultMessage::id)
                                .returns(true, ToolExecutionResultMessage::isError)
                                .returns(handling.expectedResultText, ToolExecutionResultMessage::text));
    }
}
