package dev.langchain4j.mcp.client.transport.http;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StreamableHttpMcpTransportBackoffTest {

    @Test
    void should_double_delay_and_cap_at_30_seconds() {
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 0))
                .isEqualTo(100);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 1))
                .isEqualTo(200);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 2))
                .isEqualTo(400);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 3))
                .isEqualTo(800);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 8))
                .isEqualTo(25_600);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 9))
                .isEqualTo(30_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, 100))
                .isEqualTo(30_000);
    }

    @Test
    void should_floor_small_base_and_preserve_large_server_retry() {
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(0, 0))
                .isEqualTo(100);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(50, 1))
                .isEqualTo(200);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(5_000, 0))
                .isEqualTo(5_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(5_000, 1))
                .isEqualTo(10_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(5_000, 2))
                .isEqualTo(20_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(5_000, 3))
                .isEqualTo(30_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(60_000, 0))
                .isEqualTo(60_000);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(60_000, 5))
                .isEqualTo(60_000);
    }

    @Test
    void should_handle_negative_attempt_and_overflow_safely() {
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(100, -1))
                .isEqualTo(100);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(Long.MAX_VALUE, 10))
                .isEqualTo(Long.MAX_VALUE);
        assertThat(StreamableHttpMcpTransport.computeSubsidiaryReconnectDelayMs(20_000, 10))
                .isEqualTo(30_000);
    }
}
