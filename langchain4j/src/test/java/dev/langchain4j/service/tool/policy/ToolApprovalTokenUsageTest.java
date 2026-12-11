package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.modelWithResponses;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The token usage of an invocation that suspends for approval and of its resume, in the 4 modes of an AI Service: an
 * invocation reports the token usage of its own LLM responses. The suspended invocation reports the responses up to
 * and including the one that suspended; the resume reports only the responses it got after the resume, not the ones
 * of the invocation it continues.
 */
class ToolApprovalTokenUsageTest {

    static class Bank {

        @Tool
        String balance() {
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            return "transferred";
        }
    }

    final List<AiServiceCompletedEvent> completed = new CopyOnWriteArrayList<>();

    static ChatResponse response(AiMessage message, int inputTokens, int outputTokens) {
        return ChatResponse.builder()
                .aiMessage(message)
                .tokenUsage(new TokenUsage(inputTokens, outputTokens))
                .finishReason(message.hasToolExecutionRequests() ? FinishReason.TOOL_EXECUTION : FinishReason.STOP)
                .build();
    }

    /**
     * Before the suspension: a round of a harmless call (10 + 1 tokens), then the response that suspends (100 + 2
     * tokens). After the resume: a round of a harmless call (1000 + 3 tokens), then the answer (10000 + 4 tokens).
     */
    static Model model(Mode mode) {
        return modelWithResponses(
                mode,
                response(AiMessage.from(toolCall("balance", Map.of())), 10, 1),
                response(
                        AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob"))),
                        100,
                        2),
                response(AiMessage.from(toolCall("balance", Map.of())), 1000, 3),
                response(AiMessage.from("Done."), 10000, 4));
    }

    Service service(Mode mode, Model model) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(new Bank())
                .registerListeners((AiServiceCompletedListener) completed::add));
    }

    private static TokenUsage tokenUsageOf(AiServiceCompletedEvent event) {
        Object result = event.result().orElseThrow();
        if (result instanceof Result<?> aiServiceResult) {
            return aiServiceResult.tokenUsage();
        }
        return ((ChatResponse) result).tokenUsage();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_suspended_invocation_reports_the_token_usage_of_the_responses_up_to_the_one_that_suspended(Mode mode) {
        Service service = service(mode, model(mode));

        End suspended = service.chat("Pay Bob");

        suspended.suspension();
        TokenUsage beforeAndAtTheSuspension = new TokenUsage(110, 3);
        assertThat(completed).hasSize(1);
        assertThat(tokenUsageOf(completed.get(0))).isEqualTo(beforeAndAtTheSuspension);
        if (!mode.isStreaming()) {
            assertThat(suspended.result().tokenUsage()).isEqualTo(beforeAndAtTheSuspension);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_resume_reports_only_the_token_usage_of_the_responses_it_got_after_the_resume(Mode mode) {
        Model model = model(mode);
        Service service = service(mode, model);
        ToolApprovalRequest suspension = service.chat("Pay Bob").suspension();

        End answered = service.resume(suspension.approveAll());

        assertThat(answered.answer()).isEqualTo("Done.");
        assertThat(model.requests()).hasSize(4);
        TokenUsage afterTheResume = new TokenUsage(11000, 7);
        assertThat(completed).hasSize(2);
        assertThat(tokenUsageOf(completed.get(1))).isEqualTo(afterTheResume);
        if (mode.isStreaming()) {
            assertThat(answered.finalResponse().tokenUsage()).isEqualTo(afterTheResume);
        } else {
            assertThat(answered.result().tokenUsage()).isEqualTo(afterTheResume);
        }
    }
}
