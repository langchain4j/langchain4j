package dev.langchain4j.model.openai.internal;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.internal.ProviderJson;
import dev.langchain4j.internal.ProviderJsonSpec;

class Json {

    private static final dev.langchain4j.internal.Json.JsonCodec CODEC = ProviderJson.codec(ProviderJsonSpec.builder()
            .propertyNaming(ProviderJsonSpec.PropertyNaming.SNAKE_CASE)
            .prettyPrint(true)
            .build());

    static String toJson(Object o) {
        return CODEC.toJson(o);
    }

    static <T> T fromJson(String json, Class<T> type) {
        return CODEC.fromJson(json, type);
    }

    static <T> T fromJson(SuccessfulHttpResponse response, HttpRequest request, Class<T> type) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            throw new InternalServerException("The response body from " + request.url()
                    + " is empty (HTTP status " + response.statusCode() + "), expected a JSON "
                    + type.getSimpleName());
        }
        return fromJson(body, type);
    }
}
