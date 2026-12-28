---
sidebar_position: 4
---

# Apache PDFBox


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-document-parser-apache-pdfbox</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```


## APIs

- `ApachePdfBoxDocumentParser`


## Usage

`ApachePdfBoxDocumentParser` extracts the text of PDF files:

```java
DocumentParser parser = new ApachePdfBoxDocumentParser();
Document document = parser.parse(inputStream);
```

To configure the parser, use its builder:

```java
DocumentParser parser = ApachePdfBoxDocumentParser.builder()
        .includeMetadata(true) // adds the metadata of the PDF file (for example its author) to the Document
        .maxCharacters(20_000_000)
        .maxCharactersPerPage(200_000)
        .build();
```


## Keep page numbers when splitting a PDF

Use `parsePages` to get one `Document` per page with text. Each document carries its original page number
in the `page_number` metadata entry, starting at 1. If the second page is blank, the returned documents
for the first and third pages still have page numbers 1 and 3.

To keep each text segment on a single page, pass the pages to a splitter from the `langchain4j` module:

```java
ApachePdfBoxDocumentParser parser = new ApachePdfBoxDocumentParser();
List<Document> pages = parser.parsePages(inputStream);
List<TextSegment> segments = DocumentSplitters.recursive(500, 0).splitAll(pages);

for (TextSegment segment : segments) {
    int pageNumber = segment.metadata().getInteger(ApachePdfBoxDocumentParser.PAGE_NUMBER);
    System.out.println("Page " + pageNumber + ": " + segment.text());
}
```

The page number is always present. Enable `includeMetadata(true)` to also copy PDF properties such as the author
to each page. If the PDF contains no extractable text, `parsePages` throws a `BlankDocumentException`.


## Maximum Number of Extracted Characters

By default, the parser extracts at most 10,000,000 characters of text from a document,
and reads at most 100,000 characters from a single page:

- The limit per document counts the characters of the returned text,
  including the spaces and line breaks that PDFBox adds between words, lines and pages.
  A single page from which PDFBox reads more characters than this limit also exceeds it.
- The limit per page counts the characters of the page's text as PDFBox reads it, before it adds spaces and line breaks.
  Every character drawn on the page counts, also when it is drawn more than once at the same position.

Both `parse` and `parsePages` throw a `RuntimeException` if either limit is exceeded.
The document limit applies to the entire PDF, even when parsing by page.
The exception message names the limit that was passed.

The limit per page exists because PDFBox keeps every character of a page in memory, with its position and font,
until the whole page is processed.
A page of dense text usually contains a few thousand characters.

To set different limits, use `maxCharacters` and `maxCharactersPerPage`. To remove a limit, use `-1`:

```java
DocumentParser parser = ApachePdfBoxDocumentParser.builder()
        .maxCharacters(-1)
        .maxCharactersPerPage(-1)
        .build();
```

The limits bound the amount of extracted text. They do not bound all the memory that PDFBox needs to read a document:
some small, highly compressed PDF files can need a lot of memory before these limits apply.
An `OutOfMemoryError` in the JVM of your application can affect the whole application, even with a heap limit (`-Xmx`).
So if you parse documents from sources you do not trust, parse them in a separate process with its own heap limit.


## Examples

- [ApachePdfBoxDocumentParserTest](https://github.com/langchain4j/langchain4j/blob/main/document-parsers/langchain4j-document-parser-apache-pdfbox/src/test/java/dev/langchain4j/data/document/parser/apache/pdfbox/ApachePdfBoxDocumentParserTest.java)
