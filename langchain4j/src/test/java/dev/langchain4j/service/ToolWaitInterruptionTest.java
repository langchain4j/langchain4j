package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A blocking AI Service call that waits for tools running concurrently must stop waiting when its thread is
 * interrupted, for example by a caller's timeout, even if a tool never returns.
 */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolWaitInterruptionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    interface Assistant {
        String chat(String message);
    }

    private final CountDownLatch toolStarted = new CountDownLatch(1);
    private final CountDownLatch releaseTool = new CountDownLatch(1);

    private class Tools {
        @Tool
        String hung() throws InterruptedException {
            toolStarted.countDown();
            releaseTool.await();
            return "late";
        }

        @Tool
        String quick() {
            return "quick";
        }
    }

    @Test
    void interrupting_the_caller_ends_the_wait_for_concurrent_tools() throws Exception {
        var calls = AiMessage.from(
                ToolExecutionRequest.builder()
                        .id("1")
                        .name("hung")
                        .arguments("{}")
                        .build(),
                ToolExecutionRequest.builder()
                        .id("2")
                        .name("quick")
                        .arguments("{}")
                        .build());
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(calls, AiMessage.from("done")))
                .executeToolsConcurrently()
                .tools(new Tools())
                .build();
        var failure = new CompletableFuture<Throwable>();
        var interruptRestored = new AtomicBoolean();
        var caller = new Thread(() -> {
            try {
                failure.complete(new AssertionError("the call returned " + assistant.chat("hi")));
            } catch (Throwable error) {
                interruptRestored.set(Thread.currentThread().isInterrupted());
                failure.complete(error);
            }
        });
        try {
            caller.start();
            assertThat(toolStarted.await(TIMEOUT.toSeconds(), SECONDS)).isTrue();

            caller.interrupt();

            assertThat(failure).succeedsWithin(TIMEOUT).satisfies(error -> {
                assertThat(error).isNotInstanceOf(AssertionError.class);
                assertThat(error).hasRootCauseInstanceOf(InterruptedException.class);
            });
            assertThat(interruptRestored).isTrue();
        } finally {
            releaseTool.countDown();
            caller.join(TIMEOUT.toMillis());
        }
    }
}
