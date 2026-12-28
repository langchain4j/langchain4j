package dev.langchain4j.rag.content.retriever;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.test.mock.MockEmbeddingModel;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EmbeddingStoreContentRetrieverAsyncTest {

    @Test
    void retrieveAsync_should_offload_both_blocking_components_when_opted_in() throws Exception {
        // Neither fake overrides the async methods, so with offloadBlocking(true) retrieveAsync offloads both the
        // embedding and the search to virtual threads — the result must match the blocking retrieve().
        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(new FakeEmbeddingModel())
                .embeddingStore(new FakeEmbeddingStore())
                .offloadBlocking(true)
                .build();

        List<Content> sync = retriever.retrieve(Query.from("hello"));
        List<Content> async = retriever.retrieveAsync(Query.from("hello")).get(5, SECONDS);

        assertThat(async).isEqualTo(sync);
        assertThat(async).extracting(c -> c.textSegment().text()).containsExactly("relevant");
    }

    @Test
    void retrieveAsync_should_keep_async_model_native_and_offload_only_the_blocking_store() throws Exception {
        // The realistic production shape: an async embedding model (e.g. OpenAI) with a blocking vector store.
        // The model must run on its native async path; only the store's blocking search is offloaded.
        AtomicInteger modelAsyncCalls = new AtomicInteger();
        AtomicInteger storeSearchCalls = new AtomicInteger();

        EmbeddingModel asyncModel = new FakeEmbeddingModel() {
            @Override
            public CompletableFuture<EmbeddingResponse> doEmbedAsync(EmbeddingRequest request) {
                modelAsyncCalls.incrementAndGet();
                return java.util.concurrent.CompletableFuture.completedFuture(doEmbed(request));
            }
        };
        FakeEmbeddingStore blockingStore = new FakeEmbeddingStore() {
            @Override
            public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
                storeSearchCalls.incrementAndGet();
                return super.search(request);
            }
        };

        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(asyncModel)
                .embeddingStore(blockingStore)
                .offloadBlocking(true)
                .build();

        List<Content> contents = retriever.retrieveAsync(Query.from("hello")).get(5, SECONDS);

        assertThat(contents).extracting(c -> c.textSegment().text()).containsExactly("relevant");
        assertThat(modelAsyncCalls).hasValue(1); // model used its native async path
        assertThat(storeSearchCalls).hasValue(1); // store's blocking search was offloaded
    }

    @Test
    void retrieveAsync_error_should_name_only_the_blocking_component() {
        // One blocking component (the store) among otherwise-async ones, not opted in: the error names only the
        // store, not the (async) model.
        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(new NativeAsyncEmbeddingModel())
                .embeddingStore(new FakeEmbeddingStore())
                .build();

        assertThatThrownBy(() -> retriever.retrieveAsync(Query.from("hello")).get(5, SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("searchAsync")
                .hasMessageNotContaining("doEmbedAsync");
    }

    @Test
    void retrieveAsync_should_fail_loudly_when_not_async_and_offload_not_opted_in() {
        // Default: the model is blocking and offloadBlocking is off, so retrieveAsync fails at runtime (not silently
        // offload) with the component's own async-unsupported exception and how to fix it.
        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(new FakeEmbeddingModel())
                .embeddingStore(new FakeEmbeddingStore())
                .build();

        assertThatThrownBy(() -> retriever.retrieveAsync(Query.from("hello")).get(5, SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("doEmbedAsync")
                .hasMessageContaining("offloadBlocking(true)");
    }

    @Test
    void retrieveAsync_should_use_native_searchAsync_when_model_and_store_support_async() throws Exception {
        // Both leaves are genuinely async (the model overrides doEmbedAsync, the store overrides searchAsync), so
        // retrieveAsync uses the native async path — it must call searchAsync, not the blocking search().
        AtomicInteger nativeSearchAsyncCalls = new AtomicInteger();
        FakeEmbeddingStore store = new FakeEmbeddingStore() {
            @Override
            public CompletableFuture<EmbeddingSearchResult<TextSegment>> searchAsync(EmbeddingSearchRequest request) {
                nativeSearchAsyncCalls.incrementAndGet();
                return java.util.concurrent.CompletableFuture.completedFuture(search(request));
            }
        };

        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(new NativeAsyncEmbeddingModel())
                .embeddingStore(store)
                .build();

        List<Content> async = retriever.retrieveAsync(Query.from("hello")).get(5, SECONDS);

        assertThat(async).extracting(c -> c.textSegment().text()).containsExactly("relevant");
        assertThat(nativeSearchAsyncCalls).hasValue(1);
    }

    @Test
    void retrieveAsync_cancellation_aborts_the_in_flight_embedding() {
        PendingEmbeddingModel model = new PendingEmbeddingModel();
        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(model)
                .embeddingStore(new FakeEmbeddingStore())
                .build();

        CompletableFuture<List<Content>> future = retriever.retrieveAsync(Query.from("hello"));
        assertThat(future).isNotDone();
        future.cancel(true);

        assertThat(model.pending).isCancelled();
    }

    @Test
    void retrieveAsync_cancellation_aborts_the_in_flight_search() {
        // async model (embed completes instantly) + a store whose search never completes, exposed to assert cancel
        CompletableFuture<EmbeddingSearchResult<TextSegment>> pendingSearch =
                new java.util.concurrent.CompletableFuture<>();
        FakeEmbeddingStore store = new FakeEmbeddingStore() {
            @Override
            public CompletableFuture<EmbeddingSearchResult<TextSegment>> searchAsync(EmbeddingSearchRequest request) {
                return pendingSearch;
            }
        };

        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(new NativeAsyncEmbeddingModel())
                .embeddingStore(store)
                .build();

        java.util.concurrent.CompletableFuture<List<Content>> future = retriever.retrieveAsync(Query.from("hello"));

        assertThat(future).isNotDone();
        assertThat(pendingSearch).isNotDone();

        future.cancel(true);

        // cancelling the retriever aborts the in-flight vector-store search
        assertThat(pendingSearch).isCancelled();
    }

    @Test
    void retrieveAsync_should_restore_the_invocation_of_the_query_for_native_calls() {
        UUID invocationId = UUID.randomUUID();
        Metadata metadata = Metadata.builder()
                .chatMessage(UserMessage.from("hello"))
                .invocationContext(
                        InvocationContext.builder().invocationId(invocationId).build())
                .build();

        assertSearchInvocation(Query.from("hello", metadata), invocationId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retrieveAsync_should_not_inherit_the_invocation_of_the_thread_completing_the_embedding(boolean inInvocation) {
        UUID invocationId = inInvocation ? UUID.randomUUID() : null;
        CurrentInvocation.runWithIdOrWithout(
                invocationId, () -> assertSearchInvocation(Query.from("hello"), invocationId));
    }

    private static void assertSearchInvocation(Query query, UUID expectedId) {
        PendingEmbeddingModel model = new PendingEmbeddingModel();
        AtomicReference<UUID> seenBySearch = new AtomicReference<>();
        FakeEmbeddingStore store = new FakeEmbeddingStore() {
            @Override
            public CompletableFuture<EmbeddingSearchResult<TextSegment>> searchAsync(EmbeddingSearchRequest request) {
                seenBySearch.set(CurrentInvocation.invocationId());
                return CompletableFuture.completedFuture(search(request));
            }
        };
        var retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(model)
                .embeddingStore(store)
                .build();

        var result = retriever.retrieveAsync(query);
        assertThat(result).isNotDone();
        UUID otherId = UUID.randomUUID();
        CurrentInvocation.runWithIdOrWithout(otherId, () -> {
            model.pending.complete(
                    model.doEmbed(EmbeddingRequest.builder().input("hello").build()));
            assertThat(CurrentInvocation.invocationId()).isEqualTo(otherId);
        });

        assertThat(result).succeedsWithin(5, SECONDS);
        assertThat(seenBySearch.get()).isEqualTo(expectedId);
    }

    @Test
    void retrieveAsync_should_run_offloaded_blocking_components_as_work_of_the_invocation() throws Exception {
        InvocationContext invocationContext =
                InvocationContext.builder().invocationId(UUID.randomUUID()).build();
        AtomicReference<UUID> seenBySearch = new AtomicReference<>();
        FakeEmbeddingStore store = new FakeEmbeddingStore() {
            @Override
            public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
                seenBySearch.set(CurrentInvocation.invocationId());
                return super.search(request);
            }
        };
        EmbeddingStoreContentRetriever retriever = EmbeddingStoreContentRetriever.builder()
                .embeddingModel(withoutAsyncSupport(MockEmbeddingModel.thatEmbeds(1f, 2f, 3f)))
                .embeddingStore(store)
                .offloadBlocking(true)
                .build();
        Metadata metadata = Metadata.builder()
                .chatMessage(UserMessage.from("hello"))
                .invocationContext(invocationContext)
                .build();

        retriever.retrieveAsync(Query.from("hello", metadata)).get(5, SECONDS);

        // the search runs on another thread, but it is still work of the invocation
        assertThat(seenBySearch.get()).isEqualTo(invocationContext.invocationId());
    }

    static class FakeEmbeddingModel implements EmbeddingModel {
        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
            return Response.from(textSegments.stream()
                    .map(s -> Embedding.from(new float[] {1f, 0f, 0f}))
                    .toList());
        }
    }

    private static class PendingEmbeddingModel extends FakeEmbeddingModel {
        final CompletableFuture<EmbeddingResponse> pending = new CompletableFuture<>();

        @Override
        public CompletableFuture<EmbeddingResponse> doEmbedAsync(EmbeddingRequest request) {
            return pending;
        }
    }

    // Genuinely async: overrides doEmbedAsync, so EmbeddingStoreContentRetriever treats the model as async-capable.
    static class NativeAsyncEmbeddingModel extends FakeEmbeddingModel {
        @Override
        public CompletableFuture<EmbeddingResponse> doEmbedAsync(EmbeddingRequest request) {
            return java.util.concurrent.CompletableFuture.completedFuture(doEmbed(request));
        }
    }

    static class FakeEmbeddingStore implements EmbeddingStore<TextSegment> {
        @Override
        public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
            EmbeddingMatch<TextSegment> match =
                    new EmbeddingMatch<>(0.9, "id-1", request.queryEmbedding(), TextSegment.from("relevant"));
            return new EmbeddingSearchResult<>(List.of(match));
        }

        @Override
        public String add(Embedding embedding) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void add(String id, Embedding embedding) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String add(Embedding embedding, TextSegment embedded) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> addAll(List<Embedding> embeddings) {
            throw new UnsupportedOperationException();
        }
    }

    private static MockEmbeddingModel withoutAsyncSupport(MockEmbeddingModel model) {
        MockEmbeddingModel withoutAsync = spy(model); // an embedding model without asynchronous support
        doAnswer(invocation -> AsyncNotSupported.failedFuture(MockEmbeddingModel.class, "doEmbedAsync"))
                .when(withoutAsync)
                .doEmbedAsync(any());
        return withoutAsync;
    }
}
