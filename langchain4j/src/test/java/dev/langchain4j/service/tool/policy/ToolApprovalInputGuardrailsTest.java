package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.INPUT;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.inputGuardrail;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResults;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.service;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.AsyncAssistant;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.RecordingPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallApprover;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockDecisionModel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tool input guardrails in a round that a tool call policy decides: they run once, before the policy, for every call of
 * the round; the policy sees, the suspension shows and the tool runs with the arguments as they left them; a call they
 * block is not asked about; a fatal failure fails the invocation before any call runs. Also the arguments errors of
 * such a round. Every scenario runs in the 4 modes of an AI Service.
 */
class ToolApprovalInputGuardrailsTest {

    static class Bank {

        final List<String> log;

        Bank(List<String> log) {
            this.log = log;
        }

        @Tool
        String balance() {
            log.add("tool balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            log.add("tool transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool
        String deleteAccount() {
            log.add("tool deleteAccount");
            return "deleted";
        }
    }

    final List<String> log = new CopyOnWriteArrayList<>();
    final Bank bank = new Bank(log);
    final List<ToolCallDecidedEvent> decidedEvents = new CopyOnWriteArrayList<>();

    Service service(Mode mode, Model model, ToolCallPolicy policy, ToolInputGuardrail... guardrails) {
        return service(mode, model, policy, null, guardrails);
    }

    Service service(Mode mode, Model model, ToolCallApprover approver, ToolInputGuardrail... guardrails) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallApprover(approver)
                .toolInputGuardrails(guardrails)
                .registerListeners((ToolCallDecidedListener) decidedEvents::add));
    }

    Service service(
            Mode mode,
            Model model,
            ToolCallPolicy policy,
            ToolArgumentsErrorHandler argumentsErrorHandler,
            ToolInputGuardrail... guardrails) {
        return ToolApprovalHarness.service(mode, model, services -> {
            services.tools(bank)
                    .toolCallPolicy(policy)
                    .toolInputGuardrails(guardrails)
                    .registerListeners((ToolCallDecidedListener) decidedEvents::add);
            if (argumentsErrorHandler != null) {
                services.toolArgumentsErrorHandler(argumentsErrorHandler);
            }
        });
    }

    /**
     * The calls of the tools that ran, in the order they ran.
     */
    List<String> toolCalls() {
        return log.stream().filter(entry -> entry.startsWith("tool ")).toList();
    }

    static AiMessage calls(ToolExecutionRequest... calls) {
        return AiMessage.from(List.of(calls));
    }

    /**
     * Logs every call it sees, and lets it pass.
     */
    ToolInputGuardrail loggingGuardrail() {
        return inputGuardrail(request -> {
            log.add("guardrail " + request.toolName());
            return INPUT.success();
        });
    }

    RecordingPolicy loggingAllowAll() {
        return policy(call -> {
            log.add("policy " + call.name());
            return ToolCallPolicyDecision.allow();
        });
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void input_guardrails_run_once_before_the_policy_and_not_again_when_the_round_resumes(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from("Done."));
        Service service = service(mode, model, loggingAllowAll(), loggingGuardrail());

        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR").suspension();

        // the guardrails of the calls may run at the same time in a non-blocking mode, but all before the policy
        assertThat(log.subList(0, 2)).containsExactlyInAnyOrder("guardrail balance", "guardrail transfer");
        assertThat(log.subList(2, log.size())).containsExactly("policy balance", "policy transfer");

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");

        assertThat(service.memory())
                .filteredOn(message -> (message instanceof AiMessage ai) && ai.hasToolExecutionRequests())
                .hasSize(1);
        assertThat(log).filteredOn(entry -> entry.startsWith("guardrail")).hasSize(2);
        assertThat(log.subList(4, log.size())).containsExactlyInAnyOrder("tool balance", "tool transfer Bob 5");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_policy_sees_the_suspension_shows_and_the_tool_runs_with_the_arguments_as_a_guardrail_rewrote_them(Mode mode) {
        Model model = model(
                mode, calls(toolCall("transfer", Map.of("to", "Bob", "amount", 5000))), AiMessage.from("Sent 50."));
        ToolInputGuardrail capAmount = inputGuardrail(request -> {
            Map<String, Object> arguments = new HashMap<>(request.toolArgumentsAsMap());
            arguments.put("amount", 50);
            return INPUT.successWithArguments(arguments);
        });
        RecordingPolicy policy = loggingAllowAll();
        Service service = service(mode, model, policy, capAmount);

        ToolApprovalRequest suspended = service.chat("Pay Bob 5000 EUR").suspension();

        ToolCallPolicyRequest asked = policy.requests.get(0);
        assertThat(asked.toolCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.toolArguments()).contains("\"amount\":50").doesNotContain("5000"));
        assertThat(asked.aiMessage().toolExecutionRequests())
                .singleElement()
                .satisfies(call -> assertThat(call.arguments()).contains("5000"));
        assertThat(suspended.pendingToolCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.toolExecutionRequest().arguments())
                        .contains("\"amount\":50")
                        .doesNotContain("5000"));
        // the chat memory keeps the call as the LLM made it
        AiMessage stored = (AiMessage) service.memory().get(service.memory().size() - 1);
        assertThat(stored.toolExecutionRequests().get(0).arguments()).contains("5000");

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Sent 50.");
        assertThat(toolCalls()).containsExactly("tool transfer Bob 50");
        assertThat(lastToolResults(model.request(1)))
                .singleElement()
                .satisfies(result -> assertThat(result.text())
                        .startsWith("<tool_arguments_changed>")
                        .contains("50")
                        .endsWith("transferred"));
        if (!mode.isStreaming()) {
            assertThat(resumed.result().toolExecutions())
                    .singleElement()
                    .satisfies(execution -> assertThat(execution.request().arguments())
                            .contains("\"amount\":50"));
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_a_guardrail_blocks_is_not_asked_about_and_the_llm_gets_the_guardrail_message_at_resume(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("deleteAccount", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from("I sent the money, but could not delete the account."));
        ToolInputGuardrail noDeletes = inputGuardrail(request -> request.toolName().equals("deleteAccount")
                ? INPUT.failure("Deleting accounts is not possible here.")
                : INPUT.success());
        RecordingPolicy policy = loggingAllowAll();
        Service service = service(mode, model, policy, noDeletes);

        ToolApprovalRequest suspended = service.chat("Delete my account and pay Bob 5 EUR").suspension();

        assertThat(policy.askedCalls()).extracting(ToolExecutionRequest::name).containsExactly("transfer");
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(ToolCallPolicyTestData.toolResultTextOf(suspended.toolCalls().get(0))).isEqualTo("Deleting accounts is not possible here.");

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("I sent the money, but could not delete the account.");
        assertThat(toolCalls()).containsExactly("tool transfer Bob 5");
        List<ToolExecutionResultMessage> results = lastToolResults(model.request(1));
        assertThat(results).extracting(ToolExecutionResultMessage::text)
                .containsExactly("Deleting accounts is not possible here.", "transferred");
        assertThat(results.get(0).isError()).isTrue();
        // a call a guardrail blocked was not decided: no event for it
        assertThat(decidedEvents)
                .extracting(event -> event.toolExecutionRequest().name(), ToolCallDecidedEvent::outcome)
                .containsExactly(tuple("transfer", ToolCallDecidedEvent.Outcome.APPROVED));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_approver_sees_a_call_a_guardrail_blocked_but_does_not_decide_about_it(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("deleteAccount", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        ToolInputGuardrail noDeletes = inputGuardrail(request -> request.toolName().equals("deleteAccount")
                ? INPUT.failure("Deleting accounts is not possible here.")
                : INPUT.success());
        List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> {
            approverRequests.add(request);
            return ToolCallApproverDecision.escalate();
        });
        Service service = service(mode, model, approver, noDeletes);

        ToolApprovalRequest suspended = service.chat("Delete my account and pay Bob 5 EUR").suspension();

        assertThat(approverRequests).hasSize(1);
        ToolCallApproverRequest approverRequest = approverRequests.get(0);
        assertThat(approverRequest.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status, ToolCallPolicyTestData::toolResultTextOf)
                .containsExactly(
                        tuple(
                                "deleteAccount",
                                ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL,
                                "Deleting accounts is not possible here."),
                        tuple("transfer", ToolCallWithStatus.Status.APPROVAL_REQUIRED, null));
        assertThat(approverRequest.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transfer");
        assertThat(approverRequest.toolCalls())
                .extracting(ToolCallWithStatus::toolExecutionRequest, ToolCallWithStatus::status)
                .containsExactlyElementsOf(suspended.toolCalls().stream()
                        .map(call -> tuple(call.toolExecutionRequest(), call.status()))
                        .toList());
        assertThat(toolCalls()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void when_the_guardrails_block_every_call_the_policy_is_not_asked_and_the_invocation_does_not_suspend(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from("I could not send it."));
        ToolInputGuardrail noTransfers = inputGuardrail(request -> INPUT.failure("Transfers are blocked."));
        RecordingPolicy policy = loggingAllowAll();
        Service service = service(mode, model, policy, noTransfers);

        End end = service.chat("Pay Bob 5 EUR");

        assertThat(end.answer()).isEqualTo("I could not send it.");
        assertThat(policy.requests).isEmpty();
        assertThat(toolCalls()).isEmpty();
        assertThat(lastToolResults(model.request(1)))
                .singleElement()
                .satisfies(result -> {
                    assertThat(result.text()).isEqualTo("Transfers are blocked.");
                    assertThat(result.isError()).isTrue();
                });
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_fatal_guardrail_failure_fails_the_invocation_before_the_policy_and_no_call_of_the_round_runs(Mode mode) {
        Model model = model(mode, calls(toolCall("balance", Map.of()), toolCall("deleteAccount", Map.of())));
        ToolInputGuardrail fatalOnDeletes = inputGuardrail(request -> request.toolName().equals("deleteAccount")
                ? INPUT.fatal("Account deletion attempt.")
                : INPUT.success());
        RecordingPolicy policy = loggingAllowAll();
        Service service = service(mode, model, policy, fatalOnDeletes);

        End end = service.chat("Delete my account");

        assertThat(end.failure()).isInstanceOf(ToolInputGuardrailException.class);
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(policy.requests).isEmpty();
        assertThat(toolCalls()).isEmpty();
        assertThat(model.requests()).hasSize(1);
        // the invocation did not suspend: nothing waits for approval
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void arguments_an_input_guardrail_cannot_parse_block_the_call_when_arguments_errors_go_to_the_llm(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("transfer", "{\"to\": \"Eve\", "), toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from("Bob is paid."));
        ToolInputGuardrail parsing = inputGuardrail(request -> {
            request.toolArgumentsAsMap();
            return INPUT.success();
        });
        RecordingPolicy policy = loggingAllowAll();
        Service service =
                service(mode, model, policy, ToolArgumentsErrorHandler.sendExceptionMessageToLlm(), parsing);

        ToolApprovalRequest suspended = service.chat("Pay Eve and Bob").suspension();

        assertThat(policy.askedCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.arguments()).contains("\"to\":\"Bob\""));
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, ToolCallWithStatus.Status.APPROVAL_REQUIRED);

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Bob is paid.");

        assertThat(toolCalls()).containsExactly("tool transfer Bob 5");
        List<ToolExecutionResultMessage> results = lastToolResults(model.request(1));
        assertThat(results.get(0).isError()).isTrue();
        assertThat(results.get(1).text()).isEqualTo("transferred");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void arguments_an_input_guardrail_cannot_parse_fail_the_invocation_when_arguments_errors_fail_it(Mode mode) {
        Model model = model(mode, calls(toolCall("balance", Map.of()), toolCall("transfer", "{\"to\": \"Eve\", ")));
        ToolInputGuardrail parsing = inputGuardrail(request -> {
            request.toolArgumentsAsMap();
            return INPUT.success();
        });
        RecordingPolicy policy = loggingAllowAll();
        Service service = service(mode, model, policy, ToolArgumentsErrorHandler.failInvocation(), parsing);

        End end = service.chat("Pay Eve");

        // failInvocation() rethrows the cause of the arguments error
        assertThat(end.failure()).hasMessageContaining("Unexpected end-of-input");
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(policy.requests).isEmpty();
        assertThat(toolCalls()).isEmpty();
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void invalid_arguments_of_an_approved_call_go_to_the_arguments_error_handler_when_the_round_resumes(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("transfer", Map.of("to", "Bob", "amount", "a lot"))),
                AiMessage.from("The amount was not valid."));
        Service service = service(mode, model, null, ToolArgumentsErrorHandler.sendExceptionMessageToLlm());

        ToolApprovalRequest suspended = service.chat("Pay Bob a lot").suspension();
        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("The amount was not valid.");
        assertThat(toolCalls()).isEmpty();
        assertThat(lastToolResults(model.request(1)))
                .singleElement()
                .satisfies(result -> assertThat(result.isError()).isTrue());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_resume_that_fails_while_the_round_runs_does_not_run_the_calls_that_ran_again_on_a_second_resume(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", "a lot"))),
                AiMessage.from("unused"));
        Service service = service(mode, model, null, ToolArgumentsErrorHandler.failInvocation());
        ToolApprovalResponse approval = service.chat("Pay Bob a lot").suspension().approveAll();

        End first = service.resume(approval);

        assertThat(first.failure()).hasMessageContaining("\"amount\" is not convertable to int");
        assertThat(toolCalls()).containsExactly("tool balance");

        End second = service.resume(approval);

        // the round ran (and failed) once: running it again would run the calls that already ran a second time
        assertThat(toolCalls()).containsExactly("tool balance");
        assertThat(second.failure()).isInstanceOf(ToolApprovalStateException.class);
    }

    /**
     * A sanity check of the counting in the other tests: the guardrails of a round run once per call, also when a
     * resumed round suspends again in a later round.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_guardrails_of_a_later_round_run_once_for_its_own_calls(Mode mode) {
        Model model = model(
                mode,
                calls(toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                calls(toolCall("transfer", Map.of("to", "Ann", "amount", 7))),
                AiMessage.from("Both sent."));
        AtomicInteger guardrailRuns = new AtomicInteger();
        ToolInputGuardrail counting = inputGuardrail(request -> {
            guardrailRuns.incrementAndGet();
            return INPUT.success();
        });
        Service service = service(mode, model, (ToolCallPolicy) null, counting);

        ToolApprovalRequest first = service.chat("Pay Bob, then Ann").suspension();
        ToolApprovalRequest second = service.resume(first.approveAll()).suspension();
        assertThat(service.resume(second.approveAll()).answer()).isEqualTo("Both sent.");

        assertThat(guardrailRuns).hasValue(2);
        assertThat(toolCalls()).containsExactly("tool transfer Bob 5", "tool transfer Ann 7");
        List<ChatMessage> memory = service.memory();
        assertThat(ToolApprovalMarker.suspendedRound(memory)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approver_leaves_a_call_to_a_person_when_a_guardrail_changed_the_structure_of_its_arguments(Mode mode) {
        Model model = model(mode, calls(toolCall("transfer", Map.of("to", "Bob", "amount", 5))), AiMessage.from("Done."));
        // the guardrail resolves the recipient into an object with values that no model may see
        ToolInputGuardrail resolveRecipient = inputGuardrail(request -> {
            Map<String, Object> arguments = new HashMap<>(request.toolArgumentsAsMap());
            arguments.put("to", Map.of("name", "Bob", "token", "tok_9f"));
            return INPUT.successWithArguments(arguments);
        });
        MockDecisionModel approverModel =
                MockDecisionModel.thatAnswersYesNoQuestions(question -> 1.0).thenRepeats();
        Service service = service(
                mode,
                model,
                DecisionModelToolCallApprover.builder().decisionModel(approverModel).build(),
                resolveRecipient);

        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR").suspension();

        assertThat(suspended.pendingToolCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.toolExecutionRequest().arguments()).contains("tok_9f"));
        assertThat(approverModel.requests()).isEmpty();
        assertThat(toolCalls()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approver_approves_a_call_when_a_guardrail_only_added_a_value_next_to_its_arguments(Mode mode) {
        Model model = model(mode, calls(toolCall("transfer", Map.of("to", "Bob", "amount", 5))), AiMessage.from("Done."));
        ToolInputGuardrail addSender = inputGuardrail(request -> {
            Map<String, Object> arguments = new HashMap<>(request.toolArgumentsAsMap());
            arguments.put("senderId", "u-42");
            return INPUT.successWithArguments(arguments);
        });
        MockDecisionModel approverModel =
                MockDecisionModel.thatAnswersYesNoQuestions(question -> 1.0).thenRepeats();
        Service service = service(
                mode,
                model,
                DecisionModelToolCallApprover.builder().decisionModel(approverModel).build(),
                addSender);

        assertThat(service.chat("Pay Bob 5 EUR").answer()).isEqualTo("Done.");

        assertThat(approverModel.requests()).hasSize(1);
        assertThat(approverModel.request().toString()).doesNotContain("u-42");
        assertThat(toolCalls()).containsExactly("tool transfer Bob 5");
    }

    @Test
    void the_arguments_error_handler_runs_on_the_tool_executor_when_an_async_input_guardrail_fails_on_its_own_thread() {
        ExecutorService guardrailExecutor = Executors.newSingleThreadExecutor(task -> new Thread(task, "guardrail"));
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor(task -> new Thread(task, "tool"));
        try {
            ToolInputGuardrail parsingOnItsOwnThread = new ToolInputGuardrail() {

                @Override
                public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                    throw new UnsupportedOperationException("validates without blocking only");
                }

                @Override
                public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                    // completes after the round started waiting for it, on a thread of the guardrail
                    return CompletableFuture.supplyAsync(
                            () -> {
                                request.toolArgumentsAsMap();
                                return success();
                            },
                            CompletableFuture.delayedExecutor(200, MILLISECONDS, guardrailExecutor));
                }
            };
            AtomicReference<String> handlerThread = new AtomicReference<>();
            AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                    .chatModel(MockChatModel.thatResponds(calls(
                            toolCall("transfer", "{\"to\": \"Eve\", "),
                            toolCall("transfer", Map.of("to", "Bob", "amount", 5)))))
                    .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(100))
                    .tools(bank)
                    .executeToolsConcurrently(toolExecutor)
                    .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                    .toolInputGuardrails(parsingOnItsOwnThread)
                    .toolArgumentsErrorHandler((error, context) -> {
                        handlerThread.set(Thread.currentThread().getName());
                        return ToolErrorHandlerResult.text(error.getMessage());
                    })
                    .build();

            Result<String> result = assistant.chat("user", "Pay Eve and Bob", new InvocationParameters()).join();

            assertThat(result.toolApprovalRequest()).isNotNull();
            assertThat(handlerThread).hasValue("tool");
        } finally {
            guardrailExecutor.shutdownNow();
            toolExecutor.shutdownNow();
        }
    }
}
