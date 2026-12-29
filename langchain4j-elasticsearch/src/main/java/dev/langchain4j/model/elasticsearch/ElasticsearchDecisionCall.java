package dev.langchain4j.model.elasticsearch;

import static java.nio.charset.StandardCharsets.UTF_8;

import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.json.JsonpDeserializer;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.transport.endpoints.BinaryEndpoint;
import co.elastic.clients.transport.endpoints.BinaryResponse;
import co.elastic.clients.util.BinaryData;
import co.elastic.clients.util.MissingRequiredPropertyException;
import co.elastic.clients.util.TriFunction;
import dev.langchain4j.exception.LangChain4jException;
import jakarta.json.JsonException;
import jakarta.json.stream.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.Map;

/**
 * One call of the decision task: the path, the query parameters and the JSON body, sent through the low-level
 * transport of the Elasticsearch client, so that the decision task works with every 9.x client.
 */
record ElasticsearchDecisionCall(String path, Map<String, String> queryParameters, byte[] body) {

    static final BinaryEndpoint<ElasticsearchDecisionCall> ENDPOINT = new DecisionEndpoint();

    static String bodyOf(BinaryResponse response) {
        try (response;
                InputStream content = response.content()) {
            return new String(content.readAllBytes(), UTF_8);
        } catch (IOException e) {
            throw new LangChain4jException("Failed to read the response of " + ElasticsearchDecisionMapper.PROVIDER, e);
        }
    }

    private static class DecisionEndpoint extends BinaryEndpoint<ElasticsearchDecisionCall> {

        private DecisionEndpoint() {
            super(
                    "inference.decision",
                    call -> "POST",
                    ElasticsearchDecisionCall::path,
                    call -> Map.of(),
                    ElasticsearchDecisionCall::queryParameters,
                    call -> Map.of(),
                    call -> BinaryData.of(call.body(), "application/json"),
                    null);
        }

        /**
         * When the body of an error response is not a standard Elasticsearch error, for example a JSON error of a
         * proxy in front of the cluster, the client would return it as a successful response. This deserializer turns
         * it into an error with the HTTP status code instead.
         */
        @Override
        public JsonpDeserializer<ErrorResponse> errorDeserializer(int statusCode) {
            JsonpDeserializer<ErrorResponse> standard = super.errorDeserializer(statusCode);
            TriFunction<JsonParser, JsonpMapper, JsonParser.Event, ErrorResponse> deserializer =
                    (parser, mapper, event) -> {
                        if (standard.accepts(event)) {
                            try {
                                return standard.deserialize(parser, mapper, event);
                            } catch (JsonException | MissingRequiredPropertyException e) {
                                // not a standard error: falls back to an error with the status code only
                            }
                        }
                        return ErrorResponse.of(error -> error.status(statusCode)
                                .error(cause -> cause.type("http_status_" + statusCode)
                                        .reason("Request failed with status code " + statusCode)));
                    };
            return JsonpDeserializer.of(EnumSet.allOf(JsonParser.Event.class), deserializer);
        }
    }
}
