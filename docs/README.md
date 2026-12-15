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

This command starts a local development server and opens up a browser window. Most changes are reflected live without
having to restart the server.

```bash
npm run start
```

### Blog

Blog posts are Markdown files in `blog`, published under `/blog`, with an RSS and an Atom feed. Each post has:

- front matter with `title`, `description`, `slug` (the URL, keep it stable), `date`, `authors` (keys from
  `blog/authors.yml`) and `tags` (keys from `blog/tags.yml`);
- a `<!-- truncate -->` line after the first paragraph, which the blog list shows as the summary.

A post with `draft: true` is shown by `npm run start`, but left out of `npm run build` and of the published site, so
`npm run build` does not check its links either. Remove `draft: true` locally and run `npm run build` to check them.
