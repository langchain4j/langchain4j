package dev.langchain4j.mcp.registryclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderFactory;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.okhttp.OkHttpClientBuilderFactory;
import dev.langchain4j.spi.ServiceHelper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class DefaultMcpRegistryClientRedirectTest {

    private static final String PROPERTY = "langchain4j.http.clientBuilderFactory";
    private String previousFactory;

    @BeforeEach
    void clearFactoryOverride() {
        previousFactory = System.clearProperty(PROPERTY);
    }

    @AfterEach
    void restoreFactoryOverride() {
        if (previousFactory == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, previousFactory);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {true, false})
    void should_configure_redirects_on_the_selected_client(Boolean followRedirects) {
        HttpClientBuilder clientBuilder = mock(HttpClientBuilder.class, RETURNS_SELF);
        when(clientBuilder.build()).thenReturn(MockHttpClient.withScriptedStreaming());
        HttpClientBuilderFactory factory = () -> clientBuilder;
        System.setProperty(PROPERTY, factory.getClass().getName());
        try (var services = mockStatic(ServiceHelper.class, CALLS_REAL_METHODS)) {
            services.when(() -> ServiceHelper.loadFactories(HttpClientBuilderFactory.class))
                    .thenReturn(List.of(factory));
            var builder = DefaultMcpRegistryClient.builder();
            if (followRedirects != null) {
                builder.followRedirects(followRedirects);
            }

            builder.build();

            verify(clientBuilder).followRedirects(followRedirects != null && followRedirects);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_fail_when_the_selected_client_cannot_configure_redirects(boolean followRedirects) {
        BuilderWithoutRedirectSupport clientBuilder = new BuilderWithoutRedirectSupport();
        HttpClientBuilderFactory factory = () -> clientBuilder;
        System.setProperty(PROPERTY, factory.getClass().getName());
        try (var services = mockStatic(ServiceHelper.class, CALLS_REAL_METHODS)) {
            services.when(() -> ServiceHelper.loadFactories(HttpClientBuilderFactory.class))
                    .thenReturn(List.of(factory));
            var builder = DefaultMcpRegistryClient.builder().followRedirects(followRedirects);

            assertThatThrownBy(builder::build)
                    .isInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining(BuilderWithoutRedirectSupport.class.getName())
                    .hasMessageContaining("cannot configure HTTP redirects")
                    .hasMessageContaining("httpClient(...)");
            assertThat(clientBuilder.built).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_use_the_jdk_client_by_default_even_when_another_client_cannot_configure_redirects(
            boolean followRedirects) {
        // given: the only other HTTP client on the classpath cannot configure redirects (like the Spring and
        // Quarkus clients), and no system property selects it
        BuilderWithoutRedirectSupport clientBuilder = new BuilderWithoutRedirectSupport();
        HttpClientBuilderFactory factory = () -> clientBuilder;
        try (var services = mockStatic(ServiceHelper.class, CALLS_REAL_METHODS)) {
            services.when(() -> ServiceHelper.loadFactories(HttpClientBuilderFactory.class))
                    .thenReturn(List.of(factory));

            // when
            DefaultMcpRegistryClient.builder().followRedirects(followRedirects).build();

            // then
            assertThat(clientBuilder.built).isFalse();
        }
    }

    @Test
    void should_reject_following_redirects_with_a_user_provided_client() {
        var builder = DefaultMcpRegistryClient.builder()
                .httpClient(MockHttpClient.withScriptedStreaming())
                .followRedirects(true);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "followRedirects(true) cannot be combined with httpClient(...); configure it on the HTTP client instead");
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 307})
    void should_not_follow_a_redirect_to_another_host_with_okhttp_by_default(int statusCode) throws IOException {
        System.setProperty(PROPERTY, OkHttpClientBuilderFactory.class.getName());
        List<String> requestsAtTarget = new CopyOnWriteArrayList<>();
        HttpServer target = HttpServer.create(new InetSocketAddress(0), 0);
        target.createContext("/", exchange -> {
            requestsAtTarget.add(exchange.getRequestHeaders().getFirst("X-Registry-Key"));
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        HttpServer registry = HttpServer.create(new InetSocketAddress(0), 0);
        registry.createContext("/", exchange -> {
            // the registry is reached as localhost and the target as 127.0.0.1, so the redirect goes to another host
            exchange.getResponseHeaders()
                    .add("Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/v0/health");
            exchange.sendResponseHeaders(statusCode, -1);
            exchange.close();
        });
        target.start();
        registry.start();
        try {
            McpRegistryClient client = DefaultMcpRegistryClient.builder()
                    .baseUrl("http://localhost:" + registry.getAddress().getPort())
                    .headers(Map.of("X-Registry-Key", "key"))
                    .build();

            assertThatThrownBy(client::healthCheck)
                    .isInstanceOf(HttpException.class)
                    .satisfies(e -> assertThat(((HttpException) e).statusCode()).isEqualTo(statusCode));
            assertThat(requestsAtTarget).isEmpty();
        } finally {
            registry.stop(0);
            target.stop(0);
        }
    }

    private static final class BuilderWithoutRedirectSupport implements HttpClientBuilder {

        private boolean built;

        @Override
        public Duration connectTimeout() {
            return null;
        }

        @Override
        public HttpClientBuilder connectTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Duration readTimeout() {
            return null;
        }

        @Override
        public HttpClientBuilder readTimeout(Duration timeout) {
            return this;
        }

        @Override
        public HttpClient build() {
            built = true;
            return MockHttpClient.withScriptedStreaming();
        }
    }
}
