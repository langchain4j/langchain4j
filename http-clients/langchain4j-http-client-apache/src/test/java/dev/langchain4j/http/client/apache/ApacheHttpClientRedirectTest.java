package dev.langchain4j.http.client.apache;

import dev.langchain4j.http.client.AbstractHttpClientRedirectTest;
import dev.langchain4j.http.client.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;

class ApacheHttpClientRedirectTest extends AbstractHttpClientRedirectTest {

    @Override
    protected HttpClientBuilder clientBuilder() {
        return ApacheHttpClient.builder();
    }

    @Override
    protected HttpClientBuilder clientBuilderWithNativeBuilderThatFollowsRedirects() {
        return ApacheHttpClient.builder().httpClientBuilder(HttpClients.custom());
    }

    @Override
    protected boolean followsCrossHost307RedirectsOfRequestsWithAuthorization() {
        return false; // Apache HttpClient refuses to send an Authorization header to another host with a 307 redirect
    }
}
