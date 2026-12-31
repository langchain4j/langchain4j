package dev.langchain4j.http.client.jdk;

import dev.langchain4j.http.client.AbstractHttpClientRedirectTest;
import dev.langchain4j.http.client.HttpClientBuilder;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;

class JdkHttpClientRedirectTest extends AbstractHttpClientRedirectTest {

    @Override
    protected HttpClientBuilder clientBuilder() {
        return JdkHttpClient.builder();
    }

    @Override
    protected HttpClientBuilder clientBuilderWithNativeBuilderThatFollowsRedirects() {
        return JdkHttpClient.builder().httpClientBuilder(HttpClient.newBuilder().followRedirects(Redirect.NORMAL));
    }
}
