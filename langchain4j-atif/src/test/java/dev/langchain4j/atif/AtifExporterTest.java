package dev.langchain4j.atif;

import static dev.langchain4j.atif.AtifExporter.Capture.TEXT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceCancelledEvent;
import dev.langchain4j.observability.api.event.AiServiceInvocationSummaryEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceInvocationSummaryListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AtifExporterTest {
    private static final JsonMapper JSON = new JsonMapper();

    interface Assistant {
        String chat(String message);
    }

    static class Tools {
        @Tool
        public String lookup(@P(name = "city") String city) {
            return city + " weather";
        }
    }

    private static ToolExecutionRequest call(String id, String city) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("lookup")
                .arguments("{\"city\":\"" + city + "\"}")
                .build();
    }

    private static ChatResponse response(AiMessage message, TokenUsage usage) {
        return ChatResponse.builder()
                .aiMessage(message)
                .modelName("local-fixture")
                .tokenUsage(usage)
                .build();
    }

    private static AiServiceInvocationSummaryEvent run(String first, String second) {
        var captured = new AtomicReference<AiServiceInvocationSummaryEvent>();
        var model = new ChatModel() {
            int turns;

            @Override
            public ChatResponse doChat(ChatRequest request) {
                if (turns++ == 0) {
                    return response(AiMessage.from(call(first, "Paris"), call(second, "上海")), new TokenUsage(8, 4));
                }
                return response(AiMessage.from("All done"), new TokenUsage(16, 3));
            }
        };
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new Tools())
                .registerListener((AiServiceInvocationSummaryListener) captured::set)
                .build();
        assertThat(assistant.chat("Compare the two cities")).isEqualTo("All done");
        return captured.get();
    }

    private static AtifExporter exporter() {
        return new AtifExporter("assistant", "1", TEXT, ignored -> {});
    }

    @Test
    void exports_a_real_service_invocation_with_two_calls_to_the_same_tool() throws Exception {
        var trajectory = exporter().export(run("a", "b"));
        var doc = JSON.readTree(trajectory.json());
        assertThat(doc.get("trajectory_id").asText())
                .isEqualTo(trajectory.invocationId().toString());
        assertThat(doc.get("steps")).hasSize(3);
        assertThat(doc.at("/steps/0/message").asText()).isEqualTo("Compare the two cities");
        assertThat(doc.at("/steps/1/tool_calls/1/arguments/city").asText()).isEqualTo("上海");
        assertThat(doc.at("/steps/1/observation/results/0/source_call_id").asText())
                .isEqualTo("a");
        assertThat(doc.at("/steps/1/observation/results/1/source_call_id").asText())
                .isEqualTo("b");
        assertThat(doc.at("/steps/1/observation/results/1/content").asText()).isEqualTo("上海 weather");
        assertThat(doc.at("/steps/2/message").asText()).isEqualTo("All done");
        assertThat(doc.at("/final_metrics/total_prompt_tokens").asInt()).isEqualTo(24);
        assertThat(doc.at("/final_metrics/total_completion_tokens").asInt()).isEqualTo(7);
    }

    @Test
    void keeps_idless_calls_distinct_and_correlated() throws Exception {
        JsonNode turn = JSON.readTree(exporter().export(run(null, null)).json()).at("/steps/1");
        var first = turn.at("/tool_calls/0/tool_call_id");
        var second = turn.at("/tool_calls/1/tool_call_id");
        assertThat(first.asText()).isNotBlank().isNotEqualTo(second.asText());
        assertThat(turn.at("/observation/results/0/source_call_id")).isEqualTo(first);
        assertThat(turn.at("/observation/results/1/source_call_id")).isEqualTo(second);
    }

    @Test
    void defaults_to_metadata_only() {
        var trace = new AtifExporter("assistant", "1", ignored -> {}).export(run("a", "b"));
        assertThat(trace.json())
                .contains("lookup", "local-fixture")
                .doesNotContain("Compare", "Paris", "上海", "weather", "All done");
    }

    @Test
    void writes_utf8_without_dumping_payloads_in_logs(@TempDir Path dir) throws Exception {
        var trace = exporter().export(run("a", "b"));
        var stream = new ByteArrayOutputStream();
        trace.writeTo(stream);
        assertThat(stream.toString(StandardCharsets.UTF_8)).isEqualTo(trace.json());
        var file = dir.resolve("trajectory.json");
        trace.writeTo(file);
        assertThat(Files.readString(file)).isEqualTo(trace.json());
        assertThat(trace.toString()).doesNotContain("Paris");
    }

    @Test
    void model_errors_are_reported_without_exporting_exception_text() throws Exception {
        var captured = new AtomicReference<AtifTrajectory>();
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest request) {
                        throw new IllegalStateException("sensitive failure");
                    }
                })
                .registerListener(new AtifExporter("assistant", "1", TEXT, captured::set))
                .build();
        assertThatThrownBy(() -> assistant.chat("hello")).isInstanceOf(IllegalStateException.class);
        var json = captured.get().json();
        assertThat(json).doesNotContain("sensitive failure");
        assertThat(JSON.readTree(json).at("/extra/status").asText()).isEqualTo("error");
    }

    @Test
    void one_listener_can_handle_concurrent_invocations_without_mixing_steps() throws Exception {
        var traces = new ConcurrentLinkedQueue<AtifTrajectory>();
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest request) {
                        return response(AiMessage.from("ok"), null);
                    }
                })
                .registerListener(new AtifExporter("assistant", "1", TEXT, traces::add))
                .build();
        IntStream.range(0, 24).parallel().forEach(i -> assistant.chat("prompt-" + i));
        var prompts = new ArrayList<String>();
        for (var trace : traces) {
            prompts.add(JSON.readTree(trace.json()).at("/steps/0/message").asText());
        }
        assertThat(prompts)
                .containsExactlyInAnyOrderElementsOf(
                        IntStream.range(0, 24).mapToObj(i -> "prompt-" + i).toList());
        assertThat(traces).hasSize(24).extracting(AtifTrajectory::invocationId).doesNotHaveDuplicates();
        assertThat(traces).allSatisfy(t -> assertThat(t.json()).doesNotContain("total_prompt_tokens"));
    }

    @Test
    void reversed_results_still_reference_the_right_call_and_nested_events_are_not_counted_twice() throws Exception {
        var summary = run("first", "second");
        var events = new ArrayList<>(summary.events());
        var tools = events.stream().filter(ToolExecutedEvent.class::isInstance).toList();
        Collections.swap(events, events.indexOf(tools.get(0)), events.indexOf(tools.get(1)));
        events.add(1, run("first", "second"));
        var trace = exporter().export(summary.toBuilder().events(events).build());
        var doc = JSON.readTree(trace.json());
        assertThat(doc.get("steps")).hasSize(3);
        assertThat(doc.at("/final_metrics/total_prompt_tokens").asInt()).isEqualTo(24);
        assertThat(doc.at("/steps/1/observation/results/0/source_call_id").asText())
                .isEqualTo("second");
        assertThat(doc.at("/steps/1/observation/results/0/content").asText()).isEqualTo("上海 weather");
    }

    interface StreamingAssistant {
        TokenStream chat(String message);
    }

    @Test
    void streams_are_recorded_once_per_response_instead_of_once_per_chunk() throws Exception {
        var sink = new CompletableFuture<AtifTrajectory>();
        var assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(new StreamingChatModel() {
                    @Override
                    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                        handler.onPartialResponse("one");
                        handler.onPartialResponse(" two");
                        handler.onCompleteResponse(response(AiMessage.from("one two"), new TokenUsage(5, 2)));
                    }
                })
                .registerListener(new AtifExporter("assistant", "1", TEXT, sink::complete))
                .build();
        assistant
                .chat("count")
                .onPartialResponse(chunk -> {})
                .onCompleteResponse(reply -> {})
                .onError(sink::completeExceptionally)
                .start();
        var doc = JSON.readTree(sink.get(5, TimeUnit.SECONDS).json());
        assertThat(doc.get("steps")).hasSize(2);
        assertThat(doc.at("/steps/1/message").asText()).isEqualTo("one two");
        assertThat(doc.at("/final_metrics/total_completion_tokens").asInt()).isEqualTo(2);
    }

    @Test
    void cancelled_invocations_keep_the_initial_message_and_omit_unknown_metrics() throws Exception {
        var summary = run("a", "b");
        var cancel = AiServiceCancelledEvent.builder()
                .invocationContext(summary.invocationContext())
                .build();
        var partial = summary.toBuilder()
                .events(List.of(summary.events().get(0), cancel))
                .build();
        var json = JSON.readTree(exporter().export(partial).json());
        assertThat(json.at("/extra/status").asText()).isEqualTo("cancelled");
        assertThat(json.get("steps")).hasSize(1);
        assertThat(json.at("/final_metrics/total_prompt_tokens").isMissingNode())
                .isTrue();
    }

    @Test
    void preserves_exact_numeric_arguments_and_flags_invalid_json_without_leaking_the_raw_input() throws Exception {
        var summary = run("a", "b");
        var turn = summary.events().stream()
                .filter(AiServiceResponseReceivedEvent.class::isInstance)
                .map(AiServiceResponseReceivedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        var exact = ToolExecutionRequest.builder()
                .id("a")
                .name("pay")
                .arguments("{\"price\":0.10000000000000001}")
                .build();
        var invalid = ToolExecutionRequest.builder()
                .id("a")
                .name("pay")
                .arguments("{\"secret\":")
                .build();
        var changed = turn.toBuilder()
                .response(response(AiMessage.from(exact, invalid), null))
                .build();
        var json = exporter()
                .export(summary.toBuilder().events(List.of(changed)).build())
                .json();
        assertThat(json).contains("0.10000000000000001").doesNotContain("secret");
        var calls = JSON.readTree(json).at("/steps/0/tool_calls");
        assertThat(calls.at("/0/tool_call_id").asText())
                .isNotEqualTo(calls.at("/1/tool_call_id").asText());
        assertThat(calls.at("/1/arguments").isObject()).isTrue();
        assertThat(calls.at("/1/extra/invalid_arguments").asBoolean()).isTrue();
    }
}
