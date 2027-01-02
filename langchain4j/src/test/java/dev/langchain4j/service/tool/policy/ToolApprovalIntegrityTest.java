package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What protects a suspended invocation, in the 4 modes of an AI Service: a new message while calls wait for approval, a
 * resume that does not answer the suspended round (resumed already, edited, of another conversation, of another method)
 * and a tool call policy that fails or answers wrongly. In each case, no tool call runs.
 */
class ToolApprovalIntegrityTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool
        String deleteAccount() {
            calls.add("deleteAccount");
            return "deleted";
        }
    }

    final Bank bank = new Bank();

    Service service(Mode mode, Model model, ToolCallPolicy policy) {
        return ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).toolCallPolicy(policy));
    }

    static Model balanceAndTransferThen(Mode mode, String... answers) {
        List<AiMessage> steps = new ArrayList<>();
        steps.add(AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        for (String answer : answers) {
            steps.add(AiMessage.from(answer));
        }
        return model(mode, steps);
    }

    // ---------- D1: a new message while calls wait for approval ----------

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_new_message_while_calls_wait_for_approval_fails_before_anything_is_stored_or_sent(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = service(mode, model, null);
        service.chat("Pay Bob 5 EUR").suspension();
        List<ChatMessage> before = service.memory();

        End end = service.chat("Hello?");

        assertThat(end.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("wait for approval")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.CALLS_WAIT_FOR_APPROVAL);
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(service.memory()).isEqualTo(before);
        assertThat(model.requests()).hasSize(1);
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_failure_of_a_new_message_carries_the_suspended_calls_so_that_the_suspension_can_be_dropped(Mode mode) {
        Model model = balanceAndTransferThen(mode, "I did not pay Bob.");
        Service service = service(mode, model, null);
        service.chat("Pay Bob 5 EUR").suspension();

        ToolApprovalStateException failure =
                (ToolApprovalStateException) service.chat("Hello?").failure();

        assertThat(failure.toolApprovalRequest()).isNotNull();
        End resumed = service.resume(failure.toolApprovalRequest().rejectAll("The user sent a new message instead."));
        assertThat(resumed.answer()).isEqualTo("I did not pay Bob.");
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
        assertThat(bank.calls).containsExactly("balance");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_new_message_while_calls_wait_for_approval_fails_before_the_content_retriever_gets_it(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        AtomicInteger retrievals = new AtomicInteger();
        ContentRetriever retriever = new ContentRetriever() {

            @Override
            public List<Content> retrieve(Query query) {
                retrievals.incrementAndGet();
                return List.of(Content.from("Bob's IBAN is DE00 1234."));
            }

            @Override
            public CompletableFuture<List<Content>> retrieveAsync(Query query) {
                return CompletableFuture.completedFuture(retrieve(query));
            }
        };
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).contentRetriever(retriever));
        service.chat("Pay Bob 5 EUR").suspension();
        assertThat(retrievals).hasValue(1);

        End end = service.chat("Hello?");

        assertThat(end.failure()).isExactlyInstanceOf(ToolApprovalStateException.class);
        // the new message goes nowhere, not even to the content retriever (an embedding store, a web search)
        assertThat(retrievals).hasValue(1);
    }

    // ---------- D2: a resume that does not answer the suspended round ----------

    /**
     * A store whose next write, once armed, waits until it is released.
     */
    static class WriteHoldingStore extends InMemoryChatMemoryStore {

        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean armed;

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            if (armed) {
                armed = false;
                writing.countDown();
                try {
                    release.await(10, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.updateMessages(memoryId, messages);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_second_resume_while_the_first_one_takes_off_the_suspension_fails_and_the_calls_run_once(Mode mode)
            throws Exception {
        Model model = balanceAndTransferThen(mode, "Done.");
        WriteHoldingStore store = new WriteHoldingStore();
        Service service = ToolApprovalHarness.service(mode, model, store, services -> services.tools(bank));
        ToolApprovalResponse approval = service.chat("Pay Bob 5 EUR").suspension().approveAll();
        store.armed = true;

        CompletableFuture<End> first = CompletableFuture.supplyAsync(() -> service.resume(approval));
        assertThat(store.writing.await(10, SECONDS)).isTrue();
        End second = service.resume(approval);
        store.release.countDown();

        assertThat(second.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Another resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESUME_IN_PROGRESS);
        assertThat(first.get(10, SECONDS).answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
        assertThat(model.requests()).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_second_resume_with_the_same_response_fails_and_runs_nothing_again(Mode mode) {
        Model model = balanceAndTransferThen(mode, "Done.");
        Service service = service(mode, model, null);
        ToolApprovalResponse approval = service.chat("Pay Bob 5 EUR").suspension().approveAll();
        assertThat(service.resume(approval).answer()).isEqualTo("Done.");

        End second = service.resume(approval);

        assertThat(second.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.NOTHING_TO_RESUME);
        assertThat(second.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
        assertThat(model.requests()).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_stale_resume_fails_before_any_tool_provider_runs(Mode mode) {
        var providerCalls = new AtomicInteger();
        Model model = balanceAndTransferThen(mode, "Done.");
        Service service = ToolApprovalHarness.service(mode, model, services -> services.toolProvider(request -> {
            providerCalls.incrementAndGet();
            return ToolProviderResult.builder().build();
        }).tools(bank));
        ToolApprovalResponse approval = service.chat("Pay Bob 5 EUR").suspension().approveAll();
        assertThat(service.resume(approval).answer()).isEqualTo("Done.");
        int callsBeforeStaleResume = providerCalls.get();

        End second = service.resume(approval);

        assertThat(second.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.NOTHING_TO_RESUME);
        assertThat(callsBeforeStaleResume).isPositive();
        assertThat(providerCalls).hasValue(callsBeforeStaleResume);
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_to_a_request_with_edited_arguments_fails_and_runs_nothing(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR").suspension();
        String forged = suspended.toJson().replace("\\\"amount\\\":5", "\\\"amount\\\":5000");
        assertThat(forged).isNotEqualTo(suspended.toJson());

        End end = service.resume(ToolApprovalRequest.fromJson(forged).approveAll());

        assertThat(end.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(bank.calls).isEmpty();
        // the conversation still waits for the real answer
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).contains(suspended);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_to_a_request_with_an_edited_or_removed_tool_source_fails_and_runs_nothing(Mode mode) {
        Model model = balanceAndTransferThen(mode, "Done.");
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR").suspension();
        String json = suspended.toJson();
        String source = ToolApprovalMarker.toolSourceOf(suspended.toolCalls().get(1));
        assertThat(source).startsWith("local:");
        String edited = json.replace("\"toolSource\":\"" + source + "\"", "\"toolSource\":\"programmatic\"");
        String removed = json.replace(",\"toolSource\":\"" + source + "\"", "");
        assertThat(edited).isNotEqualTo(json);
        assertThat(removed).isNotEqualTo(json);

        End editedEnd = service.resume(ToolApprovalRequest.fromJson(edited).approveAll());
        End removedEnd = service.resume(ToolApprovalRequest.fromJson(removed).approveAll());

        assertThat(editedEnd.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(removedEnd.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(bank.calls).isEmpty();
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).contains(suspended);

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_to_a_request_that_turns_a_denied_call_into_an_allowed_one_fails_and_runs_nothing(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("deleteAccount", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        ToolCallPolicy denyDeletes = policy(call -> call.name().equals("deleteAccount")
                ? ToolCallPolicyDecision.deny("Not allowed.")
                : ToolCallPolicyDecision.allow());
        Service service = service(mode, model, denyDeletes);
        ToolApprovalRequest suspended = service.chat("Delete my account and pay Bob").suspension();
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.DENIED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        ToolApprovalRequest forged = ToolApprovalRequest.builder()
                .suspendedMethodKey(suspended.suspendedMethodKey())
                .toolCalls(List.of(
                        DecidedToolCall.builder()
                                .toolExecutionRequest(suspended.toolCalls().get(0).toolExecutionRequest())
                                .status(ToolCallWithStatus.Status.ALLOWED)
                                .build(),
                        suspended.toolCalls().get(1)))
                .build();

        End end = service.resume(forged.approveAll());

        assertThat(end.failure()).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_to_the_request_of_another_conversation_fails_and_runs_nothing(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from(toolCall("transfer", Map.of("to", "Ann", "amount", 7))),
                AiMessage.from("Alice paid Bob."),
                AiMessage.from("Carl paid Ann."));
        Service service = service(mode, model, null);
        ToolApprovalRequest alice = service.chat("alice", "Pay Bob 5").suspension();
        ToolApprovalRequest carl = service.chat("carl", "Pay Ann 7").suspension();

        End wrongConversation = service.resume("carl", alice.approveAll());
        End nothingSuspended = service.resume("dave", alice.approveAll());

        assertThat(wrongConversation.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(nothingSuspended.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.NOTHING_TO_RESUME);
        assertThat(bank.calls).isEmpty();
        assertThat(model.requests()).hasSize(2);

        assertThat(service.resume("alice", alice.approveAll()).answer()).isEqualTo("Alice paid Bob.");
        assertThat(service.resume("carl", carl.approveAll()).answer()).isEqualTo("Carl paid Ann.");
        assertThat(bank.calls).containsExactly("transfer Bob 5", "transfer Ann 7");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_to_a_changed_request_fails_runs_nothing_and_carries_the_suspended_calls(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR").suspension();
        ToolApprovalRequest otherMethod = ToolApprovalRequest.builder()
                .suspendedMethodKey("com.example.OtherAssistant#chat(java.lang.String)")
                .toolCalls(suspended.toolCalls())
                .build();

        End end = service.resume(otherMethod.approveAll());

        assertThat(end.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(((ToolApprovalStateException) end.failure()).toolApprovalRequest()).isEqualTo(suspended);
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_null_response_fails_without_running_anything(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = service(mode, model, null);
        service.chat("Pay Bob 5 EUR").suspension();

        End end = service.resume(null);

        assertThat(end.failure()).isExactlyInstanceOf(IllegalArgumentException.class);
        if (mode == Mode.ASYNC || mode == Mode.REACTIVE) {
            assertThat(end.failedOnCall()).isFalse();
        }
        assertThat(bank.calls).isEmpty();
    }

    // ---------- D3: a tool call policy that fails or answers wrongly ----------

    /**
     * How a policy fails, the same way in {@code decide} and {@code decideAsync}.
     */
    enum Flaw {
        RETURNS_NULL,
        RETURNS_TOO_FEW_DECISIONS,
        RETURNS_TOO_MANY_DECISIONS,
        THROWS,
        RETURNS_A_FAILED_FUTURE,
        RETURNS_A_NULL_FUTURE
    }

    static final class FlawedPolicy implements ToolCallPolicy {

        private final Flaw flaw;

        FlawedPolicy(Flaw flaw) {
            this.flaw = flaw;
        }

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            return switch (flaw) {
                case RETURNS_NULL, RETURNS_A_NULL_FUTURE -> null;
                case RETURNS_TOO_FEW_DECISIONS -> ToolCallPolicyResult.from(ToolCallPolicyDecision.allow());
                case RETURNS_TOO_MANY_DECISIONS ->
                    ToolCallPolicyResult.from(
                            ToolCallPolicyDecision.allow(),
                            ToolCallPolicyDecision.allow(),
                            ToolCallPolicyDecision.allow());
                case THROWS, RETURNS_A_FAILED_FUTURE -> throw new IllegalStateException("the policy broke");
            };
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return switch (flaw) {
                case RETURNS_NULL -> CompletableFuture.completedFuture(null);
                case RETURNS_TOO_FEW_DECISIONS, RETURNS_TOO_MANY_DECISIONS ->
                    CompletableFuture.completedFuture(decide(request));
                // an implementation must not throw, but a broken one may
                case THROWS -> throw new IllegalStateException("the policy broke");
                case RETURNS_A_FAILED_FUTURE ->
                    CompletableFuture.failedFuture(new IllegalStateException("the policy broke"));
                case RETURNS_A_NULL_FUTURE -> null;
            };
        }
    }

    static Stream<Arguments> modesAndFlaws() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(Flaw.values()).map(flaw -> Arguments.of(mode, flaw)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("modesAndFlaws")
    void a_policy_that_fails_or_answers_wrongly_fails_the_invocation_and_no_call_of_the_round_runs(
            Mode mode, Flaw flaw) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = service(mode, model, new FlawedPolicy(flaw));

        End end = service.chat("Pay Bob 5 EUR");

        Throwable failure = end.failure();
        switch (flaw) {
            case RETURNS_NULL -> assertThat(failure).hasMessageContaining("returned a null result");
            case RETURNS_TOO_FEW_DECISIONS -> assertThat(failure).hasMessageContaining("returned 1 decisions for 2");
            case RETURNS_TOO_MANY_DECISIONS -> assertThat(failure).hasMessageContaining("returned 3 decisions for 2");
            case THROWS, RETURNS_A_FAILED_FUTURE -> assertThat(failure).hasMessage("the policy broke");
            case RETURNS_A_NULL_FUTURE -> assertThat(failure).hasMessageContaining(FlawedPolicy.class.getName());
        }
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(bank.calls).isEmpty();
        assertThat(model.requests()).hasSize(1);
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    // ---------- D3b: a tool call approver that fails or answers wrongly ----------

    /**
     * How an approver fails, the same way in {@code decide} and {@code decideAsync}.
     */
    enum ApproverFlaw {
        RETURNS_NULL,
        RETURNS_TOO_FEW_DECISIONS,
        RETURNS_TOO_MANY_DECISIONS,
        THROWS,
        RETURNS_A_FAILED_FUTURE,
        RETURNS_A_NULL_FUTURE
    }

    static final class FlawedApprover implements ToolCallApprover {

        private final ApproverFlaw flaw;

        FlawedApprover(ApproverFlaw flaw) {
            this.flaw = flaw;
        }

        @Override
        public ToolCallApproverResult decide(ToolCallApproverRequest request) {
            return switch (flaw) {
                case RETURNS_NULL, RETURNS_A_NULL_FUTURE -> null;
                case RETURNS_TOO_FEW_DECISIONS -> ToolCallApproverResult.from(ToolCallApproverDecision.approve());
                case RETURNS_TOO_MANY_DECISIONS ->
                    ToolCallApproverResult.from(
                            ToolCallApproverDecision.approve(),
                            ToolCallApproverDecision.approve(),
                            ToolCallApproverDecision.approve());
                case THROWS, RETURNS_A_FAILED_FUTURE -> throw new IllegalStateException("the approver broke");
            };
        }

        @Override
        public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
            return switch (flaw) {
                case RETURNS_NULL, RETURNS_TOO_FEW_DECISIONS, RETURNS_TOO_MANY_DECISIONS ->
                    CompletableFuture.completedFuture(decide(request));
                // an implementation must not throw, but a broken one may
                case THROWS -> throw new IllegalStateException("the approver broke");
                case RETURNS_A_FAILED_FUTURE ->
                    CompletableFuture.failedFuture(new IllegalStateException("the approver broke"));
                case RETURNS_A_NULL_FUTURE -> null;
            };
        }
    }

    static Stream<Arguments> modesAndApproverFlaws() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(ApproverFlaw.values()).map(flaw -> Arguments.of(mode, flaw)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("modesAndApproverFlaws")
    void an_approver_that_fails_or_answers_wrongly_fails_the_invocation_and_no_call_of_the_round_runs(
            Mode mode, ApproverFlaw flaw) {
        Model model = balanceAndTransferThen(mode, "unused");
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolCallApprover(new FlawedApprover(flaw)));

        End end = service.chat("Pay Bob 5 EUR");

        Throwable failure = end.failure();
        assertThat(failure).isExactlyInstanceOf(IllegalStateException.class);
        if (flaw == ApproverFlaw.THROWS || flaw == ApproverFlaw.RETURNS_A_FAILED_FUTURE) {
            assertThat(failure).hasMessage("the approver broke");
        } else {
            assertThat(failure).hasMessageContaining(FlawedApprover.class.getName());
            String method = mode.isBlocking() ? ".decide(" : ".decideAsync(";
            assertThat(failure).hasMessageContaining(method + "ToolCallApproverRequest)");
        }
        switch (flaw) {
            case RETURNS_NULL -> assertThat(failure).hasMessageContaining("returned a null result");
            case RETURNS_TOO_FEW_DECISIONS ->
                assertThat(failure).hasMessageContaining("returned 1 decisions for 2 tool calls");
            case RETURNS_TOO_MANY_DECISIONS ->
                assertThat(failure).hasMessageContaining("returned 3 decisions for 2 tool calls");
            case THROWS, RETURNS_A_FAILED_FUTURE, RETURNS_A_NULL_FUTURE -> {}
        }
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(bank.calls).isEmpty();
        assertThat(model.requests()).hasSize(1);
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    // ---------- D4 in the streaming modes: decideAsync ----------

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"ASYNC", "TOKEN_STREAM", "REACTIVE"})
    void a_policy_without_decideAsync_fails_a_non_blocking_invocation_before_any_call_runs(Mode mode) {
        Model model = balanceAndTransferThen(mode, "unused");
        ToolCallPolicy blockingOnly = request -> ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> ToolCallPolicyDecision.allow())
                .toList());
        Service service = service(mode, model, blockingOnly);

        End end = service.chat("Pay Bob 5 EUR");

        assertThat(end.failure()).isInstanceOf(AsyncNotSupportedException.class);
        assertThat(end.failedOnCall()).isFalse();
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"ASYNC", "TOKEN_STREAM", "REACTIVE"})
    void a_non_blocking_invocation_decides_with_decideAsync(Mode mode) {
        Model model = balanceAndTransferThen(mode, "Done.");
        ToolCallPolicy asyncOnly = new ToolCallPolicy() {

            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw new UnsupportedOperationException("this policy only decides without blocking");
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return CompletableFuture.completedFuture(ToolCallPolicyResult.from(request.toolCalls().stream()
                        .map(call -> ToolCallPolicyDecision.allow())
                        .toList()));
            }
        };
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(asyncOnly)
                .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve())));

        End end = service.chat("Pay Bob 5 EUR");

        assertThat(end.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    interface SharedMemoryAssistant {

        Result<String> chat(@MemoryId String memoryId, @UserMessage String message);

        Result<String> resume(@MemoryId String memoryId, ToolApprovalResponse response);
    }

    @Test
    void two_memory_ids_of_one_shared_chat_memory_cannot_both_resume_a_suspension_at_the_same_time() throws Exception {
        WriteHoldingStore store = new WriteHoldingStore();
        SharedMemoryAssistant assistant = AiServices.builder(SharedMemoryAssistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(
                                toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                        .thenResponds("Done."))
                .chatMemory(MessageWindowChatMemory.builder()
                        .maxMessages(20)
                        .chatMemoryStore(store)
                        .build())
                .tools(bank)
                .build();
        ToolApprovalResponse approval = assistant.chat("a", "Pay Bob 5 EUR").toolApprovalRequest().approveAll();
        store.armed = true;

        CompletableFuture<Result<String>> first = CompletableFuture.supplyAsync(() -> assistant.resume("a", approval));
        assertThat(store.writing.await(10, SECONDS)).isTrue();
        Throwable second = catchThrowable(() -> assistant.resume("b", approval));
        store.release.countDown();

        assertThat(second).isExactlyInstanceOf(ToolApprovalStateException.class).hasMessageContaining("Another resume");
        assertThat(first.get(10, SECONDS).content()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }
}
