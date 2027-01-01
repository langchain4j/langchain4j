package dev.langchain4j.model.vertexai.gemini;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.cloud.vertexai.api.Candidate;
import com.google.cloud.vertexai.api.Content;
import com.google.cloud.vertexai.api.FunctionCall;
import com.google.cloud.vertexai.api.GenerateContentResponse;
import com.google.cloud.vertexai.api.Part;
import com.google.cloud.vertexai.generativeai.ResponseHandler;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.output.Response;
import java.util.List;
import org.junit.jupiter.api.Test;

class StreamingChatResponseBuilderTest {

    @Test
    void should_match_synchronous_message_and_survive_chat_memory_roundtrip_for_text_separated_by_tool_calls() {
        // Given a synchronous response with two text parts separated by a function call.
        FunctionCall weatherCall = FunctionCall.newBuilder().setName("weather").build();
        GenerateContentResponse synchronousResponse = response(
                textPart("Let me check"),
                Part.newBuilder().setFunctionCall(weatherCall).build(),
                textPart(" then answer"));

        // And the same content streamed with the first text part split across chunks.
        StreamingChatResponseBuilder builder = new StreamingChatResponseBuilder();

        StreamingChatResponseBuilder.TextAndFunctions firstChunk = builder.append(response(textPart("Let me ")));
        assertThat(firstChunk.text()).isEqualTo("Let me ");
        assertThat(firstChunk.functionCalls()).isEmpty();

        StreamingChatResponseBuilder.TextAndFunctions secondChunk = builder.append(response(
                textPart("check"),
                Part.newBuilder().setFunctionCall(weatherCall).build()));
        assertThat(secondChunk.text()).isEqualTo("check");
        assertThat(secondChunk.functionCalls()).containsExactly(weatherCall);

        StreamingChatResponseBuilder.TextAndFunctions thirdChunk = builder.append(response(textPart(" then answer")));
        assertThat(thirdChunk.text()).isEqualTo(" then answer");
        assertThat(thirdChunk.functionCalls()).isEmpty();

        // When building the final streamed response.
        Response<AiMessage> streamedResponse = builder.build();
        AiMessage expectedMessage =
                FunctionCallHelper.toAiMessage(ResponseHandler.getText(synchronousResponse), List.of(weatherCall));

        // Then it matches the synchronous AiMessage.
        assertThat(streamedResponse.content()).isEqualTo(expectedMessage);
        assertThat(streamedResponse.content().text()).isEqualTo("Let me check then answer");
        assertThat(streamedResponse.content().toolExecutionRequests()).hasSize(1);
        assertThat(streamedResponse.content().toolExecutionRequests().get(0).name())
                .isEqualTo("weather");

        // When saving and reloading the final message from chat memory.
        MessageWindowChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(10);
        chatMemory.add(streamedResponse.content());
        AiMessage reloaded = (AiMessage) chatMemory.messages().get(0);

        // Then the next turn keeps the text and the single tool call.
        assertThat(reloaded).isEqualTo(expectedMessage);
        assertThat(reloaded.text()).isEqualTo("Let me check then answer");
        assertThat(reloaded.toolExecutionRequests()).hasSize(1);
        assertThat(reloaded.toolExecutionRequests().get(0).name()).isEqualTo("weather");

        List<Part> nextTurnParts = PartsMapper.map(reloaded);
        assertThat(nextTurnParts)
                .anyMatch(part -> part.hasText() && part.getText().equals("Let me check then answer"));
        assertThat(nextTurnParts).filteredOn(Part::hasFunctionCall).hasSize(1);
    }

    @Test
    void should_build_text_only_and_tool_only_responses() {
        StreamingChatResponseBuilder textOnly = new StreamingChatResponseBuilder();
        textOnly.append(response(textPart("Hello")));
        Response<AiMessage> textResponse = textOnly.build();
        assertThat(textResponse.content().text()).isEqualTo("Hello");
        assertThat(textResponse.content().toolExecutionRequests()).isEmpty();

        StreamingChatResponseBuilder toolOnly = new StreamingChatResponseBuilder();
        toolOnly.append(response(Part.newBuilder()
                .setFunctionCall(FunctionCall.newBuilder().setName("update").build())
                .build()));
        Response<AiMessage> toolResponse = toolOnly.build();
        assertThat(toolResponse.content().text()).isNull();
        assertThat(toolResponse.content().toolExecutionRequests()).hasSize(1);
        assertThat(toolResponse.content().toolExecutionRequests().get(0).name()).isEqualTo("update");
    }

    private static Part textPart(String text) {
        return Part.newBuilder().setText(text).build();
    }

    private static GenerateContentResponse response(Part... parts) {
        return GenerateContentResponse.newBuilder()
                .addCandidates(Candidate.newBuilder()
                        .setContent(
                                Content.newBuilder().addAllParts(List.of(parts)).build())
                        .build())
                .build();
    }
}
