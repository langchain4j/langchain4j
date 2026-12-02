package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResultTexts;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The tool loop of an AI Service that suspends for approval: tools that run concurrently
 * ({@code executeToolsConcurrently()}) and the limit of {@code maxToolCallingRoundTrips}. Every scenario runs in the 4
 * modes of an AI Service.
 */
class ToolApprovalToolLoopTest {

    static class Tools {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch bothStarted = new CountDownLatch(2);

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool
        String deleteAccount() {
            calls.add("deleteAccount");
            return "deleted";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }

        /**
         * Returns whether the other call of {@code meet} or {@code meetApproved} ran at the same time.
         */
        @Tool
        String meet(@P(name = "who") String who) throws InterruptedException {
            return meeting(who);
        }

        @Tool(requiresApproval = true)
        String meetApproved(@P(name = "who") String who) throws InterruptedException {
            return meeting(who);
        }

        private String meeting(String who) throws InterruptedException {
            calls.add("meet " + who);
            bothStarted.countDown();
            return bothStarted.await(5, TimeUnit.SECONDS) ? who + " met at the same time" : who + " met alone";
        }
    }

    final Tools tools = new Tools();

    // ---------- C4: executeToolsConcurrently ----------

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_calls_of_a_resumed_round_run_concurrently_and_the_llm_gets_their_results_in_its_order(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("meet", Map.of("who", "Ann")), toolCall("meetApproved", Map.of("who", "Bob"))),
                AiMessage.from("Done."));
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(tools).executeToolsConcurrently());

        ToolApprovalRequest suspended = service.chat("Meet Ann and Bob").suspension();
        assertThat(tools.calls).isEmpty();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(lastToolResultTexts(model.request(1)))
                .containsExactly("Ann met at the same time", "Bob met at the same time");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void with_concurrent_tools_no_call_starts_before_the_policy_decided_about_the_whole_round(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("balance", Map.of()), toolCall("deleteAccount", Map.of())),
                AiMessage.from("I did not delete it."));
        List<String> callsWhenDeciding = new CopyOnWriteArrayList<>();
        ToolCallPolicy denyDeletes = new ToolCallPolicy() {

            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                callsWhenDeciding.addAll(tools.calls);
                return ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                        .map(call -> call.name().equals("deleteAccount")
                                ? ToolCallPolicyDecision.deny("Not allowed.")
                                : ToolCallPolicyDecision.allow())
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        };
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(tools)
                        .toolCallPolicy(denyDeletes)
                        .executeToolsConcurrently());

        assertThat(service.chat("Delete my account").answer()).isEqualTo("I did not delete it.");

        assertThat(callsWhenDeciding).isEmpty();
        assertThat(tools.calls).containsExactly("balance");
        assertThat(lastToolResultTexts(model.request(1))).containsExactly("100 EUR", "Not allowed.");
    }

    // ---------- C5: maxToolCallingRoundTrips ----------

    /**
     * Each invocation, the one that suspended and each resume, has its own limit: approving a call starts a new
     * invocation.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_rounds_before_a_suspension_do_not_count_against_the_limit_of_the_resume(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(tools).maxToolCallingRoundTrips(2));

        ToolApprovalRequest suspended = service.chat("Check, then pay Bob").suspension();
        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(tools.calls).containsExactly("balance", "transfer Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_limit_applies_to_the_rounds_of_a_resume(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("unused"));
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(tools).maxToolCallingRoundTrips(2));
        ToolApprovalRequest suspended = service.chat("Pay Bob, then check again and again").suspension();

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.failure()).hasMessageContaining("exceeded 2 tool calling round trips");
        assertThat(resumed.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(tools.calls).containsExactly("transfer Bob", "balance");
        assertThat(model.requests()).hasSize(3);
    }
}
