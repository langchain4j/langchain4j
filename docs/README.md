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
