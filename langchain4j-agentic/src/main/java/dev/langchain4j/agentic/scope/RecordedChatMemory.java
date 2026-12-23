package dev.langchain4j.agentic.scope;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.Internal;
import dev.langchain4j.data.message.ChatMessage;
import java.util.List;

/**
 * The messages that the chat memory of an agent held when its last invocation completed, as an {@link AgenticScope}
 * with a history records them, so that they are saved with each of its checkpoints: a rollback writes them back to
 * that chat memory, and a fork writes them to the chat memory of the new scope, if the agent keeps one under its
 * memory id.
 * <p>
 * A chat memory that the agent keeps under the memory id of the scope, which is the one of every agent given its
 * memory id by the agentic system, is recorded without an id: it is found again through the scope, see
 * {@link #chatMemoryIdIn(AgenticScope)}. The copy of that id saved with the record could come back from a store as
 * another object, like an integer for a long, and name another chat memory.
 *
 * @param chatMemoryId the id that the invocation used for its chat memory when it is not the memory id of the scope,
 *        as for an agent that an integration gives an id of its own, otherwise {@code null}
 * @param messages the messages of that chat memory, without the attributes that a saved scope could not give back
 * @param order the position of this record among the ones of its scope, from the first that was made to the last
 */
@Internal
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RecordedChatMemory(
        @JsonProperty("chatMemoryId") Object chatMemoryId,
        @JsonProperty("messages") List<ChatMessage> messages,
        @JsonProperty("order") long order) {

    /**
     * @return the id of this chat memory for the given scope, which holds this record
     */
    public Object chatMemoryIdIn(AgenticScope agenticScope) {
        return chatMemoryId != null ? chatMemoryId : agenticScope.memoryId();
    }
}
