package dev.langchain4j.http.client.jdk;

import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import dev.langchain4j.internal.DefaultExecutorProvider;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;

/**
 * Watches the body of one streamed response and runs an action once a pending read has waited longer than the
 * idle timeout for data from the server. Only the time during which a read is pending counts, so a consumer that
 * takes long between two reads does not cause a timeout.
 * <p>
 * All watches share a single daemon scheduler thread, on which each watch has at most one check scheduled.
 * The thread ends after a while without any watch and is started again for the next one.
 * The action itself runs on the default executor. A watch without a timeout never schedules anything.
 */
final class StreamingIdleWatch {

    static final ScheduledThreadPoolExecutor SCHEDULER = createScheduler();

    private static final Duration MAX_NANOS = Duration.ofNanos(Long.MAX_VALUE);

    private final Duration timeout;
    private final long timeoutNanos;
    private final Consumer<HttpTimeoutException> onTimeout;

    private volatile long readStartedAt;
    private volatile boolean reading;
    private volatile boolean timedOut;

    private boolean stopped;
    private ScheduledFuture<?> check;

    /**
     * @param timeout   the idle timeout, or {@code null} for a watch that never times out
     * @param onTimeout the action to run with the timeout exception when the timeout has elapsed
     */
    StreamingIdleWatch(Duration timeout, Consumer<HttpTimeoutException> onTimeout) {
        this.timeout = timeout;
        this.timeoutNanos = timeout == null ? 0 : toNanosSaturated(timeout);
        this.onTimeout = onTimeout;
    }

    void start() {
        if (timeoutNanos > 0) {
            scheduleCheck(timeoutNanos);
        }
    }

    void readStarted() {
        readStartedAt = System.nanoTime();
        reading = true;
    }

    void readCompleted() {
        reading = false;
    }

    boolean timedOut() {
        return timedOut;
    }

    synchronized void stop() {
        stopped = true;
        if (check != null) {
            check.cancel(false);
            check = null;
        }
    }

    HttpTimeoutException timeoutException() {
        return new HttpTimeoutException(
                "No data received from the server within the streaming idle timeout of " + timeout.toMillis() + " ms");
    }

    private void check() {
        if (!reading) {
            // a read that starts from now on cannot time out earlier than one full timeout from now
            scheduleCheck(timeoutNanos);
            return;
        }
        long idleNanos = System.nanoTime() - readStartedAt;
        if (idleNanos < timeoutNanos) {
            scheduleCheck(timeoutNanos - idleNanos);
            return;
        }
        synchronized (this) {
            if (stopped) {
                return;
            }
            stopped = true;
            check = null;
        }
        timedOut = true;
        DefaultExecutorProvider.getDefaultExecutor().execute(() -> onTimeout.accept(timeoutException()));
    }

    private synchronized void scheduleCheck(long delayNanos) {
        if (!stopped) {
            check = SCHEDULER.schedule(this::check, delayNanos, NANOSECONDS);
        }
    }

    // a duration too long to count in nanoseconds means practically no limit
    private static long toNanosSaturated(Duration duration) {
        return duration.compareTo(MAX_NANOS) < 0 ? duration.toNanos() : Long.MAX_VALUE;
    }

    private static ScheduledThreadPoolExecutor createScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "langchain4j-jdk-http-client-idle-timeout");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        // let the thread end while no stream is watched
        scheduler.setKeepAliveTime(1, MINUTES);
        scheduler.allowCoreThreadTimeOut(true);
        return scheduler;
    }
}
