package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ToolApprovalTokenStreamTest {

    interface Assistant {

        TokenStream chat(String message);

        TokenStream resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        volatile boolean failTransfers;

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            if (failTransfers) {
                throw new IllegalArgumentException("the bank is closed");
            }
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }
    }

    final Bank bank = new Bank();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(50);

    Assistant assistant(MockStreamingChatModel model) {
        return AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();
    }

    static MockStreamingChatModel balanceAndTransferThen(String answer) {
        return MockStreamingChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    /**
     * Starts a stream and waits for its single terminal callback: the suspension, the complete response, or the error.
     */
    static Object run(TokenStream stream) throws Exception {
        CompletableFuture<Object> end = new CompletableFuture<>();
        stream.onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();
        return end.get(10, SECONDS);
    }

    @Test
    void ends_with_onToolApprovalRequested_then_resumes_with_a_token_stream() throws Exception {
        MockStreamingChatModel model = balanceAndTransferThen("Done.");
        Assistant assistant = assistant(model);

        Object suspended = run(assistant.chat("Pay Bob 5 EUR"));

        assertThat(suspended).isInstanceOf(ToolApprovalRequest.class);
        ToolApprovalRequest request = (ToolApprovalRequest) suspended;
        assertThat(request.pendingToolCalls())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();

        Object resumed = run(assistant.resume(request.approveAll()));

        assertThat(resumed).isInstanceOf(ChatResponse.class);
        assertThat(((ChatResponse) resumed).aiMessage().text()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(sent.subList(sent.size() - 2, sent.size()))
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("100 EUR", "transferred");
    }

    @Test
    void a_stale_resume_reports_the_pre_check_failure_when_the_stream_starts() throws Exception {
        var assistant = assistant(balanceAndTransferThen("Done."));
        var request = (ToolApprovalRequest) run(assistant.chat("Pay Bob 5 EUR"));
        var approval = request.approveAll();
        assertThat(run(assistant.resume(approval))).isInstanceOf(ChatResponse.class);

        var stale = assistant.resume(approval);
        assertThat((Throwable) run(stale))
                .isInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume");
        var ignoringErrors = assistant.resume(approval).ignoreErrors();
        assertThatThrownBy(ignoringErrors::start)
                .isInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void resume_resolves_providers_only_at_start_and_reports_the_original_failure() throws Exception {
        var resolutions = new AtomicInteger();
        var failure = new IllegalStateException("Provider unavailable");
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(balanceAndTransferThen("unused"))
                .chatMemory(memory)
                .tools(bank)
                .toolProvider(request -> {
                    if (resolutions.incrementAndGet() > 1) {
                        throw failure;
                    }
                    return new ToolProviderResult(List.of());
                })
                .build();
        var request = (ToolApprovalRequest) run(assistant.chat("Pay Bob 5 EUR"));

        var resume = assistant.resume(request.approveAll());

        assertThat(resolutions).hasValue(1);
        assertThat(run(resume)).isSameAs(failure);
        assertThat(resolutions).hasValue(2);
        assertThat(bank.calls).isEmpty();
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(request);
    }

    @Test
    void a_rejected_call_does_not_run() throws Exception {
        MockStreamingChatModel model = balanceAndTransferThen("Not sent.");
        Assistant assistant = assistant(model);
        ToolApprovalRequest request = (ToolApprovalRequest) run(assistant.chat("Pay Bob 5 EUR"));

        Object resumed = run(assistant.resume(request.rejectAll("No.")));

        assertThat(((ChatResponse) resumed).aiMessage().text()).isEqualTo("Not sent.");
        assertThat(bank.calls).containsExactly("balance");
    }

    @Test
    void a_stream_started_again_does_not_run_the_round_again() throws Exception {
        MockStreamingChatModel model = balanceAndTransferThen("Done.");
        Assistant assistant = assistant(model);
        ToolApprovalRequest request = (ToolApprovalRequest) run(assistant.chat("Pay Bob 5 EUR"));
        BlockingQueue<Object> ends = new LinkedBlockingQueue<>();
        TokenStream resume = assistant.resume(request.approveAll())
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(ends::add)
                .onCompleteResponse(ends::add)
                .onError(ends::add);
        resume.start();
        assertThat(ends.poll(10, SECONDS)).isInstanceOf(ChatResponse.class);

        resume.start();

        assertThat(ends.poll(10, SECONDS)).isInstanceOf(ToolApprovalStateException.class);
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void start_fails_when_onToolApprovalRequested_is_missing() {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));

        TokenStream stream = assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(ignored -> {})
                .onError(ignored -> {});

        assertThatThrownBy(stream::start)
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("onToolApprovalRequested");
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_reaches_onError_when_the_stream_starts() throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));
        run(assistant.chat("Pay Bob 5 EUR"));
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        TokenStream stream = assistant.chat("Hello?");
        stream.onPartialResponse(ignored -> {})
                .onToolApprovalRequested(ignored -> {})
                .onCompleteResponse(ignored -> {})
                .onError(errors::add);
        assertThat(errors).isEmpty();
        stream.start();

        assertThat(errors).singleElement().isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_fails_start_with_a_configuration_error_when_errors_are_not_handled()
            throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));
        run(assistant.chat("Pay Bob 5 EUR"));

        // neither onError nor ignoreErrors
        TokenStream stream = assistant.chat("Hello?").onToolApprovalRequested(ignored -> {});

        assertThatThrownBy(stream::start)
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .satisfies(error ->
                        assertThat(error.getSuppressed()).singleElement().isInstanceOf(ToolApprovalStateException.class));
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_is_thrown_by_start_also_when_errors_are_ignored() throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));
        run(assistant.chat("Pay Bob 5 EUR"));
        List<ChatMessage> before = memory.messages();

        TokenStream stream = assistant.chat("Hello?").onToolApprovalRequested(ignored -> {}).ignoreErrors();

        assertThatThrownBy(stream::start).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(memory.messages()).isEqualTo(before);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_stream_started_again_after_its_own_suspension_throws_from_start_also_when_errors_are_ignored()
            throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));
        CompletableFuture<ToolApprovalRequest> suspended = new CompletableFuture<>();
        TokenStream stream = assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(suspended::complete)
                .ignoreErrors();
        stream.start();
        suspended.get(10, SECONDS);
        List<ChatMessage> before = memory.messages();

        assertThatThrownBy(stream::start).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(memory.messages()).isEqualTo(before);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_null_handler_is_rejected() {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));

        assertThatThrownBy(() -> assistant.chat("Pay Bob 5 EUR").onToolApprovalRequested(null))
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_resume_that_fails_while_the_approved_calls_run_reports_the_failure_to_onError() throws Exception {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(balanceAndTransferThen("unused"))
                .chatMemory(memory)
                .tools(bank)
                .toolExecutionErrorHandler((error, context) -> {
                    throw new IllegalStateException("boom");
                })
                .build();
        bank.failTransfers = true;
        ToolApprovalRequest request = (ToolApprovalRequest) run(assistant.chat("Pay Bob 5 EUR"));
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        assistant.resume(request.approveAll())
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(ignored -> {})
                .onCompleteResponse(ignored -> {})
                .onError(errors::add)
                .start();

        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessageContaining("boom"));
    }
}
