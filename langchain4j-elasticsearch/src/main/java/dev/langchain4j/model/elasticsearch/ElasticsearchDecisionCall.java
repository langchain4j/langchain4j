package dev.langchain4j.model.elasticsearch;

import static java.nio.charset.StandardCharsets.UTF_8;

import co.elastic.clients.transport.endpoints.BinaryEndpoint;
import co.elastic.clients.transport.endpoints.BinaryResponse;
import co.elastic.clients.util.BinaryData;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * One call of the decision task: the path, the query parameters and the JSON body, sent through the low-level
 * transport of the Elasticsearch client, so that the decision task works with every 9.x client.
 */
record ElasticsearchDecisionCall(String path, Map<String, String> queryParameters, byte[] body) {

    static final BinaryEndpoint<ElasticsearchDecisionCall> ENDPOINT = new BinaryEndpoint<>(
            "inference.decision",
            call -> "POST",
            ElasticsearchDecisionCall::path,
            call -> Map.of(),
            ElasticsearchDecisionCall::queryParameters,
            call -> Map.of(),
            call -> BinaryData.of(call.body(), "application/json"),
            null);

    static String bodyOf(BinaryResponse response) {
        try (response) {
            return new String(response.content().readAllBytes(), UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
