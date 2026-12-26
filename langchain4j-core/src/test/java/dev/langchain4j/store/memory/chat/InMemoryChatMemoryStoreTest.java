package dev.langchain4j.store.memory.chat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class InMemoryChatMemoryStoreTest implements WithAssertions {
    @Test
    void test() {
        InMemoryChatMemoryStore store = new InMemoryChatMemoryStore();
        assertThat(store.getMessages("foo")).isEmpty();

        store.updateMessages("foo", Arrays.asList(new UserMessage("abc def"), new AiMessage("ghi jkl")));

        assertThat(store.getMessages("foo")).containsExactly(new UserMessage("abc def"), new AiMessage("ghi jkl"));

        store.deleteMessages("foo");

        assertThat(store.getMessages("foo")).isEmpty();
    }

    @Test
    void async() {
        InMemoryChatMemoryStore store = new InMemoryChatMemoryStore();
        assertThat(getAsync(store, "foo")).isEmpty();

        List<ChatMessage> messages = Arrays.asList(new UserMessage("abc def"), new AiMessage("ghi jkl"));
        store.updateMessagesAsync("foo", messages).toCompletableFuture().join();

        assertThat(getAsync(store, "foo")).containsExactlyElementsOf(messages);
        // async and sync views are consistent
        assertThat(store.getMessages("foo")).containsExactlyElementsOf(messages);

        store.deleteMessagesAsync("foo").toCompletableFuture().join();

        assertThat(getAsync(store, "foo")).isEmpty();
    }

    @Test
    void async_methods_should_return_failed_future_for_null_memory_id() {
        assertNullIdFailures(new InMemoryChatMemoryStore());
        assertNullIdFailures(new InMemoryChatMemoryStore(Duration.ofMinutes(1)));
    }

    private void assertNullIdFailures(InMemoryChatMemoryStore store) {

        assertThat(store.getMessagesAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(NullPointerException.class);
        assertThat(store.updateMessagesAsync(null, List.of(new UserMessage("abc def"))))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(NullPointerException.class);
        assertThat(store.deleteMessagesAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(NullPointerException.class);
    }

    @Test
    void should_expire_at_the_deadline_even_if_read_recently() {
        AtomicLong now = new AtomicLong();
        var store = new InMemoryChatMemoryStore(Duration.ofNanos(10), now::get);
        var message = new UserMessage("hello");
        store.updateMessages("a", List.of(message));

        now.set(9);
        assertThat(store.getMessages("a")).containsExactly(message);
        now.set(10);
        assertThat(getAsync(store, "a")).isEmpty();
        assertThat(store.getMessages("a")).isEmpty();
    }

    @Test
    void should_restart_expiration_only_for_the_updated_memory() {
        AtomicLong now = new AtomicLong();
        var store = new InMemoryChatMemoryStore(Duration.ofNanos(10), now::get);
        var first = new UserMessage("first");
        var second = new UserMessage("second");
        store.updateMessages("a", List.of(first));
        store.updateMessages("b", List.of(first));

        now.set(5);
        store.updateMessagesAsync("a", List.of(second)).join();
        now.set(10);
        assertThat(store.getMessages("b")).isEmpty();
        assertThat(store.getMessages("a")).containsExactly(second);
        now.set(15);
        assertThat(store.getMessages("a")).isEmpty();
    }

    @Test
    void should_allow_delete_and_reuse_before_the_original_deadline() {
        AtomicLong now = new AtomicLong();
        var store = new InMemoryChatMemoryStore(Duration.ofNanos(10), now::get);
        var message = new UserMessage("hello");
        store.updateMessages("a", List.of(message));
        store.deleteMessagesAsync("a").join();
        assertThat(store.getMessages("a")).isEmpty();
        now.set(7);
        store.updateMessages("a", List.of(message));
        now.set(10);
        assertThat(getAsync(store, "a")).containsExactly(message);
    }

    @Test
    void should_reject_invalid_expiration() {
        assertThatIllegalArgumentException().isThrownBy(() -> new InMemoryChatMemoryStore(null));
        assertThatIllegalArgumentException().isThrownBy(() -> new InMemoryChatMemoryStore(Duration.ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> new InMemoryChatMemoryStore(Duration.ofNanos(-1)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new InMemoryChatMemoryStore(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test
    void should_not_replace_messages_on_a_failed_update() {
        var store = new InMemoryChatMemoryStore(Duration.ofMinutes(1));
        var message = new UserMessage("hello");
        store.updateMessages("a", List.of(message));
        assertThat(store.updateMessagesAsync("a", null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(NullPointerException.class);
        assertThat(store.getMessages("a")).containsExactly(message);
    }

    private static List<ChatMessage> getAsync(InMemoryChatMemoryStore store, Object memoryId) {
        return store.getMessagesAsync(memoryId).toCompletableFuture().join();
    }
}
