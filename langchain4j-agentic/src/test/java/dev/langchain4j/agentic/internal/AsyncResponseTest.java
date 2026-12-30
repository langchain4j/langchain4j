package dev.langchain4j.agentic.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.spi.ExecutorProvider;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AsyncResponseTest {

    private final AgenticScope outerScope = DefaultAgenticScope.ephemeralAgenticScope();
    private final AgenticScope innerScope = DefaultAgenticScope.ephemeralAgenticScope();

    private ExecutorProvider previousProvider;

    @BeforeEach
    void runTasksOnTheSubmittingThread() {
        previousProvider = DefaultExecutorProvider.getProvider();
        DefaultExecutorProvider.setProvider(() -> Runnable::run);
    }

    @AfterEach
    void restoreProvider() {
        DefaultExecutorProvider.setProvider(previousProvider);
    }

    @Test
    void agents_nested_on_one_thread_are_all_found_until_each_of_them_is_over() {
        List<String> found = new ArrayList<>();

        new AsyncResponse<>(outerScope, "outer", () -> {
            found.add(running(outerScope) + "," + running(innerScope));
            new AsyncResponse<>(innerScope, "inner", () -> {
                found.add(running(outerScope) + "," + running(innerScope));
                return "inner result";
            });
            found.add(running(outerScope) + "," + running(innerScope));
            return "outer result";
        });
        found.add(running(outerScope) + "," + running(innerScope));

        assertThat(found).containsExactly("outer,null", "outer,inner", "outer,null", "null,null");
    }

    @Test
    void thread_of_an_agent_that_failed_is_not_running_it_anymore() {
        AsyncResponse<Object> response = new AsyncResponse<>(outerScope, "outer", () -> {
            throw new IllegalArgumentException("failed");
        });

        assertThat(running(outerScope)).isNull();
        assertThatThrownBy(response::blockingGet).hasMessageContaining("failed");
    }

    @Test
    void agent_without_a_name_is_found() {
        List<String> found = new ArrayList<>();

        new AsyncResponse<>(outerScope, null, () -> found.add(running(outerScope)));

        assertThat(found).doesNotContainNull().hasSize(1);
    }

    private static String running(AgenticScope scope) {
        return AsyncResponse.agentRunningOnCurrentThread(scope);
    }
}
