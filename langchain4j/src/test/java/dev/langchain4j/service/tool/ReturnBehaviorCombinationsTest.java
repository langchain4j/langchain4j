package dev.langchain4j.service.tool;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static dev.langchain4j.agent.tool.ReturnBehavior.TO_LLM;
import static dev.langchain4j.service.tool.ReturnBehaviorCombinationsTest.Outcome.REPROCESS;
import static dev.langchain4j.service.tool.ReturnBehaviorCombinationsTest.Outcome.RETURN_IMMEDIATELY;
import static dev.langchain4j.service.tool.ReturnBehaviorCombinationsTest.ToolStep.err;
import static dev.langchain4j.service.tool.ReturnBehaviorCombinationsTest.ToolStep.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Parameterized verification of the immediate-return/reprocess decision for every interesting combination
 * of {@link ReturnBehavior}s in a single LLM response. Each step is either {@link ToolStep#ok}
 * (executes successfully) or {@link ToolStep#err} (throws). Any error in any tool is expected
 * to force REPROCESS regardless of the other steps' behaviors.
 * <p>
 * The test is the source of truth for the intended semantics — when a row fails, either the
 * implementation needs to change or the row needs to change.
 */
class ReturnBehaviorCombinationsTest {

    interface Assistant {
        Result<String> chat(String message);

        CompletableFuture<Result<String>> chatAsync(String message);

        String chatString(String message);

        CompletableFuture<String> chatStringAsync(String message);

        void chatVoid(String message);
    }

    interface StreamingAssistant {
        TokenStream chat(String message);
    }

    static class Tools {

        @Tool(returnBehavior = TO_LLM)
        public String to_llm_ok() {
            return "to-llm";
        }

        @Tool(returnBehavior = TO_LLM)
        public String to_llm_err() {
            throw new IllegalStateException("boom (to_llm)");
        }

        @Tool(returnBehavior = IMMEDIATE)
        public String immediate_ok() {
            return "immediate";
        }

        @Tool(returnBehavior = IMMEDIATE)
        public String immediate2_ok() {
            return "immediate2";
        }

        @Tool(returnBehavior = IMMEDIATE)
        public int immediateInteger_ok() {
            return 1;
        }

        @Tool(returnBehavior = IMMEDIATE)
        public String immediate_err() {
            throw new IllegalStateException("boom (immediate)");
        }

        @Tool(returnBehavior = IMMEDIATE_IF_LAST)
        public String immediate_if_last_ok() {
            return "immediate-if-last";
        }

        @Tool(returnBehavior = IMMEDIATE_IF_LAST)
        public String immediate_if_last_err() {
            throw new IllegalStateException("boom (immediate_if_last)");
        }

        @Tool(returnBehavior = IMMEDIATE)
        public void immediateVoid_ok() {}

        @Tool(returnBehavior = IMMEDIATE)
        public String immediateNull_ok() {
            System.out.println("**** immediateNull_ok");
            return null;
        }
    }

    /**
     * Future-returning twins of the {@link Tools} methods exercised by {@link #combinations()}. Used to verify
     * that the immediate-return/reprocess decision is identical when tool results arrive asynchronously
     * (on the future's completion thread) rather than synchronously.
     */
    static class AsyncTools {

        @Tool(returnBehavior = TO_LLM)
        public CompletableFuture<String> to_llm_ok() {
            return completedLater("to-llm");
        }

        @Tool(returnBehavior = TO_LLM)
        public CompletableFuture<String> to_llm_err() {
            return failedLater("boom (to_llm)");
        }

        @Tool(returnBehavior = IMMEDIATE)
        public CompletableFuture<String> immediate_ok() {
            return completedLater("immediate");
        }

        @Tool(returnBehavior = IMMEDIATE)
        public CompletableFuture<String> immediate_err() {
            return failedLater("boom (immediate)");
        }

        @Tool(returnBehavior = IMMEDIATE_IF_LAST)
        public CompletableFuture<String> immediate_if_last_ok() {
            return completedLater("immediate-if-last");
        }

        @Tool(returnBehavior = IMMEDIATE_IF_LAST)
        public CompletableFuture<String> immediate_if_last_err() {
            return failedLater("boom (immediate_if_last)");
        }

        private static CompletableFuture<String> completedLater(String value) {
            return CompletableFuture.supplyAsync(
                    () -> value, CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
        }

        private static CompletableFuture<String> failedLater(String message) {
            return CompletableFuture.supplyAsync(
                    () -> {
                        throw new IllegalStateException(message);
                    },
                    CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
        }
    }

    enum Outcome {
        RETURN_IMMEDIATELY,
        REPROCESS
    }

    record ToolStep(ReturnBehavior behavior, boolean errors, Optional<String> toolName) {

        static ToolStep ok(ReturnBehavior behavior) {
            return new ToolStep(behavior, false, Optional.empty());
        }

        static ToolStep err(ReturnBehavior behavior) {
            return new ToolStep(behavior, true, Optional.empty());
        }

        static ToolStep withToolName(ReturnBehavior behavior, String toolName) {
            return new ToolStep(behavior, false, Optional.of(toolName));
        }

        @Override
        public String toString() {
            return errors ? behavior + "(err)" : behavior.name();
        }
    }

    static Stream<Arguments> combinations() {
        return Stream.of(
                // --- TO_LLM ---
                arguments(List.of(ok(TO_LLM)), REPROCESS),
                arguments(List.of(ok(TO_LLM), ok(TO_LLM)), REPROCESS),

                // --- IMMEDIATE / TO_LLM ---
                arguments(List.of(ok(IMMEDIATE)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(IMMEDIATE), ok(IMMEDIATE)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(TO_LLM), ok(IMMEDIATE)), REPROCESS),
                arguments(List.of(ok(IMMEDIATE), ok(TO_LLM)), REPROCESS),

                // --- IMMEDIATE_IF_LAST / TO_LLM ---
                arguments(List.of(ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(IMMEDIATE_IF_LAST), ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(TO_LLM), ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(IMMEDIATE_IF_LAST), ok(TO_LLM)), REPROCESS),

                // --- IMMEDIATE / IMMEDIATE_IF_LAST ---
                arguments(List.of(ok(IMMEDIATE), ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(IMMEDIATE_IF_LAST), ok(IMMEDIATE)), RETURN_IMMEDIATELY),

                // --- IMMEDIATE / IMMEDIATE_IF_LAST / TO_LLM ---
                arguments(List.of(ok(TO_LLM), ok(IMMEDIATE), ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(TO_LLM), ok(IMMEDIATE_IF_LAST), ok(IMMEDIATE)), REPROCESS),
                arguments(List.of(ok(IMMEDIATE), ok(TO_LLM), ok(IMMEDIATE_IF_LAST)), RETURN_IMMEDIATELY),
                arguments(List.of(ok(IMMEDIATE), ok(IMMEDIATE_IF_LAST), ok(TO_LLM)), REPROCESS),
                arguments(List.of(ok(IMMEDIATE_IF_LAST), ok(TO_LLM), ok(IMMEDIATE)), REPROCESS),
                arguments(List.of(ok(IMMEDIATE_IF_LAST), ok(IMMEDIATE), ok(TO_LLM)), REPROCESS),

                // --- ERRORS: any error in any tool => REPROCESS ---

                // single tool errors (the only call in the response errors)
                arguments(List.of(err(TO_LLM)), REPROCESS),
                arguments(List.of(err(IMMEDIATE)), REPROCESS), // would return immediately without error
                arguments(List.of(err(IMMEDIATE_IF_LAST)), REPROCESS), // would return immediately without error

                // two tools, one errors — covers both first-errors and last-errors positions
                arguments(List.of(err(IMMEDIATE), ok(IMMEDIATE)), REPROCESS), // would return immediately without error
                arguments(List.of(ok(IMMEDIATE), err(IMMEDIATE)), REPROCESS), // would return immediately without error
                arguments(
                        List.of(err(TO_LLM), ok(IMMEDIATE_IF_LAST)),
                        REPROCESS), // would return immediately without error
                arguments(
                        List.of(ok(TO_LLM), err(IMMEDIATE_IF_LAST)),
                        REPROCESS), // would return immediately without error (last itself errors)
                arguments(List.of(err(IMMEDIATE_IF_LAST), ok(TO_LLM)), REPROCESS), // already REPROCESS without error
                arguments(
                        List.of(err(IMMEDIATE), ok(IMMEDIATE_IF_LAST)),
                        REPROCESS), // would return immediately without error
                arguments(
                        List.of(ok(IMMEDIATE), err(IMMEDIATE_IF_LAST)),
                        REPROCESS), // would return immediately without error (last itself errors)

                // three tools, error in any position — would-return-immediately mixes
                arguments(List.of(err(TO_LLM), ok(IMMEDIATE), ok(IMMEDIATE_IF_LAST)), REPROCESS),
                arguments(List.of(ok(TO_LLM), err(IMMEDIATE), ok(IMMEDIATE_IF_LAST)), REPROCESS),
                arguments(List.of(ok(TO_LLM), ok(IMMEDIATE), err(IMMEDIATE_IF_LAST)), REPROCESS));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("combinations")
    void should_produce_expected_outcome(List<ToolStep> steps, Outcome expectedOutcome) {

        List<ToolExecutionRequest> toolRequests = toolRequestsFor(steps);

        // First LLM response: the tool calls under test.
        // Second LLM response: a final text answer, consumed only when the loop reprocesses.
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolRequests.toArray(new ToolExecutionRequest[0])), AiMessage.from("final answer"));

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(new Tools())
                .build();

        Result<String> result = assistant.chat("go");

        if (expectedOutcome == RETURN_IMMEDIATELY) {
            assertThat(model.requests())
                    .as("immediate return means a single LLM call (no reprocessing round trip)")
                    .hasSize(1);
            assertThat(result.content())
                    .as("immediate return means no LLM-generated text content")
                    .isNull();
            assertToolResultsAreInMemory(memory, toolRequests);
        } else {
            assertThat(model.requests())
                    .as("REPROCESS means a second LLM call to consume the tool results")
                    .hasSize(2);
            assertThat(result.content())
                    .as("REPROCESS means the second LLM response wins")
                    .isEqualTo("final answer");
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("combinations")
    void should_produce_expected_outcome__async(List<ToolStep> steps, Outcome expectedOutcome) throws Exception {

        List<ToolExecutionRequest> toolRequests = toolRequestsFor(steps);

        // First LLM response: the tool calls under test.
        // Second LLM response: a final text answer, consumed only when the loop reprocesses.
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolRequests.toArray(new ToolExecutionRequest[0])), AiMessage.from("final answer"));

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(new Tools())
                .build();

        if (steps.stream().anyMatch(ToolStep::errors)) {
            // new async default (CompletableFuture mode): a tool execution error fails the invocation
            // instead of being sent to the LLM, so the loop never reprocesses
            assertThatThrownBy(() -> assistant.chatAsync("go").get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(model.requests()).hasSize(1);
            return;
        }

        Result<String> result = assistant.chatAsync("go").get(10, TimeUnit.SECONDS);

        if (expectedOutcome == RETURN_IMMEDIATELY) {
            assertThat(model.requests())
                    .as("immediate return means a single LLM call (no reprocessing round trip)")
                    .hasSize(1);
            assertThat(result.content())
                    .as("immediate return means no LLM-generated text content")
                    .isNull();
            assertToolResultsAreInMemory(memory, toolRequests);
        } else {
            assertThat(model.requests())
                    .as("REPROCESS means a second LLM call to consume the tool results")
                    .hasSize(2);
            assertThat(result.content())
                    .as("REPROCESS means the second LLM response wins")
                    .isEqualTo("final answer");
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("combinations")
    void should_produce_expected_outcome__async_tools(List<ToolStep> steps, Outcome expectedOutcome)
            throws Exception {

        List<ToolExecutionRequest> toolRequests = toolRequestsFor(steps);

        // First LLM response: the tool calls under test.
        // Second LLM response: a final text answer, consumed only when the loop reprocesses.
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolRequests.toArray(new ToolExecutionRequest[0])), AiMessage.from("final answer"));

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        // the tools themselves return CompletableFuture, so the immediate-return/reprocess decision is made
        // when the tool result arrives asynchronously - a different code path than the sync tools above
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(new AsyncTools())
                .executeToolsConcurrently()
                .build();

        if (steps.stream().anyMatch(ToolStep::errors)) {
            // new async default: a tool execution error fails the invocation instead of going to the LLM
            assertThatThrownBy(() -> assistant.chatAsync("go").get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(model.requests()).hasSize(1);
            return;
        }

        Result<String> result = assistant.chatAsync("go").get(10, TimeUnit.SECONDS);

        if (expectedOutcome == RETURN_IMMEDIATELY) {
            assertThat(model.requests())
                    .as("immediate return means a single LLM call (no reprocessing round trip)")
                    .hasSize(1);
            assertThat(result.content())
                    .as("immediate return means no LLM-generated text content")
                    .isNull();
            assertToolResultsAreInMemory(memory, toolRequests);
        } else {
            assertThat(model.requests())
                    .as("REPROCESS means a second LLM call to consume the tool results")
                    .hasSize(2);
            assertThat(result.content())
                    .as("REPROCESS means the second LLM response wins")
                    .isEqualTo("final answer");
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("combinations")
    void should_produce_expected_outcome__streaming(List<ToolStep> steps, Outcome expectedOutcome) throws Exception {

        List<ToolExecutionRequest> toolRequests = toolRequestsFor(steps);

        // First LLM response: the tool calls under test.
        // Second LLM response: a final text answer, consumed only when the loop reprocesses.
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(toolRequests), AiMessage.from("final answer"));

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(new Tools())
                .build();

        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        assistant
                .chat("go")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(future::complete)
                .onError(future::completeExceptionally)
                .start();

        ChatResponse finalResponse = future.get(10, TimeUnit.SECONDS);

        if (expectedOutcome == RETURN_IMMEDIATELY) {
            assertThat(model.requests())
                    .as("immediate return means a single LLM call (no reprocessing round trip)")
                    .hasSize(1);
            assertThat(finalResponse.aiMessage().hasToolExecutionRequests())
                    .as("immediate return means the final response carries the tool calls, not LLM text")
                    .isTrue();
            assertToolResultsAreInMemory(memory, toolRequests);
        } else {
            assertThat(model.requests())
                    .as("REPROCESS means a second LLM call to consume the tool results")
                    .hasSize(2);
            assertThat(finalResponse.aiMessage().text())
                    .as("REPROCESS means the second LLM response wins")
                    .isEqualTo("final answer");
        }
    }

    @Test
    public void testImmediateWithoutResultReturnType() {
        // test single tool execution that returns void
        List<ToolStep> steps = List.of(ToolStep.withToolName(IMMEDIATE, "immediateVoid"));
        testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatVoid("go"));
        testImmediateWithoutResultReturnType(
                steps, assistant -> assertThat(assistant.chatString("go")).isNull());

        // test multiple tool executions all null.  Should be ok.
        steps = List.of(
                ToolStep.withToolName(IMMEDIATE, "immediateVoid"), ToolStep.withToolName(IMMEDIATE, "immediateNull"));
        testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatVoid("go"));
        testImmediateWithoutResultReturnType(
                steps, assistant -> assertThat(assistant.chatString("go")).isNull());

        // test multiple tool executions with only one that has a non-null tool result
        // this should be ok.
        steps = List.of(
                ToolStep.withToolName(IMMEDIATE, "immediateVoid"),
                ToolStep.ok(IMMEDIATE),
                ToolStep.withToolName(IMMEDIATE, "immediateNull"));
        testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatVoid("go"));
        testImmediateWithoutResultReturnType(
                steps, assistant -> assertThat(assistant.chatString("go")).isEqualTo("immediate"));

        steps = List.of(ToolStep.withToolName(IMMEDIATE, "immediate2"), ToolStep.ok(IMMEDIATE));
        // void return types should just return null
        testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatVoid("go"));

        // there's 2 tool executions that have non-null result objects so exception should be thrown
        try {
            testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatString("go"));
        } catch (IllegalConfigurationException ex) {
            // good!
        }

        // tool execution integer result object cannot resolve to String so exception should be thrown
        steps = List.of(ToolStep.withToolName(IMMEDIATE, "immediateInteger"));
        try {
            testImmediateWithoutResultReturnType(steps, assistant -> assistant.chatString("go"));
        } catch (IllegalConfigurationException ex) {
            // good!
        }
    }

    private static MockChatModel ordinaryRoundThenImmediateTool() {
        return MockChatModel.thatResponds(
                AiMessage.from(toolRequestsFor(List.of(ok(TO_LLM)))),
                AiMessage.from(toolRequestsFor(List.of(ok(IMMEDIATE)))));
    }

    @Test
    void should_return_the_value_of_an_immediate_tool_called_after_a_round_of_ordinary_tools() {
        MockChatModel model = ordinaryRoundThenImmediateTool();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new Tools())
                .build();

        assertThat(assistant.chatString("go")).isEqualTo("immediate");

        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void should_return_the_value_of_an_immediate_tool_called_after_a_round_of_ordinary_tools__async()
            throws Exception {
        MockChatModel model = ordinaryRoundThenImmediateTool();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new Tools())
                .build();

        assertThat(assistant.chatStringAsync("go").get(10, TimeUnit.SECONDS)).isEqualTo("immediate");

        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void should_list_the_tool_executions_of_every_round_in_the_result_of_an_immediate_return() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(ordinaryRoundThenImmediateTool())
                .tools(new Tools())
                .build();

        Result<String> result = assistant.chat("go");

        assertThat(result.content()).isNull();
        assertThat(result.toolExecutions())
                .extracting(execution -> execution.request().name())
                .containsExactly("to_llm_ok", "immediate_ok");
    }

    @Test
    void should_fail_when_an_ordinary_tool_is_in_the_response_that_ends_the_loop() {
        // the last tool ends the loop, but the response also has a tool whose result was meant for the LLM
        List<ToolExecutionRequest> toolRequests = toolRequestsFor(List.of(ok(TO_LLM), ok(IMMEDIATE_IF_LAST)));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(toolRequests)))
                .chatMemory(memory)
                .tools(new Tools())
                .build();

        assertThatThrownBy(() -> assistant.chatString("go"))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("AI Service method 'chatString' cannot return the result of a tool with"
                        + " ReturnBehavior.IMMEDIATE/IMMEDIATE_IF_LAST, because the LLM also called 'to_llm_ok': the"
                        + " result of a tool with ReturnBehavior.TO_LLM is meant for the LLM, which was not called"
                        + " again. Use dev.langchain4j.service.Result as your return type.");

        // the tools ran before the failure: the chat memory has their results, so the conversation can go on
        assertToolResultsAreInMemory(memory, toolRequests);
    }

    @Test
    void should_fail_when_an_ordinary_tool_is_in_the_response_that_ends_the_loop__async() {
        List<ToolExecutionRequest> toolRequests = toolRequestsFor(List.of(ok(TO_LLM), ok(IMMEDIATE_IF_LAST)));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(toolRequests)))
                .tools(new Tools())
                .build();

        assertThat(assistant.chatStringAsync("go"))
                .failsWithin(10, TimeUnit.SECONDS)
                .withThrowableThat()
                .havingRootCause()
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .withMessageContaining("because the LLM also called 'to_llm_ok'");
    }

    private void testImmediateWithoutResultReturnType(List<ToolStep> toolSteps, Consumer<Assistant> chat) {
        List<ToolExecutionRequest> toolRequests = toolRequestsFor(toolSteps);
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolRequests));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new Tools())
                .build();
        chat.accept(assistant);
        assertThat(model.requests())
                .as("immediate return means a single LLM call (no reprocessing round trip)")
                .hasSize(1);
    }

    private static MockChatModel createChatModelMock(List<ToolExecutionRequest> toolRequests) {
        MockChatModel model =
                MockChatModel.thatResponds(AiMessage.from(toolRequests.toArray(new ToolExecutionRequest[0])));
        return model;
    }

    private static void assertToolResultsAreInMemory(ChatMemory memory, List<ToolExecutionRequest> toolRequests) {
        List<ChatMessage> messages = memory.messages();
        assertThat(messages).hasSize(2 + toolRequests.size());
        assertThat(messages.subList(2, messages.size()))
                .as("every tool call has its result in memory, in request order")
                .extracting(message -> ((ToolExecutionResultMessage) message).id())
                .containsExactlyElementsOf(
                        toolRequests.stream().map(ToolExecutionRequest::id).toList());
    }

    private static List<ToolExecutionRequest> toolRequestsFor(List<ToolStep> steps) {
        List<ToolExecutionRequest> toolRequests = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            toolRequests.add(ToolExecutionRequest.builder()
                    .id("call-" + i)
                    .name(toolNameFor(steps.get(i)))
                    .arguments("{}")
                    .build());
        }
        return toolRequests;
    }

    private static String toolNameFor(ToolStep step) {
        String prefix = step.toolName().isPresent()
                ? step.toolName.get()
                : switch (step.behavior()) {
                    case TO_LLM -> "to_llm";
                    case IMMEDIATE -> "immediate";
                    case IMMEDIATE_IF_LAST -> "immediate_if_last";
                };
        return prefix + (step.errors() ? "_err" : "_ok");
    }
}
