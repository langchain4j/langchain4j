package dev.langchain4j.agentic.checkpoints;

import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpointStore;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What the integration tests of the checkpoints share: reading the executions of a monitor and the history of a
 * scope, a listener recording the requests of a model, and a store that stops as a crashed JVM does.
 */
final class CheckpointITSupport {

    private CheckpointITSupport() {}

    /** The names of the agents invoked in an execution, the root agent first. */
    static List<String> agentsOf(MonitoredExecution execution) {
        List<String> names = new ArrayList<>();
        collect(execution.topLevelInvocations(), names);
        return names;
    }

    private static void collect(AgentInvocation invocation, List<String> names) {
        names.add(invocation.agent().name());
        invocation.nestedInvocations().forEach(nested -> collect(nested, names));
    }

    /** The tokens consumed by all the agents of an execution. */
    static int tokensOf(MonitoredExecution execution) {
        return tokensOf(execution.topLevelInvocations());
    }

    private static int tokensOf(AgentInvocation invocation) {
        return invocation.totalTokenCount()
                + invocation.nestedInvocations().stream()
                        .mapToInt(CheckpointITSupport::tokensOf)
                        .sum();
    }

    /** The last checkpoint taken after the agent with the given name completed. */
    static AgenticScopeCheckpoint checkpointAfter(AgenticScope scope, String agentName) {
        return scope.checkpoints().stream()
                .filter(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED
                        && agentName.equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow();
    }

    static AgenticScopeCheckpoint last(AgenticScope scope, Event event) {
        return scope.checkpoints().stream()
                .filter(checkpoint -> checkpoint.event() == event)
                .findFirst()
                .orElseThrow();
    }

    /** The checkpoint that ended the call before the last one. */
    static AgenticScopeCheckpoint endOfThePreviousCall(AgenticScope scope) {
        return scope.checkpoints().stream()
                .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                .skip(1)
                .findFirst()
                .orElseThrow();
    }

    static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event()
                        + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    /** The messages of a request, without the system message, as one text. */
    static String conversationOf(ChatRequest request) {
        StringBuilder conversation = new StringBuilder();
        for (ChatMessage message : request.messages()) {
            if (message instanceof UserMessage userMessage) {
                conversation.append("USER: ").append(userMessage.singleText()).append('\n');
            } else if (message instanceof AiMessage aiMessage) {
                conversation.append("AI: ").append(aiMessage.text()).append('\n');
            } else if (!(message instanceof SystemMessage)) {
                conversation.append(message).append('\n');
            }
        }
        return conversation.toString();
    }

    /** A listener of a model that records the requests the model is sent. */
    static final class RecordedRequests implements ChatModelListener {

        private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public void onRequest(ChatModelRequestContext requestContext) {
            requests.add(requestContext.chatRequest());
        }

        List<ChatRequest> requests() {
            return requests;
        }
    }

    /**
     * A store that stops as the JVM of the agentic system would if it crashed: once the checkpoint that makes it
     * crash is saved it throws, and it ignores everything that the failing call still writes. What survives the
     * crash is in {@link #survivor()}.
     */
    static final class CrashingStore implements AgenticScopeCheckpointStore {

        /** Tells, from a checkpoint and the ones saved before it, whether the JVM crashes right after it. */
        interface Crash {
            boolean after(AgenticScopeCheckpoint checkpoint, List<AgenticScopeCheckpoint> previous);
        }

        private final InMemoryAgenticScopeStore survivor = new InMemoryAgenticScopeStore();
        private final Crash crash;
        private volatile boolean crashed;

        CrashingStore(Crash crash) {
            this.crash = crash;
        }

        /** The store as a new JVM finds it. */
        InMemoryAgenticScopeStore survivor() {
            return survivor;
        }

        boolean crashed() {
            return crashed;
        }

        @Override
        public synchronized void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            if (crashed) {
                return;
            }
            List<AgenticScopeCheckpoint> previous = survivor.checkpoints(key);
            survivor.saveCheckpoint(key, checkpoint, agenticScope);
            if (crash.after(checkpoint, previous)) {
                crashed = true;
                throw new Error("simulated crash after the checkpoint " + checkpoint.id() + " " + checkpoint.event()
                        + " " + checkpoint.agentName());
            }
        }

        @Override
        public List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key) {
            return survivor.checkpoints(key);
        }

        @Override
        public Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId) {
            return survivor.loadCheckpoint(key, checkpointId);
        }

        @Override
        public synchronized boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            return !crashed && survivor.save(key, agenticScope);
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return survivor.load(key);
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return !crashed && survivor.delete(key);
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return survivor.getAllKeys();
        }
    }
}
