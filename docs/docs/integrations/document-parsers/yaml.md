---
sidebar_position: 4
---

# YAML


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-document-parser-yaml</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

## APIs

- `YamlDocumentParser`

A file can contain several YAML documents separated by `---` (for example, Kubernetes manifests).
The text of the parsed `Document` then contains all of them, separated by a blank line.
Empty documents are ignored.


## Text of the Document

`YamlDocumentParser` reads a YAML document and returns its content as text, in the same form as Java's `toString()`
of maps and lists. For example, the YAML document

```yaml
name: John
roles: [admin, user]
```

becomes the text `{name=John, roles=[admin, user]}`.

YAML lets one part of a document refer to another part with an anchor (`&name`) and an alias (`*name`).
The text contains the referenced content again at each alias.

A list or map that contains itself through an alias is written as `(this Collection)` or `(this Map)`,
like Java's `toString()` does: `&a [x, *a]` becomes `[x, (this Collection)]`.
An alias that refers to a list or map that contains it through other content, for example `&a [[x, *a]]`,
has no finite text, so `parse` throws a `RuntimeException` for it.


## Maximum Number of Characters

Because aliases repeat content, a small YAML document can produce a very long text.
By default, the parser creates at most 10,000,000 characters of text from a document.
If a document produces more text, `parse` throws a `RuntimeException` instead of returning a `Document`.
The exception message names the limit.

To set a different limit, use `maxCharacters`. To create the text without a limit, use `-1`:

```java
DocumentParser parser = YamlDocumentParser.builder()
        .maxCharacters(-1)
        .build();
```

Use `-1` only for documents from sources you trust.

`FileSystemDocumentLoader` catches this exception when it loads a directory:
it skips documents with a longer text and logs a warning.


## Examples

- [YamlDocumentParserTest](https://github.com/langchain4j/langchain4j/blob/main/document-parsers/langchain4j-document-parser-yaml/src/test/java/dev/langchain4j/data/document/parser/yaml/YamlDocumentParserTest.java)
