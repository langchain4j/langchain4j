---
sidebar_position: 3
---

# Apache POI


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-document-parser-apache-poi</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```


## APIs

- `ApachePoiDocumentParser`


## Maximum Number of Extracted Characters

By default, the parser extracts at most 10,000,000 characters of text from a document.
The count includes the line breaks and other whitespace that Apache POI adds to the text.
If a document contains more text, `parse` throws a `RuntimeException` instead of returning a `Document`.
The exception message names the limit.
Some parts of a document are stored once, but appear many times in its text, so a small document can have a lot
of text. The parser checks the limit before Apache POI creates such text:
- For spreadsheets (XLS, XLSX), the parser adds up the text of the cells, including formatted numbers,
before it creates the text of the document, because many cells can refer to the same stored text or number format.
- For DOCX files, the parser adds up the text that Apache POI copies from footnotes and endnotes into each paragraph
that refers to them, before Apache POI reads the document.
Then it creates the text in the same way as Apache POI, which repeats the headers and footers for each section
and the comments for each paragraph that refers to them, and stops as soon as the text has more characters than the limit.
- For presentations (PPT, PPTX), the parser creates the text slide by slide in the same way as Apache POI,
which adds the header and footer of the presentation to each slide,
and stops as soon as the text has more characters than the limit.
- For DOC files, the parser adds up the text of the embedded objects (for example other documents or spreadsheets)
for each reference to them, because Apache POI extracts an embedded object again for each reference.
Each reference after the first one counts at least the size of the embedded object in bytes,
because Apache POI reads the object again. The parser reads each embedded object once, with the same limits.

If your application sets Apache POI to read XLS files with its event-based extractor
(`ExtractorFactory.setAllThreadsPreferEventExtractors(true)` or `ExtractorFactory.setThreadPrefersEventExtractors(true)`),
the parser cannot check the limit before the text is created.
Then `parse` throws an `IllegalStateException` for XLS files, unless the limit is turned off.

To set a different limit, use `maxCharacters`. To extract all the text, use `-1`:

```java
DocumentParser parser = ApachePoiDocumentParser.builder()
        .maxCharacters(-1)
        .build();
```


## Maximum Uncompressed Growth

DOCX, PPTX and XLSX files are ZIP archives. Their parts (mostly XML) are compressed,
and Apache POI uncompresses them into memory to read the document.
Before that, the parser adds up how much the parts grow when they are uncompressed:
for each part, its uncompressed size minus its compressed size.
Images, videos and other media files in a document are already compressed, so they add almost nothing.

By default, the parts may grow by at most 50,000,000 bytes in total.
If they grow by more, `parse` throws a `RuntimeException` instead of returning a `Document`.
The exception message names the limit.
The check also applies to such a file that is stored inside an OLE2 file, for example an encrypted DOCX.
The check does not apply to DOC, PPT and XLS files, which are not compressed.

To set a different limit, use `maxUncompressedGrowth`, for example:

```java
DocumentParser parser = ApachePoiDocumentParser.builder()
        .maxUncompressedGrowth(200_000_000)
        .build();
```

To turn the check off, use `maxUncompressedGrowth(-1)`.


`-1` turns off only the checks of this parser. The checks of Apache POI itself, described below, still apply.

`FileSystemDocumentLoader` catches the exceptions of these checks when it loads a directory:
it skips the documents that fail a check and logs a warning.


## Documents From Untrusted Sources

The limits bound the extracted text and how much the compressed parts of a document grow.
They do not bound all the memory that Apache POI needs to read a document:
Apache POI keeps the uncompressed XML of a document in memory as objects that can need about 5 times the size
of the XML, before any text is extracted.
Parts that are stored without compression do not grow, so they are limited only by the size of the file.
An `OutOfMemoryError` in the JVM of your application can affect the whole application, even with a heap limit (`-Xmx`).
So if you parse documents from sources you do not trust, limit the size of the files you accept,
and parse them in a separate process with its own heap limit.

Apache POI also rejects highly compressed parts of DOCX, PPTX and XLSX files with a check of their compression ratio.
As soon as Apache Tika parses a document in the same JVM, or creates its parsers there (for example with
`new AutoDetectParser()`, also when that parser is then passed to Tika's `ForkParser`),
Tika turns this check off for the whole JVM.
It also raises POI's limit on the number of files inside such a document from 1,000 to 10,000 for the whole JVM.
This also affects `ApachePoiDocumentParser`, for example when `langchain4j-document-parser-apache-tika`
or Easy RAG is used in the same application.


## Examples

- [ApachePoiDocumentParserTest](https://github.com/langchain4j/langchain4j/blob/main/document-parsers/langchain4j-document-parser-apache-poi/src/test/java/dev/langchain4j/data/document/parser/apache/poi/ApachePoiDocumentParserTest.java)
