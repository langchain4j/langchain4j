package dev.langchain4j.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpListPromptsRequest;
import dev.langchain4j.mcp.protocol.McpListResourceTemplatesRequest;
import dev.langchain4j.mcp.protocol.McpListResourcesRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

// without the limits, a server that never stops returning cursors makes a test run until the heap is full
@Timeout(60)
class DefaultMcpClientPaginationLimitsTest {

    private static final int MAX_REQUESTS = 1_001;

    enum ListOperation {
        TOOLS(
                McpListToolsRequest.class,
                "tools/list",
                "\"tools\":[{\"name\":\"tool\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]",
                McpClient::listTools),
        RESOURCES(
                McpListResourcesRequest.class,
                "resources/list",
                "\"resources\":[{\"uri\":\"file:///a\",\"name\":\"a\"}]",
                McpClient::listResources),
        RESOURCE_TEMPLATES(
                McpListResourceTemplatesRequest.class,
                "resources/templates/list",
                "\"resourceTemplates\":[{\"uriTemplate\":\"file:///{name}\",\"name\":\"a\"}]",
                McpClient::listResourceTemplates),
        PROMPTS(McpListPromptsRequest.class, "prompts/list", "\"prompts\":[{\"name\":\"prompt\"}]", McpClient::listPrompts);

        final Class<? extends McpClientMessage> requestType;
        final String method;
        final String items;
        final Function<McpClient, List<?>> list;

        ListOperation(
                Class<? extends McpClientMessage> requestType,
                String method,
                String items,
                Function<McpClient, List<?>> list) {
            this.requestType = requestType;
            this.method = method;
            this.items = items;
            this.list = list;
        }

        String page(String nextCursor) {
            String cursor = nextCursor == null ? "" : ",\"nextCursor\":\"" + nextCursor + "\"";
            return "{\"jsonrpc\":\"2.0\",\"result\":{" + items + cursor + "}}";
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_fail_when_server_repeats_a_cursor(ListOperation operation) throws Exception {
        // given: a server that returns the same cursor on every page
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(operation, requests, page -> operation.page("same-cursor"));

        try (McpClient client = clientBuilder(transport).build()) {

            // when-then
            assertThatThrownBy(() -> operation.list.apply(client))
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessage("The MCP server returned the same cursor twice for " + operation.method
                            + ", so the list would never end");
            assertThat(requests).hasValue(2);
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_fail_when_server_returns_more_pages_than_the_limit(ListOperation operation) throws Exception {
        // given: a server that returns a new cursor on every page
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(operation, requests, page -> operation.page("cursor-" + page));

        try (McpClient client = clientBuilder(transport).maxListPages(3).build()) {

            // when-then
            assertThatThrownBy(() -> operation.list.apply(client))
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessage("The MCP server returned more than 3 pages for " + operation.method
                            + ". If the server really has that many entries, raise the limit with"
                            + " DefaultMcpClient.Builder.maxListPages(...)");
            assertThat(requests).hasValue(3);
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_return_all_items_when_pages_reach_the_limit_exactly(ListOperation operation) throws Exception {
        // given: 3 pages, the last one without a cursor
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport =
                transport(operation, requests, page -> operation.page(page < 3 ? "cursor-" + page : null));

        try (McpClient client = clientBuilder(transport).maxListPages(3).build()) {

            // when
            List<?> items = operation.list.apply(client);

            // then
            assertThat(items).hasSize(3);
            assertThat(requests).hasValue(3);
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_fail_when_responses_are_larger_than_the_limit(ListOperation operation) throws Exception {
        // given: pages with new cursors, and a size limit that 2 pages fit into, but not 3
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(operation, requests, page -> operation.page("cursor-" + page));
        int pageSize = operation.page("cursor-1").length();

        try (McpClient client =
                clientBuilder(transport).maxListSize(2 * pageSize + 1).build()) {

            // when-then
            assertThatThrownBy(() -> operation.list.apply(client))
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessage("The responses of the MCP server for " + operation.method + " are larger than "
                            + (2 * pageSize + 1) + " characters in total. If the server really has that many"
                            + " entries, raise the limit with DefaultMcpClient.Builder.maxListSize(...)");
            assertThat(requests).hasValue(3);
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_check_the_size_before_parsing_the_response(ListOperation operation) throws Exception {
        // given: a server that returns a response that is too large and is not even valid JSON
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(operation, requests, page -> "x".repeat(1_000));

        try (McpClient client = clientBuilder(transport).maxListSize(999).build()) {

            // when-then: the size limit fails first, so the client never parses the response
            assertThatThrownBy(() -> operation.list.apply(client))
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessageStartingWith(
                            "The responses of the MCP server for " + operation.method + " are larger than 999");
            assertThat(requests).hasValue(1);
        }
    }

    @Test
    void should_fail_when_all_pages_together_take_longer_than_the_timeout() throws Exception {
        // given: a server that answers every page after 400 ms, and a 1 s timeout;
        // the 3rd page is the last one, but it arrives after about 1.2 s
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                ListOperation.PROMPTS,
                requests,
                page -> ListOperation.PROMPTS.page(page < 3 ? "cursor-" + page : null),
                400);

        try (McpClient client = clientBuilder(transport)
                .promptsTimeout(Duration.ofSeconds(1))
                .build()) {

            // when
            long start = System.nanoTime();
            assertThatThrownBy(client::listPrompts).hasRootCauseInstanceOf(TimeoutException.class);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            // then: the 3rd page does not get a full second of its own, the whole list operation stops at about 1 s
            assertThat(requests).hasValue(3);
            assertThat(elapsedMillis).isLessThan(1_500);
        }
    }

    @Test
    void should_return_all_items_when_all_pages_together_finish_within_the_timeout() throws Exception {
        // given: 2 pages of 300 ms each, and a 1 s timeout
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                ListOperation.PROMPTS,
                requests,
                page -> ListOperation.PROMPTS.page(page < 2 ? "cursor-" + page : null),
                300);

        try (McpClient client = clientBuilder(transport)
                .promptsTimeout(Duration.ofSeconds(1))
                .build()) {

            // when
            List<?> prompts = client.listPrompts();

            // then
            assertThat(prompts).hasSize(2);
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_not_fail_with_a_null_pointer_exception_when_the_transport_returns_no_response(ListOperation operation)
            throws Exception {
        // given: a transport that completes the request without a response, like an SSE stream that closes early
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(operation, requests, page -> null);

        try (McpClient client = clientBuilder(transport).build()) {

            // when-then
            assertThatThrownBy(() -> operation.list.apply(client)).isNotInstanceOf(NullPointerException.class);
            assertThat(requests).hasValue(1);
        }
    }

    @Test
    void should_share_the_max_tool_schema_size_between_all_pages_of_the_tool_list() throws Exception {
        // given: 2 pages, each with one tool that inlines a '$ref' definition (about 44 characters of schema),
        // and a limit that fits one such tool, not two
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                ListOperation.TOOLS,
                requests,
                page -> "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[{\"name\":\"with_ref_" + page + "\","
                        + "\"inputSchema\":{\"type\":\"object\","
                        + "\"$defs\":{\"A\":{\"properties\":{\"x\":{\"type\":\"string\"}}}},"
                        + "\"allOf\":[{\"$ref\":\"#/$defs/A\"}]}}]"
                        + (page < 2 ? ",\"nextCursor\":\"cursor-" + page + "\"" : "") + "}}");

        try (McpClient client = clientBuilder(transport).maxToolSchemaSize(60).build()) {

            // when
            List<ToolSpecification> tools = client.listTools();

            // then: the tool of the 2nd page goes over the limit that the 1st page has partly used up
            assertThat(tools).extracting(ToolSpecification::name).containsExactly("with_ref_1");
            assertThat(requests).hasValue(2);
        }
    }

    @Test
    void should_stop_after_1000_pages_by_default() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport =
                transport(ListOperation.TOOLS, requests, page -> ListOperation.TOOLS.page("cursor-" + page));

        try (McpClient client = clientBuilder(transport).build()) {

            // when-then
            assertThatThrownBy(client::listTools)
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessageStartingWith("The MCP server returned more than 1000 pages for tools/list.");
            assertThat(requests).hasValue(1000);
        }
    }

    @Test
    void should_stop_at_50_million_characters_by_default() throws Exception {
        // given: pages of about 1 MB each, with new cursors
        String padding = "x".repeat(1_000_000);
        AtomicInteger requests = new AtomicInteger();
        McpTransport transport = transport(
                ListOperation.TOOLS,
                requests,
                page -> "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[],\"padding\":\"" + padding
                        + "\",\"nextCursor\":\"cursor-" + page + "\"}}");

        try (McpClient client = clientBuilder(transport).build()) {

            // when-then
            assertThatThrownBy(client::listTools)
                    .isExactlyInstanceOf(IllegalResponseException.class)
                    .hasMessageStartingWith(
                            "The responses of the MCP server for tools/list are larger than 50000000 characters");
            assertThat(requests).hasValue(50);
        }
    }

    @Test
    void should_reject_limits_that_are_not_positive() {
        McpTransport transport = mock(McpTransport.class);

        assertThatThrownBy(() -> clientBuilder(transport).maxListPages(0).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxListPages");
        assertThatThrownBy(() -> clientBuilder(transport).maxListSize(-1).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxListSize");
    }

    private static DefaultMcpClient.Builder clientBuilder(McpTransport transport) {
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .cacheToolList(false);
    }

    private static McpTransport transport(ListOperation operation, AtomicInteger requests, IntFunction<String> page) {
        return transport(operation, requests, page, 0);
    }

    private static McpTransport transport(
            ListOperation operation, AtomicInteger requests, IntFunction<String> page, long delayMillis) {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(false);
        when(transport.sendInitializeRequest(any())).thenReturn(CompletableFuture.completedFuture("{}"));
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpClientMessage message =
                    invocation.getArgument(0, McpCallContext.class).message();
            if (operation.requestType.isInstance(message)) {
                int request = requests.incrementAndGet();
                if (request > MAX_REQUESTS) {
                    // stop a test whose limit does not work before it fills the heap
                    throw new AssertionError("Unexpected request " + request + " for " + operation.method);
                }
                String response = page.apply(request);
                if (delayMillis == 0) {
                    return CompletableFuture.completedFuture(response);
                }
                return CompletableFuture.supplyAsync(
                        () -> response, CompletableFuture.delayedExecutor(delayMillis, TimeUnit.MILLISECONDS));
            }
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"result\":{}}");
        });
        return transport;
    }
}
