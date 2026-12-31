package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.service;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * No tool call stays in the chat memory without a result when an invocation fails: a reply whose calls a failing
 * policy could not decide is not stored, and a resume that fails once the suspension is off stores a result for each call
 * of the resumed reply that has none, so that the conversation can go on.
 */
class ToolApprovalUnansweredCallsTest {

    static final String NOT_COMPLETED = "The call was not completed: the invocation failed or was cancelled";

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            throw new IllegalStateException("The bank is down");
        }
    }

    final Bank bank = new Bank();

    static ToolExecutionRequest call(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    static final class FailingPolicy implements ToolCallPolicy {

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            throw new IllegalStateException("The policy failed");
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return CompletableFuture.failedFuture(new IllegalStateException("The policy failed"));
        }
    }

    static void assertEveryCallHasAResult(List<ChatMessage> messages) {
        Set<String> answered = messages.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).id())
                .collect(Collectors.toSet());
        assertThat(messages)
                .filteredOn(AiMessage.class::isInstance)
                .flatExtracting(message -> ((AiMessage) message).toolExecutionRequests())
                .extracting(ToolExecutionRequest::id)
                .allSatisfy(id -> assertThat(answered).contains(id));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_reply_whose_calls_a_failing_policy_could_not_decide_is_not_stored(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(call("call-1", "balance", "{}")),
                AiMessage.from("Hello again."));
        Service service =
                service(mode, model, services -> services.tools(bank).toolCallPolicy(new FailingPolicy()));

        End failed = service.chat("What is my balance?");

        assertThat(failed.failure()).hasMessageContaining("The policy failed");
        assertThat(failed.failure().getSuppressed()).isEmpty();
        assertThat(bank.calls).isEmpty();
        assertThat(service.memory()).noneMatch(message -> message instanceof AiMessage);
        assertThat(service.memory()).singleElement().isInstanceOf(UserMessage.class);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_resume_that_fails_before_the_results_are_stored_stores_a_result_for_each_call_without_one(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(call("call-1", "transfer", "{\"to\":\"Bob\"}"), call("call-2", "balance", "{}")),
                AiMessage.from("The transfer was not completed."));
        Service service = service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transfer"))
                .toolExecutionErrorHandler((error, context) -> {
                    throw new IllegalStateException("The tool failed", error);
                }));
        ToolApprovalRequest suspended = service.chat("Pay Bob").suspension();

        End failed = service.resume(suspended.approveAll());

        assertThat(failed.failure()).hasMessageContaining("The tool failed");
        assertThat(bank.calls).contains("transfer Bob");
        List<ChatMessage> memory = service.memory();
        assertThat(ToolApprovalMarker.suspendedRound(memory)).isEmpty();
        assertEveryCallHasAResult(memory);
        assertThat(memory)
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                // the failed round stores the results of its calls itself, before the failure reaches the caller
                .contains(tuple("call-1", "Tool 'transfer' failed, so the request was stopped"));

        // the conversation goes on
        assertThat(service.chat("Did it work?").answer()).isEqualTo("The transfer was not completed.");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_denied_call_keeps_its_result_when_a_tool_before_it_fails_the_invocation(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(call("call-1", "transfer", "{\"to\":\"Bob\"}"), call("call-2", "balance", "{}")),
                AiMessage.from("Hello again."));
        Service service = service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((toolCall, request) ->
                        toolCall.toolName().equals("balance")
                                ? ToolCallPolicyDecision.deny("Not allowed.")
                                : ToolCallPolicyDecision.allow()))
                .toolExecutionErrorHandler((error, context) -> {
                    throw new IllegalStateException("The tool failed", error);
                }));

        End failed = service.chat("Pay Bob");

        assertThat(failed.failure()).hasMessageContaining("The tool failed");
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(service.memory())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("call-1", "Tool 'transfer' failed, so the request was stopped"),
                        tuple("call-2", "Not allowed."));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_resume_that_completes_stores_only_the_results_of_the_calls(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(call("call-1", "balance", "{}")),
                AiMessage.from("You have 100 EUR."));
        Service service = service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("balance")));
        ToolApprovalRequest suspended = service.chat("What is my balance?").suspension();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("You have 100 EUR.");

        assertThat(service.memory())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("100 EUR");
    }

    @Test
    void missing_results_are_only_those_of_the_calls_of_the_reply_that_ends_the_chat_memory() {
        AiMessage reply = AiMessage.from(call("call-1", "transfer", "{}"), call("call-2", "balance", "{}"));
        UserMessage user = UserMessage.from("Pay Bob");
        ToolExecutionResultMessage balance = ToolExecutionResultMessage.from("call-2", "balance", "100 EUR");

        assertThat(ToolApprovalMarker.missingResults(List.of(user, reply), reply))
                .containsExactly(
                        ToolExecutionResultMessage.from("call-1", "transfer", NOT_COMPLETED),
                        ToolExecutionResultMessage.from("call-2", "balance", NOT_COMPLETED));
        assertThat(ToolApprovalMarker.missingResults(List.of(user, reply, balance), reply))
                .containsExactly(ToolExecutionResultMessage.from("call-1", "transfer", NOT_COMPLETED));
        // every call has a result
        assertThat(ToolApprovalMarker.missingResults(
                        List.of(user, reply, balance, ToolExecutionResultMessage.from("call-1", "transfer", "done")),
                        reply))
                .isEmpty();
        // the conversation went on, or the reply is not in the chat memory any more
        assertThat(ToolApprovalMarker.missingResults(List.of(user, reply, UserMessage.from("Hi")), reply))
                .isEmpty();
        assertThat(ToolApprovalMarker.missingResults(List.of(user), reply)).isEmpty();
        assertThat(ToolApprovalMarker.missingResults(
                        List.of(user, AiMessage.from(call("call-3", "balance", "{}"))), reply))
                .isEmpty();
        assertThat(ToolApprovalMarker.missingResults(List.of(user, reply), AiMessage.from("No calls")))
                .isEmpty();
    }

    @Test
    void every_call_without_an_id_or_with_a_repeated_id_needs_its_own_result() {
        AiMessage reply = AiMessage.from(
                call(null, "transfer", "{\"to\":\"Bob\"}"),
                call(null, "transfer", "{\"to\":\"Alice\"}"),
                call(null, "balance", "{}"),
                call("call-1", "lookup", "{\"name\":\"Bob\"}"),
                call("call-1", "lookup", "{\"name\":\"Alice\"}"));
        UserMessage user = UserMessage.from("Pay Bob and Alice");
        ToolExecutionResultMessage firstTransfer = ToolExecutionResultMessage.from(null, "transfer", "sent");
        ToolExecutionResultMessage firstLookup = ToolExecutionResultMessage.from("call-1", "lookup", "IBAN 1");

        assertThat(ToolApprovalMarker.missingResults(List.of(user, reply, firstTransfer, firstLookup), reply))
                .containsExactly(
                        ToolExecutionResultMessage.from(null, "transfer", NOT_COMPLETED),
                        ToolExecutionResultMessage.from(null, "balance", NOT_COMPLETED),
                        ToolExecutionResultMessage.from("call-1", "lookup", NOT_COMPLETED));
    }
}
