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


## Examples

- [YamlDocumentParserTest](https://github.com/langchain4j/langchain4j/blob/main/document-parsers/langchain4j-document-parser-yaml/src/test/java/dev/langchain4j/data/document/parser/yaml/YamlDocumentParserTest.java)
