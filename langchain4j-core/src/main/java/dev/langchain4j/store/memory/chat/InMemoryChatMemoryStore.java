package dev.langchain4j.store.memory.chat;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;
import static java.util.Objects.requireNonNull;

import dev.langchain4j.data.message.ChatMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Implementation of {@link ChatMemoryStore} that stores state of {@link dev.langchain4j.memory.ChatMemory} (chat messages) in-memory.
 * <p>
 * This storage mechanism is transient and does not persist data across application restarts.
 */
public class InMemoryChatMemoryStore implements ChatMemoryStore {

    private record Entry(List<ChatMessage> messages, long writtenAt) {}

    private final Map<Object, List<ChatMessage>> messagesByMemoryId;
    private final Map<Object, Entry> expiringMessages;
    private final long expirationNanos;
    private final LongSupplier nanoTime;

    /**
     * Constructs a store without expiration.
     */
    public InMemoryChatMemoryStore() {
        messagesByMemoryId = new ConcurrentHashMap<>();
        expiringMessages = null;
        expirationNanos = 0;
        nanoTime = System::nanoTime;
    }

    /**
     * Expires all messages for a memory ID after the specified time since its last update.
     * Reads do not extend the lifetime. Reads and writes also reclaim expired entries for other IDs.
     * No background thread is started.
     *
     * @param expireAfterWrite a positive duration representable in nanoseconds
     * @throws IllegalArgumentException if the duration is null, zero, negative or too large
     */
    public InMemoryChatMemoryStore(Duration expireAfterWrite) {
        this(expireAfterWrite, System::nanoTime);
    }

    InMemoryChatMemoryStore(Duration expireAfterWrite, LongSupplier nanoTime) {
        ensureNotNull(expireAfterWrite, "expireAfterWrite");
        ensureTrue(!expireAfterWrite.isZero() && !expireAfterWrite.isNegative(), "expireAfterWrite must be positive");
        ensureTrue(expireAfterWrite.compareTo(Duration.ofNanos(Long.MAX_VALUE)) <= 0, "expireAfterWrite is too large");
        expirationNanos = expireAfterWrite.toNanos();
        this.nanoTime = nanoTime;
        messagesByMemoryId = null;
        expiringMessages = new LinkedHashMap<>();
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        if (expiringMessages == null) {
            return messagesByMemoryId.computeIfAbsent(memoryId, ignored -> new ArrayList<>());
        }
        synchronized (expiringMessages) {
            evictExpired(nanoTime.getAsLong());
            Entry entry = expiringMessages.get(requireNonNull(memoryId));
            return entry == null ? new ArrayList<>() : entry.messages();
        }
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        if (expiringMessages == null) {
            messagesByMemoryId.put(memoryId, messages);
            return;
        }
        requireNonNull(memoryId);
        requireNonNull(messages);
        synchronized (expiringMessages) {
            long now = nanoTime.getAsLong();
            evictExpired(now);
            // Reinsert updates at the end to keep entries in write order.
            expiringMessages.remove(memoryId);
            expiringMessages.put(memoryId, new Entry(messages, now));
        }
    }

    @Override
    public void deleteMessages(Object memoryId) {
        if (expiringMessages == null) {
            messagesByMemoryId.remove(memoryId);
            return;
        }
        synchronized (expiringMessages) {
            evictExpired(nanoTime.getAsLong());
            expiringMessages.remove(requireNonNull(memoryId));
        }
    }

    private void evictExpired(long now) {
        var entries = expiringMessages.values().iterator();
        while (entries.hasNext()) {
            if (now - entries.next().writtenAt() < expirationNanos) {
                break;
            }
            entries.remove();
        }
    }

    @Override
    public CompletableFuture<List<ChatMessage>> getMessagesAsync(Object memoryId) {
        return failOnThrow(() -> CompletableFuture.completedFuture(getMessages(memoryId)));
    }

    @Override
    public CompletableFuture<Void> updateMessagesAsync(Object memoryId, List<ChatMessage> messages) {
        return failOnThrow(() -> {
            updateMessages(memoryId, messages);
            return CompletableFuture.completedFuture(null);
        });
    }

    @Override
    public CompletableFuture<Void> deleteMessagesAsync(Object memoryId) {
        return failOnThrow(() -> {
            deleteMessages(memoryId);
            return CompletableFuture.completedFuture(null);
        });
    }
}
