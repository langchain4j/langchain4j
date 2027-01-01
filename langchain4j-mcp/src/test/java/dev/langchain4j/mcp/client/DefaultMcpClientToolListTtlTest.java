package dev.langchain4j.mcp.client;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code ttlMs} caching hint on {@code tools/list} results (MCP 2026-07-28, server/utilities/caching).
 */
@Timeout(30)
class DefaultMcpClientToolListTtlTest {

    @Test
    void should_keep_the_tool_list_cached_when_the_server_sends_no_ttl() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, null));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            List<ToolSpecification> first = client.listTools();
            List<ToolSpecification> second = client.listTools();

            // then
            assertThat(requests).hasValue(1);
            assertThat(second).isSameAs(first);
        }
    }

    @Test
    void should_keep_the_tool_list_cached_while_the_ttl_has_not_expired() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, 600_000L));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            client.listTools();
            List<ToolSpecification> second = client.listTools();

            // then
            assertThat(requests).hasValue(1);
            assertThat(second).extracting(ToolSpecification::name).containsExactly("tool-1");
        }
    }

    @Test
    void should_fetch_the_tool_list_again_on_every_call_when_the_ttl_is_zero() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, 0L));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            client.listTools();
            client.listTools();
            List<ToolSpecification> third = client.listTools();

            // then
            assertThat(requests).hasValue(3);
            assertThat(third).extracting(ToolSpecification::name).containsExactly("tool-3");
        }
    }

    @Test
    void should_treat_a_negative_ttl_as_zero() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, -5L));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            client.listTools();
            List<ToolSpecification> second = client.listTools();

            // then
            assertThat(requests).hasValue(2);
            assertThat(second).extracting(ToolSpecification::name).containsExactly("tool-2");
        }
    }

    @Test
    void should_fetch_the_tool_list_again_after_the_ttl_has_expired() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        AtomicLong now = new AtomicLong();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, 1_000L));

        try (McpClient client = clientBuilder(transport).nanoTime(now::get).build()) {
            client.listTools();
            now.addAndGet(MILLISECONDS.toNanos(999));
            client.listTools();
            assertThat(requests).hasValue(1);

            // when
            now.addAndGet(MILLISECONDS.toNanos(1));
            List<ToolSpecification> afterExpiry = client.listTools();

            // then
            assertThat(requests).hasValue(2);
            assertThat(afterExpiry).extracting(ToolSpecification::name).containsExactly("tool-2");
        }
    }

    @Test
    void should_use_the_shortest_ttl_of_all_pages() throws Exception {
        // given: page 1 is fresh for 10 minutes, page 2 (the last one) is immediately stale
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                requests,
                request -> request % 2 == 1
                        ? page("tool-" + request, "cursor-" + request, 600_000L)
                        : page("tool-" + request, null, 0L));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            List<ToolSpecification> first = client.listTools();
            List<ToolSpecification> second = client.listTools();

            // then: both pages are fetched again from the start
            assertThat(requests).hasValue(4);
            assertThat(first).extracting(ToolSpecification::name).containsExactly("tool-1", "tool-2");
            assertThat(second).extracting(ToolSpecification::name).containsExactly("tool-3", "tool-4");
        }
    }

    @Test
    void should_keep_the_ttl_of_the_pages_that_send_one() throws Exception {
        // given: only the second page carries a ttlMs
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                requests,
                request -> request % 2 == 1
                        ? page("tool-" + request, "cursor-" + request, null)
                        : page("tool-" + request, null, 0L));

        try (McpClient client = clientBuilder(transport).build()) {

            // when
            client.listTools();
            client.listTools();

            // then
            assertThat(requests).hasValue(4);
        }
    }

    @Test
    void should_not_cache_the_tool_list_when_caching_is_off_whatever_the_ttl() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, 600_000L));

        try (McpClient client = clientBuilder(transport).cacheToolList(false).build()) {

            // when
            client.listTools();
            client.listTools();

            // then
            assertThat(requests).hasValue(2);
        }
    }

    @Test
    void should_fetch_the_tool_list_again_after_eviction_even_while_fresh() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(requests, request -> page("tool-" + request, null, 600_000L));

        try (DefaultMcpClient client = clientBuilder(transport).build()) {
            client.listTools();

            // when
            client.evictToolListCache();
            List<ToolSpecification> afterEviction = client.listTools();

            // then
            assertThat(requests).hasValue(2);
            assertThat(afterEviction).extracting(ToolSpecification::name).containsExactly("tool-2");
        }
    }

    private static String page(String toolName, String nextCursor, Long ttlMs) {
        String cursor = nextCursor == null ? "" : ",\"nextCursor\":\"" + nextCursor + "\"";
        String ttl = ttlMs == null ? "" : ",\"ttlMs\":" + ttlMs;
        return "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[{\"name\":\"" + toolName
                + "\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]"
                + cursor + ttl + "}}";
    }

    private static DefaultMcpClient.Builder clientBuilder(McpTransport transport) {
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .subscribeToToolListChanges(false);
    }

    private static McpTransport transport(AtomicInteger requests, IntFunction<String> response) {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(false);
        when(transport.sendInitializeRequest(any())).thenReturn(CompletableFuture.completedFuture("{}"));
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpClientMessage message =
                    invocation.getArgument(0, McpCallContext.class).message();
            if (message instanceof McpListToolsRequest) {
                return CompletableFuture.completedFuture(response.apply(requests.incrementAndGet()));
            }
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"result\":{}}");
        });
        return transport;
    }
}
