---
sidebar_position: 21
title: Stability and Versioning
description: "What to expect when you upgrade LangChain4j: stable and beta modules, experimental APIs, breaking changes, deprecations, release cadence, older release lines and how to report a vulnerability."
---

# Stability and Versioning

This page explains what to expect when you upgrade LangChain4j: what the version numbers mean, which APIs are stable,
how changes are announced, and how often new versions come out. It describes how the project works today.

## Versions

LangChain4j is made of many modules (Maven artifacts), such as `langchain4j-core`, `langchain4j` and one module for
each integration. All modules are released together. Their versions have the form `MAJOR.MINOR.PATCH`:

- A **minor release** (for example, from 1.23.0 to 1.24.0) brings new features and fixes.
- A **patch release** (for example, from 1.24.0 to 1.24.1) brings fixes, for example for a security problem.

Each module is either **stable** or **beta**, and its version tells you which:

- A stable module has a plain version. `langchain4j-core`, `langchain4j`, several LLM provider integrations,
  such as `langchain4j-open-ai` and `langchain4j-anthropic`, and some document loaders and parsers are stable.
- A beta module has the same version with a `-beta` suffix (for example `1.26.0-beta36`).
  The two are released together: `1.26.0-beta36` goes with LangChain4j `1.26.0`.

To keep the versions of all modules in line, import the `langchain4j-bom`, as shown in [Get Started](get-started.md):
it always contains matching versions of all modules, stable and beta.

LangChain4j needs Java 17 or newer.

## Stable, beta and experimental

| | What can change |
|---|---|
| **Stable module** | Its API and behavior stay compatible. Breaking changes are rare: see [Breaking changes](#breaking-changes). |
| **Beta module** (`-beta` version) | Its API and behavior can still change in a future release, also in an incompatible way. |
| **API marked `@Experimental`** (in any module) | Can still change in a future release, also in an incompatible way, even in a stable module. |
| **API marked `@Internal`** | Not part of the public API. Can change or be removed in any release, without notice. Do not use it. |

`@Experimental` and `@Internal` are annotations in the `dev.langchain4j` package. You see them in the source code
and in your IDE, and `@Experimental` also in the [Javadoc](https://docs.langchain4j.dev/apidocs/index.html).

Beta and experimental describe how settled an API is, not its quality: beta modules go through the same reviews and
tests as stable modules.

## Breaking changes

A breaking change is a change that can make your code stop compiling, or make it behave differently,
after an upgrade.

In stable modules, breaking changes are rare. Each one is decided case by case. Most of them fix a security problem
or behavior that is clearly wrong.

Every breaking change is listed, with what to do instead, in the
[release notes](https://github.com/langchain4j/langchain4j/releases) under **Breaking Changes**. When the list is long,
it is in the upgrade notes of the release blog post, and the **Breaking Changes** section links to them. This also
applies to patch releases: a security fix sometimes has to change behavior, for example to reject input that was
accepted before.
Breaking changes to beta modules are listed there too.

Before you upgrade, read the "Breaking Changes" sections of all releases between your version and the new one, and
the upgrade notes that they link to.

## Deprecation

When a stable API is replaced, the old API is deprecated first, not removed at once:

- It is annotated with `@Deprecated`, and its Javadoc names the API to use instead.
- It stays for at least 6 months after the release that deprecated it.
- An API that is going to be removed is annotated with `@Deprecated(forRemoval = true)`, so that your compiler warns
  you about each place where you use it.

Beta modules and experimental APIs can change without being deprecated first.

## How compatibility is checked

- Pull requests are compiled and unit-tested on Java 17 (the version LangChain4j is compiled for), on every newer
  LTS release, and on the latest Java release. The unit tests of the modules that support
  [Jackson 3](tutorials/jackson-3.md) also run with Jackson 3 instead of the default Jackson 2.
- Every night, the integration tests run against real services, such as the APIs of the model providers. Each night
  uses another of the Java versions above, and every other night uses Jackson 3.
- Before each release, the integration tests run on every one of these Java versions.
- Once a week, the unit tests run on an early-access build of the next Java release, to find problems before that
  release comes out.
- Pull requests are also checked with [revapi](https://revapi.org/), a tool that compares the public API of each
  changed module with its latest release. It reports every API that changes in an incompatible way. Such a change
  must be listed, together with the reason for it, in the `revapi.json` file of the module.
  APIs marked `@Internal` are not checked.

## Release cadence

- A new minor version is released about every three weeks.
- The [milestones](https://github.com/langchain4j/langchain4j/milestones?direction=asc&sort=due_date&state=open) show
  the planned dates of the next releases.
- Patch releases come out when they are needed, for example for a security fix.
- The [release notes](https://github.com/langchain4j/langchain4j/releases) list the changes of each release.

The documentation on this site describes the latest release by default. Select "Next (unreleased)" in the version
menu at the top of the page to read the documentation built from the main branch, which can describe features that
are not released yet.

## Older release lines

Security fixes are released in the latest version of LangChain4j. Some older release lines also get patch releases,
mostly with security fixes. Which older lines get a fix depends on the vulnerability.

The [security advisory](https://github.com/langchain4j/langchain4j/security/advisories) of each vulnerability lists
every version that contains the fix. To get all fixes and new features, upgrade to the latest version.

## Reporting a vulnerability

Do not report a security problem in a public issue. Follow
[SECURITY.md](https://github.com/langchain4j/langchain4j/blob/main/SECURITY.md): it says where to send the report,
and also shows the public key that signs the releases.
