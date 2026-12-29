package dev.langchain4j.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpListPromptsRequest;
import dev.langchain4j.mcp.protocol.McpListResourceTemplatesRequest;
import dev.langchain4j.mcp.protocol.McpListResourcesRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(15)
class DefaultMcpClientListCacheRaceTest {

    enum ListOperation {
        TOOLS(
                McpListToolsRequest.class,
                "notifications/tools/list_changed",
                "\"tools\":[{\"name\":\"%s\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]",
                McpClient::listTools,
                item -> ((ToolSpecification) item).name()),
        RESOURCES(
                McpListResourcesRequest.class,
                "notifications/resources/list_changed",
                "\"resources\":[{\"uri\":\"file:///%s\",\"name\":\"%s\"}]",
                McpClient::listResources,
                item -> ((McpResource) item).name()),
        RESOURCE_TEMPLATES(
                McpListResourceTemplatesRequest.class,
                "notifications/resources/list_changed",
                "\"resourceTemplates\":[{\"uriTemplate\":\"file:///{%s}\",\"name\":\"%s\"}]",
                McpClient::listResourceTemplates,
                item -> ((McpResourceTemplate) item).name()),
        PROMPTS(
                McpListPromptsRequest.class,
                "notifications/prompts/list_changed",
                "\"prompts\":[{\"name\":\"%s\"}]",
                McpClient::listPrompts,
                item -> ((McpPrompt) item).name());

        final Class<? extends McpClientMessage> requestType;
        final String notificationMethod;
        final String bodyTemplate;
        final Function<McpClient, List<?>> list;
        final Function<Object, String> itemName;

        ListOperation(
                Class<? extends McpClientMessage> requestType,
                String notificationMethod,
                String bodyTemplate,
                Function<McpClient, List<?>> list,
                Function<Object, String> itemName) {
            this.requestType = requestType;
            this.notificationMethod = notificationMethod;
            this.bodyTemplate = bodyTemplate;
            this.list = list;
            this.itemName = itemName;
        }

        String response(String version) {
            String body = bodyTemplate.replace("%s", version);
            return "{\"jsonrpc\":\"2.0\",\"result\":{" + body + "}}";
        }

        String notification() {
            return "{\"jsonrpc\":\"2.0\",\"method\":\"" + notificationMethod + "\"}";
        }
    }

    @ParameterizedTest
    @EnumSource(ListOperation.class)
    void should_not_cache_stale_list_when_invalidated_during_in_flight_fetch(ListOperation operation) throws Exception {
        AtomicReference<McpOperationHandler> handlerRef = new AtomicReference<>();
        CountDownLatch firstRequestStarted = new CountDownLatch(1);
        CompletableFuture<String> firstResponse = new CompletableFuture<>();
        AtomicInteger requests = new AtomicInteger();

        McpTransport transport = mockTransport(handlerRef, message -> {
            if (operation.requestType.isInstance(message)) {
                int call = requests.incrementAndGet();
                if (call == 1) {
                    firstRequestStarted.countDown();
                    return firstResponse;
                }
                return CompletableFuture.completedFuture(operation.response("v2"));
            }
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"result\":{}}");
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (DefaultMcpClient client = clientBuilder(transport).build()) {
            Future<List<?>> inFlight = executor.submit(() -> operation.list.apply(client));
            assertThat(firstRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Server notifies list changed while the first fetch is still in flight.
            handlerRef.get().onMessage(operation.notification());

            // Now the stale v1 response arrives late.
            firstResponse.complete(operation.response("v1"));
            assertThat(inFlight.get(5, TimeUnit.SECONDS))
                    .extracting(operation.itemName)
                    .containsExactly("v1");

            // The next call must NOT see the stale v1 poisoned into the cache.
            List<?> refreshed = operation.list.apply(client);
            assertThat(refreshed).extracting(operation.itemName).containsExactly("v2");
            assertThat(requests).hasValue(2);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void should_not_cache_stale_tools_when_evictToolListCache_called_during_in_flight_fetch() throws Exception {
        AtomicReference<McpOperationHandler> handlerRef = new AtomicReference<>();
        CountDownLatch firstRequestStarted = new CountDownLatch(1);
        CompletableFuture<String> firstResponse = new CompletableFuture<>();
        AtomicInteger requests = new AtomicInteger();

        McpTransport transport = mockTransport(handlerRef, message -> {
            if (message instanceof McpListToolsRequest) {
                int call = requests.incrementAndGet();
                if (call == 1) {
                    firstRequestStarted.countDown();
                    return firstResponse;
                }
                return CompletableFuture.completedFuture(ListOperation.TOOLS.response("v2"));
            }
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"result\":{}}");
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (DefaultMcpClient client = clientBuilder(transport).build()) {
            Future<List<ToolSpecification>> inFlight = executor.submit(() -> client.listTools());
            assertThat(firstRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();

            client.evictToolListCache();

            firstResponse.complete(ListOperation.TOOLS.response("v1"));
            assertThat(inFlight.get(5, TimeUnit.SECONDS))
                    .extracting(ToolSpecification::name)
                    .containsExactly("v1");

            assertThat(client.listTools()).extracting(ToolSpecification::name).containsExactly("v2");
            assertThat(requests).hasValue(2);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void should_start_fresh_fetch_after_invalidation_while_old_fetch_is_in_flight() throws Exception {
        AtomicReference<McpOperationHandler> handlerRef = new AtomicReference<>();
        CountDownLatch firstRequestStarted = new CountDownLatch(1);
        CountDownLatch secondRequestStarted = new CountDownLatch(1);
        CompletableFuture<String> firstResponse = new CompletableFuture<>();
        CompletableFuture<String> secondResponse = new CompletableFuture<>();
        AtomicInteger requests = new AtomicInteger();

        McpTransport transport = mockTransport(handlerRef, message -> {
            if (message instanceof McpListToolsRequest) {
                int call = requests.incrementAndGet();
                if (call == 1) {
                    firstRequestStarted.countDown();
                    return firstResponse;
                }
                if (call == 2) {
                    secondRequestStarted.countDown();
                    return secondResponse;
                }
                throw new AssertionError("Unexpected 3rd tools/list request");
            }
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"result\":{}}");
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (DefaultMcpClient client = clientBuilder(transport).build()) {
            Future<List<ToolSpecification>> firstCall = executor.submit(() -> client.listTools());
            assertThat(firstRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();

            client.evictToolListCache();

            // A caller arriving after invalidation must start a fresh fetch rather than joining the stale one.
            Future<List<ToolSpecification>> secondCall = executor.submit(() -> client.listTools());
            assertThat(secondRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Fresh v2 arrives first, then stale v1 arrives late.
            secondResponse.complete(ListOperation.TOOLS.response("v2"));
            assertThat(secondCall.get(5, TimeUnit.SECONDS))
                    .extracting(ToolSpecification::name)
                    .containsExactly("v2");

            firstResponse.complete(ListOperation.TOOLS.response("v1"));
            assertThat(firstCall.get(5, TimeUnit.SECONDS))
                    .extracting(ToolSpecification::name)
                    .containsExactly("v1");

            // Cache must still hold v2 (late v1 must not overwrite it).
            assertThat(client.listTools()).extracting(ToolSpecification::name).containsExactly("v2");
            assertThat(requests).hasValue(2);
        } finally {
            executor.shutdownNow();
        }
    }

    private static DefaultMcpClient.Builder clientBuilder(McpTransport transport) {
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .cacheToolList(true)
                .cacheResourceList(true)
                .cachePromptList(true);
    }

    private static McpTransport mockTransport(
            AtomicReference<McpOperationHandler> handlerRef,
            Function<McpClientMessage, CompletableFuture<String>> responder) {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(false);
        doAnswer(invocation -> {
                    handlerRef.set(invocation.getArgument(0, McpOperationHandler.class));
                    return null;
                })
                .when(transport)
                .start(any(McpOperationHandler.class));
        when(transport.sendInitializeRequest(any())).thenReturn(CompletableFuture.completedFuture("{}"));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenAnswer(invocation -> responder.apply(
                        invocation.getArgument(0, McpCallContext.class).message()));
        return transport;
    }
}
