package dev.langchain4j.http.client.jdk;

import dev.langchain4j.http.client.AbstractHttpClientRedirectTest;
import dev.langchain4j.http.client.HttpClientBuilder;

class JdkHttpClientRedirectTest extends AbstractHttpClientRedirectTest {

    @Override
    protected HttpClientBuilder clientBuilder() {
        return JdkHttpClient.builder();
    }

    @Override
    protected boolean followsRedirectsByDefault() {
        return false;
    }
}
