package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

// getDefaultExecutorService() is deprecated but retained for back-compat; this test still exercises it.
@SuppressWarnings("deprecation")
class DefaultExecutorProviderTest {

    @AfterEach
    void clearProvider() {
        ExecutorProvider.set(null);
    }

    @Test
    void returns_builtin_default_when_no_provider_is_set() {
        // No ServiceLoader provider is registered in core's test classpath, so this is the built-in default.
        assertThat(ExecutorProvider.get()).isNull();
        assertThat(DefaultExecutorProvider.getDefaultExecutor()).isNotNull();
        assertThat(DefaultExecutorProvider.getDefaultExecutorService()).isNotNull();
    }

    @Test
    void set_and_get_round_trip() {
        ExecutorProvider provider = () -> Runnable::run;
        ExecutorProvider.set(provider);
        assertThat(ExecutorProvider.get()).isSameAs(provider);
    }

    @Test
    void executorService_provider_is_honored_by_both_accessors() {
        ExecutorService custom = Executors.newSingleThreadExecutor();
        try {
            ExecutorProvider.set(() -> custom);
            assertThat(DefaultExecutorProvider.getDefaultExecutor()).isSameAs(custom);
            // custom is an ExecutorService, so the ExecutorService accessor uses it too.
            assertThat(DefaultExecutorProvider.getDefaultExecutorService()).isSameAs(custom);
        } finally {
            custom.shutdownNow();
        }
    }

    @Test
    void bare_executor_provider_governs_getDefaultExecutor_but_not_getDefaultExecutorService() {
        Executor bareExecutor = Runnable::run; // an Executor that is NOT an ExecutorService
        ExecutorProvider.set(() -> bareExecutor);

        assertThat(DefaultExecutorProvider.getDefaultExecutor()).isSameAs(bareExecutor);
        // A bare Executor can't satisfy the ExecutorService-typed sites, so they fall back to the built-in.
        assertThat(DefaultExecutorProvider.getDefaultExecutorService())
                .isNotSameAs(bareExecutor)
                .isNotNull();
    }

    @Test
    void falls_back_to_builtin_when_provider_is_cleared() {
        Executor bareExecutor = Runnable::run;
        ExecutorProvider.set(() -> bareExecutor);
        ExecutorProvider.set(null);
        assertThat(ExecutorProvider.get()).isNull();
        assertThat(DefaultExecutorProvider.getDefaultExecutor()).isNotSameAs(bareExecutor);
    }

    @Test
    void provider_returning_null_falls_back_to_builtin() {
        ExecutorProvider.set(() -> null);
        assertThat(DefaultExecutorProvider.getDefaultExecutor()).isNotNull();
        assertThat(DefaultExecutorProvider.getDefaultExecutorService()).isNotNull();
    }

    @Test
    void contextAwareExecutor_wraps_tasks_with_captured_context() throws Exception {
        AtomicBoolean contextApplied = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);

        ExecutorProvider provider = new ExecutorProvider() {
            @Override
            public Executor executor() {
                return null;
            }

            @Override
            public CapturedContext captureContext() {
                return task -> () -> {
                    contextApplied.set(true);
                    try {
                        task.run();
                    } finally {
                        latch.countDown();
                    }
                };
            }
        };
        ExecutorProvider.set(provider);

        Executor contextAware = DefaultExecutorProvider.contextAwareExecutor();
        contextAware.execute(() -> {});

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(contextApplied).isTrue();
    }

    @Test
    void contextAwareExecutor_delegates_directly_without_provider() {
        AtomicBoolean delegateUsed = new AtomicBoolean(false);
        Executor delegate = task -> {
            delegateUsed.set(true);
            task.run();
        };

        Executor contextAware = DefaultExecutorProvider.contextAwareExecutor(delegate);
        contextAware.execute(() -> {});

        assertThat(delegateUsed).isTrue();
    }

    @Test
    void contextAwareExecutor_wraps_on_custom_delegate() throws Exception {
        AtomicReference<String> threadNameOnTask = new AtomicReference<>();
        AtomicBoolean contextApplied = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);

        ExecutorProvider provider = new ExecutorProvider() {
            @Override
            public Executor executor() {
                return null;
            }

            @Override
            public CapturedContext captureContext() {
                return task -> () -> {
                    contextApplied.set(true);
                    task.run();
                };
            }
        };
        ExecutorProvider.set(provider);

        ExecutorService custom = Executors.newSingleThreadExecutor();
        try {
            Executor contextAware = DefaultExecutorProvider.contextAwareExecutor(custom);
            contextAware.execute(() -> {
                threadNameOnTask.set(Thread.currentThread().getName());
                latch.countDown();
            });

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(contextApplied).isTrue();
            assertThat(threadNameOnTask.get())
                    .isNotEqualTo(Thread.currentThread().getName());
        } finally {
            custom.shutdownNow();
        }
    }
}
