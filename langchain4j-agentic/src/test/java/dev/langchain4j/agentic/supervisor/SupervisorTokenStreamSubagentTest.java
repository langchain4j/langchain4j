package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A TokenStream sub-agent of a supervisor whose root method returns String must be consumed to
 * completion before the next planning turn. Otherwise the planner sees
 * {@link DelayedResponse#PENDING} and {@link SupervisorResponseStrategy#LAST} returns that literal.
 */
class SupervisorTokenStreamSubagentTest {

    private static final String STORY = "A small cat slept in the sun.";

    public interface StreamingWriter {

        @UserMessage("Write a story about {{topic}}. Return only the story.")
        @Agent(description = "Writes a story about a topic", outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    /**
     * Completes on another thread after a delay so a missing blocking join would observe
     * {@link DelayedResponse#PENDING} when the supervisor reads the invocation output.
     */
    private static class DelayedStreamingChatModel implements StreamingChatModel {

        private final String text;
        private final long delayMillis;

        DelayedStreamingChatModel(String text, long delayMillis) {
            this.text = text;
            this.delayMillis = delayMillis;
        }

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            Thread thread = new Thread(
                    () -> {
                        try {
                            Thread.sleep(delayMillis);
                            handler.onPartialResponse(text);
                            handler.onCompleteResponse(ChatResponse.builder()
                                    .aiMessage(AiMessage.from(text))
                                    .build());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            handler.onError(e);
                        } catch (RuntimeException e) {
                            handler.onError(e);
                        }
                    },
                    "delayed-streaming-chat-model");
            thread.start();
        }
    }

    @Test
    void supervisor_waits_for_token_stream_subagent_before_planning_again() {
        MockChatModel plannerModel = MockChatModel.thatResponds("""
                        {"agentName": "write", "arguments": {"topic": "a cat"}}
                        """).thenResponds("""
                        {"agentName": "done", "arguments": {"response": "recap"}}
                        """);

        StreamingWriter writer = AgenticServices.agentBuilder(StreamingWriter.class)
                .streamingChatModel(new DelayedStreamingChatModel(STORY, 200))
                .build();

        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(writer)
                .build();

        ResultWithAgenticScope<String> result = supervisor.invokeWithAgenticScope("Tell me a story about a cat");

        assertThat(result.result()).isEqualTo(STORY);
        assertThat(result.agenticScope().readState("story")).isEqualTo(STORY);
        assertThat(plannerModel.requests()).hasSize(2);
        String secondPlannerPrompt = plannerModel.requests().get(1).messages().toString();
        assertThat(secondPlannerPrompt).contains(STORY);
        assertThat(secondPlannerPrompt).doesNotContain(DelayedResponse.PENDING);
    }

    /**
     * Completes with {@code onError} on another thread after a delay, so the supervisor
     * has to consume the TokenStream to observe the failure.
     */
    private static class DelayedErrorStreamingChatModel implements StreamingChatModel {

        private final RuntimeException error;
        private final long delayMillis;

        DelayedErrorStreamingChatModel(RuntimeException error, long delayMillis) {
            this.error = error;
            this.delayMillis = delayMillis;
        }

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            Thread thread = new Thread(
                    () -> {
                        try {
                            Thread.sleep(delayMillis);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            handler.onError(e);
                            return;
                        }
                        handler.onError(error);
                    },
                    "delayed-error-streaming-chat-model");
            thread.start();
        }
    }

    @Test
    void supervisor_routes_token_stream_subagent_failure_through_error_handler() {
        MockChatModel plannerModel = MockChatModel.thatResponds("""
                        {"agentName": "write", "arguments": {"topic": "a cat"}}
                        """).thenResponds("""
                        {"agentName": "done", "arguments": {"response": "recap"}}
                        """);

        AtomicInteger errorHandlerCalls = new AtomicInteger();
        AtomicReference<ErrorContext> capturedError = new AtomicReference<>();
        AtomicReference<AgentInvocationError> invocationError = new AtomicReference<>();

        StreamingWriter writer = AgenticServices.agentBuilder(StreamingWriter.class)
                .streamingChatModel(new DelayedErrorStreamingChatModel(new RuntimeException("stream failed"), 200))
                .listener(new AgentListener() {
                    @Override
                    public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
                        invocationError.set(agentInvocationError);
                    }
                })
                .build();

        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(writer)
                .errorHandler(errorContext -> {
                    errorHandlerCalls.incrementAndGet();
                    capturedError.set(errorContext);
                    return ErrorRecoveryResult.result("fallback story");
                })
                .build();

        ResultWithAgenticScope<String> result = supervisor.invokeWithAgenticScope("Tell me a story about a cat");

        assertThat(errorHandlerCalls.get()).isEqualTo(1);
        assertThat(capturedError.get().agentName()).isEqualTo("write");
        assertThat(capturedError.get().exception())
                .isInstanceOf(AgentInvocationException.class)
                .hasRootCauseMessage("stream failed");
        assertThat(invocationError.get()).isNotNull();
        assertThat(invocationError.get().error())
                .isInstanceOf(AgentInvocationException.class)
                .hasRootCauseMessage("stream failed");
        assertThat(result.result()).isEqualTo("fallback story");
        assertThat(result.agenticScope().readState("story")).isEqualTo("fallback story");
        assertThat(result.agenticScope().state().keySet()).noneMatch(key -> key.startsWith("__activated_"));
        assertThat(plannerModel.requests()).hasSize(2);
        String secondPlannerPrompt = plannerModel.requests().get(1).messages().toString();
        assertThat(secondPlannerPrompt).contains("fallback story");
        assertThat(secondPlannerPrompt).doesNotContain(DelayedResponse.PENDING);
    }
}
