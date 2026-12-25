package dev.langchain4j.http.client.okhttp;

import dev.langchain4j.http.client.AbstractHttpClientRedirectTest;
import dev.langchain4j.http.client.HttpClientBuilder;

class OkHttpClientRedirectTest extends AbstractHttpClientRedirectTest {

    @Override
    protected HttpClientBuilder clientBuilder() {
        return OkHttpClient.builder();
    }

    @Override
    protected boolean followsRedirectsByDefault() {
        return true;
    }
}
