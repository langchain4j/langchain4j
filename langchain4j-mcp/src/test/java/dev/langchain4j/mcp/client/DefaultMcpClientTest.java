package dev.langchain4j.mcp.client;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.mcp.protocol.McpCallToolRequest;
import dev.langchain4j.mcp.protocol.McpCancellationNotification;
import dev.langchain4j.mcp.protocol.McpCancellationParams;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpClientRequest;
import dev.langchain4j.mcp.protocol.McpListToolsParams;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

public class DefaultMcpClientTest {
    @Test
    public void should_construct_valid_client_with_minimally_mocked_transport() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();

        // when
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();

        // then: client is properly constructed
        assertThat(client).isNotNull();
        // and: transport failure callback is set
        verify(transport).onFailure(any());
        // and: transport is started
        verify(transport).start(any());
        // and: transport is left open
        verify(transport, never()).close();
    }

    @Test
    public void should_expose_server_instructions_from_initialize_result() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode initializeResult = JsonNodeFactory.instance.objectNode();
        initializeResult.putObject("result").put("instructions", "Use this server for file operations.");
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.completedFuture(initializeResult.toString()));

        // when
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();

        // then
        assertThat(client.instructions()).isEqualTo("Use this server for file operations.");
    }

    @Test
    public void should_close_transport_when_client_is_closed() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();

        // when
        client.close();

        // then: the transport is closed
        verify(transport).close();
    }

    @Test
    public void executeToolAsync_should_return_a_failed_future_when_the_client_is_closed() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        client.close();
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("1")
                .name("echo")
                .arguments("{}")
                .build();

        // when
        CompletableFuture<ToolExecutionResult> future = client.executeToolAsync(request, null);

        // then
        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessage("The client is closed");
    }

    @Test
    public void executeToolAsync_should_return_a_failed_future_for_invalid_arguments() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("1")
                .name("echo")
                .arguments("{not json")
                .build();

        // when
        CompletableFuture<ToolExecutionResult> future = client.executeToolAsync(request, null);

        // then
        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(ToolArgumentsException.class);
    }

    @Test
    public void should_reinitialize_when_transport_onFailure() throws Exception {
        // given: a client that will have its onFailure callback run
        final McpTransport transport = getMinimalMcpTransportMock();
        final ArgumentCaptor<Runnable> onFailureCaptor = ArgumentCaptor.forClass(Runnable.class);
        doNothing().when(transport).onFailure(onFailureCaptor.capture());

        new DefaultMcpClient.Builder().transport(transport).build();

        // sanity check: transport was started
        verify(transport).start(any(McpOperationHandler.class));

        // when: onFailure callback is triggered
        onFailureCaptor.getValue().run();

        // then: a second transport start occurred
        verify(transport, times(2)).start(any(McpOperationHandler.class));
    }

    @Test
    public void failed_reconnection_keeps_the_transport_in_the_protocol_mode_of_the_client() {
        // given: a client connected to a modern server over HTTP
        McpTransport transport = getModernHttpTransportMock();
        ArgumentCaptor<Runnable> onFailureCaptor = ArgumentCaptor.forClass(Runnable.class);
        doNothing().when(transport).onFailure(onFailureCaptor.capture());
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .reconnectInterval(Duration.ZERO)
                .build();
        assertThat(client.isModernProtocol()).isTrue();

        // when: the server goes away, so that both protocol detection and the legacy fallback fail
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        onFailureCaptor.getValue().run();

        // then: the transport is back in modern mode, so later requests still carry the modern headers
        verify(transport, times(2)).start(any(McpOperationHandler.class));
        verify(transport).sendInitializeRequest(any());
        ArgumentCaptor<Boolean> modes = ArgumentCaptor.forClass(Boolean.class);
        verify(transport, atLeastOnce()).setModernProtocol(modes.capture());
        assertThat(modes.getAllValues()).contains(false).last().isEqualTo(true);
        assertThat(client.isModernProtocol()).isTrue();
    }

    @Test
    public void failed_reconnection_keeps_the_protocol_version_the_client_negotiated() {
        // given: a client that negotiated a newer modern version than the one it probes with
        McpTransport transport = getModernHttpTransportMock();
        String unsupportedVersion = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32022,"
                + "\"message\":\"Unsupported protocol version\",\"data\":{\"supported\":[\"2027-01-01\"]}}}";
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(unsupportedVersion))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()));
        ArgumentCaptor<Runnable> onFailureCaptor = ArgumentCaptor.forClass(Runnable.class);
        doNothing().when(transport).onFailure(onFailureCaptor.capture());
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .reconnectInterval(Duration.ZERO)
                .build();
        assertThat(client.isModernProtocol()).isTrue();

        // when: the server goes away
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        onFailureCaptor.getValue().run();

        // then: the transport advertises the negotiated version again, not the one the failed probe used
        ArgumentCaptor<String> versions = ArgumentCaptor.forClass(String.class);
        verify(transport, atLeastOnce()).setProtocolVersion(versions.capture());
        assertThat(versions.getAllValues())
                .contains(DefaultMcpClient.PROTOCOL_VERSION_MODERN)
                .last()
                .isEqualTo("2027-01-01");
    }

    @Test
    public void failed_reconnection_keeps_a_legacy_client_in_legacy_mode() {
        // given: a client connected to a legacy server over HTTP
        McpTransport transport = getLegacyHttpTransportMock();
        ArgumentCaptor<Runnable> onFailureCaptor = ArgumentCaptor.forClass(Runnable.class);
        doNothing().when(transport).onFailure(onFailureCaptor.capture());
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .reconnectInterval(Duration.ZERO)
                .build();
        assertThat(client.isModernProtocol()).isFalse();

        // when: the reconnection fails during protocol detection, after the transport was switched to modern
        String invalidRequest =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32021," + "\"message\":\"Invalid request\"}}";
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(invalidRequest));
        onFailureCaptor.getValue().run();

        // then: the transport is back in legacy mode
        ArgumentCaptor<Boolean> modes = ArgumentCaptor.forClass(Boolean.class);
        verify(transport, atLeastOnce()).setModernProtocol(modes.capture());
        assertThat(modes.getAllValues()).contains(true).last().isEqualTo(false);
        assertThat(client.isModernProtocol()).isFalse();
    }

    @Test
    public void failed_initialization_is_not_hidden_by_a_transport_that_fails_to_switch_back() {
        // given: a server that is down and a custom transport that cannot switch its protocol mode back
        McpTransport transport = getModernHttpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.failedFuture(new IOException("Connection refused")));
        IllegalStateException restoreFailure = new IllegalStateException("cannot switch the protocol mode");
        doNothing().doNothing().doThrow(restoreFailure).when(transport).setModernProtocol(anyBoolean());

        // when-then: the initialization failure is thrown, with the restore failure attached to it
        assertThatThrownBy(() -> new DefaultMcpClient.Builder()
                        .transport(transport)
                        .autoHealthCheck(false)
                        .build())
                .hasStackTraceContaining("Connection refused")
                .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(restoreFailure));
    }

    @Test
    public void should_reinitialize_when_health_check_fails() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        doThrow(new RuntimeException("server unreachable")).when(transport).checkHealth();

        final CountDownLatch restarted = new CountDownLatch(1);
        doAnswer(invocation -> {
                    restarted.countDown();
                    return null;
                })
                .when(transport)
                .start(any(McpOperationHandler.class));

        try (DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheckInterval(java.time.Duration.ofMillis(10))
                .build()) {
            assertThat(restarted.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    public void should_not_reinitialize_when_health_check_fails_after_close() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        final CountDownLatch healthCheckRunning = new CountDownLatch(1);
        final CountDownLatch neverCompletes = new CountDownLatch(1);
        doAnswer(invocation -> {
                    healthCheckRunning.countDown();
                    try {
                        neverCompletes.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("health check interrupted", e);
                    }
                    return null;
                })
                .when(transport)
                .checkHealth();

        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheckInterval(java.time.Duration.ofMillis(10))
                .build();
        assertThat(healthCheckRunning.await(5, TimeUnit.SECONDS)).isTrue();

        final CountDownLatch restarted = new CountDownLatch(1);
        doAnswer(invocation -> {
                    restarted.countDown();
                    return null;
                })
                .when(transport)
                .start(any(McpOperationHandler.class));

        client.close();

        assertThat(restarted.await(2, TimeUnit.SECONDS)).isFalse();
        verify(transport, times(1)).start(any(McpOperationHandler.class));
    }

    @Test
    public void has_an_explicit_key_only_when_one_was_set() throws Exception {
        try (DefaultMcpClient withKey = new DefaultMcpClient.Builder()
                        .transport(getMinimalMcpTransportMock())
                        .key("github")
                        .build();
                DefaultMcpClient withoutKey = new DefaultMcpClient.Builder()
                        .transport(getMinimalMcpTransportMock())
                        .build()) {

            assertThat(withKey.hasExplicitKey()).isTrue();
            assertThat(withKey.key()).isEqualTo("github");
            assertThat(withoutKey.hasExplicitKey()).isFalse();
            assertThat(withoutKey.key()).isNotBlank();
        }
    }

    @Test
    public void trusts_the_tool_hints_of_its_server_only_when_set() throws Exception {
        try (DefaultMcpClient byDefault = new DefaultMcpClient.Builder()
                        .transport(getMinimalMcpTransportMock())
                        .build();
                DefaultMcpClient trusting = new DefaultMcpClient.Builder()
                        .transport(getMinimalMcpTransportMock())
                        .trustToolHints(true)
                        .build();
                DefaultMcpClient notTrusting = new DefaultMcpClient.Builder()
                        .transport(getMinimalMcpTransportMock())
                        .trustToolHints(false)
                        .build()) {

            assertThat(byDefault.trustsToolHints()).isFalse();
            assertThat(trusting.trustsToolHints()).isTrue();
            assertThat(notTrusting.trustsToolHints()).isFalse();
        }
    }

    @Test
    public void should_throw_from_build_when_there_is_no_transport() {
        // given
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder();

        // when
        assertThatThrownBy(() -> clientBuilder.build())
                // then
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("transport")
                .hasMessageContaining("null");
    }

    @Test
    public void should_throw_from_build_when_transport_initialize_throws() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final var exception = new RuntimeException("apples");
        doThrow(exception).when(transport).sendInitializeRequest(any());
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder().transport(transport);

        // when
        assertThatThrownBy(() -> clientBuilder.build())
                // then: DefaultMcpClient's initializer wraps all exceptions
                // in its own RuntimeException at the moment
                .isInstanceOf(Throwable.class)
                .hasMessageContaining("apples");

        // and: transport should be started
        verify(transport).start(any(McpOperationHandler.class));
        // and: the transport is stopped, not closed: the caller gets no client, but keeps owning the transport
        verify(transport).stop();
        verify(transport, never()).close();
    }

    @Test
    public void should_not_react_to_transport_callbacks_if_there_is_no_object() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final var exception = new RuntimeException("apples");
        final ArgumentCaptor<Runnable> onFailureCaptor = ArgumentCaptor.forClass(Runnable.class);
        doNothing().when(transport).onFailure(onFailureCaptor.capture());
        doThrow(exception).when(transport).sendInitializeRequest(any());
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder().transport(transport);

        // and: exception was thrown during initialization (so there is no object)
        assertThatThrownBy(() -> clientBuilder.build()).isInstanceOf(Throwable.class);
        // but: some actions have occurred
        verify(transport).start(any(McpOperationHandler.class));
        verify(transport).sendInitializeRequest(any());

        // when: onFailure callback is triggered
        assertThatCode(() -> {
                    onFailureCaptor.getValue().run();
                })
                .doesNotThrowAnyException();

        // then: no further actions should be taken
        verify(transport, times(1)).start(any(McpOperationHandler.class));
        verify(transport, times(1)).sendInitializeRequest(any());
        // and: the transport was stopped once, by the failed build, and not again by the callback
        verify(transport, times(1)).stop();
        verify(transport, never()).close();
    }

    @Test
    public void should_stop_the_transport_when_the_initialization_times_out() throws Exception {
        // given: a server that never answers the initialize request, like a stdio subprocess that fails to boot
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendInitializeRequest(any())).thenReturn(new CompletableFuture<>());
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .initializationTimeout(Duration.ofMillis(100));

        // when
        assertThatThrownBy(() -> clientBuilder.build()).hasCauseInstanceOf(TimeoutException.class);

        // then: the transport started for the failed build is stopped after it was started, so that a subprocess
        // or a connection started for it does not outlive the attempt, which a Supplier<McpClient> may repeat
        InOrder inOrder = inOrder(transport);
        inOrder.verify(transport).start(any(McpOperationHandler.class));
        inOrder.verify(transport).stop();
        verify(transport, never()).close();
    }

    @Test
    public void should_stop_the_transport_when_starting_it_fails() throws Exception {
        // given: a transport that cannot start, like a stdio command that does not exist
        final McpTransport transport = getMinimalMcpTransportMock();
        doThrow(new RuntimeException("apples")).when(transport).start(any(McpOperationHandler.class));
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder().transport(transport);

        // when
        assertThatThrownBy(() -> clientBuilder.build()).hasMessageContaining("apples");

        // then
        verify(transport).stop();
        verify(transport, never()).close();
    }

    @Test
    public void should_stop_the_transport_when_the_failure_comes_after_the_initialization() throws Exception {
        // given: an initialization that succeeds, followed by a health check that cannot be scheduled
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .autoHealthCheckInterval(Duration.ZERO);

        // when
        assertThatThrownBy(() -> clientBuilder.build()).isInstanceOf(IllegalArgumentException.class);

        // then
        verify(transport).stop();
        verify(transport, never()).close();
    }

    @Test
    public void should_report_the_initialization_failure_when_stopping_the_transport_also_fails() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        doThrow(new RuntimeException("apples")).when(transport).sendInitializeRequest(any());
        doThrow(new RuntimeException("oranges")).when(transport).stop();
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder().transport(transport);

        // when
        assertThatThrownBy(() -> clientBuilder.build())
                // then: the failure of the stop does not replace the failure that matters to the caller
                .hasMessageContaining("apples");
        verify(transport).stop();
    }

    @Test
    public void should_allow_another_build_with_the_same_transport_after_a_failed_one() throws Exception {
        // given: a server that refuses the first initialization and accepts the next one, like one still booting
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("not yet")))
                .thenReturn(CompletableFuture.completedFuture(
                        JsonNodeFactory.instance.objectNode().toString()));
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY);

        // when: the first build fails and the second one, with the same transport, succeeds
        assertThatThrownBy(() -> clientBuilder.build()).hasMessageContaining("not yet");
        try (DefaultMcpClient client = clientBuilder.build()) {
            // then: the failed build stopped the transport, which the caller kept, and the next build started it again
            InOrder inOrder = inOrder(transport);
            inOrder.verify(transport).start(any(McpOperationHandler.class));
            inOrder.verify(transport).stop();
            inOrder.verify(transport).start(any(McpOperationHandler.class));
            verify(transport, never()).close();
        }
        // and: the client that was built owns the transport and closes it with itself
        verify(transport).close();
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    public void should_terminate_the_stdio_subprocess_when_the_initialization_times_out(@TempDir Path tempDir)
            throws Exception {
        // given: a real subprocess that records its PID and never answers, like a server that hangs while booting
        final Path pidFile = tempDir.resolve("pid");
        final McpTransport transport = StdioMcpTransport.builder()
                .command(List.of(
                        "sh", "-c", "echo $$ > \"$0.tmp\"; mv \"$0.tmp\" \"$0\"; exec sleep 60", pidFile.toString()))
                .build();
        final DefaultMcpClient.Builder clientBuilder = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion(DefaultMcpClient.PROTOCOL_VERSION_LEGACY)
                .initializationTimeout(Duration.ofSeconds(2));

        // when
        assertThatThrownBy(() -> clientBuilder.build()).hasCauseInstanceOf(TimeoutException.class);

        // then: the subprocess started for the failed attempt is gone
        final long pid = Long.parseLong(Files.readString(pidFile).trim());
        final var subprocess = ProcessHandle.of(pid);
        if (subprocess.isPresent()) {
            assertThat(subprocess.get().onExit()).succeedsWithin(Duration.ofSeconds(10));
        }
    }

    @Test
    public void should_list_tools() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        final ObjectNode toolsJsonResult = getToolResultJson(
                new ToolDefinition("testTool", "A test tool", new ToolArg("argument1", "string", "An argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolsJsonResult.toString()));

        // when
        final List<ToolSpecification> tools = client.listTools();

        // then
        assertThat(tools).isNotNull().hasSize(1);

        final ToolSpecification tool = tools.get(0);
        assertThat(tool.name()).isEqualTo("testTool");
        assertThat(tool.description()).isEqualTo("A test tool");
    }

    @Test
    public void should_throw_mcp_exception_when_tool_list_is_refused() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        final ObjectNode errorResponse = JsonNodeFactory.instance.objectNode();
        errorResponse.put("jsonrpc", "2.0").put("id", 1);
        errorResponse.putObject("error").put("code", -32600).put("message", "You are not allowed to use these tools");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse.toString()));

        // when + then: the server's reason reaches the caller instead of a NullPointerException
        assertThatThrownBy(client::listTools)
                .isInstanceOf(McpException.class)
                .hasMessageContaining("You are not allowed to use these tools");
    }

    @Test
    public void should_preserve_error_data_when_tool_list_is_refused() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        final ObjectNode errorResponse = JsonNodeFactory.instance.objectNode();
        errorResponse.put("jsonrpc", "2.0").put("id", 1);
        final ObjectNode error = errorResponse.putObject("error");
        error.put("code", -32001).put("message", "Rate limited");
        error.putObject("data").put("retryAfter", 5);
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse.toString()));

        final Throwable thrown = catchThrowable(client::listTools);

        assertThat(thrown).isInstanceOf(McpException.class);
        final McpException exception = (McpException) thrown;
        assertThat(exception.errorCode()).isEqualTo(-32001);
        assertThat(exception.errorCodeAsLong()).isEqualTo(-32001L);
        assertThat(exception.errorDataAsJson()).isEqualTo("{\"retryAfter\":5}");
        assertThat(exception.errorDataAsMap()).containsEntry("retryAfter", 5);
    }

    @Test
    public void should_preserve_64_bit_error_code_when_tool_list_is_refused() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();
        final ObjectNode errorResponse = JsonNodeFactory.instance.objectNode();
        errorResponse.put("jsonrpc", "2.0").put("id", 1);
        errorResponse.putObject("error").put("code", 10990201005L).put("message", "Moderation blocked");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse.toString()));

        final Throwable thrown = catchThrowable(client::listTools);

        assertThat(thrown).isInstanceOf(McpException.class).hasMessage("Code: 10990201005, message: Moderation blocked");
        final McpException exception = (McpException) thrown;
        assertThat(exception.errorCodeAsLong()).isEqualTo(10990201005L);
    }

    @Test
    public void should_notify_execute_tool_error_for_64_bit_protocol_error_code() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        final McpClientListener listener = mock(McpClientListener.class);
        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .addListener(listener)
                .build();
        final ObjectNode errorResponse = JsonNodeFactory.instance.objectNode();
        errorResponse.put("jsonrpc", "2.0").put("id", 1);
        errorResponse.putObject("error").put("code", 10990201005L).put("message", "Moderation blocked");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse.toString()));

        final Throwable thrown = catchThrowable(() ->
                client.executeTool(ToolExecutionRequest.builder().name("testTool").arguments("{}").build()));

        assertThat(thrown).isExactlyInstanceOf(ToolExecutionException.class).hasMessage("Moderation blocked");
        assertThat(((ToolExecutionException) thrown).errorCodeAsLong()).isEqualTo(10990201005L);
        verify(listener).onExecuteToolError(any(McpCallContext.class), same((ToolExecutionException) thrown));
        verify(listener, never()).afterExecuteTool(any(), any(), any());
    }

    @Test
    public void should_cache_tool_list() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .build();
        final ObjectNode toolsJsonResult = getToolResultJson(
                new ToolDefinition("testTool", "A test tool", new ToolArg("argument1", "string", "An argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolsJsonResult.toString()));

        // when: asking for tools twice
        final List<ToolSpecification> tools1 = client.listTools();
        final List<ToolSpecification> tools2 = client.listTools();

        // then: the tools are cached
        assertThat(tools2).isSameAs(tools1);
        // and: also do a sanity check
        assertThat(tools1).isNotNull().isNotEmpty();
        // and: the transport operation was executed only once
        verify(transport, times(1)).sendRequest(any(McpCallContext.class));
    }

    @Test
    public void should_evict_tool_list_cache() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .build();
        final ObjectNode toolsJsonResult = getToolResultJson(
                new ToolDefinition("testTool", "A test tool", new ToolArg("argument1", "string", "An argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolsJsonResult.toString()));

        // and: the tools are cached
        final List<ToolSpecification> tools = client.listTools();
        // and: the tool list is changed
        final ObjectNode newToolsJsonResult = getToolResultJson(new ToolDefinition(
                "testToolAnother",
                "Another test tool",
                new ToolArg("argumentAnother1", "integer", "Another argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(newToolsJsonResult.toString()));

        // when
        client.evictToolListCache();
        final List<ToolSpecification> toolsAfterEviction = client.listTools();

        // then: the tools were retrieved again
        assertThat(tools).isNotNull().isNotEmpty();
        assertThat(toolsAfterEviction).isNotNull().isNotEmpty();
        assertThat(toolsAfterEviction).isNotSameAs(tools);
        // and: the tool lists are different
        assertThat(tools.get(0).name()).isEqualTo("testTool");
        assertThat(toolsAfterEviction.get(0).name()).isEqualTo("testToolAnother");
        // and: the transport operation was executed once more after the eviction
        verify(transport, times(2)).sendRequest(any(McpCallContext.class));
    }

    @Test
    public void should_allow_to_disable_tool_list_caching() {
        // given: a client built with caching disabled
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .cacheToolList(false)
                .build();
        final ObjectNode toolsJsonResult = getToolResultJson(
                new ToolDefinition("testTool", "A test tool", new ToolArg("argument1", "string", "An argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolsJsonResult.toString()));

        // and: an initial tool list is retrieved
        final List<ToolSpecification> initialTools = client.listTools();
        // and: the tool list is changed
        final ObjectNode newToolsJsonResult = getToolResultJson(new ToolDefinition(
                "testToolAnother",
                "Another test tool",
                new ToolArg("argumentAnother1", "integer", "Another argument")));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(newToolsJsonResult.toString()));

        // when
        final List<ToolSpecification> subsequentTools = client.listTools();

        // then: the tools were retrieved again
        assertThat(initialTools).isNotNull().isNotEmpty();
        assertThat(subsequentTools).isNotNull().isNotEmpty();
        assertThat(subsequentTools).isNotSameAs(initialTools);
        // and: the tool lists are different
        assertThat(initialTools.get(0).name()).isEqualTo("testTool");
        assertThat(subsequentTools.get(0).name()).isEqualTo("testToolAnother");
        // and: the transport operation was executed as many times as tools were retrieved
        verify(transport, times(2)).sendRequest(any(McpCallContext.class));
    }

    @Test
    public void listener_should_run_before_meta_supplier() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        List<String> callOrder = new ArrayList<>();
        McpClientListener listener = new McpClientListener() {
            @Override
            public void beforeExecuteTool(McpCallContext context) {
                callOrder.add("listener");
            }
        };
        McpMetaSupplier metaSupplier = ctx -> {
            callOrder.add("meta");
            return Map.of("key", "value");
        };

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .listener(listener)
                .metaSupplier(metaSupplier)
                .build();

        // when
        callOrder.clear();
        client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        // then
        assertThat(callOrder)
                .as("Listener must run before meta supplier so that listeners can set up context "
                        + "(e.g. a tracing span) that the meta supplier can then reference")
                .containsExactly("listener", "meta");
    }

    @Test
    public void should_use_custom_tool_result_converter_for_content_responses() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .result(Map.of("value", content.get(0).get("text")))
                .resultText("custom:" + content.get(0).get("text"))
                .isError(isError)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .toolResultConverter(converter)
                .build();

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        assertThat(result.resultText()).isEqualTo("custom:ok");
        assertThat(result.result()).isEqualTo(Map.of("value", "ok"));
    }

    @Test
    public void should_use_custom_tool_result_converter_for_timeout_fallback() {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .resultText("custom-timeout:" + content.get(0).get("text"))
                .isError(isError)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                // this transport never answers anything, so leaving the protocol version to be
                // detected would spend the whole detection timeout before the test even starts
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .toolResultConverter(converter)
                .build();

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        assertThat(result.resultText()).isEqualTo("custom-timeout:There was a timeout executing the tool");
    }

    @Test
    public void should_report_a_tool_execution_timeout_as_an_error() {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .build();

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("There was a timeout executing the tool");
    }

    @Test
    public void should_report_a_tool_execution_timeout_as_an_error_on_the_reactive_path() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .build();

        ToolExecutionResult result = client.executeToolAsync(
                        ToolExecutionRequest.builder()
                                .name("test")
                                .arguments("{}")
                                .build(),
                        null)
                .get();

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("There was a timeout executing the tool");
    }

    @Test
    public void tool_timeout_cancellation_is_supplied_with_its_context_before_listeners_are_notified() {
        List<String> events = verifyTimeoutCancellationOrder(client -> client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build()));

        assertThat(events).containsExactly("meta:tools/call", "meta:cancel", "listener:error");
    }

    @Test
    public void async_tool_timeout_cancellation_is_supplied_with_its_context_before_listeners_are_notified() {
        List<String> events = verifyTimeoutCancellationOrder(client -> client.executeToolAsync(
                        ToolExecutionRequest.builder()
                                .name("test")
                                .arguments("{}")
                                .build(),
                        null)
                .join());

        assertThat(events).containsExactly("meta:tools/call", "meta:cancel", "listener:error");
    }

    /**
     * Runs an operation that times out and records, in order, the messages that the meta supplier is called with
     * and the listener error notifications. The meta supplier must get the cancellation in a context (so that,
     * e.g., a tracing span can be attached to it), and while the timed out operation is still in progress from
     * the listeners' point of view.
     */
    private static List<String> verifyTimeoutCancellationOrder(
            java.util.function.Consumer<DefaultMcpClient> operation) {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());
        List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Long> toolCallId = new AtomicReference<>();
        McpClientListener listener = new McpClientListener() {
            @Override
            public void onExecuteToolError(McpCallContext context, Throwable error) {
                events.add("listener:error");
            }
        };
        McpMetaSupplier metaSupplier = context -> {
            assertThat(context)
                    .as("the meta supplier must always get a context")
                    .isNotNull();
            if (context.message() instanceof McpCallToolRequest request) {
                toolCallId.set(request.getId());
                events.add("meta:tools/call");
            } else if (context.message() instanceof McpCancellationNotification cancellation) {
                assertThat(((McpCancellationParams) cancellation.getParams()).getRequestId())
                        .isEqualTo(toolCallId.get());
                events.add("meta:cancel");
            }
            return Map.of();
        };
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .listener(listener)
                .metaSupplier(metaSupplier)
                .build();

        operation.accept(client);

        verify(transport).sendMessage(any(McpCancellationNotification.class));
        return events;
    }

    @Test
    public void cancelling_async_tool_future_cancels_transport_request() {
        McpTransport transport = getMinimalMcpTransportMock();
        McpClientListener listener = mock(McpClientListener.class);
        CompletableFuture<String> transportFuture = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(transportFuture);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .toolExecutionTimeout(java.time.Duration.ofSeconds(30))
                .build();

        CompletableFuture<ToolExecutionResult> resultFuture = client.executeToolAsync(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), null);

        ArgumentCaptor<McpCallContext> requestCaptor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport).sendRequest(requestCaptor.capture());
        Long requestId = requestCaptor.getValue().message().getId();

        assertThat(resultFuture.cancel(true)).isTrue();
        assertThat(resultFuture.isCancelled()).isTrue();
        assertThat(transportFuture.isCancelled())
                .as("cancelling the client future must abort the in-flight transport request")
                .isTrue();

        ArgumentCaptor<McpClientMessage> cancellationCaptor = ArgumentCaptor.forClass(McpClientMessage.class);
        verify(transport).sendMessage(cancellationCaptor.capture());
        McpCancellationNotification cancellation = (McpCancellationNotification) cancellationCaptor.getValue();
        McpCancellationParams params = (McpCancellationParams) cancellation.getParams();
        assertThat(params.getRequestId()).isEqualTo(requestId);
        assertThat(params.getReason()).isEqualTo("Cancelled");
        McpCallContext context = requestCaptor.getValue();
        verify(listener).beforeExecuteTool(same(context));
        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onExecuteToolError(same(context), errorCaptor.capture());
        assertThat(errorCaptor.getValue()).isInstanceOf(CancellationException.class);
        verify(listener, never()).afterExecuteTool(any(), any(), any());
    }

    @Test
    public void async_tool_execution_cancelled_by_server_fails_with_cancellation_exception() {
        McpTransport transport = getMinimalMcpTransportMock();
        McpClientListener listener = mock(McpClientListener.class);
        CompletableFuture<String> transportFuture = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(transportFuture);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .toolExecutionTimeout(java.time.Duration.ofSeconds(30))
                .build();

        CompletableFuture<ToolExecutionResult> resultFuture = client.executeToolAsync(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), null);
        transportFuture.completeExceptionally(new CancellationException("cancelled by the server"));

        // same as the blocking executeTool(), which surfaces a server-side cancellation as CancellationException
        assertThat(resultFuture
                        .handle((result, error) -> unwrapCompletionException(error))
                        .join())
                .isInstanceOf(CancellationException.class)
                .hasMessage("cancelled by the server");

        ArgumentCaptor<McpCallContext> requestCaptor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport).sendRequest(requestCaptor.capture());
        McpCallContext context = requestCaptor.getValue();
        verify(listener).beforeExecuteTool(same(context));
        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onExecuteToolError(same(context), errorCaptor.capture());
        assertThat(errorCaptor.getValue())
                .isInstanceOf(CancellationException.class)
                .hasMessage("cancelled by the server");
        verify(listener, never()).afterExecuteTool(any(), any(), any());
    }

    @Test
    public void cancelling_async_tool_future_does_not_send_notification_for_modern_http() {
        McpTransport transport = getModernHttpTransportMock();
        McpClientListener listener = mock(McpClientListener.class);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .autoHealthCheck(false)
                .listener(listener)
                .toolExecutionTimeout(java.time.Duration.ofSeconds(30))
                .build();

        CompletableFuture<String> transportFuture = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(transportFuture);

        CompletableFuture<ToolExecutionResult> resultFuture = client.executeToolAsync(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), null);

        assertThat(resultFuture.cancel(true)).isTrue();
        assertThat(resultFuture.isCancelled()).isTrue();
        assertThat(transportFuture.isCancelled()).isTrue();
        verify(transport, never()).sendMessage(any(McpCancellationNotification.class));
        ArgumentCaptor<McpCallContext> contextCaptor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(listener).beforeExecuteTool(contextCaptor.capture());
        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onExecuteToolError(same(contextCaptor.getValue()), errorCaptor.capture());
        assertThat(errorCaptor.getValue()).isInstanceOf(CancellationException.class);
        verify(listener, never()).afterExecuteTool(any(), any(), any());
    }

    @Test
    public void cancelling_async_tool_future_during_server_cancellation_notifies_listener_once() {
        McpTransport transport = getMinimalMcpTransportMock();
        McpClientListener listener = mock(McpClientListener.class);
        CompletableFuture<String> transportFuture = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(transportFuture);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .toolExecutionTimeout(java.time.Duration.ofSeconds(30))
                .build();

        CompletableFuture<ToolExecutionResult> resultFuture = client.executeToolAsync(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), null);
        doAnswer(invocation -> {
                    resultFuture.cancel(true);
                    return null;
                })
                .when(listener)
                .onExecuteToolError(any(), any());

        transportFuture.completeExceptionally(new CancellationException("cancelled by the server"));

        assertThat(resultFuture.isCancelled()).isTrue();
        assertThat(transportFuture.isCancelled()).isTrue();
        ArgumentCaptor<McpCallContext> contextCaptor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(listener).beforeExecuteTool(contextCaptor.capture());
        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onExecuteToolError(same(contextCaptor.getValue()), errorCaptor.capture());
        assertThat(errorCaptor.getValue())
                .isInstanceOf(CancellationException.class)
                .hasMessage("cancelled by the server");
        verify(listener, never()).afterExecuteTool(any(), any(), any());
        verify(transport).sendMessage(any(McpCancellationNotification.class));
    }

    @Test
    public void async_tool_execution_sends_mcp_param_headers() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        AtomicReference<McpCallContext> toolCallContext = new AtomicReference<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpCallContext context = invocation.getArgument(0);
            if (context.message() instanceof McpCallToolRequest) {
                toolCallContext.set(context);
                return CompletableFuture.completedFuture(
                        buildToolCompleteResponse("done").toString());
            }
            if (context.message() instanceof McpListToolsRequest) {
                return CompletableFuture.completedFuture(toolsListWithParamHeader());
            }
            return CompletableFuture.completedFuture(getDiscoverResult().toString());
        });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        // the tool list has to be known before the header mapping can be looked up in it
        client.listTools();

        ToolExecutionResult result = client.executeToolAsync(
                        ToolExecutionRequest.builder()
                                .name("regionEcho")
                                .arguments("{\"region\": \"us-west1\", \"value\": \"hello\"}")
                                .build(),
                        null)
                .get();

        assertThat(result.resultText()).isEqualTo("done");
        assertThat(toolCallContext.get().mcpParamHeaders()).isEqualTo(Map.of("Region", "us-west1"));
    }

    @Test
    public void multi_round_trip_retry_sends_mcp_param_headers() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        List<McpCallContext> toolCallContexts = new ArrayList<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpCallContext context = invocation.getArgument(0);
            if (context.message() instanceof McpCallToolRequest) {
                toolCallContexts.add(context);
                return CompletableFuture.completedFuture(
                        toolCallContexts.size() == 1
                                ? buildInputRequiredResponse(true, false).toString()
                                : buildToolCompleteResponse("done").toString());
            }
            if (context.message() instanceof McpListToolsRequest) {
                return CompletableFuture.completedFuture(toolsListWithParamHeader());
            }
            return CompletableFuture.completedFuture(getDiscoverResult().toString());
        });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        client.listTools();

        ToolExecutionResult result = client.executeTool(ToolExecutionRequest.builder()
                .name("regionEcho")
                .arguments("{\"region\": \"us-west1\", \"value\": \"hello\"}")
                .build());

        assertThat(result.resultText()).isEqualTo("done");
        // both the first attempt and the retry have to carry the header mapping
        assertThat(toolCallContexts).hasSize(2);
        assertThat(toolCallContexts.get(0).mcpParamHeaders()).isEqualTo(Map.of("Region", "us-west1"));
        assertThat(toolCallContexts.get(1).mcpParamHeaders()).isEqualTo(Map.of("Region", "us-west1"));
    }

    @Test
    public void should_pass_the_error_flag_to_a_custom_tool_result_converter_on_timeout() {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .resultText(String.valueOf(content.get(0).get("text")))
                .isError(isError)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .toolResultConverter(converter)
                .build();

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("There was a timeout executing the tool");
    }

    @Test
    public void should_not_report_a_successful_tool_execution_as_an_error() {
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        DefaultMcpClient client =
                new DefaultMcpClient.Builder().transport(transport).build();

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        assertThat(result.isError()).isFalse();
        assertThat(result.resultText()).isEqualTo("ok");
    }

    @Test
    public void should_use_custom_tool_result_converter_for_listener_application_level_error_path() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        ObjectNode resultNode = toolResult.putObject("result");
        resultNode.put("isError", true);
        resultNode.putArray("content").addObject().put("type", "text").put("text", "bad");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        class CapturingListener implements McpClientListener {
            ToolExecutionResult toolResult;

            @Override
            public void afterExecuteTool(McpCallContext context, ToolExecutionResult result, Map<String, Object> raw) {
                this.toolResult = result;
            }
        }

        CapturingListener listener = new CapturingListener();
        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .result(Map.of("message", content.get(0).get("text")))
                .resultText("custom-error")
                .isError(isError)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .listener(listener)
                .toolResultConverter(converter)
                .build();

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("custom-error");

        assertThat(listener.toolResult).isNotNull();
        assertThat(listener.toolResult.resultText()).isEqualTo("custom-error");
        assertThat(listener.toolResult.result()).isEqualTo(Map.of("message", "bad"));
        assertThat(listener.toolResult.isError()).isTrue();
    }

    @Test
    public void should_throw_for_application_level_error_even_if_custom_converter_does_not_propagate_is_error()
            throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        ObjectNode resultNode = toolResult.putObject("result");
        resultNode.put("isError", true);
        resultNode.putArray("content").addObject().put("type", "text").put("text", "bad");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .resultText((String) content.get(0).get("text"))
                .isError(false)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .toolResultConverter(converter)
                .build();

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("bad");
    }

    @Test
    public void should_throw_tool_execution_exception_for_application_level_error_with_multiple_result_contents()
            throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        ObjectNode resultNode = toolResult.putObject("result");
        resultNode.put("isError", true);
        resultNode.putArray("content").addObject().put("type", "text").put("text", "bad");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .resultContents(List.of(TextContent.from("bad"), TextContent.from("details")))
                .isError(isError)
                .build();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .toolResultConverter(converter)
                .build();

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("bad\ndetails");
    }

    /**
     * Verify that when a tool list operation returns a cursor, the client
     * proceeds to another request using that cursor.
     */
    @Test
    public void should_paginate_tool_list_using_cursor() throws Exception {
        // given
        final McpTransport transport = getMinimalMcpTransportMock();
        final DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .build();

        // first page: 2 tools + nextCursor
        final ObjectNode firstPage = getToolResultJson(
                new ToolDefinition("tool1", "First tool"), new ToolDefinition("tool2", "Second tool"));
        ((ObjectNode) firstPage.get("result")).put("nextCursor", "cursor-page2");

        // second page: 1 tool, no nextCursor
        final ObjectNode secondPage = getToolResultJson(new ToolDefinition("tool3", "Third tool"));

        final ArgumentCaptor<McpCallContext> callCaptor = ArgumentCaptor.forClass(McpCallContext.class);
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(firstPage.toString()))
                .thenReturn(CompletableFuture.completedFuture(secondPage.toString()));

        // when
        final List<ToolSpecification> tools = client.listTools();

        // then: all tools from both pages are returned
        assertThat(tools).hasSize(3);
        assertThat(tools.stream().map(ToolSpecification::name).collect(Collectors.toList()))
                .containsExactly("tool1", "tool2", "tool3");

        // and: the transport was called exactly twice
        verify(transport, times(2)).sendRequest(callCaptor.capture());

        // and: the first request has no cursor
        McpListToolsRequest firstRequest =
                (McpListToolsRequest) callCaptor.getAllValues().get(0).message();
        assertThat(firstRequest.getParams()).isNull();

        // and: the second request carries the cursor from the first response
        McpListToolsRequest secondRequest =
                (McpListToolsRequest) callCaptor.getAllValues().get(1).message();
        assertThat(secondRequest.getParams()).isInstanceOf(McpListToolsParams.class);
        assertThat(((McpListToolsParams) secondRequest.getParams()).getCursor()).isEqualTo("cursor-page2");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void should_use_literal_dotted_property_for_mcp_param_header() throws Exception {
        McpTransport transport = getModernHttpTransportMock();
        ObjectNode toolList = getToolResultJson(new ToolDefinition(
                "dottedTool",
                "Dotted property",
                new ToolArg("config.region", "string", "Region"),
                new ToolArg("region", "string", "Region")));
        ObjectNode properties = (ObjectNode)
                toolList.get("result").get("tools").get(0).get("inputSchema").get("properties");
        ((ObjectNode) properties.get("config.region")).put("x-mcp-header", "Literal-Region");
        ((ObjectNode) properties.get("region")).put("x-mcp-header", "Top-Region");
        properties
                .putObject("config")
                .put("type", "object")
                .putObject("properties")
                .putObject("region")
                .put("type", "string")
                .put("x-mcp-header", "Nested-Region");
        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(toolList.toString()))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        DefaultMcpClient client = createMcpClient(transport);
        List<ToolSpecification> tools = client.listTools();
        Map<List<String>, String> headerMappings =
                (Map<List<String>, String>) tools.get(0).metadata().get(McpToolMetadataKeys.MCP_PARAM_HEADERS);
        assertThat(headerMappings)
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        List.of("config.region"),
                        "Literal-Region",
                        List.of("config", "region"),
                        "Nested-Region",
                        List.of("region"),
                        "Top-Region"));
        client.executeTool(ToolExecutionRequest.builder()
                .name("dottedTool")
                .arguments("{\"config.region\":\"literal\",\"config\":{\"region\":\"nested\"},\"region\":\"top\"}")
                .build());

        ArgumentCaptor<McpCallContext> captor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport, times(3)).sendRequest(captor.capture());
        assertThat(captor.getAllValues().get(2).mcpParamHeaders())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("Literal-Region", "literal", "Nested-Region", "nested", "Top-Region", "top"));
    }

    @Test
    public void meta_supplier_should_not_drop_progress_token() throws Exception {
        final McpTransport transport = getMinimalMcpTransportMock();

        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .progressHandler(notification -> {})
                .metaSupplier(context -> Map.of("tenant", "acme"))
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        ArgumentCaptor<McpCallContext> captor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport).sendRequest(captor.capture());
        McpClientRequest request = (McpClientRequest) captor.getValue().message();
        Map<String, Object> meta = request.getParams().getMeta();

        // The user-supplied _meta must not overwrite the framework-managed progressToken.
        assertThat(meta).containsKey("tenant");
        assertThat(meta).containsKey("progressToken");
    }

    @Test
    public void modern_protocol_should_inject_required_meta_fields() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        // First call is server/discover, second is the tool call
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        DefaultMcpClient client = createMcpClient(transport);

        client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        ArgumentCaptor<McpCallContext> captor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport, times(2)).sendRequest(captor.capture());
        // The second call is the tool execution (first is discover)
        McpClientRequest toolRequest =
                (McpClientRequest) captor.getAllValues().get(1).message();
        Map<String, Object> meta = toolRequest.getParams().getMeta();

        assertThat(meta).containsKey("io.modelcontextprotocol/protocolVersion");
        assertThat(meta.get("io.modelcontextprotocol/protocolVersion")).isEqualTo("2026-07-28");
        assertThat(meta).containsKey("io.modelcontextprotocol/clientInfo");
        assertThat(meta).containsKey("io.modelcontextprotocol/clientCapabilities");
    }

    @Test
    public void modern_protocol_meta_should_not_be_overwritten_by_user_supplier() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode toolResult = JsonNodeFactory.instance.objectNode();
        toolResult
                .putObject("result")
                .putArray("content")
                .addObject()
                .put("type", "text")
                .put("text", "ok");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()))
                .thenReturn(CompletableFuture.completedFuture(toolResult.toString()));

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .metaSupplier(context -> Map.of(
                        "io.modelcontextprotocol/protocolVersion", "SHOULD-NOT-APPEAR",
                        "custom-key", "custom-value"))
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());

        ArgumentCaptor<McpCallContext> captor = ArgumentCaptor.forClass(McpCallContext.class);
        verify(transport, times(3)).sendRequest(captor.capture());
        McpClientRequest toolRequest =
                (McpClientRequest) captor.getAllValues().get(2).message();
        Map<String, Object> meta = toolRequest.getParams().getMeta();

        // Protocol-level fields must take precedence over user-supplied values
        assertThat(meta.get("io.modelcontextprotocol/protocolVersion")).isEqualTo("2026-07-28");
        // User-supplied custom fields should still be present
        assertThat(meta.get("custom-key")).isEqualTo("custom-value");
    }

    // ========== MRTR tests ==========

    @Test
    public void mrtr_requestState_only_should_retry_and_succeed() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode inputRequired = buildInputRequiredResponse(true, false);
        ObjectNode complete = buildToolCompleteResponse("done");

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString())) // discover
                .thenReturn(CompletableFuture.completedFuture(
                        inputRequired.toString())) // first tool call -> input_required
                .thenReturn(CompletableFuture.completedFuture(complete.toString())); // retry -> complete

        DefaultMcpClient client = createMcpClient(transport);

        ToolExecutionResult result = client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build());
        assertThat(result.resultText()).isEqualTo("done");

        // 4 calls: discover, first tool call, retry
        verify(transport, times(3)).sendRequest(any(McpCallContext.class));
    }

    @Test
    public void mrtr_retry_timeout_cancels_retry_request_and_notifies_server() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);
        CompletableFuture<String> retryNeverCompletes = new CompletableFuture<>();

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(
                        buildInputRequiredResponse(true, false).toString()))
                .thenAnswer(invocation -> {
                    McpCallContext retryContext = invocation.getArgument(0);
                    Long retryRequestId = retryContext.message().getId();
                    handlerRef.get().expectResponse(retryRequestId, retryNeverCompletes);
                    return retryNeverCompletes;
                });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        try {
            client.executeTool(
                    ToolExecutionRequest.builder().name("test").arguments("{}").build());

            ArgumentCaptor<McpCallContext> requestCaptor = ArgumentCaptor.forClass(McpCallContext.class);
            verify(transport, times(3)).sendRequest(requestCaptor.capture());
            Long retryRequestId =
                    ((McpClientRequest) requestCaptor.getAllValues().get(2).message()).getId();

            java.lang.reflect.Field pendingOperationsField =
                    DefaultMcpClient.class.getDeclaredField("pendingOperations");
            pendingOperationsField.setAccessible(true);
            Map<?, ?> pendingOperations = (Map<?, ?>) pendingOperationsField.get(client);
            assertThat(pendingOperations.containsKey(retryRequestId)).isFalse();
            assertThat(retryNeverCompletes.isCancelled()).isTrue();

            ArgumentCaptor<McpClientMessage> cancellationCaptor = ArgumentCaptor.forClass(McpClientMessage.class);
            verify(transport).sendMessage(cancellationCaptor.capture());
            McpCancellationNotification cancellation = (McpCancellationNotification) cancellationCaptor.getValue();
            McpCancellationParams params = (McpCancellationParams) cancellation.getParams();
            assertThat(params.getRequestId()).isEqualTo(retryRequestId);
        } finally {
            client.close();
        }
    }

    @Test
    public void mrtr_with_inputRequests_should_throw() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode inputRequired = buildInputRequiredResponse(true, true);

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString()));

        DefaultMcpClient client = createMcpClient(transport);

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("inputRequests");
    }

    @Test
    public void mrtr_max_retries_exceeded_should_throw() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode inputRequired = buildInputRequiredResponse(true, false);

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString())) // attempt 1
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString())) // retry 1
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString())) // retry 2
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString())); // retry 3 -> exceeds limit

        DefaultMcpClient client = createMcpClient(transport);

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("retry limit");
    }

    @Test
    public void mrtr_max_retries_exceeded_should_be_reported_to_listeners() {
        final McpTransport transport = getModernMcpTransportMock();
        ObjectNode inputRequired = buildInputRequiredResponse(true, false);
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString()));
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = createMcpClient(transport, listener);

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .hasMessageContaining("retry limit");

        ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onExecuteToolError(any(McpCallContext.class), error.capture());
        assertThat(error.getValue()).hasMessageContaining("retry limit");
    }

    @Test
    public void mrtr_max_retries_exceeded_for_resource_should_be_reported_to_listeners() {
        final McpTransport transport = getModernMcpTransportMock();
        ObjectNode inputRequired = buildInputRequiredResponse(true, false);
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString()));
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = createMcpClient(transport, listener);

        assertThatThrownBy(() -> client.readResource("file:///test")).hasMessageContaining("retry limit");

        ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        verify(listener).onResourceGetError(any(McpCallContext.class), error.capture());
        assertThat(error.getValue()).hasMessageContaining("retry limit");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void interrupted_tool_execution_should_be_reported_to_listeners(boolean cancellationFails) {
        final McpTransport transport = getMinimalMcpTransportMock();
        if (cancellationFails) {
            doThrow(new IllegalStateException("transport closed"))
                    .when(transport)
                    .sendMessage(any(McpCancellationNotification.class));
        }
        CompletableFuture<String> pending = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(pending);
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .build();

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                            .name("test")
                            .arguments("{}")
                            .build()))
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            // clear the interrupt flag, so that it doesn't affect other tests
            Thread.interrupted();
        }

        assertThat(pending.isCancelled()).isTrue();
        verify(transport).sendMessage(any(McpCancellationNotification.class));
        verify(listener).onExecuteToolError(any(McpCallContext.class), any(RuntimeException.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void interrupt_during_tool_retry_cancels_only_the_in_flight_request(boolean sharedChannel) throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        when(transport.requiresCancellationNotification()).thenReturn(sharedChannel);
        CountDownLatch retrySent = new CountDownLatch(1);
        CompletableFuture<String> pending = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(
                        buildInputRequiredResponse(true, false).toString()))
                .thenAnswer(invocation -> {
                    retrySent.countDown();
                    return pending;
                });

        try (DefaultMcpClient client = createMcpClient(transport)) {
            ToolExecutionRequest request =
                    ToolExecutionRequest.builder().name("test").arguments("{}").build();
            assertInterruptStatusRestored(() -> client.executeTool(request), retrySent);
            assertThat(pending.isCancelled()).isTrue();
        }

        if (sharedChannel) {
            ArgumentCaptor<McpCallContext> calls = ArgumentCaptor.forClass(McpCallContext.class);
            verify(transport, times(3)).sendRequest(calls.capture());
            ArgumentCaptor<McpClientMessage> sent = ArgumentCaptor.forClass(McpClientMessage.class);
            verify(transport).sendMessage(sent.capture());
            McpCancellationParams params =
                    (McpCancellationParams) ((McpCancellationNotification) sent.getValue()).getParams();
            assertThat(params.getRequestId())
                    .isEqualTo(calls.getValue().message().getId());
        } else {
            verify(transport, never()).sendMessage(any(McpCancellationNotification.class));
        }
    }

    @Test
    public void interrupted_resource_read_should_be_reported_to_listeners() {
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = createClientWithPendingOperations(listener);

        runInterrupted(() -> client.readResource("file:///test"));

        verify(listener).onResourceGetError(any(McpCallContext.class), any(RuntimeException.class));
    }

    @Test
    public void interrupted_prompt_get_should_be_reported_to_listeners() {
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = createClientWithPendingOperations(listener);

        runInterrupted(() -> client.getPrompt("test", Map.of()));

        verify(listener).onPromptGetError(any(McpCallContext.class), any(RuntimeException.class));
    }

    private static DefaultMcpClient createClientWithPendingOperations(McpClientListener listener) {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .build();
    }

    private static void runInterrupted(ThrowingCallable operation) {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(operation).hasCauseInstanceOf(InterruptedException.class);
        } finally {
            // clear the interrupt flag, so that it doesn't affect other tests
            Thread.interrupted();
        }
    }

    @Test
    public void tool_timeout_cancellation_is_supplied_with_the_invocation_context_of_the_tool_call() {
        final McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());
        InvocationContext invocationContext = InvocationContext.builder().build();
        AtomicReference<McpCallContext> cancellationContext = new AtomicReference<>();
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(1))
                .metaSupplier(context -> {
                    if (context.message() instanceof McpCancellationNotification) {
                        cancellationContext.set(context);
                    }
                    return Map.of();
                })
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), invocationContext);

        assertThat(cancellationContext.get()).isNotNull();
        assertThat(cancellationContext.get().invocationContext()).isSameAs(invocationContext);
    }

    @Test
    public void async_tool_execution_failing_to_send_should_be_reported_to_listeners() {
        final McpTransport transport = getMinimalMcpTransportMock();
        IllegalStateException failure = new IllegalStateException("transport is closed");
        when(transport.sendRequest(any(McpCallContext.class))).thenThrow(failure);
        McpClientListener listener = mock(McpClientListener.class);
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .listener(listener)
                .build();

        CompletableFuture<ToolExecutionResult> result = client.executeToolAsync(
                ToolExecutionRequest.builder().name("test").arguments("{}").build(), null);

        assertThat(result).isCompletedExceptionally();
        verify(listener).onExecuteToolError(any(McpCallContext.class), same(failure));
    }

    private static DefaultMcpClient createMcpClient(McpTransport transport, McpClientListener listener) {
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .subscribeToToolListChanges(false)
                .listener(listener)
                .build();
    }

    private static DefaultMcpClient createMcpClient(McpTransport transport) {
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .subscribeToToolListChanges(false)
                .build();
        return client;
    }

    @Test
    public void mrtr_without_requestState_or_inputRequests_should_throw() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode inputRequired = buildInputRequiredResponse(false, false);

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(inputRequired.toString()));

        DefaultMcpClient client = createMcpClient(transport);

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("without requestState");
    }

    @Test
    public void mrtr_unknown_resultType_should_throw() throws Exception {
        final McpTransport transport = getModernMcpTransportMock();

        ObjectNode unknownType = JsonNodeFactory.instance.objectNode();
        ObjectNode result = unknownType.putObject("result");
        result.put("resultType", "partial");
        result.putArray("content").addObject().put("type", "text").put("text", "ok");

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(unknownType.toString()));

        DefaultMcpClient client = createMcpClient(transport);

        assertThatThrownBy(() -> client.executeTool(ToolExecutionRequest.builder()
                        .name("test")
                        .arguments("{}")
                        .build()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Unexpected resultType");
    }

    private static ObjectNode buildInputRequiredResponse(boolean withRequestState, boolean withInputRequests) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        ObjectNode result = node.putObject("result");
        result.put("resultType", "input_required");
        if (withRequestState) {
            result.put("requestState", "opaque-state-token");
        }
        if (withInputRequests) {
            ObjectNode inputRequests = result.putObject("inputRequests");
            ObjectNode req = inputRequests.putObject("req1");
            req.put("method", "sampling/createMessage");
            req.putObject("params");
        }
        return node;
    }

    private static ObjectNode buildToolCompleteResponse(String text) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        ObjectNode result = node.putObject("result");
        result.put("resultType", "complete");
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return node;
    }

    @Test
    public void silent_server_falls_back_to_legacy_within_the_protocol_detection_timeout() {
        // a server that simply ignores the unknown server/discover request
        McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        long start = System.currentTimeMillis();
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                // the two timeouts are kept far apart so that the assertion below distinguishes
                // them by a wide margin instead of by a few hundred milliseconds, which a loaded
                // machine cannot be trusted to honour
                .protocolDetectionTimeout(java.time.Duration.ofMillis(200))
                .initializationTimeout(java.time.Duration.ofMinutes(2))
                .build();
        long elapsed = System.currentTimeMillis() - start;

        assertThat(client.isModernProtocol()).isFalse();
        verify(transport).sendInitializeRequest(any());
        // waiting anywhere near the initialization timeout means detection ignored its own
        assertThat(elapsed).isLessThan(30_000);
    }

    @Test
    public void protocol_detection_falls_back_to_the_initialization_timeout() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> new CompletableFuture<>());

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .initializationTimeout(java.time.Duration.ofMillis(200))
                .build();

        // Without an explicit protocolDetectionTimeout the detection request must not impose a
        // shorter timeout of its own, or a server that is slow to boot is misdetected as legacy.
        // This is read from the field rather than measured, because timing how long the client
        // took cannot tell the two timeouts apart reliably on a loaded machine.
        assertThat(readDuration(client, "protocolDetectionTimeout")).isEqualTo(java.time.Duration.ofMillis(200));
        assertThat(client.isModernProtocol()).isFalse();
        verify(transport).sendInitializeRequest(any());
    }

    private static java.time.Duration readDuration(DefaultMcpClient client, String fieldName) throws Exception {
        java.lang.reflect.Field field = DefaultMcpClient.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (java.time.Duration) field.get(client);
    }

    @Test
    public void an_interrupt_during_protocol_detection_fails_instead_of_falling_back_to_legacy() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        CountDownLatch detectionSent = new CountDownLatch(1);
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            detectionSent.countDown();
            return new CompletableFuture<>();
        });
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Boolean> interruptFlagKept = new AtomicReference<>();

        Thread connecting = new Thread(() -> {
            try {
                new DefaultMcpClient.Builder()
                        .transport(transport)
                        .initializationTimeout(Duration.ofMinutes(2))
                        .build();
            } catch (Throwable e) {
                failure.set(e);
                interruptFlagKept.set(Thread.currentThread().isInterrupted());
            }
        });
        connecting.start();
        assertThat(detectionSent.await(10, TimeUnit.SECONDS)).isTrue();
        connecting.interrupt();
        connecting.join(10_000);

        assertThat(connecting.isAlive()).isFalse();
        assertThat(failure.get()).hasCauseInstanceOf(InterruptedException.class);
        assertThat(interruptFlagKept.get()).isTrue();
        verify(transport, never()).sendInitializeRequest(any());
        verify(transport).stop();
    }

    @Test
    public void explicit_protocol_version_skips_the_detection_request() {
        McpTransport transport = getMinimalMcpTransportMock();

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .build();

        assertThat(client.isModernProtocol()).isFalse();
        verify(transport).sendInitializeRequest(any());
        verify(transport, never()).sendRequest(any(McpCallContext.class));
    }

    @Test
    public void legacy_health_check_restores_interrupt_status() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        CountDownLatch pingSent = new CountDownLatch(1);
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            pingSent.countDown();
            return new CompletableFuture<>();
        });
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .pingTimeout(java.time.Duration.ofSeconds(30))
                .build();

        assertInterruptStatusRestored(client::checkHealth, pingSent);
    }

    @Test
    public void modern_health_check_restores_interrupt_status() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        CountDownLatch pingSent = new CountDownLatch(1);
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    pingSent.countDown();
                    return new CompletableFuture<>();
                });
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .pingTimeout(java.time.Duration.ofSeconds(30))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        assertInterruptStatusRestored(client::checkHealth, pingSent);
    }

    @Test
    public void paginated_list_restores_interrupt_status() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        CountDownLatch listSent = new CountDownLatch(1);
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            listSent.countDown();
            return new CompletableFuture<>();
        });
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofSeconds(30))
                .build();

        assertInterruptStatusRestored(() -> client.listTools(), listSent);
    }

    private static void assertInterruptStatusRestored(ThrowingCallable operation, CountDownLatch requestSent)
            throws Exception {
        FutureTask<Boolean> interruptStatus = new FutureTask<>(() -> {
            assertThatThrownBy(operation).hasCauseInstanceOf(InterruptedException.class);
            return Thread.currentThread().isInterrupted();
        });
        Thread thread = new Thread(interruptStatus);
        thread.start();
        try {
            assertThat(requestSent.await(5, TimeUnit.SECONDS)).isTrue();
            // Sending the request can finish before the caller parks in the timed Future.get().
            await().atMost(5, TimeUnit.SECONDS).until(() -> thread.getState() == Thread.State.TIMED_WAITING);
            thread.interrupt();
            assertThat(interruptStatus.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            thread.interrupt();
            thread.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    public void tools_list_without_result_is_rejected() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"id\":1}"));
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .build();

        assertThatThrownBy(client::listTools)
                .isInstanceOf(IllegalResponseException.class)
                .hasMessage("Result does not contain 'result' element");
    }

    @Test
    public void tools_list_without_tools_element_is_rejected() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2025-11-25")
                .build();

        assertThatThrownBy(client::listTools)
                .isInstanceOf(IllegalResponseException.class)
                .hasMessage("Result does not contain 'tools' element");
    }

    @Test
    public void concurrent_list_tools_caller_fails_when_the_running_fetch_fails_with_an_error() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicInteger toolListRequests = new AtomicInteger();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpCallContext context = invocation.getArgument(0);
            if (context.message() instanceof McpListToolsRequest) {
                toolListRequests.incrementAndGet();
                fetchStarted.countDown();
                releaseFetch.await();
                throw new StackOverflowError("simulated");
            }
            return CompletableFuture.completedFuture(getDiscoverResult().toString());
        });
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = listToolsInDaemonThread(client, firstFailure);
        first.start();
        assertThat(fetchStarted.await(5, TimeUnit.SECONDS)).isTrue();
        Thread second = listToolsInDaemonThread(client, secondFailure);
        second.start();
        // wait until the second caller is parked on the fetch that the first caller is running
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (second.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(second.getState()).isEqualTo(Thread.State.WAITING);

        releaseFetch.countDown();
        first.join(5_000);
        // before the fix, the second caller waited forever for a result that never came
        second.join(5_000);

        assertThat(second.isAlive()).isFalse();
        assertThat(firstFailure.get()).isInstanceOf(StackOverflowError.class);
        assertThat(secondFailure.get()).isInstanceOf(StackOverflowError.class);
        assertThat(toolListRequests).hasValue(1);
    }

    private static Thread listToolsInDaemonThread(DefaultMcpClient client, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try {
                client.listTools();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.setDaemon(true);
        return thread;
    }

    @Test
    public void list_tools_excludes_a_tool_over_the_configured_max_tool_schema_size() {
        String toolsList = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"resultType\":\"complete\",\"tools\":["
                + "{\"name\":\"with_ref\",\"inputSchema\":{\"type\":\"object\","
                + "\"$defs\":{\"A\":{\"properties\":{\"x\":{\"type\":\"string\"}}}},"
                + "\"allOf\":[{\"$ref\":\"#/$defs/A\"}]}},"
                + "{\"name\":\"plain\",\"inputSchema\":{\"type\":\"object\"}}]}}";

        assertThat(clientListingTools(toolsList, null).listTools())
                .extracting(ToolSpecification::name)
                .containsExactly("with_ref", "plain");
        assertThat(clientListingTools(toolsList, 1).listTools())
                .extracting(ToolSpecification::name)
                .containsExactly("plain");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    public void max_tool_schema_size_must_be_greater_than_zero(int maxToolSchemaSize) {
        McpTransport transport = getModernStdioTransportMock();
        DefaultMcpClient.Builder builder =
                new DefaultMcpClient.Builder().transport(transport).maxToolSchemaSize(maxToolSchemaSize);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxToolSchemaSize must be greater than zero, but is: " + maxToolSchemaSize);
        verify(transport, never()).start(any());
        verify(transport, never()).stop();
    }

    private static DefaultMcpClient clientListingTools(String toolsList, Integer maxToolSchemaSize) {
        McpTransport transport = getModernStdioTransportMock();
        when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
            McpCallContext context = invocation.getArgument(0);
            if (context.message() instanceof McpListToolsRequest) {
                return CompletableFuture.completedFuture(toolsList);
            }
            return CompletableFuture.completedFuture(getDiscoverResult().toString());
        });
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .maxToolSchemaSize(maxToolSchemaSize)
                .build();
    }

    private static McpTransport getMinimalMcpTransportMock() {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(true);
        ObjectNode emptyJsonNode = JsonNodeFactory.instance.objectNode();
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.completedFuture(emptyJsonNode.toString()));
        return transport;
    }

    private static ObjectNode getDiscoverResult() {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        ObjectNode result = node.putObject("result");
        result.putArray("supportedVersions").add("2026-07-28");
        result.putObject("capabilities");
        result.put("resultType", "complete");
        return node;
    }

    private static McpTransport getModernStdioTransportMock() {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(true);
        ObjectNode discoverResult = getDiscoverResult();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(discoverResult.toString()));
        return transport;
    }

    private static McpTransport getModernHttpTransportMock() {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(false);
        ObjectNode discoverResult = getDiscoverResult();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(CompletableFuture.completedFuture(discoverResult.toString()));
        return transport;
    }

    private static McpTransport getLegacyHttpTransportMock() {
        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(false);
        ObjectNode emptyJsonNode = JsonNodeFactory.instance.objectNode();
        when(transport.sendInitializeRequest(any()))
                .thenReturn(CompletableFuture.completedFuture(emptyJsonNode.toString()));
        return transport;
    }

    private static McpTransport getModernMcpTransportMock() {
        return getModernStdioTransportMock();
    }

    private static ObjectNode getToolResultJson(ToolDefinition... tools) {
        final ArrayNode toolsArray = JsonNodeFactory.instance.arrayNode();
        toolsArray.addAll(Stream.of(tools)
                .map(tool -> {
                    final ObjectNode toolNode = JsonNodeFactory.instance.objectNode();
                    toolNode.put("name", tool.name());
                    toolNode.put("description", tool.description());
                    final ObjectNode inputSchema = toolNode.putObject("inputSchema");
                    inputSchema.put("type", "object");
                    final ObjectNode properties = inputSchema.putObject("properties");
                    for (ToolArg arg : tool.args) {
                        final ObjectNode argNode = properties.putObject(arg.name);
                        argNode.put("type", arg.type);
                        argNode.put("description", arg.description);
                    }
                    return toolNode;
                })
                .collect(Collectors.toList()));

        final ObjectNode rootNode = JsonNodeFactory.instance.objectNode();
        rootNode.putObject("result").set("tools", toolsArray);
        return rootNode;
    }

    /**
     * A tools/list response with a single tool whose 'region' parameter carries an
     * 'x-mcp-header' annotation, so that the client has a header mapping to apply.
     */
    private static String toolsListWithParamHeader() {
        ObjectNode tool = JsonNodeFactory.instance.objectNode();
        tool.put("name", "regionEcho");
        tool.put("description", "Echoes the region back");
        ObjectNode inputSchema = tool.putObject("inputSchema");
        inputSchema.put("type", "object");
        ObjectNode properties = inputSchema.putObject("properties");
        properties.putObject("region").put("type", "string").put("x-mcp-header", "Region");
        properties.putObject("value").put("type", "string");
        inputSchema.putArray("required").add("region").add("value");

        ArrayNode toolsArray = JsonNodeFactory.instance.arrayNode();
        toolsArray.add(tool);
        ObjectNode rootNode = JsonNodeFactory.instance.objectNode();
        rootNode.putObject("result").set("tools", toolsArray);
        return rootNode.toString();
    }

    @Test
    public void activeSubscriptions_cleared_after_unsubscribe() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        // The subscription request gets a future that never completes (simulating an open SSE stream)
        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = createMcpClient(transport);
        long subscriptionId = client.subscribeToResources(List.of("file:///test"));

        Map<Long, ?> activeSubscriptions = getActiveSubscriptions(client);
        assertThat(activeSubscriptions).containsKey(subscriptionId);

        client.unsubscribeFromResources(subscriptionId);
        assertThat(activeSubscriptions).doesNotContainKey(subscriptionId);
    }

    @Test
    public void activeSubscriptions_cleared_after_graceful_server_closure() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = createMcpClient(transport);
        long subscriptionId = client.subscribeToResources(List.of("file:///test"));
        assertThat(getActiveSubscriptions(client)).containsKey(subscriptionId);

        // The server ends the subscription gracefully, e.g. during its own shutdown
        // (see the spec's Graceful Closure) - the original subscriptions/listen request
        // finally gets its (empty) response, well after it was acknowledged.
        ObjectNode gracefulClosure = JsonNodeFactory.instance.objectNode();
        gracefulClosure.putObject("result").put("resultType", "complete");
        sseStream.complete(gracefulClosure.toString());

        assertThat(getActiveSubscriptions(client)).doesNotContainKey(subscriptionId);
    }

    @Test
    public void unsubscribe_over_http_does_not_send_cancellation_notification() throws Exception {
        McpTransport transport = getModernHttpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        long subscriptionId = client.subscribeToResources(List.of("file:///test"));
        client.unsubscribeFromResources(subscriptionId);

        assertThat(sseStream.isCancelled()).isTrue();
        verify(transport, never()).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void unsubscribe_over_stdio_sends_cancellation_notification() throws Exception {
        McpTransport transport = getModernStdioTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        long subscriptionId = client.subscribeToResources(List.of("file:///test"));
        client.unsubscribeFromResources(subscriptionId);

        assertThat(sseStream.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void subscribeToResources_throws_mcp_exception_on_immediate_server_rejection() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        // The subscription request completes immediately with a JSON-RPC error, before any
        // notifications/subscriptions/acknowledged notification is ever sent
        ObjectNode errorResponse = JsonNodeFactory.instance.objectNode();
        ObjectNode error = errorResponse.putObject("error");
        error.put("code", -32602);
        error.put("message", "Unknown resource URI");
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(errorResponse.toString()));

        DefaultMcpClient client = createMcpClient(transport);

        // The rejection must surface as an exception to the caller, not just a logged warning
        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///nonexistent")))
                .isInstanceOf(McpException.class)
                .hasMessageContaining("Unknown resource URI");

        assertThat(getActiveSubscriptions(client)).isEmpty();
    }

    @Test
    public void subscribeToResources_throws_on_transport_error_before_acknowledgement() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        // The subscription request fails with a transport error
        CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("Connection refused"));
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(failed);

        DefaultMcpClient client = createMcpClient(transport);

        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///test")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Connection refused");

        assertThat(getActiveSubscriptions(client)).isEmpty();
    }

    @Test
    public void subscribeToResources_returns_only_after_server_acknowledges() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        // Simulates an open SSE stream that stays open for the lifetime of the subscription
        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    // The server acknowledges the subscription right after accepting the request
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = createMcpClient(transport);
        long subscriptionId = client.subscribeToResources(List.of("file:///test"));

        assertThat(getActiveSubscriptions(client)).containsKey(subscriptionId);
    }

    /**
     * Unlike the test above, the acknowledgement here is deliberately delayed and delivered
     * from a separate thread, so this test can actually distinguish "blocks until acknowledged"
     * from an implementation that (bug) returns immediately regardless of the ack.
     */
    @Test
    public void subscribeToResources_blocks_until_server_sends_delayed_acknowledgement() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);
        AtomicReference<Long> capturedSubscriptionId = new AtomicReference<>();

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    capturedSubscriptionId.set(ctx.message().getId());
                    // No acknowledgement is sent yet - the test sends it later, explicitly
                    return sseStream;
                });

        DefaultMcpClient client = createMcpClient(transport);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Long> subscribeFuture = executor.submit(() -> client.subscribeToResources(List.of("file:///test")));

            // The call must still be blocked, since no acknowledgement has been sent
            Thread.sleep(200);
            assertThat(subscribeFuture.isDone()).isFalse();

            handlerRef
                    .get()
                    .onMessage(buildSubscriptionAcknowledgedNotification(capturedSubscriptionId.get(), "file:///test")
                            .toString());

            long subscriptionId = subscribeFuture.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(subscriptionId).isEqualTo(capturedSubscriptionId.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void late_acknowledgement_after_timeout_is_a_safe_no_op() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);
        AtomicReference<Long> capturedSubscriptionId = new AtomicReference<>();

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    capturedSubscriptionId.set(ctx.message().getId());
                    return sseStream;
                });

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .resourcesTimeout(java.time.Duration.ofMillis(100))
                .build();

        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///test")))
                .isInstanceOf(RuntimeException.class)
                .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);

        // The server's acknowledgement finally arrives, well after the client gave up.
        // It must be ignored rather than throw or resurrect the timed-out subscription.
        assertThatCode(() -> handlerRef
                        .get()
                        .onMessage(
                                buildSubscriptionAcknowledgedNotification(capturedSubscriptionId.get(), "file:///test")
                                        .toString()))
                .doesNotThrowAnyException();
    }

    @Test
    public void close_unblocks_a_pending_subscribeToResources_call() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        // The stream never completes and the server never acknowledges
        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(sseStream);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                // long enough that only close() (not the timeout) can unblock the call below
                .resourcesTimeout(java.time.Duration.ofSeconds(30))
                .build();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Long> subscribeFuture = executor.submit(() -> client.subscribeToResources(List.of("file:///test")));
            Thread.sleep(200);
            assertThat(subscribeFuture.isDone()).isFalse();

            client.close();

            // Not merely an IllegalStateException: cancelling the stream would complete the
            // acknowledgement with a CancellationException, which extends IllegalStateException
            // and would therefore satisfy a laxer assertion while telling the caller nothing
            assertThatThrownBy(() -> subscribeFuture.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .rootCause()
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("MCP client was closed");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void subscribeToResources_throws_if_server_never_acknowledges() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        // The stream stays open but the server never sends notifications/subscriptions/acknowledged
        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(sseStream);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .resourcesTimeout(java.time.Duration.ofMillis(100))
                .build();

        // Without a wait-for-acknowledgement fix, this call would return immediately
        // instead of timing out
        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///test")))
                .isInstanceOf(RuntimeException.class)
                .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);

        assertThat(getActiveSubscriptions(client)).isEmpty();
        assertThat(sseStream.isCancelled()).isTrue();
    }

    @Test
    public void subscribeToResources_throws_when_server_declines_the_requested_resources() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    // The server acknowledges the subscription, but the acknowledgement carries none
                    // of the requested resource subscriptions, meaning it will never send updates
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId())
                                    .toString());
                    return sseStream;
                });

        List<Throwable> reportedErrors = new ArrayList<>();
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .listener(new McpClientListener() {
                    @Override
                    public void onResourcesSubscribeError(McpCallContext context, Throwable error) {
                        reportedErrors.add(error);
                    }
                })
                .build();

        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///test")))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("declined to honour");

        assertThat(reportedErrors).hasSize(1);
        assertThat(getActiveSubscriptions(client)).isEmpty();
        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
        assertThat(sseStream.isCancelled()).isTrue();
    }

    @Test
    public void subscribeToResources_fails_fast_when_server_ends_subscription_without_acknowledging() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(sseStream);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                // long enough that a timeout, rather than the closure below, would fail the test
                .resourcesTimeout(java.time.Duration.ofSeconds(30))
                .build();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Long> subscribeFuture = executor.submit(() -> client.subscribeToResources(List.of("file:///test")));
            Thread.sleep(200);
            assertThat(subscribeFuture.isDone()).isFalse();

            // The server closes the subscription (see the spec's Graceful Closure) without ever
            // having acknowledged it, so the caller must not keep waiting for an acknowledgement
            ObjectNode gracefulClosure = JsonNodeFactory.instance.objectNode();
            gracefulClosure.putObject("result").put("resultType", "complete");
            sseStream.complete(gracefulClosure.toString());

            assertThatThrownBy(() -> subscribeFuture.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .rootCause()
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("without ever acknowledging it");
        } finally {
            executor.shutdownNow();
        }

        assertThat(getActiveSubscriptions(client)).isEmpty();
        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
    }

    @Test
    public void subscribeToResources_reports_cancellation_before_acknowledgement_to_listener() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(sseStream);

        List<Throwable> reportedErrors = new ArrayList<>();
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .resourcesTimeout(java.time.Duration.ofSeconds(30))
                .listener(new McpClientListener() {
                    @Override
                    public void onResourcesSubscribeError(McpCallContext context, Throwable error) {
                        reportedErrors.add(error);
                    }
                })
                .build();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Long> subscribeFuture = executor.submit(() -> client.subscribeToResources(List.of("file:///test")));
            Thread.sleep(200);
            assertThat(subscribeFuture.isDone()).isFalse();

            // Cancelling the stream is what unsubscribeFromResources() and a server-sent
            // notifications/cancelled both end up doing
            sseStream.cancel(true);

            assertThatThrownBy(() -> subscribeFuture.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .rootCause()
                    .isInstanceOf(java.util.concurrent.CancellationException.class);
        } finally {
            executor.shutdownNow();
        }

        assertThat(reportedErrors).hasSize(1);
        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
    }

    @Test
    public void subscribeToResources_does_not_leak_when_transport_throws_synchronously() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenThrow(new IllegalStateException("Transport is reconnecting"));

        List<Throwable> reportedErrors = new ArrayList<>();
        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .listener(new McpClientListener() {
                    @Override
                    public void onResourcesSubscribeError(McpCallContext context, Throwable error) {
                        reportedErrors.add(error);
                    }
                })
                .build();

        assertThatThrownBy(() -> client.subscribeToResources(List.of("file:///test")))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("Transport is reconnecting");

        assertThat(reportedErrors).hasSize(1);
        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
        assertThat(getActiveSubscriptions(client)).isEmpty();
    }

    @Test
    public void subscribeToResources_throws_on_malformed_server_rejection() throws Exception {
        McpTransport transport = getModernMcpTransportMock();

        // A rejection whose error object lacks the mandatory "code" and "message" fields.
        // Parsing it fails, but the caller still has to be unblocked rather than wait out the timeout
        ObjectNode malformedError = JsonNodeFactory.instance.objectNode();
        malformedError.putObject("error");

        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(CompletableFuture.completedFuture(malformedError.toString()));

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                // long enough that the call timing out, instead of failing, would fail the test
                .resourcesTimeout(java.time.Duration.ofSeconds(5))
                .build();

        // Which exception the malformed error produces is an implementation detail; what matters is
        // that the caller is told promptly instead of waiting out resourcesTimeout
        long startedAt = System.nanoTime();
        Throwable thrown = catchThrowable(() -> client.subscribeToResources(List.of("file:///test")));
        java.time.Duration elapsed = java.time.Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(thrown).isNotNull();
        assertThat(elapsed).isLessThan(java.time.Duration.ofSeconds(2));

        assertThat(getActiveSubscriptions(client)).isEmpty();
        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
    }

    @Test
    public void pendingSubscriptionAcks_cleared_after_successful_subscribe() throws Exception {
        McpTransport transport = getModernMcpTransportMock();
        AtomicReference<McpOperationHandler> handlerRef = captureMessageHandler(transport);

        CompletableFuture<String> sseStream = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenAnswer(invocation -> {
                    McpCallContext ctx = invocation.getArgument(0);
                    handlerRef
                            .get()
                            .onMessage(buildSubscriptionAcknowledgedNotification(
                                            ctx.message().getId(), "file:///test")
                                    .toString());
                    return sseStream;
                });

        DefaultMcpClient client = createMcpClient(transport);
        client.subscribeToResources(List.of("file:///test"));

        assertThat(getPendingSubscriptionAcks(client)).isEmpty();
    }

    @Test
    public void timeout_over_http_does_not_send_cancellation_notification_modern() throws Exception {
        McpTransport transport = getModernHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("slowTool").arguments("{}").build());

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, never()).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void list_timeout_over_stdio_sends_cancellation_notification_modern() throws Exception {
        McpTransport transport = getModernStdioTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        assertThatThrownBy(client::listTools).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void list_timeout_over_http_does_not_send_cancellation_notification_modern() throws Exception {
        McpTransport transport = getModernHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        assertThatThrownBy(client::listTools).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, never()).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void timeout_over_http_sends_cancellation_notification_legacy() throws Exception {
        McpTransport transport = getLegacyHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("slowTool").arguments("{}").build());

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void timeout_over_stdio_sends_cancellation_notification_modern() throws Exception {
        McpTransport transport = getModernStdioTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("slowTool").arguments("{}").build());

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void timeout_over_stdio_sends_cancellation_notification_legacy() throws Exception {
        McpTransport transport = getMinimalMcpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .toolExecutionTimeout(java.time.Duration.ofMillis(100))
                .build();

        client.executeTool(
                ToolExecutionRequest.builder().name("slowTool").arguments("{}").build());

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void resource_read_timeout_cancels_pending_request_and_sends_cancellation_notification() {
        McpTransport transport = getModernStdioTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .resourcesTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        assertThatThrownBy(() -> client.readResource("test://resource")).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void resource_read_timeout_over_http_cancels_without_cancellation_notification() {
        McpTransport transport = getModernHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(getDiscoverResult().toString()))
                .thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2026-07-28")
                .resourcesTimeout(java.time.Duration.ofMillis(100))
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();

        assertThatThrownBy(() -> client.readResource("test://resource")).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, never()).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void prompt_get_timeout_cancels_pending_request_and_sends_cancellation_notification() {
        McpTransport transport = getLegacyHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .promptsTimeout(java.time.Duration.ofMillis(100))
                .build();

        assertThatThrownBy(() -> client.getPrompt("test", Map.of())).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @Test
    public void resource_subscribe_timeout_cancels_pending_request_and_sends_cancellation_notification() {
        McpTransport transport = getLegacyHttpTransportMock();

        CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(neverCompletes);

        DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .autoHealthCheck(false)
                .protocolVersion("2025-11-25")
                .resourcesTimeout(java.time.Duration.ofMillis(100))
                .build();

        assertThatThrownBy(() -> client.subscribeToResource("test://resource")).isInstanceOf(RuntimeException.class);

        assertThat(neverCompletes.isCancelled()).isTrue();
        verify(transport, times(1)).sendMessage(any(McpClientMessage.class));
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, ?> getActiveSubscriptions(DefaultMcpClient client) throws Exception {
        java.lang.reflect.Field field = DefaultMcpClient.class.getDeclaredField("activeSubscriptions");
        field.setAccessible(true);
        return (Map<Long, ?>) field.get(client);
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, ?> getPendingSubscriptionAcks(DefaultMcpClient client) throws Exception {
        java.lang.reflect.Field field = DefaultMcpClient.class.getDeclaredField("pendingSubscriptionAcks");
        field.setAccessible(true);
        return (Map<Long, ?>) field.get(client);
    }

    /**
     * Captures the {@link McpOperationHandler} that the client hands to {@code transport.start(...)},
     * so that tests can simulate server-initiated notifications (e.g. subscription acknowledgements).
     * Must be called before the transport is passed to {@link DefaultMcpClient.Builder#build()}.
     */
    private static AtomicReference<McpOperationHandler> captureMessageHandler(McpTransport transport) {
        AtomicReference<McpOperationHandler> handlerRef = new AtomicReference<>();
        doAnswer(invocation -> {
                    handlerRef.set(invocation.getArgument(0));
                    return null;
                })
                .when(transport)
                .start(any(McpOperationHandler.class));
        return handlerRef;
    }

    /**
     * Builds the acknowledgement a spec-compliant server sends as the first message on a
     * subscription stream. {@code honouredUris} are the resource subscriptions the server agreed
     * to honour; passing none simulates a server that acknowledges but declines them all.
     */
    private static ObjectNode buildSubscriptionAcknowledgedNotification(long subscriptionId, String... honouredUris) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("jsonrpc", "2.0");
        node.put("method", "notifications/subscriptions/acknowledged");
        ObjectNode params = node.putObject("params");
        params.putObject("_meta").put("io.modelcontextprotocol/subscriptionId", subscriptionId);
        ObjectNode notifications = params.putObject("notifications");
        if (honouredUris.length > 0) {
            ArrayNode resourceSubscriptions = notifications.putArray("resourceSubscriptions");
            for (String uri : honouredUris) {
                resourceSubscriptions.add(uri);
            }
        }
        return node;
    }

    private static record ToolDefinition(String name, String description, ToolArg... args) {}

    private static record ToolArg(String name, String type, String description) {}
}
