---
sidebar_position: 8
title: "RAG (Retrieval-Augmented Generation) in Java"
sidebar_label: "RAG (Retrieval-Augmented Generation)"
description: "RAG in Java with LangChain4j: load, split, embed and store your documents, then retrieve the relevant parts so the LLM answers from your own data."
---

# RAG (Retrieval-Augmented Generation)

An LLM knows only the data it was trained on. It does not know your documents, your product data,
or anything that happened after its training. To let it answer questions about such data, you can:
- Use RAG, which this page covers
- Fine-tune the LLM with your data
- [Combine RAG and fine-tuning](https://gorilla.cs.berkeley.edu/blogs/9_raft.html)

RAG is usually the easiest place to start: you do not train a model,
and when your data changes, you only update what RAG searches.


## What is RAG?
With RAG, your application does not send the user's question to the LLM directly.
It first searches your own data for the pieces of information that are relevant to the question,
adds them to the prompt, and then sends the prompt to the LLM.
The LLM answers with this information in front of it.
This way it can answer questions about data it has never seen,
and it is less likely to make up an answer (hallucinate), although RAG cannot rule this out completely.

Relevant pieces of information can be found using various
[information retrieval](https://en.wikipedia.org/wiki/Information_retrieval) methods.
The most popular are:
- Full-text (keyword) search. This method uses techniques like TF-IDF and BM25
to search documents by matching the keywords in a query (e.g., what the user is asking)
against a database of documents.
It ranks results based on the frequency and relevance of these keywords in each document.
- Vector search, also known as "semantic search".
Text documents are converted into vectors of numbers using embedding models.
It then finds and ranks documents based on the cosine similarity
or other similarity/distance measures between the query vector and document vectors,
thus capturing deeper semantic meanings.
- Hybrid. Combining multiple search methods (e.g., full-text + vector) usually improves the effectiveness of the search.

This page focuses mostly on vector search, which works with every [embedding store](/integrations/embedding-stores).
Full-text and hybrid search are done by the search engine or database itself,
so they are available in the integrations whose backend supports them:

| Integration | Full-text search | Hybrid search |
|---|---|---|
| [Azure AI Search](/integrations/embedding-stores/azure-ai-search) | ✅ `AzureAiSearchContentRetriever` | ✅ `AzureAiSearchContentRetriever`, optionally with re-ranking |
| [Azure Cosmos DB for NoSQL](/integrations/embedding-stores/azure-cosmos-nosql) | ✅ `AzureCosmosDBNoSqlContentRetriever` | ✅ `AzureCosmosDBNoSqlContentRetriever` |
| [Elasticsearch](/integrations/embedding-stores/elasticsearch) | ✅ `ElasticsearchContentRetriever` | ✅ `ElasticsearchContentRetriever` |
| [Infinispan](/integrations/embedding-stores/infinispan) | ✅ `InfinispanContentRetriever` | |
| [Milvus](/integrations/embedding-stores/milvus) (`langchain4j-milvus-v2`) | | ✅ dense and sparse vectors, including Milvus' built-in BM25 |
| [Neo4j](/integrations/embedding-stores/neo4j) | | ✅ vector and full-text index |
| [PGVector](/integrations/embedding-stores/pgvector) | | ✅ vector and PostgreSQL full-text search (`SearchMode.HYBRID`) |

You can also combine search methods yourself: a `DefaultQueryRouter` sends each query to several content retrievers
(for example, one for vector search and one for full-text search),
and the `DefaultRetrievalAugmentor` merges their results with Reciprocal Rank Fusion
(see [Query Router](#query-router) and [Content Aggregator](#content-aggregator)).
And retrieval does not have to run for every message:
you can [give a content retriever to the LLM as a tool](/tutorials/ai-services#rag-as-a-tool),
so that the LLM decides when to search.


## RAG Stages
The RAG process is divided into 2 distinct stages: indexing and retrieval.
LangChain4j provides tooling for both stages.

### Indexing

During the indexing stage, documents are pre-processed in a way that enables efficient search during the retrieval stage.

This process can vary depending on the information retrieval method used.
For vector search, this typically involves cleaning the documents, enriching them with additional data and metadata,
splitting them into smaller segments (aka chunking), embedding these segments, and finally storing them in an embedding store (aka vector database).

The indexing stage usually occurs offline, meaning it does not require end users to wait for its completion.
This can be achieved through, for example, a cron job that re-indexes internal company documentation once a week during the weekend.
The code responsible for indexing can also be a separate application that only handles indexing tasks.

However, in some scenarios, end users may want to upload their custom documents to make them accessible to the LLM.
In this case, indexing should be performed online and be a part of the main application.

Here is a simplified diagram of the indexing stage:
![Indexing: a DocumentLoader with a DocumentParser loads your files as Documents; optionally, a DocumentTransformer cleans them, a DocumentSplitter splits them into TextSegments and a TextSegmentTransformer enriches the segments; the EmbeddingModel embeds each TextSegment, and the EmbeddingStore stores the TextSegments with their Embeddings](/img/rag-ingestion.svg)


### Retrieval

The retrieval stage usually occurs online, when a user submits a question that should be answered using the indexed documents.

This process can vary depending on the information retrieval method used.
For vector search, this typically involves embedding the user's query (question)
and performing a similarity search in the embedding store.
Relevant segments (pieces of the original documents) are then injected into the prompt and sent to the LLM.

Here is a simplified diagram of the retrieval stage:
![Retrieval: the question is embedded, similar TextSegments are found in the EmbeddingStore and added to the prompt for the ChatModel](/img/rag-retrieval.svg)


## RAG Flavours in LangChain4j

LangChain4j offers three flavors of RAG:
- [Easy RAG](/tutorials/rag/#easy-rag): the easiest way to start with RAG
- [Naive RAG](/tutorials/rag/#naive-rag): a basic implementation of RAG using vector search
- [Advanced RAG](/tutorials/rag/#advanced-rag): a modular RAG framework that allows for additional steps such as
query transformation, retrieval from multiple sources, and re-ranking


## Easy RAG
LangChain4j has an "Easy RAG" feature that makes it as easy as possible to get started with RAG.
You don't have to learn about embeddings, choose a vector store, find the right embedding model,
figure out how to parse and split documents, etc.
Just point to your document(s), and LangChain4j will do its magic.

If you need a customizable RAG, skip to the [next section](/tutorials/rag#core-rag-apis).

If you are using Quarkus, there is an even easier way to do Easy RAG.
Please read [Quarkus documentation](https://docs.quarkiverse.io/quarkus-langchain4j/dev/rag-easy-rag.html).

:::note
The quality of such "Easy RAG" will, of course, be lower than that of a tailored RAG setup.
However, this is the easiest way to start learning about RAG and/or make a proof of concept.
Later, you will be able to transition smoothly from Easy RAG to more advanced RAG,
adjusting and customizing more and more aspects.
:::

1. Import the `langchain4j-easy-rag` dependency:
```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-easy-rag</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```
On Windows, Easy RAG needs a recent JDK, because it runs an in-process embedding model.
See the Windows note on the [In-process (ONNX)](/integrations/embedding-models/in-process) page.

2. Let's load your documents:
```java
List<Document> documents = FileSystemDocumentLoader.loadDocuments("/home/langchain4j/documentation");
```
This will load all files from the specified directory.

<details>
<summary>What is happening under the hood?</summary>

The Apache Tika library, which supports a wide variety of document types,
is used to detect document types and parse them.
Since we did not explicitly specify which `DocumentParser` to use,
the `FileSystemDocumentLoader` will load an `ApacheTikaDocumentParser`,
provided by `langchain4j-easy-rag` dependency through SPI.

By default, this parser extracts at most 10,000,000 characters of text from a document.
When a directory is loaded, documents with more text are skipped, with a warning in the log.
To change the limit, pass the parser yourself, for example without a limit:
```java
List<Document> documents = FileSystemDocumentLoader.loadDocuments(
        "/home/langchain4j/documentation",
        ApacheTikaDocumentParser.builder().maxCharacters(-1).build());
```
See [Apache Tika](/integrations/document-parsers/apache-tika) for more details.
</details>

<details>
<summary>How to customize loading documents?</summary>

If you want to load documents from all subdirectories, you can use the `loadDocumentsRecursively` method:
```java
List<Document> documents = FileSystemDocumentLoader.loadDocumentsRecursively("/home/langchain4j/documentation");
```
Additionally, you can filter documents by using a glob or regex:
```java
PathMatcher pathMatcher = FileSystems.getDefault().getPathMatcher("glob:*.pdf");
List<Document> documents = FileSystemDocumentLoader.loadDocuments("/home/langchain4j/documentation", pathMatcher);
```

:::note
When using `loadDocumentsRecursively` method, you might want to use a double asterisk (instead of a single one)
in glob: `glob:**.pdf`.
:::
</details>

3. Now, we need to preprocess and store documents in a specialized embedding store, also known as vector database.
This is necessary to quickly find relevant pieces of information when a user asks a question.
We can use any of our 30+ [supported embedding stores](/integrations/embedding-stores),
but for simplicity, we will use an in-memory one:
```java
InMemoryEmbeddingStore<TextSegment> embeddingStore = new InMemoryEmbeddingStore<>();
EmbeddingStoreIngestor.ingest(documents, embeddingStore);
```

<details>
<summary>What is happening under the hood?</summary>

1. The `EmbeddingStoreIngestor` loads a `DocumentSplitter` from the `langchain4j-easy-rag` dependency through SPI.
Each `Document` is split into smaller pieces (`TextSegment`s) each consisting of no more than 300 tokens
and with a 30-token overlap.

2. The `EmbeddingStoreIngestor` loads an `EmbeddingModel` from the `langchain4j-easy-rag` dependency through SPI.
Each `TextSegment` is converted into an `Embedding` using the `EmbeddingModel`.

:::note
We have chosen [bge-small-en-v1.5](https://huggingface.co/BAAI/bge-small-en-v1.5) as the default embedding model for Easy RAG.
It has achieved an impressive score on the [MTEB leaderboard](https://huggingface.co/spaces/mteb/leaderboard),
and its quantized version occupies only 24 megabytes of space.
Therefore, we can easily load it into memory and run it in the same process using [ONNX Runtime](https://onnxruntime.ai/).

Yes, that's right, you can convert text into embeddings entirely offline, without any external services,
in the same JVM process.
LangChain4j offers some popular embedding models
[out-of-the-box](/integrations/embedding-models/in-process).
:::

3. All `TextSegment`-`Embedding` pairs are stored in the `EmbeddingStore`.
</details>

4. The last step is to create an [AI Service](/tutorials/ai-services) that will serve as our API to the LLM:
```java
interface Assistant {

    String chat(String userMessage);
}

ChatModel chatModel = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(GPT_4_O_MINI)
    .build();

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(chatModel)
    .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
    .contentRetriever(EmbeddingStoreContentRetriever.from(embeddingStore))
    .build();
```
Here, we configure the `Assistant` to use an OpenAI LLM to answer user questions,
remember the 10 latest messages in the conversation,
and retrieve relevant content from an `EmbeddingStore` that contains our documents.

5. And now we are ready to chat with it!
```java
String answer = assistant.chat("How to do Easy RAG with LangChain4j?");
```


## Core RAG APIs
LangChain4j offers a rich set of APIs to make it easy for you to build custom RAG pipelines,
ranging from simple ones to advanced ones.
In this section, we will cover the main domain classes and APIs.


### Document
A `Document` class represents an entire document, such as a single PDF file or a web page.
At the moment, the `Document` can only represent textual information,
but future updates will enable it to support images and tables as well.

<details>
<summary>Useful methods</summary>

- `Document.text()` returns the text of the `Document`
- `Document.metadata()` returns the `Metadata` of the `Document` (see "Metadata" section below)
- `Document.toTextSegment()` converts the `Document` into a `TextSegment` (see "TextSegment" section below)
- `Document.from(String, Metadata)` creates a `Document` from text and `Metadata`
- `Document.from(String)` creates a `Document` from text with empty `Metadata`
</details>

### Metadata
Each `Document` contains `Metadata`.
It stores meta information about the `Document`, such as its name, source, last update date, owner,
or any other relevant details.

The `Metadata` is stored as a key-value map, where the key is of the `String` type,
and the value can be one of the following types: `String`, `Integer`, `Long`, `Float`, `Double`, `UUID`.

`Metadata` is useful for several reasons:
- When including the content of the `Document` in a prompt to the LLM,
metadata entries can also be included, providing the LLM with additional information to consider.
For example, providing the `Document` name and source can help improve the LLM's understanding of the content.
- When searching for relevant content to include in the prompt,
one can filter by `Metadata` entries.
For example, you can narrow down a semantic search to only `Document`s
belonging to a specific owner.
- When the source of the `Document` is updated (for example, a specific page of documentation),
one can easily locate the corresponding `Document` by its metadata entry (for example, "id", "source", etc.)
and update it in the `EmbeddingStore` as well to keep it in sync.

<details>
<summary>Useful methods</summary>

- `Metadata.from(Map)` creates `Metadata` from a `Map`
- `Metadata.put(String key, String value)` / `put(String, int)` / etc., adds an entry to the `Metadata`
- `Metadata.putAll(Map)` adds multiple entries to the `Metadata`
- `Metadata.getString(String key)` / `getInteger(String key)` / etc., returns a value of the `Metadata` entry, casting it to the required type
- `Metadata.containsKey(String key)` checks whether `Metadata` contains an entry with the specified key
- `Metadata.remove(String key)` removes an entry from the `Metadata` by key
- `Metadata.copy()` returns a copy of the `Metadata`
- `Metadata.toMap()` converts `Metadata` into a `Map`
- `Metadata.merge(Metadata)` merges the current `Metadata` with another `Metadata`
</details>

### Document Loader
You can create a `Document` from a `String`, but a simpler method is to use one of our document loaders included in the library:
- `FileSystemDocumentLoader` from the `langchain4j` module
- `ClassPathDocumentLoader` from the `langchain4j` module
- `UrlDocumentLoader` from the `langchain4j` module
- `AmazonS3DocumentLoader` from the `langchain4j-document-loader-amazon-s3` module
- `AzureBlobStorageDocumentLoader` from the `langchain4j-document-loader-azure-storage-blob` module
- `GitHubDocumentLoader` from the `langchain4j-document-loader-github` module
- `GoogleCloudStorageDocumentLoader` from the `langchain4j-document-loader-google-cloud-storage` module
- `SeleniumDocumentLoader` from the `langchain4j-document-loader-selenium` module
- `PlaywrightDocumentLoader` from the `langchain4j-document-loader-playwright` module
- `TencentCosDocumentLoader` from the `langchain4j-document-loader-tencent-cos` module


### Document Parser
`Document`s can represent files in various formats, such as PDF, DOC, TXT, etc.
To parse each of these formats, there's a `DocumentParser` interface with several implementations included in the library:
- `TextDocumentParser` from the `langchain4j` module, which can parse files in plain text format (e.g. TXT, HTML, MD, etc.)
- `ApachePdfBoxDocumentParser` from the `langchain4j-document-parser-apache-pdfbox` module, which can parse PDF files
- `ApachePoiDocumentParser` from the `langchain4j-document-parser-apache-poi` module, which can parse MS Office file formats
(e.g. DOC, DOCX, PPT, PPTX, XLS, XLSX, etc.)
- `ApacheTikaDocumentParser` from the `langchain4j-document-parser-apache-tika` module,
which can automatically detect and parse almost all existing file formats
- `DoclingDocumentParser` from the `langchain4j-document-parser-docling` module, 
  which uses [Docling Java](https://docling-project.github.io/docling-java/current/) and [Docling](https://docling.ai) to process documents.
- `MarkdownDocumentParser` from the `langchain4j-document-parser-markdown` module,
  which can parse files in markdown format
- `YamlDocumentParser` from the `langchain4j-document-parser-yaml` module,
  which can parse files in yaml format

Here is an example of how to load one or multiple `Document`s from the file system:
```java
// Load a single document
Document document = FileSystemDocumentLoader.loadDocument("/home/langchain4j/file.txt", new TextDocumentParser());

// Load all documents from a directory
List<Document> documents = FileSystemDocumentLoader.loadDocuments("/home/langchain4j", new TextDocumentParser());

// Load all *.txt documents from a directory
PathMatcher pathMatcher = FileSystems.getDefault().getPathMatcher("glob:*.txt");
List<Document> documents = FileSystemDocumentLoader.loadDocuments("/home/langchain4j", pathMatcher, new TextDocumentParser());

// Load all documents from a directory and its subdirectories
List<Document> documents = FileSystemDocumentLoader.loadDocumentsRecursively("/home/langchain4j", new TextDocumentParser());
```

You can also load documents without explicitly specifying a `DocumentParser`.
In this case, a default `DocumentParser` will be used.
The default one is loaded through SPI (e.g. from `langchain4j-document-parser-apache-tika` or `langchain4j-easy-rag`, if one of them is imported).
If no `DocumentParser`s are found through SPI, a `TextDocumentParser` is used as a fallback.


### Document Transformer
`DocumentTransformer` implementations can perform a variety of document transformations such as:
- Cleaning: This involves removing unnecessary noise from the `Document`'s text, which can save tokens and reduce distractions.
- Filtering: to completely exclude particular `Document`s from the search.
- Enriching: Additional information can be added to `Document`s to potentially enhance search results.
- Summarizing: The `Document` can be summarized, and its short summary can be stored in the `Metadata`
to be later included in each `TextSegment` (which we will cover below) to potentially improve the search.
- Etc.

`Metadata` entries can also be added, modified, or removed at this stage.

Currently, the only implementation provided out-of-the-box is `HtmlToTextDocumentTransformer`
in the `langchain4j-document-transformer-jsoup` module,
which can extract desired text content and metadata entries from the raw HTML.

Since there is no one-size-fits-all solution, we recommend implementing your own `DocumentTransformer`,
tailored to your unique data.


### Graph Transformer

`GraphTransformer` is an interface that converts unstructured `Document` objects into structured `GraphDocument`s by extracting **semantic graph elements** such as nodes and relationships.
It is ideal for converting raw text into structured semantic graphs

A `GraphTransformer` transforms raw documents into `GraphDocument`s. These include:

* A set of **nodes** (`GraphNode`) representing entities or concepts in the text.
* A set of **relationships** (`GraphEdge`) representing how those entities are connected.
* The original `Document` as the `source`.

The default implementation is `LLMGraphTransformer`, which uses a language model (e.g., OpenAI) to extract graph information from natural language using prompt engineering.

#### Key Benefits

* **Entity and Relationship Extraction**: Identify key concepts and their semantic connections.
* **Graph Representation**: Output is ready for integration into knowledge graphs or graph databases.
* **Model-Powered Parsing**: Uses a large language model to infer structure from unstructured text.

#### Maven Dependency

```xml
<dependency>
  <groupId>dev.langchain4j</groupId>
  <artifactId>langchain4j-community-llm-graph-transformer</artifactId>
  <version>1.25.0-beta35</version>
</dependency>
```

#### Example Usage

```java
import dev.langchain4j.data.document.Document;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.community.data.document.graph.GraphDocument;
import dev.langchain4j.community.data.document.graph.GraphNode;
import dev.langchain4j.community.data.document.graph.GraphEdge;
import dev.langchain4j.community.data.document.transformer.graph.GraphTransformer;
import dev.langchain4j.community.data.document.transformer.graph.llm.LLMGraphTransformer;

import java.time.Duration;
import java.util.Set;

public class GraphTransformerExample {
    public static void main(String[] args) {
        // Create a GraphTransformer backed by an LLM
        GraphTransformer transformer = new LLMGraphTransformer(
            OpenAiChatModel.builder()
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .timeout(Duration.ofSeconds(60))
                .build()
        );

        // Input document
        Document document = Document.from("Barack Obama was born in Hawaii and served as the 44th President of the United States.");

        // Transform the document
        GraphDocument graphDocument = transformer.transform(document);

        // Access nodes and relationships
        Set<GraphNode> nodes = graphDocument.nodes();
        Set<GraphEdge> relationships = graphDocument.relationships();

        nodes.forEach(System.out::println);
        relationships.forEach(System.out::println);
    }
}
```

#### Output Example

```
GraphNode(name=Barack Obama, type=Person)
GraphNode(name=Hawaii, type=Location)
GraphEdge(from=Barack Obama, predicate=was born in, to=Hawaii)

GraphEdge(from=Barack Obama, predicate=served as, to=President of the United States)
```



### Text Segment
Once your `Document`s are loaded, it is time to split (chunk) them into smaller segments (pieces).
LangChain4j's domain model includes a `TextSegment` class that represents a segment of a `Document`.
As the name suggests, `TextSegment` can represent only textual information.

<details>
<summary>To split or not to split?</summary>

There are several reasons why you might want to include only a few relevant segments
instead of the entire knowledge base in the prompt:
- LLMs have a limited context window, so the entire knowledge base might not fit
- The more information you provide in the prompt, the longer it takes for the LLM to process it and respond
- The more information you provide in the prompt, the more you pay
- Irrelevant information in the prompt might distract the LLM and increase the chance of hallucinations
- The more information you provide in the prompt, the harder it is to explain based on which information the LLM responded

We can address these concerns by splitting a knowledge base into smaller, more digestible segments.
How big should those segments be? That is a good question. As always, it depends.

There are currently 2 widely used approaches:
1. Each document (e.g., a PDF file, a web page, etc.) is atomic and indivisible.
During retrieval in the RAG pipeline, the N most relevant documents are retrieved and injected into the prompt.
You will most probably need to use a long-context LLM in this case since documents can be quite long.
This approach is suitable if retrieving complete documents is important,
such as when you can't afford to miss some details.
- Pros: No context is lost.
- Cons:
  - More tokens are consumed.
  - Sometimes, documents can contain multiple sections/topics, and not all of them are relevant to the query.
  - Vector search quality suffers because complete documents of various sizes are compressed into a single, fixed-length vector.

2. Documents are split into smaller segments, such as chapters, paragraphs, or sometimes even sentences.
During retrieval in the RAG pipeline, the N most relevant segments are retrieved and injected into the prompt.
The challenge lies in ensuring each segment provides sufficient context/information for the LLM to understand it.
Missing context can lead to the LLM misinterpreting the given segment and hallucinating.
A common strategy is to split documents into segments with overlap, but this doesn't completely solve the problem.
Several advanced techniques can help here, for example, "sentence window retrieval", "auto-merging retrieval",
and "parent document retrieval".
We won't go into details here, but essentially, these methods help to fetch more context around the retrieved segments,
providing the LLM with additional information before and after the retrieved segment.
- Pros:
  - Better quality of vector search.
  - Reduced token consumption.
- Cons: Some context may still be lost.

</details>

<details>
<summary>Useful methods</summary>

- `TextSegment.text()` returns the text of the `TextSegment`
- `TextSegment.metadata()` returns the `Metadata` of the `TextSegment`
- `TextSegment.from(String, Metadata)` creates a `TextSegment` from text and `Metadata`
- `TextSegment.from(String)` creates a `TextSegment` from text with empty `Metadata`
</details>

### Document Splitter
LangChain4j has a `DocumentSplitter` interface with several out-of-the-box implementations:
- `DocumentByParagraphSplitter`
- `DocumentByLineSplitter`
- `DocumentBySentenceSplitter`
- `DocumentByWordSplitter`
- `DocumentByCharacterSplitter`
- `DocumentByRegexSplitter`
- Recursive: `DocumentSplitters.recursive(...)`

They all work as follows:
1. You instantiate a `DocumentSplitter`, specifying the desired size of `TextSegment`s and,
optionally, an overlap in characters or tokens.
2. You call the `split(Document)` or `splitAll(List<Document>)` methods of the `DocumentSplitter`.
3. The `DocumentSplitter` splits the given `Document`s into smaller units,
the nature of which varies with the splitter. For instance, `DocumentByParagraphSplitter` divides
a document into paragraphs (defined by two or more consecutive newline characters),
while `DocumentBySentenceSplitter` uses the OpenNLP library's sentence detector to split
a document into sentences, and so on.
4. The `DocumentSplitter` then combines these smaller units (paragraphs, sentences, words, etc.) into `TextSegment`s,
attempting to include as many units as possible in a single `TextSegment` without exceeding the limit set in step 1.
If some of the units are still too large to fit into a `TextSegment`, it calls a sub-splitter.
This is another `DocumentSplitter` capable of splitting units that do not fit into more granular units.
All `Metadata` entries are copied from the `Document` to each `TextSegment`.
A unique metadata entry "index" is added to each text segment.
The first `TextSegment` will contain `index=0`, the second `index=1`, and so on.


### Text Segment Transformer
`TextSegmentTransformer` is similar to `DocumentTransformer` (described above), but it transforms `TextSegment`s.

As with the `DocumentTransformer`, there is no one-size-fits-all solution,
so we recommend implementing your own `TextSegmentTransformer`, tailored to your unique data.

One technique that works quite well for improving retrieval is to include the `Document` title or a short summary
in each `TextSegment`.


### Embedding Input Mapper

`EmbeddingInputMapper` maps one `TextSegment` to zero or more `MappedSegment`s. Each `MappedSegment` has
two parts:

- `embeddingInput()`: the text that is embedded;
- `storedSegment()`: the content written to the `EmbeddingStore` and returned by retrieval.

This decouples what is embedded from what is stored. By default both are the same segment, but they can
differ: the stored content can be the original segment or the generated description.

This is useful when the text a user searches for is not the same as the text you want to give to the LLM.
A common example is code. General-purpose embedding models are trained mostly on natural language, and raw
source code is quite different from that training distribution: identifiers, syntax, and control flow carry
meaning that a text embedding model may not represent well. As a result, embedding raw code directly often
retrieves poorly.

A better retrieval representation is usually a natural-language description of the code: what it does, which
problem it solves, when it should be used (the application scenario), what its inputs and outputs are, and what
questions it answers. This bridges the vocabulary gap between a natural-language query and the code. For example,
a user may ask "How do I parse a CSV file?", while the code only contains `CsvParser.parse(...)`. A description
that says "parses CSV files into rows" contains the query vocabulary; the raw code may not. Generating several
different descriptions for the same code gives the retriever multiple chances to match the user's wording and
intent.

The same idea applies to non-code text: a summary, a contextualized chunk, or a set of hypothetical questions
can be a better retrieval representation than the raw text.

```java
public class CodeDescriptionMapping implements EmbeddingInputMapper {

    @Override
    public List<MappedSegment> map(TextSegment segment) {
        String code = segment.text();
        String filePath = segment.metadata().getString("file_path");
        String context = (filePath == null ? "" : filePath + "\n") + code;

        // These helpers are application-specific. They can call a ChatModel,
        // read a precomputed cache, or be generated offline.
        String explanation = explainWhatItDoes(context);
        String usage = describeWhenToUseIt(context);
        String questions = generateQuestionsUsersMayAsk(context);

        return List.of(
                // Keep the original code (and its path) as one of the representations
                // so exact identifiers, class names, and signatures remain searchable.
                MappedSegment.of(TextSegment.from(context), segment),
                MappedSegment.of(TextSegment.from("What this code does:\n" + explanation), segment),
                MappedSegment.of(TextSegment.from("When to use this code:\n" + usage), segment),
                MappedSegment.of(TextSegment.from("Questions this code answers:\n" + questions), segment)
        );
    }
}
```

Then, you can call `map` for one segment or `mapAll` for a batch, then embed the inputs and store the
stored segments:

```java
EmbeddingInputMapper codeMapping = new CodeDescriptionMapping();

List<MappedSegment> mapped = codeMapping.map(codeSegment);
List<TextSegment> embeddingInputs =
        mapped.stream().map(MappedSegment::embeddingInput).toList();
List<TextSegment> segmentsToStore =
        mapped.stream().map(MappedSegment::storedSegment).toList();

List<Embedding> embeddings = embeddingModel.embedAll(embeddingInputs).content();
embeddingStore.addAll(embeddings, segmentsToStore);
```

`map` may return an empty list or `null` to skip a segment. For a single representation, return a
single-element list.

#### LLMBasedEmbeddingInputMapper

`LLMBasedEmbeddingInputMapper` is a ready-to-use implementation that asks a `ChatModel` to generate
retrieval-oriented descriptions for each segment. The LLM decides how many descriptions are useful, and the
original segment is always included as one of the mapped segments.

```java
EmbeddingInputMapper mapper = new LLMBasedEmbeddingInputMapper(chatModel);
```

For best results, configure the `ChatModel` to declare `RESPONSE_FORMAT_JSON_SCHEMA` and, where supported,
enable `strictJsonSchema(true)`. This is optional: without it, `AiServices` falls back to prompt-based JSON
formatting and best-effort parsing, which may be less reliable.

Each call invokes the LLM, so cache generated descriptions when the same content is ingested repeatedly.

#### Possible negative impacts on retrieval

Because one segment can produce multiple vectors, increase the retriever's `maxResults` to at least
`desiredDistinctResults * representationsPerSegment` to ensure enough distinct segments are retrieved.
Otherwise, with the default `maxResults = 3` and three representations per segment, all result slots
may be occupied by vectors belonging to the same segment, which the aggregator then fuses into a 
single `Content`. Both `DefaultContentAggregator` and `ReRankingContentAggregator` combine duplicate 
`Content` by adding their reciprocal-rank scores, boosting segments that match through multiple
representations. To avoid this behavior, deduplicate results before aggregation or use a single
representation per segment; when querying an `EmbeddingStore` directly, deduplicate by original text
or a stable metadata key such as `parent_id`.

:::note
- Recall is not guaranteed; measure Recall@K on your own data.
- Cost scales with the number of representations.
- LLM-generated descriptions make ingestion non-idempotent; cache them.
:::


### Embedding
The `Embedding` class encapsulates a numerical vector that represents the "semantic meaning"
of the content that has been embedded (usually text, such as a `TextSegment`).

Read more about vector embeddings here:
- https://www.elastic.co/what-is/vector-embedding
- https://www.pinecone.io/learn/vector-embeddings/
- https://cloud.google.com/blog/topics/developers-practitioners/meet-ais-multitool-vector-embeddings

<details>
<summary>Useful methods</summary>

- `Embedding.dimension()` returns the dimension of the embedding vector (its length)
- `CosineSimilarity.between(Embedding, Embedding)` calculates the cosine similarity between 2 `Embedding`s
- `Embedding.normalize()` normalizes the embedding vector (in place)
</details>


### Embedding Model
The `EmbeddingModel` interface represents a special type of model that converts text into an `Embedding`.

Currently supported embedding models can be found [here](/category/embedding-models).

<details>
<summary>Useful methods</summary>

- `EmbeddingModel.embed(String)` embeds the given text
- `EmbeddingModel.embed(TextSegment)` embeds the given `TextSegment`
- `EmbeddingModel.embedAll(List<TextSegment>)` embeds all the given `TextSegment`
- `EmbeddingModel.dimension()` returns the dimension of the `Embedding` produced by this model
</details>

#### Request/response API and per-call parameters

Besides the convenience methods above, `EmbeddingModel` accepts an `EmbeddingRequest` and returns an
`EmbeddingResponse`, which lets you pass **per-call parameters**:

```java
EmbeddingResponse response = embeddingModel.embed(EmbeddingRequest.builder()
    .input("What is the capital of France?")
    .inputType(EmbeddingInputType.QUERY) // query vs document, see the section below
    .dimensions(256)                     // reduce output dimensionality (on models that support it)
    .build());

List<Embedding> embeddings = response.embeddings();
```

Per-call parameters are strictly opt-in: each provider declares what it supports via `supportedParameters()`.
If a request uses a parameter the model does not support, it fails fast with `UnsupportedFeatureException`
rather than silently ignoring it. See also
[Query vs Document Embeddings](#query-vs-document-embeddings-opt-in).

#### Multimodal embeddings

Some models embed images (and interleaved text + image) into the same vector space. Build inputs from `Content`
parts; on models that support it (Cohere Embed v4, Voyage multimodal, Google Gemini Embedding 2, Amazon Titan
Multimodal, Jina CLIP, ...) the parts are fused into a single embedding:

```java
EmbeddingResponse response = embeddingModel.embed(EmbeddingRequest.builder()
    .input(TextContent.from("a photo of a cat"), ImageContent.from("https://example.com/cat.png"))
    .build());
```

A model declares its supported modalities via `supportedContentTypes()`; passing an image to a text-only model
fails fast with `UnsupportedFeatureException`. `EmbeddingModel` observability (listeners) is described in the
[Observability](/tutorials/observability) tutorial.


### Embedding Store
The `EmbeddingStore` interface represents a store for `Embedding`s, also known as vector database.
It allows for the storage and efficient search of similar (close in the embedding space) `Embedding`s.

Currently supported embedding stores can be found [here](/integrations/embedding-stores).

`EmbeddingStore` can store `Embedding`s alone or together with the corresponding `TextSegment`:
- It can store only `Embedding`, by ID. Original embedded data can be stored elsewhere and correlated using the ID.
- It can store both `Embedding` and the original data that has been embedded (usually `TextSegment`).

<details>
<summary>Useful methods</summary>

- `EmbeddingStore.add(Embedding)` adds a given `Embedding` to the store and returns a random ID
- `EmbeddingStore.add(String id, Embedding)` adds a given `Embedding` with a specified ID to the store
- `EmbeddingStore.add(Embedding, TextSegment)` adds a given `Embedding` with an associated `TextSegment` to the store and returns a random ID
- `EmbeddingStore.addAll(List<Embedding>)` adds a list of given `Embedding`s to the store and returns a list of random IDs
- `EmbeddingStore.addAll(List<Embedding>, List<TextSegment>)` adds a list of given `Embedding`s with associated `TextSegment`s to the store and returns a list of random IDs
- `EmbeddingStore.addAll(List<String> ids, List<Embedding>, List<TextSegment>)` adds a list of given `Embedding`s with associated IDs and `TextSegment`s to the store
- `EmbeddingStore.search(EmbeddingSearchRequest)` searches for the most similar `Embedding`s
- `EmbeddingStore.remove(String id)` removes a single `Embedding` from the store by ID
- `EmbeddingStore.removeAll(Collection<String> ids)` removes all `Embedding`s from the store whose IDs are present in the given collection.
- `EmbeddingStore.removeAll(Filter)` removes all `Embedding`s that match the specified `Filter` from the store
- `EmbeddingStore.removeAll()` removes all `Embedding`s from the store
</details>


####  EmbeddingSearchRequest
The `EmbeddingSearchRequest` represents a request to search in an `EmbeddingStore`.
It has the following attributes:
- `Embedding queryEmbedding`: The embedding used as a reference.
- `int maxResults`: The maximum number of results to return. This is an optional parameter. Default: 3.
- `double minScore`: The minimum score, ranging from 0 to 1 (inclusive). Only embeddings with a score >= `minScore` will be returned. This is an optional parameter. Default: 0.
- `Filter filter`: The filter to be applied to the `Metadata` during search. Only `TextSegment`s whose `Metadata` matches the `Filter` will be returned.

#### Filter
The `Filter` allows filtering by `Metadata` entries when performing a vector search.

Currently, the following `Filter` types/operations are supported:
-  `IsEqualTo`
-  `IsNotEqualTo`
-  `IsGreaterThan`
-  `IsGreaterThanOrEqualTo`
-  `IsLessThan`
-  `IsLessThanOrEqualTo`
-  `IsIn`
-  `IsNotIn`
-  `ContainsString`
-  `And`
-  `Not`
-  `Or`

A comparison value must be a `String`, `UUID`, `Boolean`, `Integer`, `Long`, `Float`, `Double`,
`Byte`, `Short`, `BigInteger`, `BigDecimal`, an enum, or a date/time value:
`LocalDate`, `LocalDateTime`, `LocalTime`, `OffsetDateTime`, `OffsetTime`, `ZonedDateTime`, `Instant`,
`Year`, `YearMonth`, `MonthDay`, `java.util.Date`, `java.sql.Date`, `java.sql.Time` or `java.sql.Timestamp`.
A `Float` or `Double` must be a finite number, not `NaN` or infinite.
For `IsIn` and `IsNotIn`, this applies to every value in the collection.
Any other value, for example a nested `List`, a `Map`, a `Character` or `Double.NaN`,
is rejected with an `IllegalArgumentException` when the `Filter` is created.

`Metadata` itself stores only `String`, `UUID`, `Integer`, `Long`, `Float` and `Double` values (see [Metadata](#metadata)),
so compare with a value of the same type as the stored one, for example an enum by its name:

```java
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

Filter filter = metadataKey("category").isEqualTo(category.name());
```

The other types are for stores that also hold data written outside LangChain4j,
and are passed to the store as they are.
Individual embedding stores may support only some of these value types.

:::note
Not all embedding stores support filtering by `Metadata`,
please see the "Filtering by Metadata" column [here](https://docs.langchain4j.dev/integrations/embedding-stores/).

Some stores that support filtering by `Metadata` do not support all possible `Filter` types/operations.
For example, `ContainsString` is currently supported only by Milvus, PgVector and Qdrant.
:::

More details about `Filter` can be found [here](https://github.com/langchain4j/langchain4j/pull/610).

#### Parsing a Filter from SQL
`SqlFilterParser` turns an SQL `WHERE` clause into a `Filter`.
It is in the `langchain4j-embedding-store-filter-parser-sql` module:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-embedding-store-filter-parser-sql</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

```java
Filter filter = new SqlFilterParser().parse("category = 'docs' AND year >= 2024");
```

`SqlFilterParser` has limits for very large or deeply nested filters.
By default, it throws an `IllegalArgumentException` when a filter has more than 100 conditions
(each comparison, `IN` and `BETWEEN` counts as one),
has parentheses nested more than 50 levels deep (parentheses of function calls and `IN` lists count too),
or takes longer than 5 seconds to parse.
Very large filters, for example with thousands of conditions or `IN` values,
can take several seconds to parse on a slow or busy machine,
so increase the parse timeout too if you use such filters.
You can change these limits:

```java
SqlFilterParser sqlFilterParser = SqlFilterParser.builder()
        .maxConditions(5000)
        .maxNestingDepth(100)
        .parseTimeout(Duration.ofSeconds(10))
        .build();
```

`SqlFilterParser` also throws an `IllegalArgumentException` when a filter contains
a `CASE` or `CAST` expression, a nested `SELECT` or an array (for example, `ARRAY[1, 2]`), as these are not supported.

`LanguageModelSqlFilterBuilder` from the same module creates a `Filter` for a `Query` with the help of an LLM.
First, describe the `Metadata` of your `TextSegment`s as if it were an SQL table, using `TableDefinition`:

```java
TableDefinition tableDefinition = TableDefinition.builder()
        .name("documentation")
        .addColumn("product", "VARCHAR", "one of [iPhone, iPad, MacBook]")
        .build();
```

Then create a `LanguageModelSqlFilterBuilder` and use it as the dynamic filter of an `EmbeddingStoreContentRetriever`
(see [Embedding Store Content Retriever](#embedding-store-content-retriever)):

```java
LanguageModelSqlFilterBuilder sqlFilterBuilder = LanguageModelSqlFilterBuilder.builder()
        .chatModel(chatModel)
        .tableDefinition(tableDefinition)
        .sqlFilterParser(sqlFilterParser) // optional, new SqlFilterParser() by default
        .build();

ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
        .embeddingStore(embeddingStore)
        .embeddingModel(embeddingModel)
        .dynamicFilter(sqlFilterBuilder::build)
        .build();
```

With its default prompt, `LanguageModelSqlFilterBuilder` asks the LLM for an SQL query that answers the `Query`,
for example `SELECT * FROM documentation WHERE product = 'iPhone'`,
and `SqlFilterParser` turns the `WHERE` clause of this query into a `Filter`.

Do not use `LanguageModelSqlFilterBuilder` for access control.
The filter is written by an LLM from the user's query, so the user can influence it.
Also, when the parser rejects the SQL (for example, because it is over one of the limits above),
`LanguageModelSqlFilterBuilder` tries once more with the SQL statement it extracts from the LLM's answer,
and when that fails too, it returns `null` and no filter is applied to the search.
Keep your own filter outside the LLM's output and combine it with the generated one:

```java
ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
        .embeddingStore(embeddingStore)
        .embeddingModel(embeddingModel)
        .dynamicFilter(query -> {
            String userId = query.metadata().invocationParameters().get("userId");
            Filter userFilter = metadataKey("userId").isEqualTo(userId);
            Filter generatedFilter = sqlFilterBuilder.build(query);
            return generatedFilter == null ? userFilter : userFilter.and(generatedFilter);
        })
        .build();
```

Note that `filter(...)` and `dynamicFilter(...)` of `EmbeddingStoreContentRetriever` replace each other:
only the one set last is used, so set your own filter inside `dynamicFilter(...)`, as shown above.


#### EmbeddingSearchResult
The `EmbeddingSearchResult` represents a result of a search in an `EmbeddingStore`.
It contains the list of `EmbeddingMatch`es.


#### Embedding Match
The `EmbeddingMatch` represents a matched `Embedding` along with its relevance score, ID, and original embedded data (usually `TextSegment`).


### Embedding Store Ingestor
The `EmbeddingStoreIngestor` represents an ingestion pipeline and is responsible for 
ingesting `Document`s into an `EmbeddingStore`.

In the simplest configuration, `EmbeddingStoreIngestor` embeds provided `Document`s
using a specified `EmbeddingModel` and stores them, along with their `Embedding`s in a specified `EmbeddingStore`:

```java
EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
        .embeddingModel(embeddingModel)
        .embeddingStore(embeddingStore)
        .build();

ingestor.ingest(document1);
ingestor.ingest(document2, document3);
IngestionResult ingestionResult = ingestor.ingest(List.of(document4, document5, document6));
```

All `ingest()` methods in `EmbeddingStoreIngestor` return an `IngestionResult`.
The `IngestionResult` contains useful information, including `TokenUsage`,
which shows how many tokens were used for embedding.

Optionally, the `EmbeddingStoreIngestor` can transform `Document`s using a specified `DocumentTransformer`.
This can be useful if you want to clean, enrich, or format `Document`s before embedding them.

Optionally, the `EmbeddingStoreIngestor` can split `Document`s into `TextSegment`s using a specified `DocumentSplitter`.
This can be useful if `Document`s are big, and you want to split them into smaller `TextSegment`s to improve the quality
of similarity searches and reduce the size and cost of a prompt sent to the LLM.

Optionally, the `EmbeddingStoreIngestor` can transform `TextSegment`s using a specified `TextSegmentTransformer`.
This can be useful if you want to clean, enrich, or format `TextSegment`s before embedding them.

Optionally, the `EmbeddingStoreIngestor` can map each `TextSegment` to one or more `MappedSegment`s using an
`EmbeddingInputMapper`. Each mapped segment carries the text to embed and the content to store, so the two can
differ. See [Embedding Input Mapper](#embedding-input-mapper).

An example:
```java
EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()

    // adding userId metadata entry to each Document to be able to filter by it later
    .documentTransformer(document -> {
        document.metadata().put("userId", "12345");
        return document;
    })

    // splitting each Document into TextSegments of 1000 tokens each, with a 200-token overlap
    .documentSplitter(DocumentSplitters.recursive(1000, 200, new OpenAiTokenCountEstimator("gpt-6-luna")))

    // adding a name of the Document to each TextSegment to improve the quality of search
    .textSegmentTransformer(textSegment -> TextSegment.from(
            textSegment.metadata().getString("file_name") + "\n" + textSegment.text(),
            textSegment.metadata()
    ))
        
        
    // explain segments from different perspectives
    .embeddingInputMapper(segment -> List.of(
            MappedSegment.same(segment),
            MappedSegment.of(TextSegment.from(explainWhatItDoes(segment)), segment),
            MappedSegment.of(TextSegment.from(describeWhenToUseIt(segment)), segment),
            MappedSegment.of(TextSegment.from(generateQuestionsUsersMayAsk(segment)), segment)
    ))

    .embeddingModel(embeddingModel)
    .embeddingStore(embeddingStore)
    .build();
```

#### Query vs Document Embeddings (opt-in)

Some embedding models (e.g. Cohere Embed v4, Voyage, Google) produce better retrieval quality when documents
and queries are embedded differently. You can opt in by declaring the input type: `DOCUMENT` on the
`EmbeddingStoreIngestor` (for the indexed segments) and `QUERY` on the `EmbeddingStoreContentRetriever` (for the
query, see [Embedding Store Content Retriever](#embedding-store-content-retriever)).

```java
EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
    .embeddingModel(embeddingModel)
    .embeddingStore(embeddingStore)
    .embeddingInputType(EmbeddingInputType.DOCUMENT)
    .build();
```

When `embeddingInputType` is not set, no input type is sent. When it is set, the selected `EmbeddingModel` must
support the input type parameter (see its `supportedParameters()`), otherwise embedding fails fast with
`UnsupportedFeatureException`.


## Naive RAG

Once our documents are ingested (see previous sections), we can create
an `EmbeddingStoreContentRetriever` to enable naive RAG functionality.

When using [AI Services](/tutorials/ai-services), naive RAG can be configured as follows:
```java
ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
    .embeddingStore(embeddingStore)
    .embeddingModel(embeddingModel)
    .maxResults(5)
    .minScore(0.75)
    .build();

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .contentRetriever(contentRetriever)
    .build();
```

[Naive RAG Example](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_2_naive/Naive_RAG_Example.java)


## Advanced RAG

Advanced RAG can be implemented with LangChain4j with the following core components:
- `QueryTransformer`
- `QueryRouter`
- `ContentRetriever`
- `ContentAggregator`
- `ContentInjector`

The following diagram shows how these components work together:
![Advanced RAG: the QueryTransformer turns the user's query into one or more queries, the QueryRouter sends each query to one or more ContentRetrievers, the ContentAggregator combines and ranks what they return, and the ContentInjector adds it to the original UserMessage, which is sent to the LLM](/img/advanced-rag.svg)

The process is as follows:
1. The user produces a `UserMessage`, which is converted into a `Query`
2. The `QueryTransformer` transforms the `Query` into one or multiple `Query`s
3. Each `Query` is routed by the `QueryRouter` to one or more `ContentRetriever`s
4. Each `ContentRetriever` retrieves relevant `Content`s for each `Query`
5. The `ContentAggregator` combines all retrieved `Content`s into a single final ranked list
6. This list of `Content`s is injected into the original `UserMessage`
7. Finally, the `UserMessage`, containing the original query along with the injected relevant content, is sent to the LLM

Please refer to the Javadoc of each component for more details.

### Retrieval Augmentor

`RetrievalAugmentor` is an entry point into the RAG pipeline.
It is responsible for augmenting a `ChatMessage` with relevant `Content`s
retrieved from various sources.

An instance of a `RetrievalAugmentor` can be specified during the creation of an [AI Service](/tutorials/ai-services):
```java
Assistant assistant = AiServices.builder(Assistant.class)
    ...
    .retrievalAugmentor(retrievalAugmentor)
    .build();
```
Every time an AI Service is invoked, the specified `RetrievalAugmentor`
will be called to augment the current `UserMessage`.

You can use the default implementation of a `RetrievalAugmentor`
(described below) or implement a custom one.

### Default Retrieval Augmentor

LangChain4j provides an out-of-the-box implementation of the `RetrievalAugmentor` interface:
`DefaultRetrievalAugmentor`, which should be suitable for the majority of RAG use cases.
It was inspired by [this article](https://blog.langchain.dev/deconstructing-rag)
and [this paper](https://arxiv.org/abs/2312.10997).
It is recommended to review these resources for a better understanding of the concept.

### Query
`Query` represents a user query in the RAG pipeline.
It contains the text of the query and query metadata.

#### Query Metadata
The `Metadata` inside the `Query` contains information that might be useful in various components
of the RAG pipeline, for example:
- `Metadata.userMessage()` - the original `UserMessage` that should be augmented
- `Metadata.chatMemoryId()` - the value of a `@MemoryId`-annotated method parameter. More details [here](/tutorials/ai-services/#chat-memory). This can be used to identify the user and apply access restrictions or filters during the retrieval.
- `Metadata.chatMemory()` - all previous `ChatMessage`s. This can help to understand the context in which the `Query` was asked.
- `Metadata.invocationParameters()` - contains `InvocationParameters` that can be specified when invoking AI Service:

```java
interface Assistant {
    String chat(@UserMessage String userMessage, InvocationParameters parameters);
}

InvocationParameters parameters = InvocationParameters.from(Map.of("userId", "12345"));
String response = assistant.chat("Hello", parameters);
```

`InvocationParameters` can also be accessed within other AI Service components, such as:
- [`@Tool`-annotated method](/tutorials/tools#invocationparameters)
- [`ToolProvider`](/tutorials/tools#specifying-tools-dynamically): inside the `ToolProviderRequest`
- [`ToolArgumentsErrorHandler`](/tutorials/tools#handling-tool-arguments-errors)
  and [`ToolExecutionErrorHandler`](https://docs.langchain4j.dev/tutorials/tools#handling-tool-execution-errors):
  inside the `ToolErrorContext`

Parameters are stored in a mutable, thread safe `Map`.

Data can be passed between AI Service components inside the `InvocationParameters`
(for example, from one RAG component to another or from a RAG component to a tool)
during a single invocation of the AI Service.

### Query Transformer
`QueryTransformer` transforms the given `Query` into one or multiple `Query`s.
The goal is to enhance retrieval quality by modifying or expanding the original `Query`.

Some known approaches to improve retrieval include:
- Query compression
- Query expansion
- Query re-writing
- Step-back prompting
- Hypothetical document embeddings (HyDE)

More details can be found [here](https://blog.langchain.dev/query-transformations/).

LangChain4j also has an optional community [Prompt Repetition](/integrations/prompt-repetition/) module that provides `RepeatingQueryTransformer`. It repeats the retrieval query before content retrieval and should be used to transform the query itself, not the final augmented prompt sent to the model.

#### Default Query Transformer
`DefaultQueryTransformer` is the default implementation used in `DefaultRetrievalAugmentor`.
It does not make any modifications to the `Query`, it just passes it through.

#### Compressing Query Transformer
`CompressingQueryTransformer` uses an LLM to compress the given `Query`
and previous conversation into a standalone `Query`.
This is useful when the user might ask follow-up questions that refer to information
in previous questions or answers.

Here is an example:
```
User: Tell me about John Doe
AI: John Doe was a ...
User: Where did he live?
```
The query `Where did he live?` by itself would not be able to retrieve the needed information
because there is no explicit reference to John Doe, making it unclear who `he` refers to.

When using `CompressingQueryTransformer`, the LLM will read the entire conversation
and transform `Where did he live?` into `Where did John Doe live?`.

#### Expanding Query Transformer
`ExpandingQueryTransformer` uses an LLM to expand the given `Query` into multiple `Query`s.
This is useful because LLM can rephrase and reformulate `Query` in various ways,
which will help to retrieve more relevant content.

### Content
`Content` represents the content relevant to the user `Query`.
Currently, it is limited to text content (i.e., `TextSegment`),
but in the future it may support other modalities (e.g., images, audio, video, etc.).

### Content Retriever
`ContentRetriever` retrieves `Content`s from an underlying data source using a given `Query`.
The underlying data source can be virtually anything:
- Embedding store
- Full-text search engine
- Hybrid of vector and full-text search
- Web Search Engine
- Knowledge graph
- SQL database
- etc.

The list of `Content` returned by `ContentRetriever` is ordered by relevance, from highest to lowest.

#### Embedding Store Content Retriever
`EmbeddingStoreContentRetriever` retrieves relevant `Content` from the `EmbeddingStore` using
the `EmbeddingModel` to embed the `Query`.

Here is an example:
```java
EmbeddingStore embeddingStore = ...
EmbeddingModel embeddingModel = ...

ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
    .embeddingStore(embeddingStore)
    .embeddingModel(embeddingModel)
    .maxResults(3)
     // maxResults can also be specified dynamically depending on the query
    .dynamicMaxResults(query -> 3)
    .minScore(0.75)
     // minScore can also be specified dynamically depending on the query
    .dynamicMinScore(query -> 0.75)
    .filter(metadataKey("userId").isEqualTo("12345"))
    // filter can also be specified dynamically depending on the query
    .dynamicFilter(query -> {
        String userId = query.metadata().invocationParameters().get("userId");
        return metadataKey("userId").isEqualTo(userId);
    })
    .build();

interface Assistant {
    String chat(@UserMessage String userMessage, InvocationParameters parameters);
}

InvocationParameters parameters = InvocationParameters.from(Map.of("userId", "12345"));
String response = assistant.chat("Hello", parameters);
```

To embed the query with `input_type=query` (pairing with the ingestor's `DOCUMENT`, see
[Query vs Document Embeddings](#query-vs-document-embeddings-opt-in)), set the input type on the retriever:

```java
ContentRetriever contentRetriever = EmbeddingStoreContentRetriever.builder()
    .embeddingStore(embeddingStore)
    .embeddingModel(embeddingModel)
    .embeddingInputType(EmbeddingInputType.QUERY)
    .build();
```

The default is unchanged (no input type is sent). The `EmbeddingModel` must support the `input_type` parameter.

#### Web Search Content Retriever
`WebSearchContentRetriever` retrieves relevant `Content` from the web using a `WebSearchEngine`.

All supported `WebSearchEngine` integrations can be [found here](/category/web-search-engines).

Here is an example:
```java
WebSearchEngine googleSearchEngine = GoogleCustomWebSearchEngine.builder()
        .apiKey(System.getenv("GOOGLE_API_KEY"))
        .csi(System.getenv("GOOGLE_SEARCH_ENGINE_ID"))
        .build();

ContentRetriever contentRetriever = WebSearchContentRetriever.builder()
        .webSearchEngine(googleSearchEngine)
        .maxResults(3)
        .build();
```
Complete example can be found [here](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_08_Advanced_RAG_Web_Search_Example.java).

#### SQL Database Content Retriever
`SqlDatabaseContentRetriever` is an experimental implementation of the `ContentRetriever`
that can be found in the `langchain4j-experimental-sql` module.

It uses the `DataSource` and an LLM to generate and execute SQL queries
for given natural language `Query`.

See javadoc of the `SqlDatabaseContentRetriever` for more information.

Here is an [example](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_10_Advanced_RAG_SQL_Database_Retreiver_Example.java).

#### Azure AI Search Content Retriever
`AzureAiSearchContentRetriever` is an integration with
[Azure AI Search](https://azure.microsoft.com/en-us/products/ai-services/ai-search).
It supports full-text, vector, and hybrid search, as well as re-ranking. 
It can be found in the `langchain4j-azure-ai-search` module.
Please refer to the `AzureAiSearchContentRetriever` Javadoc for more information.

#### Neo4j Content Retriever
`Neo4jContentRetriever` is an integration with the [Neo4j](https://neo4j.com/) graph database.
It converts natural language queries into Neo4j Cypher queries
and retrieves relevant information by running these queries in Neo4j.
It can be found in the `langchain4j-community-neo4j-retriever` module.

#### Elasticsearch Content Retriever
`ElasticsearchContentRetriever` is an integration with
[Elasticsearch](https://www.elastic.co/elasticsearch).
It supports full-text, vector, and hybrid search.
It can be found in the `langchain4j-elasticsearch` module.
Please refer to the `ElasticsearchContentRetriever` Javadoc for more information.

#### Infinispan Content Retriever
`InfinispanContentRetriever` is an integration with [Infinispan](https://infinispan.org/).
It supports full-text search over the text stored by `InfinispanEmbeddingStore`.
It can be found in the `langchain4j-infinispan` module.
See the [Infinispan integration page](/integrations/embedding-stores/infinispan) for more details.

### Query Router
`QueryRouter` is responsible for routing `Query` to the appropriate `ContentRetriever`(s).

#### Default Query Router
`DefaultQueryRouter` is the default implementation used in `DefaultRetrievalAugmentor`.
It routes each `Query` to all configured `ContentRetriever`s.

#### Language Model Query Router
`LanguageModelQueryRouter` uses the LLM to decide where to route the given `Query`.
In an asynchronous or reactive AI Service, its chat model needs
[native asynchronous support](/tutorials/non-blocking#provider-support);
with any other chat model, set `offloadBlocking(true)` on the `DefaultRetrievalAugmentor`,
otherwise the AI Service call fails with an `UnsupportedFeatureException` that tells you to do so.
(Calling `routeAsync(...)` on the router directly returns a future failed with an `AsyncNotSupportedException`.)

#### Decision Model Query Router
`DecisionModelQueryRouter` uses a [decision model](/tutorials/decision-models) to decide which `ContentRetriever`s
can help answer the given `Query`. When none can, no retrieval is performed.

### Content Aggregator
The `ContentAggregator` is responsible for aggregating multiple ranked lists of `Content` from:
- multiple `Query`s
- multiple `ContentRetriever`s
- both

#### Default Content Aggregator
The `DefaultContentAggregator` is the default implementation of `ContentAggregator`,
which performs two-stage Reciprocal Rank Fusion (RRF).
Please see [`DefaultContentAggregator` Javadoc](https://javadoc.io/doc/dev.langchain4j/langchain4j-core/latest/dev/langchain4j/rag/content/aggregator/DefaultContentAggregator.html) for more details.

#### Re-Ranking Content Aggregator
The `ReRankingContentAggregator` uses a `ScoringModel`, like Cohere, to perform re-ranking.
A [decision model](/tutorials/decision-models#re-ranking-retrieved-content) can also be used, with `DecisionScoringModel`.
The calls of a scoring model can be observed with [listeners](/tutorials/observability#scoringmodel-listener).
The complete list of supported scoring (re-ranking) models can be found
[here](https://docs.langchain4j.dev/category/scoring-reranking-models).
Please see [`ReRankingContentAggregator` Javadoc](https://javadoc.io/doc/dev.langchain4j/langchain4j-core/latest/dev/langchain4j/rag/content/aggregator/ReRankingContentAggregator.html) for more details.

### Content Injector

`ContentInjector` is responsible for injecting of `Content`s returned by `ContentAggregator` into the `UserMessage`.

#### Default Content Injector

`DefaultContentInjector` is the default implementation of `ContentInjector` that simply appends `Content`s
to the end of a `UserMessage` with the prefix `Answer using the following information:`.

You can customize how `Content`s are injected into the `UserMessage` in 3 ways:
- Override the default `PromptTemplate`:
```java
RetrievalAugmentor retrievalAugmentor = DefaultRetrievalAugmentor.builder()
    .contentInjector(DefaultContentInjector.builder()
        .promptTemplate(PromptTemplate.from("{{userMessage}}\n{{contents}}"))
        .build())
    .build();
```
Please note that `PromptTemplate` must contain `{{userMessage}}` and `{{contents}}` variables.
- Extend `DefaultContentInjector` and override one of the `format` methods
- Implement a custom `ContentInjector`

`DefaultContentInjector` also supports injecting `Metadata` entries from retrieved `Content.textSegment()`:
```java
DefaultContentInjector.builder()
    .metadataKeysToInclude(List.of("source"))
    .build()
```
In this case, `TextSegment.text()` will be prepended with the "content: " prefix,
and each value from `Metadata` will be prepended with a key.
The final `UserMessage` will look like this:
```
How can I cancel my reservation?

Answer using the following information:
content: To cancel a reservation, go to ...
source: ./cancellation_procedure.html

content: Cancellation is allowed for ...
source: ./cancellation_policy.html
```

### Parallelization

When there is only a single `Query` and a single `ContentRetriever`,
`DefaultRetrievalAugmentor` performs query routing and content retrieval in the same thread.
Otherwise, an `Executor` is used to parallelize the processing.
By default, a modified (`keepAliveTime` is 1 second instead of 60 seconds) `Executors.newCachedThreadPool()`
is used, but you can provide a custom `Executor` instance when creating the `DefaultRetrievalAugmentor`:
```java
DefaultRetrievalAugmentor.builder()
        ...
        .executor(executor)
        .build;
```


## Accessing Sources

If you wish to access the sources (retrieved `Content`s used to augment the message)
when using [AI Services](/tutorials/ai-services),
you can easily do so by wrapping the return type in the `Result` class:
```java
interface Assistant {

    Result<String> chat(String userMessage);
}

Result<String> result = assistant.chat("How to do Easy RAG with LangChain4j?");

String answer = result.content();
List<Content> sources = result.sources();
```

When streaming, a `Consumer<List<Content>>` can be specified using the `onRetrieved()` method:
```java
interface Assistant {

    TokenStream chat(String userMessage);
}

assistant.chat("How to do Easy RAG with LangChain4j?")
    .onRetrieved((List<Content> sources) -> ...)
    .onPartialResponse(...)
    .onCompleteResponse(...)
    .onError(...)
    .start();
```

## Controlling what is stored in chat memory

When using a `RetrievalAugmentor` with [AI Services](/tutorials/ai-services),
you can control whether the **augmented** user message (with retrieved `Content` injected)
or the **original** user message is stored in chat memory.

This behavior is configured using the `storeRetrievedContentInChatMemory` option
on the `AiServices` builder.

### Configuration

- `true` (default)  
  Stores the **augmented** `UserMessage` (original query plus retrieved content)
  in chat memory.  
  The same augmented message is also sent to the LLM.

- `false`  
  Stores only the **original** `UserMessage` (without retrieved content)
  in chat memory.  
  The augmented message is still sent to the LLM during inference.

Storing only the original user message can be useful when you want to keep
chat history concise and aligned with the user’s actual input,
while still providing the LLM with retrieved context for answer generation.

### Example

```java
interface Assistant {

    String chat(String userMessage);
}

ChatModel chatModel = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(GPT_4_O_MINI)
    .build();

MessageWindowChatMemory chatMemory =
    MessageWindowChatMemory.withMaxMessages(10);

RetrievalAugmentor retrievalAugmentor =
    DefaultRetrievalAugmentor.builder()
        .contentRetriever(
            EmbeddingStoreContentRetriever.from(embeddingStore, embeddingModel))
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(chatModel)
    .chatMemory(chatMemory)
    .retrievalAugmentor(retrievalAugmentor)
    // Store only the original user message in chat memory
    .storeRetrievedContentInChatMemory(false)
    .build();
```


:::note
The whole retrieval graph has asynchronous counterparts (`augmentAsync`, `retrieveAsync`, `routeAsync`,
`aggregateAsync`), so RAG does not have to block a thread. A component that has not implemented its counterpart
fails loudly by default rather than silently blocking; opt in to offloading it instead with
`offloadBlocking(true)` on `DefaultRetrievalAugmentor` or `EmbeddingStoreContentRetriever`.
See [Non-blocking and Reactive](/tutorials/non-blocking).
:::

## Examples

- [Easy RAG](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_1_easy/Easy_RAG_Example.java)
- [Naive RAG](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_2_naive/Naive_RAG_Example.java)
- [Advanced RAG with Query Compression](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_01_Advanced_RAG_with_Query_Compression_Example.java)
- [Advanced RAG with Query Routing](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_02_Advanced_RAG_with_Query_Routing_Example.java)
- [Advanced RAG with Re-Ranking](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_03_Advanced_RAG_with_ReRanking_Example.java)
- [Advanced RAG with Including Metadata](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_04_Advanced_RAG_with_Metadata_Example.java)
- [Advanced RAG with Metadata Filtering](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_05_Advanced_RAG_with_Metadata_Filtering_Examples.java)
- [Advanced RAG with multiple Retrievers](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_07_Advanced_RAG_Multiple_Retrievers_Example.java)
- [Advanced RAG with Web Search](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_08_Advanced_RAG_Web_Search_Example.java)
- [Advanced RAG with SQL Database](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_10_Advanced_RAG_SQL_Database_Retreiver_Example.java)
- [Skipping Retrieval](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_06_Advanced_RAG_Skip_Retrieval_Example.java)
- [RAG + Tools](https://github.com/langchain4j/langchain4j-examples/blob/main/customer-support-agent-example/src/test/java/dev/langchain4j/example/CustomerSupportAgentIT.java)
- [Loading Documents](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/DocumentLoaderExamples.java)
