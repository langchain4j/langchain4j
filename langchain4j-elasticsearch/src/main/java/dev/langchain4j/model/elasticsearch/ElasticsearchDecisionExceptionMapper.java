package dev.langchain4j.model.elasticsearch;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.transport.TransportException;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.internal.ExceptionMapper;
import java.net.SocketTimeoutException;

/**
 * Maps the errors of the Elasticsearch client to the exceptions of LangChain4j: an error response of Elasticsearch by
 * its HTTP status code, and a socket timeout of the client, such as a read timeout, to a {@link TimeoutException}. Both
 * the current and the legacy low-level REST clients of Elasticsearch are supported.
 */
class ElasticsearchDecisionExceptionMapper extends ExceptionMapper.DefaultExceptionMapper {

    static final ElasticsearchDecisionExceptionMapper INSTANCE = new ElasticsearchDecisionExceptionMapper();

    @Override
    public RuntimeException mapException(Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof ElasticsearchException error) {
                return mapHttpStatusCode(error, error.status());
            }
            if (cause instanceof TransportException error && error.statusCode() >= 400) {
                return mapHttpStatusCode(error, error.statusCode());
            }
            if (cause instanceof ResponseException error) {
                return mapHttpStatusCode(error, error.getResponse().getStatusCode());
            }
            if (cause instanceof org.elasticsearch.client.ResponseException error) {
                return mapHttpStatusCode(error, error.getResponse().getStatusLine().getStatusCode());
            }
            if (cause instanceof SocketTimeoutException) {
                return new TimeoutException(t);
            }
        }
        return super.mapException(t);
    }
}
