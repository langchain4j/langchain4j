---
sidebar_position: 5
---

# Playwright


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-document-loader-playwright</artifactId>
    <version>1.25.0-beta35</version>

</dependency>
```


## APIs

- `PlaywrightDocumentLoader`


## Examples

- [PlaywrightDocumentLoaderIT](https://github.com/langchain4j/langchain4j/blob/main/document-loaders/langchain4j-document-loader-playwright/src/test/java/dev/langchain4j/data/document/loader/playwright/PlaywrightDocumentLoaderIT.java)

### Using a Local Moli Browser

`PlaywrightDocumentLoader` accepts any Playwright `Browser` instance, so you can connect to a locally running Moli browser over the Chrome DevTools Protocol (CDP) using `connectOverCDP()`.

1. Start Moli locally:

```bash
moli serve
```

By default, Moli exposes a CDP endpoint at `http://127.0.0.1:9222`.

2. Connect Playwright to Moli and load a JavaScript-rendered page:

```java
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Playwright;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.loader.playwright.PlaywrightDocumentLoader;

public class MoliPlaywrightExample {

    public static void main(String[] args) {
        try (Playwright playwright = Playwright.create();
            Browser browser = playwright.chromium().connectOverCDP("http://127.0.0.1:9222")) {

            PlaywrightDocumentLoader loader = PlaywrightDocumentLoader.builder()
                    .browser(browser)
                    .build();

            Document document = loader.load("https://example.com");
            // Contains the rendered HTML returned by Playwright
            System.out.println(document.text());
        }
    }
}
```

> **Note:** For pages that load content asynchronously after the page load event, `PlaywrightDocumentLoader` may return before the desired content is available. In such cases, consider using Playwright directly to wait for the content before retrieving the rendered HTML.
