package dev.langchain4j.atif;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceCancelledEvent;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.event.AiServiceInvocationSummaryEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceInvocationSummaryListener;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Exports one ATIF v1.8 trajectory per AI Service invocation, including failed and cancelled calls.
 * Nested invocation summaries are separate traces and never contribute to the parent's totals.
 * The sink runs on the notifying thread and must support concurrent calls.
 */
public final class AtifExporter implements AiServiceInvocationSummaryListener {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** Metadata includes model and tool names, IDs and token counts. TEXT also exports sensitive content. */
    public enum Capture {
        METADATA,
        TEXT
    }

    private final String agent;
    private final String version;
    private final Capture capture;
    private final Consumer<AtifTrajectory> sink;

    public AtifExporter(String agent, String version, Consumer<AtifTrajectory> sink) {
        this(agent, version, Capture.METADATA, sink);
    }

    public AtifExporter(String agent, String version, Capture capture, Consumer<AtifTrajectory> sink) {
        this.agent = Objects.requireNonNull(agent);
        this.version = Objects.requireNonNull(version);
        this.capture = Objects.requireNonNull(capture);
        this.sink = Objects.requireNonNull(sink);
    }

    @Override
    public void onEvent(AiServiceInvocationSummaryEvent summary) {
        sink.accept(export(summary));
    }

    /** Convert an already collected summary without invoking the sink. */
    public AtifTrajectory export(AiServiceInvocationSummaryEvent summary) {
        var id = summary.invocationContext().invocationId();
        var doc = JSON.createObjectNode();
        doc.put("schema_version", "ATIF-v1.8").put("trajectory_id", id.toString());
        doc.putObject("agent").put("name", agent).put("version", version);
        var run = new Run(doc.putArray("steps"));
        String status = "completed";
        for (var event : summary.events()) {
            if (event instanceof AiServiceStartedEvent start) {
                start.systemMessage().ifPresent(system -> run.step("system", system.text()));
                run.step("user", text(start.userMessage().contents()));
            } else if (event instanceof AiServiceResponseReceivedEvent response) {
                run.turn(response.response());
            } else if (event instanceof ToolExecutedEvent tool) {
                run.observe(tool);
            } else if (event instanceof AiServiceErrorEvent) {
                status = "error";
            } else if (event instanceof AiServiceCancelledEvent) {
                status = "cancelled";
            }
        }
        run.totals(doc.putObject("final_metrics"));
        doc.putObject("extra").put("status", status).put("capture", capture.name());
        return new AtifTrajectory(id, doc.toString());
    }

    private String text(List<Content> contents) {
        if (capture == Capture.METADATA) {
            return "";
        }
        return contents.stream()
                .map(content -> content instanceof TextContent t ? t.text() : "[non-text content]")
                .collect(Collectors.joining("\n"));
    }

    private final class Run {
        private final ArrayNode steps;
        private final Set<String> ids = new HashSet<>();
        // Providers can omit IDs. Only match those calls by name in their declared order.
        private final Map<CallKey, ArrayDeque<String>> pending = new HashMap<>();
        private ObjectNode current;
        private ArrayNode results;
        private long input;
        private long output;
        private boolean inputKnown = true;
        private boolean outputKnown = true;
        private int turns;

        private Run(ArrayNode steps) {
            this.steps = steps;
        }

        private ObjectNode step(String source, String message) {
            return steps.addObject()
                    .put("step_id", steps.size())
                    .put("source", source)
                    .put("message", capture == Capture.TEXT && message != null ? message : "");
        }

        private void turn(ChatResponse response) {
            pending.clear();
            results = null;
            turns++;
            var ai = response.aiMessage();
            current = step("agent", ai.text());
            if (response.modelName() != null) {
                current.put("model_name", response.modelName());
            }
            metrics(response.tokenUsage());
            if (ai.hasToolExecutionRequests()) {
                var calls = current.putArray("tool_calls");
                for (var request : ai.toolExecutionRequests()) {
                    call(calls, request);
                }
            }
        }

        private void call(ArrayNode calls, ToolExecutionRequest request) {
            String id = request.id();
            if (id == null || id.isBlank() || !ids.add(id)) {
                id = "call-" + steps.size() + "-" + (calls.size() + 1);
                while (!ids.add(id)) {
                    id += "-";
                }
            }
            pending.computeIfAbsent(CallKey.of(request), ignored -> new ArrayDeque<>())
                    .add(id);
            var call = calls.addObject().put("tool_call_id", id).put("function_name", request.name());
            call.putObject("arguments");
            String raw = request.arguments();
            if (capture == Capture.TEXT && raw != null && !raw.isBlank()) {
                try {
                    JsonNode args = JSON.readTree(raw);
                    if (args.isObject()) {
                        call.set("arguments", args);
                        return;
                    }
                } catch (JsonProcessingException ignored) {
                    // Preserve the trace even when the model returned malformed tool arguments.
                }
                call.putObject("extra").put("invalid_arguments", true);
            }
        }

        private void observe(ToolExecutedEvent tool) {
            var queue = pending.get(CallKey.of(tool.request()));
            if (queue == null || queue.isEmpty()) {
                return;
            }
            if (results == null) {
                results = current.putObject("observation").putArray("results");
            }
            var result = results.addObject().put("source_call_id", queue.remove());
            if (capture == Capture.TEXT) {
                result.put("content", text(tool.resultContents()));
            }
            try {
                if (tool.isError()) {
                    result.putObject("extra").put("is_error", true);
                }
            } catch (UnsupportedOperationException ignored) {
                // Older integrations may not report an outcome.
            }
        }

        private void metrics(TokenUsage usage) {
            Integer in = usage == null ? null : usage.inputTokenCount();
            Integer out = usage == null ? null : usage.outputTokenCount();
            inputKnown &= in != null;
            outputKnown &= out != null;
            if (in == null && out == null) {
                return;
            }
            var metrics = current.putObject("metrics");
            if (in != null) {
                input += in;
                metrics.put("prompt_tokens", in);
            }
            if (out != null) {
                output += out;
                metrics.put("completion_tokens", out);
            }
        }

        private void totals(ObjectNode metrics) {
            metrics.put("total_steps", steps.size());
            if (turns > 0 && inputKnown) {
                metrics.put("total_prompt_tokens", input);
            }
            if (turns > 0 && outputKnown) {
                metrics.put("total_completion_tokens", output);
            }
        }
    }

    private record CallKey(String id, String name) {
        static CallKey of(ToolExecutionRequest request) {
            String id = request.id();
            return new CallKey(id == null || id.isBlank() ? null : id, request.name());
        }
    }
}
