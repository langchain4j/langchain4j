package dev.langchain4j.agentic.micrometer;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.micrometer.MicrometerMetricsAgentListenerTest.Writer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.test.mock.MockChatModel;
import io.micrometer.registry.otlp.OtlpConfig;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class MicrometerMetricsAgentListenerOtlpTest {

    static final long TOOL_MILLIS = 250;

    public static class SlowFacts {

        @Tool
        public String lookup() throws InterruptedException {
            Thread.sleep(TOOL_MILLIS);
            return "facts";
        }
    }

    @Test
    void exports_the_durations_in_seconds_when_the_base_time_unit_of_the_registry_is_seconds() {
        List<Metric> metrics = export(key -> key.equals("otlp.baseTimeUnit") ? "seconds" : null);

        for (String name : List.of("gen_ai.invoke_agent.duration", "gen_ai.execute_tool.duration")) {
            Metric metric = metric(metrics, name);
            assertThat(metric.getUnit()).as(name).isEqualTo("seconds");
            HistogramDataPoint duration = metric.getHistogram().getDataPoints(0);
            assertThat(duration.getCount()).as(name).isEqualTo(1);
            assertThat(duration.getSum()).as(name).isBetween(0.2, 10.0);
        }
    }

    @Test
    void exports_the_durations_in_milliseconds_with_the_default_configuration_of_the_registry() {
        List<Metric> metrics = export(OtlpConfig.DEFAULT);

        for (String name : List.of("gen_ai.invoke_agent.duration", "gen_ai.execute_tool.duration")) {
            Metric metric = metric(metrics, name);
            assertThat(metric.getUnit()).as(name).isEqualTo("milliseconds");
            assertThat(metric.getHistogram().getDataPoints(0).getSum()).as(name).isBetween(200.0, 10_000.0);
        }
    }

    private static List<Metric> export(OtlpConfig config) {
        List<byte[]> exports = new CopyOnWriteArrayList<>();
        OtlpMeterRegistry registry = OtlpMeterRegistry.builder(config)
                .metricsSender(request -> exports.add(request.getMetricsData()))
                .build();
        Writer writer = AgenticServices.agentBuilder(Writer.class)
                .name("writer")
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(toolCall("lookup", Map.of())), AiMessage.from("a story")))
                .tools(new SlowFacts())
                .listener(new MicrometerMetricsAgentListener(registry))
                .build();

        writer.write("dragons");
        registry.close();

        return exports.stream()
                .map(MicrometerMetricsAgentListenerOtlpTest::parse)
                .flatMap(request -> request.getResourceMetricsList().stream())
                .flatMap(resource -> resource.getScopeMetricsList().stream())
                .flatMap(scope -> scope.getMetricsList().stream())
                .toList();
    }

    private static ExportMetricsServiceRequest parse(byte[] export) {
        try {
            return ExportMetricsServiceRequest.parseFrom(export);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Metric metric(List<Metric> metrics, String name) {
        return metrics.stream()
                .filter(metric -> metric.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError(name + " was not exported"));
    }
}
