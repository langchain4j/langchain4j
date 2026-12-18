package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.function.Function.identity;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.internal.Json;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The mark of a suspended round in the chat memory: when a tool call requires approval, the AI Service stores the LLM
 * response with an attribute that holds its {@link ToolApprovalRequest}. The chat memory then ends with that LLM
 * response, whose tool calls have no results yet, until the application resumes the invocation.
 * <p>
 * The mark lets the AI Service tell a suspended round from any other LLM response, fail fast when the application sends
 * a new message instead of resuming, and check that a {@link ToolApprovalResponse} answers the round that is suspended,
 * with the calls as they were decided. The attribute is never sent to the LLM.
 *
 * @since 1.25.0
 */
@Internal
public final class ToolApprovalMarker {

    /**
     * The name of the attribute of the suspended LLM response ({@link AiMessage#attributes()}): the JSON of its
     * {@link ToolApprovalRequest}, a string, so that every chat memory store keeps it as it is.
     */
    public static final String ATTRIBUTE = "langchain4j.toolApprovalRequest";

    private ToolApprovalMarker() {}

    /**
     * Marks an LLM response as the suspended round of {@code toolApprovalRequest}.
     *
     * @return a copy of {@code aiMessage} with the mark
     */
    public static AiMessage mark(AiMessage aiMessage, ToolApprovalRequest toolApprovalRequest) {
        Map<String, Object> attributes = new LinkedHashMap<>(aiMessage.attributes());
        attributes.put(ATTRIBUTE, toolApprovalRequest.toJson());
        return aiMessage.toBuilder().attributes(attributes).build();
    }

    /**
     * The round that is suspended in a conversation: the one of its last message, when that is a marked LLM response.
     *
     * @param messages the messages of the conversation, in order
     * @return the suspended round, or empty when the conversation does not end with a suspended round
     * @throws IllegalArgumentException if the mark cannot be read
     */
    public static Optional<ToolApprovalRequest> suspendedRound(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Optional.empty();
        }
        return suspendedRound(messages.get(messages.size() - 1));
    }

    /**
     * The round a message suspends, when it is a marked LLM response.
     *
     * @return the suspended round, or empty when the message is not a marked LLM response
     * @throws IllegalArgumentException if the mark cannot be read
     */
    static Optional<ToolApprovalRequest> suspendedRound(ChatMessage message) {
        if (message instanceof AiMessage aiMessage && aiMessage.attributes().get(ATTRIBUTE) instanceof String json) {
            return Optional.of(ToolApprovalRequest.fromJson(json));
        }
        return Optional.empty();
    }

    /**
     * The messages of a conversation that ends with a suspended round, with the mark taken off that round. A resume stores
     * them before any call of the round runs, so that the round can be resumed only once: a second resume, also after
     * a failure, a cancellation or a crash while the calls run, finds nothing to resume, and no call runs twice. This
     * holds within one JVM; with several instances of an application, resume one conversation on one instance at a
     * time.
     *
     * @param messages the messages of the conversation, in order, ending with the suspended round
     * @return a copy of the messages, the last one without the mark
     */
    public static List<ChatMessage> withoutMark(List<ChatMessage> messages) {
        List<ChatMessage> result = new ArrayList<>(messages);
        AiMessage suspended = (AiMessage) result.get(result.size() - 1);
        Map<String, Object> attributes = new LinkedHashMap<>(suspended.attributes());
        attributes.remove(ATTRIBUTE);
        result.set(result.size() - 1, suspended.toBuilder().attributes(attributes).build());
        return result;
    }

    /**
     * Fails when tool calls of the conversation wait for approval: a new message cannot be sent before the suspended
     * invocation is resumed.
     *
     * @throws ToolApprovalStateException if the conversation ends with a suspended round, or with a mark that cannot be
     *                                    read
     */
    public static void ensureNoSuspendedRound(List<ChatMessage> messages, Object memoryId) {
        readableSuspendedRound(messages, memoryId).ifPresent(suspended -> {
            throw new ToolApprovalStateException(
                    Kind.CALLS_WAIT_FOR_APPROVAL,
                    ("%s tool call(s) of the conversation '%s' wait for approval. Resume the suspended invocation with"
                                    + " the AI Service method that takes a ToolApprovalResponse before sending a new"
                                    + " message; to drop the suspension, resume it with ToolApprovalRequest.rejectAll(...)."
                                    + " The suspended calls are in toolApprovalRequest() of this exception")
                            .formatted(suspended.pendingToolCalls().size(), memoryId),
                    suspended);
        });
    }

    /**
     * The suspended LLM response of a conversation, after checking that the conversation ends with a suspended round,
     * that {@code response} answers exactly that round, and that the suspended calls are the calls of that LLM
     * response.
     *
     * @throws ToolApprovalStateException if there is nothing to resume, if the response answers another round, or if
     *                                    the suspended round cannot be read or does not match its LLM response
     */
    public static AiMessage suspendedReplyAnsweredBy(
            ToolApprovalResponse response, List<ChatMessage> messages, Object memoryId) {
        ToolApprovalRequest suspended = readableSuspendedRound(messages, memoryId)
                .orElseThrow(() -> new ToolApprovalStateException(
                        Kind.NOTHING_TO_RESUME,
                        ("Nothing to resume in the conversation '%s': it"
                                + " does not end with tool calls that wait for approval (it may have been resumed"
                                + " already, or the resume uses another memory id than the suspended invocation)")
                                .formatted(memoryId),
                        null));
        if (!suspended.equals(response.toolApprovalRequest())) {
            throw new ToolApprovalStateException(
                    Kind.RESPONSE_DOES_NOT_MATCH,
                    ("The ToolApprovalResponse does not answer the tool calls that wait for approval in the"
                                    + " conversation '%s': resume with the ToolApprovalRequest of the suspended"
                                    + " invocation, unchanged. The suspended calls are in toolApprovalRequest() of this"
                                    + " exception")
                            .formatted(memoryId),
                    suspended);
        }
        AiMessage reply = (AiMessage) messages.get(messages.size() - 1);
        List<ToolExecutionRequest> calls = reply.toolExecutionRequests();
        List<ToolCallWithStatus> pendingCalls = suspended.toolCalls();
        boolean matches = calls.size() == pendingCalls.size();
        for (int i = 0; matches && i < calls.size(); i++) {
            ToolExecutionRequest pending = pendingCalls.get(i).toolExecutionRequest();
            matches = Objects.equals(calls.get(i).name(), pending.name())
                    && Objects.equals(calls.get(i).id(), pending.id());
        }
        if (!matches) {
            throw new ToolApprovalStateException(
                    Kind.CHAT_MEMORY_CHANGED,
                    ("The tool calls that wait for approval in the conversation '%s' are not the calls of the"
                                    + " suspended LLM response: the chat memory was changed")
                            .formatted(memoryId),
                    null);
        }
        return reply;
    }

    /**
     * The identity of a tool's source that a suspension keeps for each call, so that a resume runs a call only with a tool
     * from the same source: the method of a local tool, the keys of the MCP servers of an MCP tool, and only the kind
     * of the source for a programmatic tool and for kinds of sources an application defines.
     */
    static @Nullable String toolSourceId(@Nullable ToolSource source) {
        if (source == null) {
            return null;
        }
        if (source instanceof ToolSource.Local local) {
            return "local:" + local.declaringClassName() + "#" + local.methodName() + "("
                    + String.join(",", local.parameterTypeNames()) + ")";
        }
        if (source instanceof ToolSource.Mcp mcp) {
            return "mcp:" + Json.toJson(new ArrayList<>(new TreeSet<>(mcp.serverKeys())));
        }
        if (source instanceof ToolSource.Programmatic) {
            return "programmatic";
        }
        return "other:" + source.getClass().getName();
    }

    /**
     * The identity a suspension keeps for a call of a tool that did not exist when the invocation was suspended: such a call never
     * runs with a tool that appeared since.
     */
    static final String NO_TOOL = "none";

    /**
     * The identity of the source of the call's tool when the invocation was suspended, or {@code null} when not known.
     */
    static @Nullable String toolSourceOf(ToolCallWithStatus call) {
        return call instanceof PendingToolCall pending
                ? pending.toolSource()
                : ((DecidedToolCall) call).toolSource();
    }

    private static final String NOT_COMPLETED_RESULT_TEXT =
            "The call was not completed: the invocation failed or was cancelled";

    /**
     * Stores a result for each call of a resumed LLM response that has none, after a resume that failed once the
     * suspension was taken off ({@link #withoutMark(List)}): the LLM gets a text saying that the call was not
     * completed, so that the conversation can go on. Nothing is stored when every call has a result, or when the chat
     * memory does not end with the LLM response and its results (for example when the conversation went on, or the LLM
     * response was evicted). A failure to store them is added as suppressed to {@code failure}.
     *
     * @param chatMemory   the chat memory of the resumed invocation
     * @param resumedReply the LLM response whose round was resumed
     * @param failure      the failure of the resume
     */
    public static void storeMissingResults(ChatMemory chatMemory, AiMessage resumedReply, Throwable failure) {
        try {
            List<ChatMessage> missing = missingResults(chatMemory.messages(), resumedReply);
            if (!missing.isEmpty()) {
                chatMemory.add(missing);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Writes missing results synchronously for an undelivered suspension that was canceled,
     * or for a resume that failed or was canceled after its mark was removed.
     * Nothing is written unless the suspended message is still last in memory, apart from any
     * results already stored for it.
     * This method never throws. Any failure, including an {@link Error}, fails the returned future.
     *
     * @since 1.26.0
     */
    @Internal
    public static CompletableFuture<Void> storeMissingResultsWithoutThrowing(
            ChatMemory memory, AiMessage suspendedReply) {
        // Repeat the write from storeMissingResults(ChatMemory, AiMessage, Throwable) to leave the
        // legacy method and its suppression of write failures unchanged.
        return failOnThrow(() -> {
            var missing = missingResults(memory.messages(), suspendedReply);
            if (!missing.isEmpty()) {
                memory.add(missing);
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * Non-blocking counterpart of {@link #storeMissingResults(ChatMemory, AiMessage, Throwable)}: nothing is thrown,
     * a failure fails the returned future.
     */
    public static CompletableFuture<Void> storeMissingResultsAsync(ChatMemory chatMemory, AiMessage resumedReply) {
        return failOnThrow(() -> chatMemory.messagesAsync().thenCompose(messages -> {
            List<ChatMessage> missing = missingResults(messages, resumedReply);
            return missing.isEmpty() ? CompletableFuture.completedFuture(null) : chatMemory.addAsync(missing);
        }));
    }

    /**
     * Returns {@code resume}, but when it fails (also when it is cancelled), it fails only once the results of the
     * calls of {@code resumedReply} that have none are stored (see
     * {@link #storeMissingResults(ChatMemory, AiMessage, Throwable)}).
     * Do not wrap {@code ToolService.resumeInferenceAndToolsLoopAsync} in this helper.
     * The runner stores missing results after reporting cancellation, so this helper could duplicate them.
     */
    public static <T> CompletableFuture<T> storeMissingResultsOnFailure(
            ChatMemory chatMemory, AiMessage resumedReply, CompletableFuture<T> resume) {
        return resume.handle((value, error) -> {
                    if (error == null) {
                        return CompletableFuture.completedFuture(value);
                    }
                    Throwable cause = unwrapCompletionException(error);
                    return storeMissingResultsAsync(chatMemory, resumedReply)
                            .handle((ignored, storeError) -> {
                                if (storeError != null) {
                                    cause.addSuppressed(unwrapCompletionException(storeError));
                                }
                                return CompletableFuture.<T>failedFuture(cause);
                            })
                            .thenCompose(identity());
                })
                .thenCompose(identity());
    }

    /**
     * The results to store for the calls of {@code resumedReply} that have none, when {@code messages} end with that
     * LLM response and its results. Returns an empty list otherwise.
     *
     * @since 1.26.0
     */
    @Internal
    public static List<ChatMessage> missingResults(List<ChatMessage> messages, AiMessage resumedReply) {
        List<ToolExecutionRequest> calls = resumedReply.toolExecutionRequests();
        int reply = messages.size() - 1;
        while (reply >= 0 && messages.get(reply) instanceof ToolExecutionResultMessage) {
            reply--;
        }
        if (reply < 0
                || !(messages.get(reply) instanceof AiMessage aiMessage)
                || !aiMessage.hasToolExecutionRequests()
                || !aiMessage.toolExecutionRequests().equals(calls)) {
            return List.of();
        }
        List<ToolExecutionRequest> unanswered = new ArrayList<>(calls);
        for (ChatMessage message : messages.subList(reply + 1, messages.size())) {
            ToolExecutionResultMessage result = (ToolExecutionResultMessage) message;
            for (Iterator<ToolExecutionRequest> call = unanswered.iterator(); call.hasNext(); ) {
                if (answers(result, call.next())) {
                    call.remove();
                    break;
                }
            }
        }
        List<ChatMessage> missing = new ArrayList<>();
        for (ToolExecutionRequest call : unanswered) {
            missing.add(ToolExecutionResultMessage.from(call, NOT_COMPLETED_RESULT_TEXT));
        }
        return missing;
    }

    private static boolean answers(ToolExecutionResultMessage result, ToolExecutionRequest call) {
        return Objects.equals(result.id(), call.id())
                && (call.id() != null || Objects.equals(result.toolName(), call.name()));
    }

    private static Optional<ToolApprovalRequest> readableSuspendedRound(List<ChatMessage> messages, Object memoryId) {
        try {
            return suspendedRound(messages);
        } catch (IllegalArgumentException e) {
            ToolApprovalStateException failure = new ToolApprovalStateException(
                    Kind.SUSPENSION_UNREADABLE,
                    ("The conversation '%s' ends with tool"
                            + " calls that wait for approval, but they cannot be read, for example because another"
                            + " version of LangChain4j wrote them: %s. To go on with the conversation, remove its last"
                            + " message from the chat memory, or clear the chat memory")
                            .formatted(memoryId, e.getMessage()),
                    null);
            failure.initCause(e);
            throw failure;
        }
    }
}
