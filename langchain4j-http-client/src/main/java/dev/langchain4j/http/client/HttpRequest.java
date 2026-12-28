package dev.langchain4j.http.client;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.Arrays.asList;
import static java.util.stream.Collectors.joining;

import dev.langchain4j.Experimental;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class HttpRequest {

    private final HttpMethod method;
    private final String url;
    private final Map<String, List<String>> headers;
    private final Map<String, String> formDataFields;
    private final Map<String, FormDataFile> formDataFiles;
    private final String body;

    public HttpRequest(Builder builder) {
        validate(builder);
        this.method = ensureNotNull(builder.method, "method");
        this.url = buildUrl(builder);
        this.headers = HttpHeaders.copyCaseInsensitive(builder.headers);
        this.formDataFields = copy(builder.formDataFields);
        this.formDataFiles = copy(builder.formDataFiles);
        this.body = builder.body;
    }

    private static void validate(Builder builder) {
        boolean hasBody = builder.body != null;
        boolean hasFormDataFields = builder.formDataFields != null && !builder.formDataFields.isEmpty();
        boolean hasFormDataFiles = builder.formDataFiles != null && !builder.formDataFiles.isEmpty();
        if (hasBody && hasFormDataFields) {
            throw illegalArgument("Cannot specify both body and formDataFields");
        }
        if (hasBody && hasFormDataFiles) {
            throw illegalArgument("Cannot specify both body and formDataFiles");
        }
    }

    private static String buildUrl(Builder builder) {
        String url = ensureNotBlank(builder.url, "url");
        if (isNullOrEmpty(builder.queryParams)) {
            return url;
        }

        String queryString = buildQueryString(builder.queryParams);
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + queryString;
    }

    private static String buildQueryString(Map<String, String> queryParams) {
        return queryParams.entrySet().stream()
                .map(entry -> encodeQueryParam(entry.getKey()) + "=" + encodeQueryParam(entry.getValue()))
                .collect(joining("&"));
    }

    private static String encodeQueryParam(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public HttpMethod method() {
        return method;
    }

    public String url() {
        return url;
    }

    public Map<String, List<String>> headers() {
        return headers;
    }

    /**
     * @since 1.10.0
     */
    @Experimental
    public Map<String, String> formDataFields() {
        return formDataFields;
    }

    /**
     * @since 1.10.0
     */
    @Experimental
    public Map<String, FormDataFile> formDataFiles() {
        return formDataFiles;
    }

    public String body() {
        return body;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private HttpMethod method;
        private String url;
        private Map<String, List<String>> headers;
        private Map<String, String> queryParams;
        private Map<String, String> formDataFields;
        private Map<String, FormDataFile> formDataFiles;
        private String body;

        private Builder() {}

        public Builder method(HttpMethod method) {
            this.method = method;
            return this;
        }

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        public Builder url(String baseUrl, String path) {
            ensureNotBlank(baseUrl, "baseUrl");
            ensureNotBlank(path, "path");

            if (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            if (path.startsWith("/")) {
                path = path.substring(1);
            }
            this.url = baseUrl + "/" + path;
            return this;
        }

        /**
         * Adds a header. It replaces a header added earlier with the same name, ignoring case,
         * as HTTP header names are case-insensitive.
         */
        public Builder addHeader(String name, String... values) {
            ensureNotBlank(name, "name");
            ensureNotEmpty(values, "values");

            putHeader(name, asList(values));
            return this;
        }

        /**
         * Adds the headers. Each one replaces a header added earlier with the same name, ignoring case,
         * as HTTP header names are case-insensitive.
         */
        public Builder addHeaders(Map<String, String> headers) {
            if (isNullOrEmpty(headers)) {
                return this;
            }
            headers.forEach((name, value) -> putHeader(name, List.of(value)));
            return this;
        }

        private void putHeader(String name, List<String> values) {
            if (this.headers == null) {
                this.headers = new HashMap<>();
            } else {
                this.headers.keySet().removeIf(name::equalsIgnoreCase);
            }
            this.headers.put(name, values);
        }

        public Builder headers(Map<String, List<String>> headers) {
            this.headers = headers == null ? null : new HashMap<>(headers);
            return this;
        }

        public Builder addQueryParam(String name, String value) {
            ensureNotBlank(name, "name");
            ensureNotBlank(value, "value");

            if (this.queryParams == null) {
                this.queryParams = new LinkedHashMap<>();
            }
            this.queryParams.put(name, value);
            return this;
        }

        public Builder addQueryParams(Map<String, String> queryParams) {
            if (isNullOrEmpty(queryParams)) {
                return this;
            }
            if (this.queryParams == null) {
                this.queryParams = new LinkedHashMap<>();
            }
            this.queryParams.putAll(queryParams);
            return this;
        }

        public Builder queryParams(Map<String, String> queryParams) {
            if (queryParams == null) {
                this.queryParams = null;
            } else {
                this.queryParams = new LinkedHashMap<>(queryParams);
            }
            return this;
        }

        /**
         * @since 1.10.0
         */
        @Experimental
        public Builder addFormDataField(String name, String value) {
            ensureNotBlank(name, "name");
            ensureNotNull(value, "value");

            if (this.formDataFields == null) {
                this.formDataFields = new LinkedHashMap<>();
            }
            this.formDataFields.put(name, value);
            return this;
        }

        /**
         * @since 1.10.0
         */
        @Experimental
        public Builder formDataFields(Map<String, String> formDataFields) {
            if (formDataFields == null) {
                this.formDataFields = null;
            } else {
                this.formDataFields = new LinkedHashMap<>(formDataFields);
            }
            return this;
        }

        /**
         * @since 1.10.0
         */
        @Experimental
        public Builder addFormDataFile(String name, String fileName, String contentType, byte[] content) {
            if (content.length == 0) {
                return this;
            }
            if (this.formDataFiles == null) {
                this.formDataFiles = new LinkedHashMap<>();
            }
            this.formDataFiles.put(name, new FormDataFile(fileName, contentType, content));
            return this;
        }

        /**
         * @since 1.10.0
         */
        @Experimental
        public Builder formDataFiles(Map<String, FormDataFile> formDataFiles) {
            if (formDataFiles == null) {
                this.formDataFiles = null;
            } else {
                this.formDataFiles = new LinkedHashMap<>(formDataFiles);
            }
            return this;
        }

        public Builder body(String body) {
            this.body = body;
            return this;
        }

        public HttpRequest build() {
            return new HttpRequest(this);
        }
    }
}
