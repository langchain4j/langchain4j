package dev.langchain4j.model.elasticsearch;

import static java.nio.charset.StandardCharsets.UTF_8;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.endpoints.BinaryEndpoint;
import co.elastic.clients.transport.endpoints.BinaryResponse;
import co.elastic.clients.util.BinaryData;
import dev.langchain4j.internal.Json;
import java.io.IOException;
import java.util.Map;

/**
 * Creates and reads decision inference endpoints with plain JSON, so that the tests work with every 9.x client.
 */
class ElasticsearchDecisionTestEndpoints {

    private record Call(String method, String path, byte[] body) {}

    private static final BinaryEndpoint<Call> ENDPOINT = new BinaryEndpoint<>(
            "test.inference",
            Call::method,
            Call::path,
            call -> Map.of(),
            call -> Map.of(),
            call -> Map.of(),
            call -> call.body() == null ? null : BinaryData.of(call.body(), "application/json"),
            null);

    static String create(ElasticsearchClient client, String inferenceId, String service, String modelId)
            throws IOException {
        String body = Json.toJson(Map.of("service", service, "service_settings", Map.of("model_id", modelId)));
        return send(client, new Call("PUT", "/_inference/decision/" + inferenceId, body.getBytes(UTF_8)));
    }

    static String get(ElasticsearchClient client, String inferenceId) throws IOException {
        return send(client, new Call("GET", "/_inference/decision/" + inferenceId, null));
    }

    private static String send(ElasticsearchClient client, Call call) throws IOException {
        try (BinaryResponse response = client._transport().performRequest(call, ENDPOINT, null)) {
            return new String(response.content().readAllBytes(), UTF_8);
        }
    }
}
