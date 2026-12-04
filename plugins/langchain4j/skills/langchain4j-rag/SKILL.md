---
name: langchain4j-rag
description: Implement RAG with LangChain4j — load documents, Easy RAG ingest, EmbeddingStore, and EmbeddingStoreContentRetriever on AiServices. Use when retrieving from documents, vector stores, or langchain4j-easy-rag.
---

# LangChain4j RAG

Docs: https://docs.langchain4j.dev/tutorials/rag.md · Embedding stores: https://docs.langchain4j.dev/tutorials/embedding-stores.md

## Easy RAG (quick path)

Dependencies (versions via `langchain4j-bom` **1.24.1**; Easy RAG is on the **beta** line, e.g. `1.24.1-beta34`):

- `dev.langchain4j:langchain4j`
- `dev.langchain4j:langchain4j-easy-rag`
- A chat model module (e.g. `langchain4j-open-ai`)

```java
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.loader.FileSystemDocumentLoader;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

List<Document> documents = FileSystemDocumentLoader.loadDocuments("/path/to/docs");

InMemoryEmbeddingStore<TextSegment> embeddingStore = new InMemoryEmbeddingStore<>();
EmbeddingStoreIngestor.ingest(documents, embeddingStore);
// Easy RAG SPI loads a DocumentSplitter (~300 tokens, 30 overlap) and an in-process
// EmbeddingModel (bge-small-en-v1.5 via ONNX) from langchain4j-easy-rag.

interface Assistant {
    String chat(String userMessage);
}

ChatModel chatModel = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-4o-mini")
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
        .contentRetriever(EmbeddingStoreContentRetriever.from(embeddingStore))
        .build();

String answer = assistant.chat("How to do Easy RAG with LangChain4j?");
```

Recursive load / globs: `FileSystemDocumentLoader.loadDocumentsRecursively(...)` and a `PathMatcher` (for recursive PDFs prefer `glob:**.pdf`).

## Explicit retriever

```java
ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
        .embeddingStore(embeddingStore)
        .embeddingModel(embeddingModel)
        .maxResults(5)
        .minScore(0.6)
        .build();
```

Also: `.filter(...)` / `.dynamicFilter(...)` (they replace each other), `.dynamicMaxResults(...)`, `.offloadBlocking(...)`.

Wire with `.contentRetriever(...)` or a full `.retrievalAugmentor(...)` on `AiServices`.

## Custom ingest pipeline

```java
EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
        .documentSplitter(/* ... */)
        .embeddingModel(embeddingModel)
        .embeddingStore(embeddingStore)
        .build();
ingestor.ingest(documents);
```

## Notes

- Prefer real embedding-store modules from the comparison docs for production; `InMemoryEmbeddingStore` is for demos.
- Document loaders/parsers live in separate modules (`document-loaders`, `document-parsers` in this repo).
- Do not confuse this with the experimental `langchain4j-skills` module (Agent Skills for LLMs). That is unrelated to this marketplace plugin.
