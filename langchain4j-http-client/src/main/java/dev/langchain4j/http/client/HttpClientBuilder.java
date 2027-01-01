package dev.langchain4j.http.client;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import java.time.Duration;

public interface HttpClientBuilder {

    Duration connectTimeout();

    HttpClientBuilder connectTimeout(Duration timeout);

    Duration readTimeout();

    /**
     * Sets the read timeout of the HTTP client.
     *
     * @param timeout the read timeout. {@link Duration#ZERO} means no read timeout.
     *                {@code null} means the default of the HTTP client, which is not always "no read timeout".
     * @return this builder
     */
    HttpClientBuilder readTimeout(Duration timeout);

    /**
     * Sets whether the HTTP client follows HTTP redirects (3xx responses with a {@code Location} header).
     * <p>
     * When this method is not called, the JDK, OkHttp and Apache HTTP clients of LangChain4j do not follow redirects.
     * If you pass your own builder of the underlying library to them (for example
     * {@code OkHttpClientBuilder.okHttpClientBuilder(...)}), the redirect setting of that builder is used instead.
     * <p>
     * When redirects are followed, the request to the redirect target can carry the headers that the application
     * added to the original request (API keys, session IDs) and, for {@code 307} and {@code 308} responses,
     * the original request body, even when the target is another host.
     * Follow redirects only for servers you trust.
     * <p>
     * The default implementation throws {@link UnsupportedFeatureException}.
     * The JDK, OkHttp and Apache HTTP client builders of LangChain4j implement this method.
     *
     * @param followRedirects {@code true} to follow redirects, {@code false} to not follow them:
     *                        the JDK, OkHttp and Apache HTTP clients then report a 3xx response as an
     *                        {@link HttpException} that carries its status code and body
     * @return this builder
     * @throws UnsupportedFeatureException if this builder cannot configure redirects
     * @since 1.25.1
     */
    default HttpClientBuilder followRedirects(boolean followRedirects) {
        throw new UnsupportedFeatureException(getClass().getName() + " cannot configure HTTP redirects");
    }

    HttpClient build();
}
