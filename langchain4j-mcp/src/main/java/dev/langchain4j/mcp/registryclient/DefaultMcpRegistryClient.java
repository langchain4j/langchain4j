package dev.langchain4j.mcp.registryclient;

import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;

import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.log.LoggingHttpClient;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.mcp.registryclient.model.McpGetServerResponse;
import dev.langchain4j.mcp.registryclient.model.McpRegistryHealth;
import dev.langchain4j.mcp.registryclient.model.McpRegistryPong;
import dev.langchain4j.mcp.registryclient.model.McpServerList;
import dev.langchain4j.mcp.registryclient.model.McpServerListRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public class DefaultMcpRegistryClient implements McpRegistryClient {

    private static final String OFFICIAL_REGISTRY_URL = "https://registry.modelcontextprotocol.io";
    private static final String HTTP_CLIENT_FACTORY_PROPERTY = "langchain4j.http.clientBuilderFactory";
    private static final String JDK_HTTP_CLIENT_FACTORY = "dev.langchain4j.http.client.jdk.JdkHttpClientBuilderFactory";
    private static final DateTimeFormatter DATE_TIME_FORMATTER = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .append(ISO_LOCAL_DATE_TIME)
            .parseLenient()
            .appendLiteral('Z') // we are using UTC time and the official registry requires the 'Z' to be present
            .toFormatter();

    private final String baseUrl;
    private final HttpClient httpClient;
    private final Supplier<Map<String, String>> headers;

    // this is used to validate path parameters to prevent URL injection attacks
    private static final Pattern ALLOWED_URL_CHARACTERS = Pattern.compile("[a-zA-Z0-9\\-_./]+");

    private DefaultMcpRegistryClient(
            String baseUrl,
            HttpClient httpClient,
            Supplier<Map<String, String>> headers,
            boolean followRedirects,
            boolean logRequests,
            boolean logResponses) {
        this.baseUrl = Utils.getOrDefault(baseUrl, OFFICIAL_REGISTRY_URL);
        this.headers = Utils.getOrDefault(headers, () -> HashMap::new);
        if (httpClient != null && followRedirects) {
            throw new IllegalArgumentException(
                    "followRedirects(true) cannot be combined with httpClient(...); configure it on the HTTP client instead");
        }
        HttpClient httpClientToUse =
                httpClient != null ? httpClient : createDefaultHttpClient(followRedirects);
        if (logRequests || logResponses) {
            this.httpClient = new LoggingHttpClient(httpClientToUse, logRequests, logResponses);
        } else {
            this.httpClient = httpClientToUse;
        }
    }

    @Override
    public McpServerList listServers(McpServerListRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0/servers")
                .addQueryParams(serverListQueryParams(request))
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpServerList.class);
    }

    @Override
    @SuppressWarnings("removal")
    public McpGetServerResponse getServerDetails(String serverName) {
        Objects.requireNonNull(serverName, "serverName cannot be null");
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0/servers/" + encode(serverName))
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpGetServerResponse.class);
    }

    @Override
    public McpGetServerResponse getSpecificServerVersion(String serverName, String version) {
        Objects.requireNonNull(serverName, "serverName cannot be null");
        Objects.requireNonNull(version, "version cannot be null");
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0.1/servers/" + encode(serverName) + "/versions/" + encode(version))
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpGetServerResponse.class);
    }

    @Override
    public McpServerList getAllVersionsOfServer(String serverName) {
        Objects.requireNonNull(serverName, "serverName cannot be null");
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0.1/servers/" + encode(serverName) + "/versions")
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpServerList.class);
    }

    @Override
    public McpRegistryHealth healthCheck() {
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0/health")
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpRegistryHealth.class);
    }

    @Override
    public McpRegistryPong ping() {
        HttpRequest httpRequest = HttpRequest.builder()
                .method(HttpMethod.GET)
                .url(baseUrl, "/v0/ping")
                .addHeaders(currentHeaders())
                .build();
        return sendAndProcessResponse(httpRequest, McpRegistryPong.class);
    }

    private Map<String, String> currentHeaders() {
        Map<String, String> map = new HashMap<>(headers.get());
        map.put("Content-Type", "application/json");
        map.put("Accept", "application/json, application/problem+json");
        return map;
    }

    private String encode(String parameter) {
        if (parameter == null || parameter.isEmpty()) {
            throw new IllegalArgumentException("Parameter must not be null or empty");
        }
        if (!ALLOWED_URL_CHARACTERS.matcher(parameter).matches()) {
            throw new IllegalArgumentException("Parameter contains unsafe characters");
        }
        for (String part : parameter.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("Parameter must not contain empty, '.' or '..' path segments: "
                        + parameter);
            }
        }
        return URLEncoder.encode(parameter, StandardCharsets.UTF_8);
    }

    private Map<String, String> serverListQueryParams(McpServerListRequest request) {
        Map<String, String> params = new LinkedHashMap<>();
        if (request.getCursor() != null) {
            params.put("cursor", request.getCursor());
        }
        if (request.getLimit() != null) {
            params.put("limit", request.getLimit().toString());
        }
        if (request.getSearch() != null) {
            params.put("search", request.getSearch());
        }
        if (request.getUpdatedSince() != null) {
            params.put("updated_since", request.getUpdatedSince().format(DATE_TIME_FORMATTER));
        }
        if (request.getVersion() != null) {
            params.put("version", request.getVersion());
        }
        return params;
    }

    private <T> T sendAndProcessResponse(HttpRequest httpRequest, Class<T> returnType) {
        SuccessfulHttpResponse response = httpClient.execute(httpRequest);
        try {
            return McpRegistryJson.fromJson(response.body(), returnType);
        } catch (RuntimeException e) {
            throw new McpRegistryClientException(e);
        }
    }

    private static HttpClient createDefaultHttpClient(boolean followRedirects) {
        String selectedFactory = System.getProperty(HTTP_CLIENT_FACTORY_PROPERTY);
        if (selectedFactory != null && !selectedFactory.equals(JDK_HTTP_CLIENT_FACTORY)) {
            return createDiscoveredHttpClient(followRedirects);
        }
        try {
            return JdkHttpClient.builder().followRedirects(followRedirects).build();
        } catch (NoClassDefFoundError e) {
            return createDiscoveredHttpClient(followRedirects); // the application excluded the JDK client
        }
    }

    private static HttpClient createDiscoveredHttpClient(boolean followRedirects) {
        HttpClientBuilder clientBuilder = HttpClientBuilderLoader.loadHttpClientBuilder();
        try {
            clientBuilder.followRedirects(followRedirects);
        } catch (UnsupportedFeatureException e) {
            throw new UnsupportedFeatureException(clientBuilder.getClass().getName()
                    + " cannot configure HTTP redirects, so the registry client cannot make sure that redirects are "
                    + (followRedirects ? "followed" : "not followed")
                    + "; configure redirects on the HTTP client and pass it with httpClient(...) instead");
        }
        return clientBuilder.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String baseUrl;
        private HttpClient httpClient;
        private Supplier<Map<String, String>> headers;
        private boolean followRedirects = false;
        private boolean logRequests = false;
        private boolean logResponses = false;

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets the HTTP client used for all requests to the registry.
         * Without it, the client uses the JDK HTTP client, even if other HTTP clients are on the classpath too.
         * It uses another client only when the {@code langchain4j.http.clientBuilderFactory} system property names
         * it, or when the JDK client is excluded from the classpath; {@link HttpClientBuilderLoader} then selects it.
         * <p>
         * The registry client does not change the redirect setting of the supplied client. Some HTTP clients follow
         * redirects by default (OkHttp, Apache), which can send the custom headers to another host; turn redirects
         * off on the client unless the registry needs them.
         *
         * @param httpClient the HTTP client
         * @return this builder
         */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        /**
         * Sets custom headers. The map is copied for each request and is never modified by the client.
         */
        public Builder headers(Map<String, String> headers) {
            this.headers = () -> headers;
            return this;
        }

        /**
         * Supplies custom headers once per request. The returned map is copied before protocol defaults are added,
         * so it may be immutable. Changes returned by the supplier take effect on subsequent requests.
         */
        public Builder headersSupplier(Supplier<Map<String, String>> headers) {
            this.headers = headers;
            return this;
        }

        /**
         * Sets whether the client follows HTTP redirects. Disabled by default: a redirect response ({@code 3xx})
         * then fails the request.
         * <p>
         * When enabled, the client follows redirects, also to other hosts, and the request to the redirect target
         * can carry the custom headers of this client (see {@link #headers(Map)}). Enable it only for registries
         * you trust.
         * <p>
         * Cannot be combined with {@link #httpClient(HttpClient)}; configure redirects on the HTTP client instead.
         * If the selected HTTP client cannot configure redirects (see {@link HttpClientBuilder#followRedirects(boolean)}),
         * building the registry client fails with an {@link UnsupportedFeatureException}.
         *
         * @param followRedirects whether to follow HTTP redirects
         * @return this builder
         * @since 1.26.0
         */
        public Builder followRedirects(boolean followRedirects) {
            this.followRedirects = followRedirects;
            return this;
        }

        public Builder logRequests(boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public Builder logResponses(boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public DefaultMcpRegistryClient build() {
            return new DefaultMcpRegistryClient(baseUrl, httpClient, headers, followRedirects, logRequests, logResponses);
        }
    }
}
