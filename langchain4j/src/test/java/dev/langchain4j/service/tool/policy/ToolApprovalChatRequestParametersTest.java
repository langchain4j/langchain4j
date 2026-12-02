package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link ChatRequestParameters} given to a resume method reach the requests to the LLM after the resume, in the 4 modes
 * of an AI Service; the parameters of the suspended invocation are not kept with the suspension.
 */
class ToolApprovalChatRequestParametersTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    interface BlockingAssistant {

        Result<String> chat(@UserMessage String message, ChatRequestParameters parameters);

        Result<String> resume(ToolApprovalResponse response, ChatRequestParameters parameters);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(@UserMessage String message, ChatRequestParameters parameters);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response, ChatRequestParameters parameters);
    }

    interface StreamingAssistant {

        TokenStream chat(@UserMessage String message, ChatRequestParameters parameters);

        TokenStream resume(ToolApprovalResponse response, ChatRequestParameters parameters);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(@UserMessage String message, ChatRequestParameters parameters);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response, ChatRequestParameters parameters);
    }

    final Bank bank = new Bank();

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_parameters_given_to_the_resume_reach_the_llm_and_those_of_the_suspended_invocation_do_not(Mode mode) {
        List<AiMessage> steps = List.of(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        MockChatModel chatModel = mode.isStreaming() ? null : MockChatModel.thatResponds(steps);
        MockStreamingChatModel streamingModel = mode.isStreaming() ? MockStreamingChatModel.thatResponds(steps) : null;
        Object assistant = assistant(mode, chatModel, streamingModel);
        ChatRequestParameters chatParameters =
                ChatRequestParameters.builder().temperature(0.9).build();
        ChatRequestParameters resumeParameters =
                ChatRequestParameters.builder().maxOutputTokens(50).build();

        ToolApprovalRequest suspended = chat(mode, assistant, "Pay Bob", chatParameters).suspension();
        End resumed = resume(mode, assistant, suspended.approveAll(), resumeParameters);

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("transfer Bob");
        List<ChatRequestParameters> sent = (chatModel != null ? chatModel.requests() : streamingModel.requests())
                .stream()
                .map(request -> request.parameters())
                .toList();
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).temperature()).isEqualTo(0.9);
        assertThat(sent.get(1).maxOutputTokens()).isEqualTo(50);
        assertThat(sent.get(1).temperature()).isNull();
    }

    private Object assistant(Mode mode, MockChatModel chatModel, MockStreamingChatModel streamingModel) {
        Class<?> type =
                switch (mode) {
                    case BLOCKING -> BlockingAssistant.class;
                    case ASYNC -> AsyncAssistant.class;
                    case TOKEN_STREAM -> StreamingAssistant.class;
                    case REACTIVE -> ReactiveAssistant.class;
                };
        AiServices<?> builder = AiServices.builder(type);
        if (mode.isStreaming()) {
            builder.streamingChatModel(streamingModel);
        } else {
            builder.chatModel(chatModel);
        }
        return builder.chatMemory(MessageWindowChatMemory.withMaxMessages(100))
                .tools(bank)
                .build();
    }

    private static End chat(Mode mode, Object assistant, String message, ChatRequestParameters parameters) {
        return switch (mode) {
            case BLOCKING -> ToolApprovalHarness.blocking(() -> ((BlockingAssistant) assistant).chat(message, parameters));
            case ASYNC -> ToolApprovalHarness.async(() -> ((AsyncAssistant) assistant).chat(message, parameters));
            case TOKEN_STREAM ->
                ToolApprovalHarness.tokenStream(() -> ((StreamingAssistant) assistant).chat(message, parameters));
            case REACTIVE ->
                ToolApprovalHarness.reactive(() -> ((ReactiveAssistant) assistant).chat(message, parameters));
        };
    }

    private static End resume(
            Mode mode, Object assistant, ToolApprovalResponse response, ChatRequestParameters parameters) {
        return switch (mode) {
            case BLOCKING ->
                ToolApprovalHarness.blocking(() -> ((BlockingAssistant) assistant).resume(response, parameters));
            case ASYNC -> ToolApprovalHarness.async(() -> ((AsyncAssistant) assistant).resume(response, parameters));
            case TOKEN_STREAM ->
                ToolApprovalHarness.tokenStream(() -> ((StreamingAssistant) assistant).resume(response, parameters));
            case REACTIVE ->
                ToolApprovalHarness.reactive(() -> ((ReactiveAssistant) assistant).resume(response, parameters));
        };
    }
}
