package dev.langchain4j.model.bedrock;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamFrame;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.eventstream.HeaderValue;
import software.amazon.awssdk.eventstream.Message;

/**
 * Runs against a local server, so no AWS account is needed. The response takes longer than the 30 seconds after which
 * the HTTP clients of the AWS SDK give up by default.
 */
class BedrockSlowResponseIT {

    private static final Duration RESPONSE_DELAY = Duration.ofSeconds(32);
    private static final Duration TIMEOUT = Duration.ofSeconds(50);

    private final SlowBedrockServer server = new SlowBedrockServer();
    private final Properties originalProperties =
            (Properties) System.getProperties().clone();

    @BeforeEach
    void startServer() throws Exception {
        System.setProperty("aws.accessKeyId", "test");
        System.setProperty("aws.secretAccessKey", "test");
        System.setProperty("aws.endpointUrlBedrockRuntime", "http://localhost:" + server.start());
    }

    @AfterEach
    void stopServer() {
        System.setProperties(originalProperties);
        server.stop();
    }

    @Test
    void should_wait_for_a_slow_response_until_the_configured_timeout() {
        BedrockChatModel model = BedrockChatModel.builder()
                .modelId("test-model")
                .timeout(TIMEOUT)
                .maxRetries(0)
                .build();
        BedrockStreamingChatModel streamingModel = BedrockStreamingChatModel.builder()
                .modelId("test-model")
                .timeout(TIMEOUT)
                .build();

        CompletableFuture<String> sync = CompletableFuture.supplyAsync(() -> model.chat("hello"));
        CompletableFuture<String> async = model.chatAsync(ChatRequest.builder()
                        .messages(UserMessage.from("hello"))
                        .build())
                .thenApply(response -> response.aiMessage().text());
        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        streamingModel.chat("hello", handler);
        CompletableFuture<String> streaming =
                CompletableFuture.supplyAsync(() -> handler.get().aiMessage().text());

        assertThat(Map.of(
                        "sync", outcome(sync),
                        "async", outcome(async),
                        "streaming", outcome(streaming)))
                .isEqualTo(Map.of("sync", "hi", "async", "hi", "streaming", "hi"));
        assertThat(server.requests).hasValue(3);
    }

    private static String outcome(CompletableFuture<String> future) {
        return future.handle((text, error) -> error == null ? text : error.toString())
                .orTimeout(90, SECONDS)
                .join();
    }

    private static class SlowBedrockServer {

        private static final String CONVERSE_RESPONSE = """
                {"output":{"message":{"role":"assistant","content":[{"text":"hi"}]}},"stopReason":"end_turn",\
                "usage":{"inputTokens":1,"outputTokens":1,"totalTokens":2}}""";

        private final AtomicInteger requests = new AtomicInteger();
        private final EventLoopGroup eventLoop = new NioEventLoopGroup(1);

        int start() throws InterruptedException {
            Channel channel = new ServerBootstrap()
                    .group(eventLoop)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(Channel channel) {
                            channel.pipeline().addLast(new ProtocolDetector());
                        }
                    })
                    .bind("localhost", 0)
                    .sync()
                    .channel();
            return ((InetSocketAddress) channel.localAddress()).getPort();
        }

        void stop() {
            eventLoop.shutdownGracefully(0, 5, SECONDS);
        }

        private void respondLater(ChannelHandlerContext context, Runnable response) {
            requests.incrementAndGet();
            context.executor().schedule(response, RESPONSE_DELAY.toSeconds(), SECONDS);
        }

        /**
         * The synchronous AWS client uses HTTP/1.1, the asynchronous one starts directly with HTTP/2.
         */
        private class ProtocolDetector extends ByteToMessageDecoder {

            @Override
            protected void decode(ChannelHandlerContext context, ByteBuf in, List<Object> out) {
                if (in.readableBytes() < 3) {
                    return;
                }
                if (in.toString(in.readerIndex(), 3, UTF_8).equals("PRI")) {
                    context.pipeline()
                            .addLast(
                                    Http2FrameCodecBuilder.forServer().build(),
                                    new Http2MultiplexHandler(new ChannelInitializer<>() {
                                        @Override
                                        protected void initChannel(Channel stream) {
                                            stream.pipeline().addLast(new Http2Handler());
                                        }
                                    }));
                } else {
                    context.pipeline()
                            .addLast(new HttpServerCodec(), new HttpObjectAggregator(1_000_000), new Http1Handler());
                }
                context.pipeline().remove(this);
            }
        }

        private class Http1Handler extends SimpleChannelInboundHandler<FullHttpRequest> {

            @Override
            protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
                respondLater(context, () -> {
                    ByteBuf body = Unpooled.copiedBuffer(CONVERSE_RESPONSE, UTF_8);
                    DefaultFullHttpResponse response =
                            new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, body);
                    response.headers()
                            .set("content-type", "application/json")
                            .set("content-length", body.readableBytes());
                    context.writeAndFlush(response);
                });
            }
        }

        private class Http2Handler extends SimpleChannelInboundHandler<Http2StreamFrame> {

            private boolean streaming;

            @Override
            protected void channelRead0(ChannelHandlerContext context, Http2StreamFrame frame) {
                if (frame instanceof Http2HeadersFrame headers) {
                    streaming = headers.headers().path().toString().endsWith("/converse-stream");
                } else if (frame instanceof Http2DataFrame data && data.isEndStream()) {
                    respondLater(context, () -> {
                        context.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                                .status("200")
                                .set(
                                        "content-type",
                                        streaming ? "application/vnd.amazon.eventstream" : "application/json")));
                        byte[] body = streaming ? converseStreamResponse() : CONVERSE_RESPONSE.getBytes(UTF_8);
                        context.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(body), true));
                    });
                }
            }
        }

        private static byte[] converseStreamResponse() {
            Map<String, String> events = new LinkedHashMap<>();
            events.put("messageStart", "{\"role\":\"assistant\"}");
            events.put("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"hi\"}}");
            events.put("contentBlockStop", "{\"contentBlockIndex\":0}");
            events.put("messageStop", "{\"stopReason\":\"end_turn\"}");
            events.put(
                    "metadata",
                    "{\"usage\":{\"inputTokens\":1,\"outputTokens\":1,\"totalTokens\":2},\"metrics\":{\"latencyMs\":1}}");

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            events.forEach((type, payload) -> new Message(
                            Map.of(
                                    ":message-type", HeaderValue.fromString("event"),
                                    ":event-type", HeaderValue.fromString(type),
                                    ":content-type", HeaderValue.fromString("application/json")),
                            payload.getBytes(UTF_8))
                    .encode(body));
            return body.toByteArray();
        }
    }
}
