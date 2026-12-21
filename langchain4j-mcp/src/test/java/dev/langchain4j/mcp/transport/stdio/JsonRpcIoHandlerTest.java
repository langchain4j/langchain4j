package dev.langchain4j.mcp.transport.stdio;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class JsonRpcIoHandlerTest {

    @Test
    void should_read_lines_and_pass_them_to_the_handler() {
        // given
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1}\n{\"jsonrpc\":\"2.0\",\"id\":2}\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<String> received = new ArrayList<>();

        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, received::add, false);

        // when
        handler.run();

        // then
        assertThat(received).containsExactly("{\"jsonrpc\":\"2.0\",\"id\":1}", "{\"jsonrpc\":\"2.0\",\"id\":2}");
    }

    @Test
    void a_handler_that_throws_should_not_stop_the_read_loop() {
        // a message the handler cannot process must not strand the subprocess with a dead reader
        String input = "boom\n{\"jsonrpc\":\"2.0\",\"id\":1}\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<String> received = new ArrayList<>();

        JsonRpcIoHandler handler = new JsonRpcIoHandler(
                in,
                out,
                line -> {
                    if (line.equals("boom")) {
                        throw new IllegalStateException("cannot handle this");
                    }
                    received.add(line);
                },
                false);

        // when
        handler.run();

        // then
        assertThat(received).containsExactly("{\"jsonrpc\":\"2.0\",\"id\":1}");
    }

    @Test
    void should_write_messages_with_line_separator_on_submit() throws Exception {
        // given
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, ignored -> {}, false);

        // when
        handler.submit("{\"x\":1}");

        // then
        assertThat(out.toString(UTF_8)).isEqualTo("{\"x\":1}" + System.lineSeparator());
    }

    @Test
    void should_read_multibyte_messages_as_utf8() {
        // given
        String message = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"caf\u00e9 \ud55c\uae00 \ud83d\ude80\"}";
        ByteArrayInputStream in = new ByteArrayInputStream((message + "\n").getBytes(UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<String> received = new ArrayList<>();

        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, received::add, false);

        // when
        handler.run();

        // then
        assertThat(received).containsExactly(message);
    }

    @Test
    void should_write_multibyte_messages_as_utf8() throws Exception {
        // given
        String message = "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":\"caf\u00e9 \ud55c\uae00 \ud83d\ude80\"}";
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, ignored -> {}, false);

        // when
        handler.submit(message);

        // then
        assertThat(out.toByteArray()).isEqualTo((message + System.lineSeparator()).getBytes(UTF_8));
    }

    @Test
    void should_stop_reading_after_close() throws Exception {
        // given
        BlockingInputStream in = new BlockingInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, ignored -> {}, false);

        Thread thread = new Thread(handler);
        thread.start();

        // when: IO thread is blocked on read
        assertThat(in.readStarted.await(1, TimeUnit.SECONDS)).isTrue();

        // and when: handler is closed
        handler.close();
        thread.join(1000);

        // then: reader thread exits
        assertThat(thread.isAlive()).isFalse();
    }

    @Test
    void should_propagate_io_exception_when_output_stream_fails_on_submit() {
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, failingOut, ignored -> {}, false);

        assertThatThrownBy(() -> handler.submit("{\"x\":1}"))
                .isInstanceOf(IOException.class)
                .hasMessage("Broken pipe");
    }

    @Test
    void should_propagate_io_exception_when_output_stream_flush_fails_on_submit() {
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        OutputStream failingFlushOut = new OutputStream() {
            @Override
            public void write(int b) {}

            @Override
            public void flush() throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, failingFlushOut, ignored -> {}, false);

        assertThatThrownBy(() -> handler.submit("{\"x\":1}"))
                .isInstanceOf(IOException.class)
                .hasMessage("Broken pipe");
    }

    @Test
    void should_throw_io_exception_when_submitting_after_close() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, out, ignored -> {}, false);
        handler.close();

        assertThatThrownBy(() -> handler.submit("{\"x\":1}"))
                .isInstanceOf(IOException.class)
                .hasMessage("JsonRpcIoHandler is closed");
        assertThat(out.toByteArray()).isEmpty();
    }

    @Test
    void should_still_close_input_when_closing_output_throws() throws Exception {
        BlockingInputStream in = new BlockingInputStream();
        OutputStream failingCloseOut = new OutputStream() {
            @Override
            public void write(int b) {}

            @Override
            public void close() throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        JsonRpcIoHandler handler = new JsonRpcIoHandler(in, failingCloseOut, ignored -> {}, false);

        Thread thread = new Thread(handler);
        thread.setDaemon(true);
        thread.start();
        assertThat(in.readStarted.await(1, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(handler::close).isInstanceOf(IOException.class).hasMessage("Broken pipe");
        thread.join(1000);

        assertThat(thread.isAlive()).isFalse();
    }

    @Test
    void should_close_output_before_input_and_suppress_secondary_close_exception() {
        List<String> closeOrder = new ArrayList<>();
        InputStream failingIn = new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public void close() throws IOException {
                closeOrder.add("in");
                throw new IOException("in failed");
            }
        };
        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) {}

            @Override
            public void close() throws IOException {
                closeOrder.add("out");
                throw new IOException("out failed");
            }
        };
        JsonRpcIoHandler handler = new JsonRpcIoHandler(failingIn, failingOut, ignored -> {}, false);

        assertThatThrownBy(handler::close)
                .isInstanceOf(IOException.class)
                .hasMessage("out failed")
                .satisfies(error -> assertThat(error.getSuppressed())
                        .singleElement()
                        .isInstanceOf(IOException.class)
                        .satisfies(suppressed -> assertThat(suppressed).hasMessage("in failed")));
        assertThat(closeOrder).containsExactly("out", "in");
    }

    private static class BlockingInputStream extends InputStream {

        private final CountDownLatch readStarted = new CountDownLatch(1);
        private final CountDownLatch closeCalled = new CountDownLatch(1);

        @Override
        public int read() {
            readStarted.countDown();
            try {
                closeCalled.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }

        @Override
        public void close() throws IOException {
            closeCalled.countDown();
        }
    }
}
