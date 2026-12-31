## LangChain4j Documentation

### Table of Contents

- [Prerequisites](#prerequisites)
- [Installation](#installation)
- [Reference tables](#reference-tables)

This is built using [Docusaurus](https://docusaurus.io/), a modern static docs/website generator.

### Prerequisites

- [Node.JS](https://nodejs.org/en/download) (20+)
- Java 17 or later, only for pages with a `reference` block (see [Writing pages](#writing-pages)). Maven comes with
  the repository (`mvnw`).

If Node.js is managed by Node Version Manager (nvm), run:
```shell
nvm use
```

### Installation

This command installs all the Node dependencies.

```bash
npm ci
```

### Build

This command builds the deployable static artifacts (i.e., html, js, css, etc) under the `build` directory. This static content can then be deployed to `GitHub pages` or `Vercel`, etc.

```bash
npm run build
```

Run it before you open a pull request: it checks links and anchors, and `npm run start` does not.

### Local Development

This command starts a local development server and opens up a browser window. Changes to pages, snippets and
`release.json` are shown live, without restarting the server. The pages in `docs` are served under `/next/` (the
"Next (unreleased)" version), so open for example `http://localhost:3000/next/intro`. The other paths show the docs of
the latest release (see [Release snapshots](#release-snapshots)).

```bash
npm run start
```

### How the pages are built

The page sources are in `docs`. Before Docusaurus reads them, `npm run start` and `npm run build` run
`scripts/expand.mjs`, which writes the finished pages to `.generated/next`: it pastes code snippets, fills in versions
and checks links (see [Writing pages](#writing-pages)). Always edit the files in `docs`: `.generated` is not committed,
and every run overwrites it. Run the expansion alone with `npm run expand`, and its tests with `npm run test:scripts`.

The tables of `reference` blocks come from `.generated/reference`, which `npm run reference` writes from the Java
sources of the repository (see [Reference tables](#reference-tables)). Run it once before `npm run start` or
`npm run build`, and again after a builder or a contract test changes.

If the expansion finds a problem, it prints it as `file:line: message` and the build fails. `npm run start` keeps
running and shows the last good version of that page until you fix it.

### Writing pages

**Links.** Link to another page by its file, with a relative path, for example
`[AI Services](../tutorials/ai-services.md#chat-memory)`. Do not use absolute links such as `/tutorials/ai-services` or
`https://docs.langchain4j.dev/tutorials/ai-services`: the site has one copy of the docs per release, and an absolute
link takes the reader to another release. The build rejects them. Absolute links are fine for files that exist once,
such as `/img/...` and `/apidocs/...`.

**Code snippets.** Code that a page shows can come from a compiled Java file instead of being typed into the page:

1. Put the code in a Maven module under `docs/snippets` (for example `docs/snippets/core`, listed in `docs/pom.xml`),
   in `src/main/java` or `src/test/java`, and mark the lines to show:

   ```java
   // tag::call[]
   String answer = model.chat("Hello!");
   // end::call[]
   ```

2. In the page, write an empty code block that names the module, the file and the region:

   ````markdown
   ```java snippet="snippets/core/FirstCall.java#call"
   ```
   ````

   The file is found by its name, so each file name must be unique in its module.
3. Check that the snippets compile (CI does the same in every pull request):

   ```bash
   ./mvnw -Pdocs -pl docs/snippets/core -am compile
   ```

**Versions.** `release.json` holds the latest released version of each release line: `core` (for example
`langchain4j`), `beta` (modules with `-betaN` versions), `community` and `spring`. In a page:

- `{{version core}}` becomes the version, for example in a Maven dependency.
- `{{since 1.27.0}}` becomes "Since 1.27.0" once 1.27.0 is released, and "Not released yet" before that. A `-betaN`
  version means the `beta` line; for the other lines, name the line: `{{since community 1.27.0-beta37}}`.

**Dependencies.** To show which artifacts to add, write a `dependency` code block with one artifact per line:

````markdown
```dependency
langchain4j-open-ai
langchain4j-test scope=test
```
````

It becomes three tabs, Maven, Gradle (Groovy) and Gradle (Kotlin), with the version of each artifact from
`release.json`:

- `langchain4j-community-*` artifacts get the `community` version;
- Spring Boot starters (`*-spring-boot-starter`, `*-spring-boot4-starter`) get the `spring` version;
- every other artifact must be in `langchain4j-bom/pom.xml`, and gets the `core` or the `beta` version, the same as
  in the BOM.

Only `dev.langchain4j` artifacts can be listed; show other libraries in a normal code block. The only option is
`scope=test`. An artifact that is in none of these places fails the build. The page does not need to import the tab
components: they are imported for you.

### Release snapshots

The site keeps a copy of the docs of the latest release, made from the release tag, and serves it at `/`. The pages
in `docs` are served at `/next/`. A change merged to `docs` therefore shows at `/next/` after the next deployment, and
at `/` only when the next snapshot is made. The "Edit this page" link of both opens the page in `docs`, because the copy
is made from there. Context7 (`context7.json` in the repository root) reads the copy, so it describes the release.

`npm run snapshot` makes this copy after a release. This is the command that made the 1.26 copy (community
integrations are released separately, so their version can be the one of the previous release):

```bash
npm run snapshot -- --tag 1.26.0 --core 1.26.0 --beta 1.26.0-beta36 --community 1.25.0-beta35 \
    --spring 1.26.0-beta36 --apply <commit>
```

- `--tag`: the release tag (a git tag, not a branch or a commit). The copy contains what this tag contains, plus the
  page changes of the `--apply` commits, never other changes from `main`.
- `--core`, `--beta`, `--community`, `--spring`: the released version of each release line. They are written to the
  `release.json` of the copy, and the versions in the front matter of the Get Started page must match them.
- `--apply <commit>` (can be repeated): a commit whose page changes are applied to the tag first, in the given order.
  The tag still shows the versions of the release before it, so pass the commit that updated the versions in the
  pages after the release, and the commits that fixed pages of the release on `main` since. If a change does not
  apply, nothing is written.

The command runs the tag's own `scripts/expand.mjs` with your environment, so pass only tags and commits of this
repository. Docusaurus and the other tools come from the `node_modules` of your checkout, not from the tag.

The command expands the pages of the tag with the tag's own `scripts/expand.mjs` and runs
`docusaurus docs:version` on them. The result replaces the previous release in `versioned_docs`,
`versioned_sidebars` and `versions.json`. `versioned_inputs/<version>` keeps what the copy was made from (the page
sources, `snippets`, `pom.xml`, `release.json` and `langchain4j-bom/pom.xml`). Its Maven files are saved as
`pom.xml.txt`, so that dependency tools (Renovate, the GitHub dependency graph) do not read them as part of the build.
Commit these folders in a pull request, like any other change. Some pages have Windows line endings. The command
checks the tag out without converting them, but if your git changes line endings (`core.autocrlf`), also add the
folders with `git -c core.autocrlf=false add`, so that the copy keeps the line endings of each page.

A fix made directly in `versioned_docs` is overwritten by the next snapshot, so make the same fix in `docs` too.

**Reference tables.** To show the builder options of an integration class, write a `reference` code block with one
class per line:

````markdown
```reference
OpenAiChatModel
```
````

It becomes a table with every option of `OpenAiChatModel.builder()`: its name, its type, its default and the first
sentence of its Javadoc, marked "Deprecated", "Experimental" or "Since <version>" where the code says so ("Not released
yet" when that version is newer than the release in `release.json`). When the
generator finds contract tests of the class (see [Reference tables](#reference-tables)), a second table shows the
contract test results: what these tests check, and "Not tested" for the rest. No second table does not always mean
that the class has no contract tests. Write the full name (`dev.langchain4j.model.openai.OpenAiChatModel`)
when two classes have the same simple name; the build says when that is needed. A class that is not in the reference
data fails the build.

### Reference tables

`npm run reference` runs the generator in `tools/reference-generator`. It reads the `src/main/java` folder of every
module in `langchain4j-bom` with the JDK's Javadoc tool, without building these modules, and writes one JSON file
per module that has at least one class of the reference plus `index.json` to `.generated/reference` (not committed).
CI runs it before every docs build, and Java CI runs it with the expansion in every pull request. So a renamed class
fails there when a `reference` block or a file in `reference/` names it, and a renamed option fails when a file in
`reference/` names it.

- **Classes:** public classes that implement an integration interface (`ChatModel`, `EmbeddingModel`,
  `EmbeddingStore`, `ContentRetriever`, `WebSearchEngine`, `DocumentParser`, `ModelCatalog`, `TokenCountEstimator`
  and others, listed in `ReferenceDoclet.INTEGRATION_INTERFACES`) and have a builder factory: a `public static`
  method named `builder` or `...Builder` that returns a class.
- **Options:** the public methods of the builder (and of its superclasses) that return the builder, except `self()`.
  Overloads are one row; a status that only some overloads have names them. A class with several builder factories
  (for example `PgVectorEmbeddingStore.builder()` and `PgVectorEmbeddingStore.datasourceBuilder()`) gets one table
  per factory, headed by the factory call; `builder()` comes first.
- **Defaults:** read from the code when the value is a literal, a constant, an enum constant,
  `Duration.ofSeconds(<number>)` (and the other `Duration.ofX` methods) or a `static final` field set to one of these,
  and the class sets the option in one of these ways:
  - `getOrDefault(builder.<option>, <value>)`, also `getOrDefault(builder.<option>,
    getOrDefault(parameters.<getter>(), <value>))`, where the default request parameters come first;
  - `getOrDefault(<parameter>, <value>)` in the constructor that `build()` calls with the builder fields, as in
    `new X(this.a, this.b)`;
  - a private `boolean` builder field without an initializer that only its setter sets: the default is `false`;
  - a builder that passes the option to another builder of the class, as in `new DatasourceBuilder().table(builder.table)`:
    the default of that builder's option.

  Any other default leaves the cell empty, and one line under the table explains what an empty cell means: the
  generator never guesses.
  A default the code does not show can be written in `reference/<artifactId>.json`:

  ```json
  {
    "classes": {
      "OpenAiChatModel": {
        "options": {
          "timeout": {
            "description": "The connect and read timeout of each HTTP request. When it is not set, the model waits 15 seconds to connect and 60 seconds to read."
          }
        }
      }
    }
  }
  ```

  `description` replaces the Javadoc sentence. `default` is a JSON string, number or boolean, and the table shows it
  as Java: `"text"`, `3`, `false`. When the default is not one such value (as for `timeout` above, which has two),
  say it in `description` instead. An option override applies to every builder of the class that has the option.
  The run fails when this file names a class or an option that does not exist, or sets a default that the code
  already gives. Run `npm run reference` again after you change a file in `reference/`.
- **Contract test results:** read from the `src/test/java` folders, from the contract tests of `langchain4j-core`
  (`AbstractChatModelIT`, `AbstractStreamingChatModelIT`, `AbstractEmbeddingModelIT`, `AbstractDecisionModelIT`,
  `EmbeddingStoreWithFilteringIT` and the other `EmbeddingStore*IT`). Each `supportsX()` method of the contract is a
  capability, and its value is what the test of the class returns. The tests of the class's own module count. The
  class of a test is found by the `X.builder()` or `new X(...)` calls in the methods that give the object under test
  (for example `models()` or `embeddingStore()`), also through fields, local variables and other classes of the
  module that these methods call. A class that a test builds in another way (for example in a test fixture that
  the generator does not follow) gets no contract test table. A value is shown only when a test that runs with that
  value checks it, whether the test class sets the value or inherits it from the contract. For example, a test with
  `@EnabledIf("supportsChatAsync")` checks `supportsChatAsync()` only when it is `true`: when the value is `false`,
  the test does not run, so the table says "Not tested" and not "No". A test that starts with
  `assumeTrue(supportsModelNames() && rejectsUnknownModelNames())` runs only when both are `true`.

  A test that the class overrides with `@Disabled`, or without a test annotation, does not count. Anything else is
  "Not tested", except `supportsDefaultRequestParameters`: the contract checks it only in the tests of features that
  the model does not support, so the row is left out when no test checks it. When two tests of a class disagree (for example two models), the value is "Varies by model or
  configuration". A value that is not a plain `true`, `false` or a combination of other capabilities is not shown.
  A reviewed value and a note can be set in `reference/<artifactId>.json`, next to the options, for example where the
  tests use one model and other models behave differently:

  ```json
  {
    "classes": {
      "OpenAiChatModel": {
        "capabilities": {
          "supportsStopSequencesParameter": {"value": "varies", "note": "the tested model does not support it"}
        }
      }
    }
  }
  ```

  `value` is `yes`, `no` or `varies`; `note` is optional. The run fails when the class has no such capability.

To see what was read, run the generator with `--verbose`:

```bash
npm run reference -- --verbose
```

It also lists the classes without a builder factory, the builders it could not read, and the contract tests that
were skipped or that build no class of their own module.

### Blog

Blog posts are Markdown files in `blog`, published under `/blog`, with an RSS and an Atom feed. Each post has:

- front matter with `title`, `description`, `slug` (the URL, keep it stable), `date`, `authors` (keys from
  `blog/authors.yml`) and `tags` (keys from `blog/tags.yml`);
- a `<!-- truncate -->` line after the first paragraph, which the blog list shows as the summary.

A post with `draft: true` is shown by `npm run start`, but left out of `npm run build` and of the published site, so
`npm run build` does not check its links either. Remove `draft: true` locally and run `npm run build` to check them.
