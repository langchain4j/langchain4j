package dev.langchain4j.mcp.registryclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class DefaultMcpRegistryClientPathTest {

    private final MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(
            SuccessfulHttpResponse.builder().statusCode(200).body("{}").build());

    private final DefaultMcpRegistryClient client = DefaultMcpRegistryClient.builder()
            .baseUrl("https://registry.example.com")
            .httpClient(httpClient)
            .build();

    @ParameterizedTest(name = "{0} rejects \"{2}\"")
    @MethodSource("operationsWithUnsafeValues")
    void rejects_values_that_are_not_a_single_safe_path_segment(
            String operation, BiConsumer<DefaultMcpRegistryClient, String> call, String value) {

        assertThatThrownBy(() -> call.accept(client, value)).isInstanceOf(IllegalArgumentException.class);

        assertThat(httpClient.requests()).isEmpty();
    }

    static Stream<Arguments> operationsWithUnsafeValues() {
        return Stream.of(
                        Arguments.of("details", (BiConsumer<DefaultMcpRegistryClient, String>)
                                DefaultMcpRegistryClient::getServerDetails),
                        Arguments.of("versions", (BiConsumer<DefaultMcpRegistryClient, String>)
                                DefaultMcpRegistryClient::getAllVersionsOfServer),
                        Arguments.of("version (server name)", (BiConsumer<DefaultMcpRegistryClient, String>)
                                (client, value) -> client.getSpecificServerVersion(value, "1.0.0")),
                        Arguments.of("version (version)", (BiConsumer<DefaultMcpRegistryClient, String>)
                                (client, value) -> client.getSpecificServerVersion("io.github.user/server", value)))
                .flatMap(operation -> Stream.of(".", "..", "../health", "io.github.user/..", "a//b", "/a", "a/", "a?b", "a#b", "a%2Fb", "a b")
                        .map(value -> Arguments.of(operation.get()[0], operation.get()[1], value)));
    }

    @Test
    void server_details_are_requested_with_the_server_name_as_one_path_segment() {
        client.getServerDetails("io.github.user/server");

        assertThat(httpClient.request().url())
                .isEqualTo("https://registry.example.com/v0/servers/io.github.user%2Fserver");
    }

    @Test
    void server_versions_are_requested_with_the_server_name_as_one_path_segment() {
        client.getAllVersionsOfServer("io.github.user/server");

        assertThat(httpClient.request().url())
                .isEqualTo("https://registry.example.com/v0.1/servers/io.github.user%2Fserver/versions");
    }

    @Test
    void specific_version_is_requested_with_the_server_name_and_version_as_path_segments() {
        client.getSpecificServerVersion("io.github.user/server", "1.0.0-beta.1");

        assertThat(httpClient.request().url())
                .isEqualTo("https://registry.example.com/v0.1/servers/io.github.user%2Fserver/versions/1.0.0-beta.1");
    }
}
