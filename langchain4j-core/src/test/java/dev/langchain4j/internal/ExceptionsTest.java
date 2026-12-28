package dev.langchain4j.internal;

import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class ExceptionsTest implements WithAssertions {
    @Test
    void illegal_argument() {
        assertThat(Exceptions.illegalArgument("test %s", "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("test test");
    }

    @Test
    void runtime() {
        assertThat(Exceptions.runtime("test %s", "test"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("test test");
    }

    @Test
    void unwrapCompletionException_returns_non_wrapper_throwable_unchanged() {
        RuntimeException cause = new RuntimeException("boom");
        assertThat(Exceptions.unwrapCompletionException(cause)).isSameAs(cause);
    }

    @Test
    void unwrapCompletionException_unwraps_CompletionException() {
        RuntimeException cause = new RuntimeException("boom");
        assertThat(Exceptions.unwrapCompletionException(new CompletionException(cause)))
                .isSameAs(cause);
    }

    @Test
    void unwrapCompletionException_unwraps_ExecutionException() {
        RuntimeException cause = new RuntimeException("boom");
        assertThat(Exceptions.unwrapCompletionException(new ExecutionException(cause)))
                .isSameAs(cause);
    }

    @Test
    void unwrapCompletionException_unwraps_nested_wrappers() {
        // e.g. a blocking Future.get() (ExecutionException) bridged into CompletableFuture composition
        // (CompletionException) - the real cause must still be reachable
        RuntimeException cause = new RuntimeException("boom");
        Throwable nested = new CompletionException(new ExecutionException(cause));
        assertThat(Exceptions.unwrapCompletionException(nested)).isSameAs(cause);
    }

    @Test
    void unwrapCompletionException_returns_wrapper_unchanged_when_cause_is_null() {
        CompletionException noCause = new CompletionException(null);
        assertThat(Exceptions.unwrapCompletionException(noCause)).isSameAs(noCause);
    }

    @Test
    void unwrapCompletionException_handles_null() {
        assertThat(Exceptions.unwrapCompletionException(null)).isNull();
    }

    @Test
    void isConfigurationError_is_true_for_errors_that_happen_again_for_every_request() {
        assertThat(Exceptions.isConfigurationError(new AuthenticationException("invalid API key")))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(new ModelNotFoundException("unknown model")))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(new UnsupportedFeatureException("images are not supported")))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(new AsyncNotSupportedException("no async")))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(new IllegalArgumentException("model name must be set")))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(
                        new CompletionException(new ModelNotFoundException("unknown model"))))
                .isTrue();
        assertThat(Exceptions.isConfigurationError(
                        new ExecutionException(new AuthenticationException("invalid API key"))))
                .isTrue();
    }

    @Test
    void isConfigurationError_is_false_for_failures_of_one_request() {
        assertThat(Exceptions.isConfigurationError(new RuntimeException("down")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new TimeoutException("timed out")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new InternalServerException("502")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new ContentFilteredException("refused")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new InvalidDecisionResponseException("missing answer")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new IllegalStateException("unexpected")))
                .isFalse();
        assertThat(Exceptions.isConfigurationError(new RuntimeException(new IllegalArgumentException("nested"))))
                .isFalse();
    }
}
