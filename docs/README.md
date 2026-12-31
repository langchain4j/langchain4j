## LangChain4j Documentation

### Table of Contents

- [Prerequisites](#prerequisites)
- [Installation](#installation)

This is built using [Docusaurus](https://docusaurus.io/), a modern static docs/website generator.

### Prerequisites

- [Node.JS](https://nodejs.org/en/download) (20+)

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

### Blog

Blog posts are Markdown files in `blog`, published under `/blog`, with an RSS and an Atom feed. Each post has:

- front matter with `title`, `description`, `slug` (the URL, keep it stable), `date`, `authors` (keys from
  `blog/authors.yml`) and `tags` (keys from `blog/tags.yml`);
- a `<!-- truncate -->` line after the first paragraph, which the blog list shows as the summary.

A post with `draft: true` is shown by `npm run start`, but left out of `npm run build` and of the published site, so
`npm run build` does not check its links either. Remove `draft: true` locally and run `npm run build` to check them.
