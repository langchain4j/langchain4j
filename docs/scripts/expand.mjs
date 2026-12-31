#!/usr/bin/env node
// Expands the documentation page sources in `docs/docs` into plain Markdown in `docs/.generated/next`, which is what
// Docusaurus, the llms plugin and the Markdown copies of the pages read.
//
// - A fenced block with a `snippet="<module>/<File>.java#<region>"` attribute and an empty body is replaced with the
//   code between `// tag::<region>[]` and `// end::<region>[]` in that file. `<module>` is a Maven module under the
//   docs root that `docs/pom.xml` lists (for example `snippets/core`), so the code is compiled by `./mvnw -Pdocs`.
//   The file is searched by name under its `src/main/java` and `src/test/java` folders and must be unique.
// - `{{version <line>}}` is replaced with the version of that line in `docs/release.json`.
// - `{{since [<line>] <version>}}` becomes "Since <version>" when `docs/release.json` shows that version as released,
//   and "Not released yet" otherwise. Without a line, a `-betaN` version means `beta`, any other version `core`.
// - A fenced block with the info string `dependency` lists one artifact per line (`[<group>:]<artifact> [scope=test]`,
//   group `dev.langchain4j` by default) and becomes Maven, Gradle (Groovy) and Gradle (Kotlin) tabs. The version comes
//   from `docs/release.json`: `community` for `langchain4j-community-*`, `spring` for other Spring Boot starters
//   (`*-spring-boot-starter`, `*-spring-boot4-starter`), and
//   `core` or `beta` for the other artifacts, depending on the version property `langchain4j-bom/pom.xml` gives them.
// - A fenced block with the info string `reference` lists one class per line (`OpenAiChatModel`, or the full name when
//   the simple name is ambiguous) and becomes a table of its builder options and, when contract tests cover it, a
//   table of the contract test results (what the tests check, and "Not tested" for the rest). The data comes from `docs/.generated/reference`, which `npm run reference` writes from
//   the Java sources (see `docs/tools/reference-generator`).
// - Absolute links to docs pages (`](/tutorials/...)`, `](https://docs.langchain4j.dev/tutorials/...)`) are
//   rejected: they leave the version the reader is in.
//
// Every problem is reported as `file:line: message`; the exit code is 1 if there is any. Pages with a problem are not
// written, so a running `npm run start` keeps showing their last good version.
//
// Usage: node scripts/expand.mjs (`npm run expand`; `npm run start` also expands again on every change)

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const DOCS_ROOT = path.dirname(path.dirname(fileURLToPath(import.meta.url)));

export const DOCS_PATHS = {
    root: DOCS_ROOT,
    src: path.join(DOCS_ROOT, 'docs'),
    out: path.join(DOCS_ROOT, '.generated', 'next'),
    release: path.join(DOCS_ROOT, 'release.json'),
    bom: path.join(DOCS_ROOT, '..', 'langchain4j-bom', 'pom.xml'),
    reference: path.join(DOCS_ROOT, '.generated', 'reference'),
};

const PAGE_EXTENSIONS = new Set(['.md', '.mdx']);
const RELEASE_LINES = ['core', 'beta', 'community', 'spring'];
const CORE_VERSION = /^\d+\.\d+\.\d+$/;
const BETA_VERSION = /^\d+\.\d+\.\d+-beta\d+$/;
const SNIPPET_SOURCE_FOLDERS = ['src/main/java', 'src/test/java'];
const SNIPPET_FILE = /^[A-Za-z0-9_-]+(\/[A-Za-z0-9_-]+)*\/[A-Za-z0-9_]+\.java$/;

const NON_DOC_ROUTES = ['/apidocs', '/blog', '/img', '/llms.txt', '/llms-full.txt'];
const SITE_PATH = String.raw`((?:https?://docs\.langchain4j\.dev)?/[^\s)"'>]*)`;
const LINKS = [
    new RegExp(String.raw`\]\(\s*<?${SITE_PATH}`, 'g'),
    new RegExp(String.raw`^\s{0,3}\[[^\]]+\]:\s*<?${SITE_PATH}`, 'g'),
    new RegExp(String.raw`\b(?:href|to)=["']${SITE_PATH}`, 'g'),
];
const INLINE_CODE = /(`+)[^`]*?\1/g;

const FENCE_OPEN = /^(\s*)(`{3,}|~{3,})(.*)$/;
const SNIPPET_ATTRIBUTE = /\bsnippet="([^"]*)"/;
const TOKEN = /\{\{\s*(since|version)\s+([^}\s][^}]*)\}\}/g;
const TOKEN_START = /\{\{\s*(since|version)\s+[^}\s]/;
const TAG = /^\s*\/\/\s*(tag|end)::([A-Za-z0-9_.-]+)\[\]\s*$/;
const DEFAULT_GROUP = 'dev.langchain4j';
const SPRING_BOOT_STARTER = /-spring-boot\d*-starter$/;
const COORDINATE = /^(?:([A-Za-z0-9_.-]+):)?([A-Za-z0-9_.-]+)$/;
const CLASS_NAME = /^[A-Za-z_$][\w$]*(\.[A-Za-z_$][\w$]*)*$/;
const ARTIFACT_ID = /^[A-Za-z0-9][A-Za-z0-9._-]*$/;
const DEFAULT_LEGEND = 'An empty *Default* means that there is no single fixed default: the option may have none, or one '
    + 'that depends on other settings or on the provider. See the description.';
const CAPABILITY_VALUES = { true: '✅ Yes', false: '❌ No', varies: 'Varies by model or configuration', 'not-tested': 'Not tested' };
const CAPABILITY_LEGEND = 'These results come from the integration tests of LangChain4j and apply to the models and '
    + 'configurations that these tests use. *Not tested* means that no active contract test checks it.';
/** Labels for the capabilities whose method name alone reads wrong. Others are made from the name. */
const CAPABILITY_LABELS = {
    supportsDefaultRequestParameters: 'Default request parameters set on the builder',
    supportsModelNameParameter: 'Model name per request',
    supportsMaxOutputTokensParameter: 'Max output tokens per request',
    supportsStopSequencesParameter: 'Stop sequences per request',
    supportsToolChoiceRequired: 'Tool choice `REQUIRED`',
    supportsToolChoiceRequiredWithSingleTool: 'Tool choice `REQUIRED` with one specific tool',
    supportsToolChoiceRequiredWithMultipleTools: 'Tool choice `REQUIRED` with several tools',
    supportsJsonResponseFormat: 'JSON mode without a schema',
    supportsJsonResponseFormatWithSchema: 'JSON response format with a schema',
    supportsJsonResponseFormatWithRawSchema: 'JSON response format with a raw JSON schema',
    supportsToolsAndJsonResponseFormatWithSchema: 'Tools together with a JSON schema',
    supportsSingleImageInputAsBase64EncodedString: 'One image as a Base64 string',
    supportsMultipleImageInputsAsBase64EncodedStrings: 'Several images as Base64 strings',
    supportsSingleImageInputAsPublicURL: 'One image as a public URL',
    supportsMultipleImageInputsAsPublicURLs: 'Several images as public URLs',
    supportsChatAsync: 'Asynchronous chat (`chatAsync`)',
    supportsStreamingCancellation: 'Streaming cancellation (handler API)',
    supportsInputTypeParameter: 'Input type (query or document) per request',
    supportsDimensionsParameter: 'Embedding dimensions per request',
    supportsInterleavedInput: 'Text and images in one embedding',
    supportsContains: 'Metadata `contains` filter',
    supportsRemoveAllByFilter: 'Remove all by filter',
    supportsAsync: 'Asynchronous decisions',
    supportsModelNames: 'Model name per request',
    rejectsUnknownModelNames: 'Rejects unknown model names',
};
const BOM_LINES = { '${langchain4j.stable.version}': 'core', '${langchain4j.beta.version}': 'beta' };
const TABS_IMPORTS = [
    { name: 'Tabs', pattern: /^import\s+Tabs\s+from\s+['"]@theme\/Tabs['"]/m, line: "import Tabs from '@theme/Tabs';" },
    { name: 'TabItem', pattern: /^import\s+TabItem\s+from\s+['"]@theme\/TabItem['"]/m, line: "import TabItem from '@theme/TabItem';" },
];

/**
 * Expands one page. Returns the expanded text and the problems found (`<pagePath>:<line>: <message>`).
 * `context` holds `pagePath` (used in messages), `root` (the docs root), `release` (the parsed release record),
 * `modules` (the Maven module folders that may hold snippets, relative to `root`), `bom` (the path of
 * `langchain4j-bom/pom.xml`, read only when the page has a dependency block), `reference` (the folder of the reference
 * data, read only when the page has a reference block) and an optional `cache`.
 */
export function expandPage(text, { pagePath, root, release, modules, bom, reference, cache = new Map() }) {
    const problems = [];
    const report = (lineIndex, message) => problems.push(`${pagePath}:${lineIndex + 1}: ${message}`);
    // Each line keeps its own line ending; pasted code lines take the ending of the line that opens their block.
    const parts = text.split(/(\r?\n)/);
    const lines = parts.filter((_, index) => index % 2 === 0);
    const endings = parts.filter((_, index) => index % 2 === 1);
    const output = [];
    const emit = (line, lineIndex) => output.push(line + (endings[lineIndex] ?? ''));
    const prose = (line, lineIndex) => {
        checkLinks(line, lineIndex, report);
        return replaceTokens(line, lineIndex, release, report);
    };
    let hasDependencies = false;

    for (let i = 0; i < lines.length; i++) {
        const open = FENCE_OPEN.exec(lines[i]);
        if (!open) {
            emit(prose(lines[i], i), i);
            continue;
        }
        const [, indent, fence, info] = open;
        const closeIndex = findClosingFence(lines, i + 1, fence);
        if (closeIndex === -1) {
            report(i, 'code block is not closed');
            lines.slice(i).forEach((line, offset) => emit(line, i + offset));
            break;
        }
        if (info.trim() === 'dependency') {
            hasDependencies = true;
            const dependencies = readDependencies(lines, i, closeIndex, { release, bom, cache }, report);
            const tabLines = dependencyTabs(dependencies ?? [], fence);
            tabLines.forEach((tabLine, index) => emit(tabLine === '' ? '' : indent + tabLine, index === tabLines.length - 1 ? closeIndex : i));
            i = closeIndex;
            continue;
        }
        if (info.trim() === 'reference') {
            const tableLines = referenceTables(lines, i, closeIndex, { release, reference, cache }, report);
            if (tableLines.length > 0 && (lines[closeIndex + 1] ?? '').trim() !== '') {
                tableLines.push(''); // without it, Markdown reads the next line as a row of the table
            }
            tableLines.forEach((tableLine, index) => emit(tableLine === '' ? '' : indent + tableLine, index === tableLines.length - 1 ? closeIndex : i));
            i = closeIndex;
            continue;
        }
        const snippet = SNIPPET_ATTRIBUTE.exec(info);
        if (!snippet) {
            for (let j = i; j < closeIndex; j++) {
                emit(replaceTokens(lines[j], j, release, report), j);
            }
            emit(lines[closeIndex], closeIndex);
            i = closeIndex;
            continue;
        }
        if (lines.slice(i + 1, closeIndex).some(bodyLine => bodyLine.trim() !== '')) {
            report(i, `a snippet block must be empty: its code comes from ${snippet[1]}`);
        }
        const code = readSnippet(snippet[1], { root, modules, cache }, message => report(i, message));
        const newInfo = replaceTokens(info.replace(SNIPPET_ATTRIBUTE, ''), i, release, report).replace(/\s+/g, ' ').trimEnd();
        emit(`${indent}${fence}${newInfo}`, i);
        for (const codeLine of code ?? []) {
            emit(codeLine === '' ? '' : indent + codeLine, i);
        }
        emit(`${indent}${fence}`, closeIndex);
        i = closeIndex;
    }
    if (hasDependencies) {
        addTabsImports(output, lines, endings, text);
    }
    return { text: output.join(''), problems };
}

/** Reads the artifacts of the dependency block between `openIndex` and `closeIndex`, with the version of each. */
function readDependencies(lines, openIndex, closeIndex, { release, bom, cache }, report) {
    const dependencies = [];
    let valid = true;
    for (let j = openIndex + 1; j < closeIndex; j++) {
        if (lines[j].trim() === '') {
            continue;
        }
        const [coordinate, ...options] = lines[j].trim().split(/\s+/);
        const match = COORDINATE.exec(coordinate);
        if (!match) {
            report(j, `dependency "${coordinate}": expected [<group>:]<artifact>, for example langchain4j-open-ai`);
            valid = false;
            continue;
        }
        const [, group = DEFAULT_GROUP, artifact] = match;
        let scope;
        for (const option of options) {
            if (option === 'scope=test' && scope === undefined) {
                scope = 'test';
            } else {
                report(j, `dependency ${artifact}: unknown option "${option}" (the only option is scope=test)`);
                valid = false;
            }
        }
        if (dependencies.some(dependency => dependency.group === group && dependency.artifact === artifact)) {
            report(j, `dependency ${artifact} is listed twice`);
            valid = false;
            continue;
        }
        const releaseLine = group === DEFAULT_GROUP ? releaseLineOf(artifact, bom, cache, message => report(j, message)) : undefined;
        if (releaseLine === undefined) {
            if (group !== DEFAULT_GROUP) {
                report(j, `dependency ${group}:${artifact}: only ${DEFAULT_GROUP} artifacts have a version in release.json`);
            }
            valid = false;
            continue;
        }
        dependencies.push({ group, artifact, scope, version: release.versions[releaseLine] });
    }
    if (dependencies.length === 0 && valid) {
        report(openIndex, 'a dependency block needs at least one artifact, for example langchain4j-open-ai');
    }
    return valid ? dependencies : undefined;
}

function releaseLineOf(artifact, bom, cache, report) {
    if (artifact.startsWith('langchain4j-community-')) {
        return 'community';
    }
    if (SPRING_BOOT_STARTER.test(artifact)) {
        return 'spring';
    }
    const bomLines = bomReleaseLines(bom, cache);
    if (bomLines instanceof Error) {
        report(`dependency ${artifact}: cannot read the BOM (${bomLines.message})`);
        return undefined;
    }
    if (!bomLines.has(artifact)) {
        report(`dependency ${artifact}: not in langchain4j-bom/pom.xml, and not a community artifact or a Spring Boot starter`);
        return undefined;
    }
    return bomLines.get(artifact);
}

/** Maps each dev.langchain4j artifact of the BOM to its release line. Returns an Error when the BOM cannot be read. */
function bomReleaseLines(bom, cache) {
    const key = `bom:${bom}`;
    if (!cache.has(key)) {
        try {
            const xml = fs.readFileSync(bom, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
            const lines = new Map();
            for (const [, dependency] of xml.matchAll(/<dependency>([\s\S]*?)<\/dependency>/g)) {
                const value = element => new RegExp(`<${element}>\\s*([^<]*?)\\s*</${element}>`).exec(dependency)?.[1];
                const releaseLine = BOM_LINES[value('version')];
                if (value('groupId') === DEFAULT_GROUP && releaseLine) {
                    lines.set(value('artifactId'), releaseLine);
                }
            }
            cache.set(key, lines);
        } catch (error) {
            cache.set(key, error);
        }
    }
    return cache.get(key);
}

/** The Markdown and MDX lines of the build tool tabs, without indentation. */
function dependencyTabs(dependencies, fence) {
    const gradle = dependency => `${dependency.scope === 'test' ? 'testImplementation' : 'implementation'}`;
    const coordinates = dependency => `${dependency.group}:${dependency.artifact}:${dependency.version}`;
    const tab = (value, label, language, code) => [
        `<TabItem value="${value}" label="${label}"${value === 'maven' ? ' default' : ''}>`,
        '',
        `${fence}${language}`,
        ...code,
        fence,
        '',
        '</TabItem>',
    ];
    return [
        '<Tabs groupId="build-tool">',
        ...tab('maven', 'Maven', 'xml', dependencies.flatMap(dependency => [
            '<dependency>',
            `    <groupId>${dependency.group}</groupId>`,
            `    <artifactId>${dependency.artifact}</artifactId>`,
            `    <version>${dependency.version}</version>`,
            ...(dependency.scope ? [`    <scope>${dependency.scope}</scope>`] : []),
            '</dependency>',
        ])),
        ...tab('gradleGroovy', 'Gradle (Groovy)', 'groovy', dependencies.map(dependency => `${gradle(dependency)} '${coordinates(dependency)}'`)),
        ...tab('gradleKotlin', 'Gradle (Kotlin)', 'kotlin', dependencies.map(dependency => `${gradle(dependency)}("${coordinates(dependency)}")`)),
        '</Tabs>',
    ];
}

/**
 * Renders the reference block between `openIndex` and `closeIndex`: for each class, a table of its builder options and,
 * when contract tests cover it, a table of its contract test results.
 */
function referenceTables(lines, openIndex, closeIndex, { release, reference, cache }, report) {
    const names = [];
    for (let j = openIndex + 1; j < closeIndex; j++) {
        const name = lines[j].trim();
        if (name === '') {
            continue;
        }
        if (!CLASS_NAME.test(name)) {
            report(j, `reference "${name}": expected a class name, for example OpenAiChatModel`);
        } else if (names.some(entry => entry.name === name)) {
            report(j, `reference ${name} is listed twice`);
        } else {
            names.push({ name, lineIndex: j });
        }
    }
    if (names.length === 0) {
        report(openIndex, 'a reference block needs at least one class, for example OpenAiChatModel');
        return [];
    }
    const data = readReference(reference, cache);
    if (data.problem) {
        report(openIndex, data.problem);
        return [];
    }
    const output = [];
    for (const { name, lineIndex } of names) {
        const classReport = message => report(lineIndex, `reference ${name}: ${message}`);
        const type = findClass(name, data, reference, cache, classReport);
        if (type) {
            let tables;
            try {
                tables = classTables(type, release);
            } catch (error) {
                classReport(`the reference data of ${type.module.artifactId}.json cannot be read (${error.message}); `
                    + 'run `npm run reference` again');
                continue;
            }
            output.push(...(output.length > 0 ? [''] : []), ...tables);
        }
    }
    return output;
}

function readReference(reference, cache) {
    if (!cache.has('reference:index')) {
        const indexFile = path.join(reference ?? '', 'index.json');
        let data;
        try {
            const index = JSON.parse(fs.readFileSync(indexFile, 'utf8'));
            data = isObject(index?.classes) && isObject(index?.simpleNames)
                ? { index }
                : { problem: `${indexFile} has no "classes" and "simpleNames" objects; run \`npm run reference\` again` };
        } catch (error) {
            data = { problem: `cannot read the reference data (${error.code === 'ENOENT' ? `${indexFile} does not exist` : error.message}); `
                + 'run `npm run reference` first (it needs Java 17 or later)' };
        }
        cache.set('reference:index', data);
    }
    return cache.get('reference:index');
}

function findClass(name, { index }, reference, cache, report) {
    const qualifiedNames = name.includes('.')
        ? (Object.hasOwn(index.classes, name) ? [name] : [])
        : (Object.hasOwn(index.simpleNames, name) && Array.isArray(index.simpleNames[name]) ? index.simpleNames[name] : []);
    if (qualifiedNames.length === 0) {
        report('not in the reference data, which has the public classes that implement an integration interface '
            + '(ChatModel, EmbeddingStore, ...) and have a static builder() or ...Builder() method');
        return undefined;
    }
    if (qualifiedNames.length > 1) {
        report(`ambiguous, use the full name: ${qualifiedNames.join(' or ')}`);
        return undefined;
    }
    const artifact = index.classes[qualifiedNames[0]];
    if (typeof artifact !== 'string' || !ARTIFACT_ID.test(artifact)) {
        report(`index.json gives no valid artifact for ${qualifiedNames[0]}; run \`npm run reference\` again`);
        return undefined;
    }
    const key = `reference:${artifact}`;
    if (!cache.has(key)) {
        cache.set(key, readArtifact(path.join(reference, `${artifact}.json`)));
    }
    const module = cache.get(key);
    if (module.problem) {
        report(module.problem);
        return undefined;
    }
    const type = module.classes.find(entry => entry?.qualifiedName === qualifiedNames[0]);
    if (!type) {
        report(`${artifact}.json does not have ${qualifiedNames[0]}, which index.json lists; run \`npm run reference\` again`);
        return undefined;
    }
    return { ...type, module };
}

function readArtifact(file) {
    try {
        const module = JSON.parse(fs.readFileSync(file, 'utf8'));
        return Array.isArray(module?.classes)
            ? module
            : { problem: `${file} has no "classes" list; run \`npm run reference\` again` };
    } catch (error) {
        return { problem: `cannot read ${error.code === 'ENOENT' ? `${file}: it does not exist` : `${file}: ${error.message}`}; `
            + 'run `npm run reference` again' };
    }
}

function isObject(value) {
    return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function classTables(type, release) {
    const status = [`\`${type.module.artifactId}\``, type.module.stability];
    if (type.experimental) {
        status.push('experimental');
    }
    if (type.deprecated) {
        status.push('deprecated');
    }
    if (type.since) {
        status.push(sinceText(type.since, type.module, release));
    }
    const builders = type.builders ?? [];
    const output = builders.flatMap((builder, i) => [
        ...(i > 0 ? [''] : []),
        builders.length === 1
            ? `**\`${type.name}\` builder options** (${status.join(', ')})`
            : `**\`${type.name}.${builder.factory}\` options** (${status.join(', ')})`,
        '',
        '| Option | Type | Default | Description |',
        '| --- | --- | --- | --- |',
        ...builder.options.map(option => `| ${code(option.name)} | ${optionTypes(option)} | ${optionDefault(option)} | ${optionDescription(option, type.module, release)} |`),
    ]);
    if (builders.some(builder => builder.options.some(option => !hasDefault(option)))) {
        output.push('', DEFAULT_LEGEND);
    }
    if (type.capabilities && Object.keys(type.capabilities.values).length > 0) {
        const notes = type.capabilities.notes ?? {};
        output.push(
            '',
            `**\`${type.name}\` contract test results (tested models)** (from the contract tests ${type.capabilities.tests.map(test => `\`${test}\``).join(', ')})`,
            '',
            '| Capability | Result |',
            '| --- | --- |',
            ...Object.entries(type.capabilities.values)
                .map(([name, value]) => [capabilityLabel(name), `${CAPABILITY_VALUES[value]}${notes[name] ? `: ${escapeMarkdown(notes[name])}` : ''}`])
                .sort(([a], [b]) => a.localeCompare(b, 'en'))
                .map(([label, result]) => `| ${label} | ${result} |`),
            '',
            CAPABILITY_LEGEND,
        );
    }
    return output;
}

function optionTypes(option) {
    const several = option.signatures.length > 1;
    return [...new Set(option.signatures.map(signature => signatureTypes(signature, several)))].join(' or ');
}

/** The parameter types of one overload: `String`, (`Boolean`, `String`) when there are several, or "no parameter". */
function signatureTypes({ parameters }, inParentheses = true) {
    const types = parameters.map(code).join(', ');
    return parameters.length === 0 ? 'no parameter' : inParentheses && parameters.length > 1 ? `(${types})` : types;
}

function hasDefault(option) {
    return option.default !== null && option.default !== undefined;
}

/** The default as Java code: `"text"`, `3`, `false`, or an expression such as `Duration.ofSeconds(60)`. */
function optionDefault(option) {
    if (!hasDefault(option)) {
        return '';
    }
    return code(option.defaultExpression === true ? String(option.default) : JSON.stringify(option.default));
}

/**
 * The description of an option. A status that all overloads share (deprecated, experimental, since) is said once; a
 * status of only some overloads names them, as in "*Experimental* for (`Boolean`, `String`)."
 */
function optionDescription(option, module, release) {
    const signatures = option.signatures;
    const several = signatures.length > 1;
    const forSignature = signature => (several ? ` for ${signatureTypes(signature)}` : '');
    const parts = [];
    const deprecated = signatures.filter(signature => signature.deprecated);
    if (deprecated.length === signatures.length) {
        parts.push('**Deprecated.**', ...new Set(deprecated.map(signature => signature.deprecatedText).filter(Boolean).map(escapeMarkdown)));
    } else {
        deprecated.forEach(signature => parts.push(`**Deprecated**${forSignature(signature)}${signature.deprecatedText ? `: ${escapeMarkdown(signature.deprecatedText)}` : '.'}`));
    }
    const experimental = signatures.filter(signature => signature.experimental);
    if (experimental.length === signatures.length) {
        parts.push('*Experimental.*');
    } else {
        experimental.forEach(signature => parts.push(`*Experimental*${forSignature(signature)}.`));
    }
    parts.push(...new Set(signatures.map(signature => signature.description).filter(Boolean).map(escapeMarkdown)));
    const since = new Set(signatures.map(signature => signature.since));
    if (since.size === 1 && signatures[0].since) {
        parts.push(sinceText(signatures[0].since, module, release) + '.');
    } else {
        signatures.filter(signature => signature.since)
            .forEach(signature => parts.push(`${sinceText(signature.since, module, release)}${forSignature(signature)}.`));
    }
    return parts.join(' ');
}

/** Like `{{since ...}}`: "Since X" when X is released, "Not released yet" otherwise. Any other text is shown as it is. */
function sinceText(version, module, release) {
    const released = CORE_VERSION.test(version) ? release.versions.core : BETA_VERSION.test(version) ? release.versions[module.releaseLine] : undefined;
    if (released === undefined || isBeta(version) !== isBeta(released)) {
        return `Since ${escapeMarkdown(version)}`;
    }
    return compareVersions(version, released) <= 0 ? `Since ${version}` : 'Not released yet';
}

/** A label from `CAPABILITY_LABELS`, or from the name: `supportsImageInput` becomes "Image input". */
function capabilityLabel(name) {
    if (Object.hasOwn(CAPABILITY_LABELS, name)) {
        return CAPABILITY_LABELS[name];
    }
    const words = name.replace(/^supports/, '')
        .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
        .replace(/([A-Z]+)([A-Z][a-z]{2,})/g, '$1 $2')
        .split(' ')
        .map(word => (/^[A-Z]{2,}s?$/.test(word) ? word : word === 'Json' ? 'JSON' : word.toLowerCase()));
    const label = words.join(' ');
    return label.charAt(0).toUpperCase() + label.slice(1);
}

/** Escapes text so that Markdown and MDX show it as it is, also inside a table cell. */
function escapeMarkdown(text) {
    return text.replaceAll('&', '&amp;').replace(/[\\`*_[\]{}|#]/g, character => `\\${character}`).replaceAll('<', '&lt;').replaceAll('>', '&gt;');
}

/** Inline code that shows `text` as it is, also inside a table cell. */
function code(text) {
    const longestRun = Math.max(0, ...[...text.matchAll(/`+/g)].map(run => run[0].length));
    const fence = '`'.repeat(longestRun + 1);
    const padding = longestRun > 0 ? ' ' : '';
    return `${fence}${padding}${text.replaceAll('|', '\\|')}${padding}${fence}`;
}

/** Adds the imports of the tab components after the front matter, unless the page already has them. */
function addTabsImports(output, lines, endings, text) {
    const missing = TABS_IMPORTS.filter(entry => !entry.pattern.test(text));
    if (missing.length === 0) {
        return;
    }
    const newline = endings[0] ?? '\n';
    const frontMatterEnd = lines[0].trimEnd() === '---' ? lines.findIndex((line, index) => index > 0 && line.trimEnd() === '---') : -1;
    output.splice(frontMatterEnd + 1, 0, ...missing.map(entry => entry.line + newline), newline);
}

function findClosingFence(lines, start, fence) {
    const closing = new RegExp(`^\\s*${fence[0] === '`' ? '`' : '~'}{${fence.length},}\\s*$`);
    for (let j = start; j < lines.length; j++) {
        if (closing.test(lines[j])) {
            return j;
        }
    }
    return -1;
}

function checkLinks(line, lineIndex, report) {
    const withoutCode = line.replace(INLINE_CODE, '');
    for (const pattern of LINKS) {
        for (const match of withoutCode.matchAll(pattern)) {
            if (isDocRoute(match[1])) {
                report(lineIndex, `absolute link ${match[1]}: link to the page file with a relative path instead (for example ../tutorials/ai-services.md)`);
            }
        }
    }
}

function isDocRoute(target) {
    const route = (target.startsWith('http') ? target.slice(target.indexOf('/', 'https://'.length)) : target).split(/[?#]/)[0];
    if (route === '/' || route === '') {
        return false;
    }
    return !NON_DOC_ROUTES.some(nonDoc => route === nonDoc || route.startsWith(nonDoc + '/'));
}

function replaceTokens(line, lineIndex, release, report) {
    if (TOKEN_START.test(line.replace(TOKEN, ''))) {
        report(lineIndex, 'a {{since ...}} or {{version ...}} marker is not closed with }}');
    }
    return line.replace(TOKEN, (token, kind, rawArgument) => {
        const argument = rawArgument.trim();
        if (kind === 'version') {
            if (!RELEASE_LINES.includes(argument)) {
                report(lineIndex, `${token}: unknown release line "${argument}" (known: ${RELEASE_LINES.join(', ')})`);
                return token;
            }
            return release.versions[argument];
        }
        const parts = argument.split(/\s+/);
        const [releaseLine, version] = parts.length === 2 ? parts : [isBeta(parts[0]) ? 'beta' : 'core', parts[0]];
        if (parts.length > 2 || !RELEASE_LINES.includes(releaseLine) || !isVersion(version)) {
            report(lineIndex, `${token}: expected {{since <version>}} or {{since <line> <version>}}, `
                + `with a line from ${RELEASE_LINES.join(', ')} (for example {{since community 1.26.0-beta36}})`);
            return token;
        }
        const released = release.versions[releaseLine];
        if (isBeta(version) !== isBeta(released)) {
            report(lineIndex, `${token}: ${version} does not belong to the ${releaseLine} line (${released}); `
                + `name the line, for example {{since community ${version}}}`);
            return token;
        }
        return compareVersions(version, released) <= 0 ? `Since ${version}` : 'Not released yet';
    });
}

const isBeta = version => /-beta\d+$/.test(version);
const isVersion = version => CORE_VERSION.test(version) || BETA_VERSION.test(version);

export function compareVersions(a, b) {
    const parse = version => version.split(/[.-]/).map(part => Number(part.replace('beta', '')));
    const [left, right] = [parse(a), parse(b)];
    for (let i = 0; i < Math.max(left.length, right.length); i++) {
        const difference = (left[i] ?? 0) - (right[i] ?? 0);
        if (difference !== 0) {
            return Math.sign(difference);
        }
    }
    return 0;
}

/** Returns the problems of a release record: `core` needs an `X.Y.Z` version, the other lines an `X.Y.Z-betaN` one. */
export function checkRelease(release, releasePath) {
    if (typeof release?.versions !== 'object' || release.versions === null) {
        return [`${releasePath}: expected {"versions": {"core": "X.Y.Z", "beta": "X.Y.Z-betaN", ...}}`];
    }
    return RELEASE_LINES.flatMap(line => {
        const version = release.versions[line];
        const format = line === 'core' ? CORE_VERSION : BETA_VERSION;
        return typeof version === 'string' && format.test(version)
            ? []
            : [`${releasePath}: versions.${line} is ${JSON.stringify(version)}, expected ${line === 'core' ? 'X.Y.Z' : 'X.Y.Z-betaN'}`];
    });
}

/** Returns the folders (relative to `root`, with `/`) of the Maven modules that `root/pom.xml` lists, nested ones too. */
export function snippetModules(root) {
    const modules = new Set();
    const collect = folder => {
        const pom = path.join(root, folder, 'pom.xml');
        if (!fs.existsSync(pom)) {
            return;
        }
        const xml = fs.readFileSync(pom, 'utf8').replace(/<!--[\s\S]*?-->/g, '');
        for (const [, module] of xml.matchAll(/<module>\s*([^<\s]+)\s*<\/module>/g)) {
            const moduleFolder = path.posix.normalize(path.posix.join(folder, module));
            if (!moduleFolder.startsWith('..') && !modules.has(moduleFolder)) {
                modules.add(moduleFolder);
                collect(moduleFolder);
            }
        }
    };
    collect('.');
    return modules;
}

function readSnippet(reference, { root, modules, cache }, report) {
    const [filePath, region, extra] = reference.split('#');
    if (extra !== undefined || !region || !SNIPPET_FILE.test(filePath)) {
        report(`snippet="${reference}": expected <module>/<File>.java#<region>, for example snippets/core/FirstCall.java#call`);
        return undefined;
    }
    const moduleFolder = path.posix.dirname(filePath);
    if (!modules.has(moduleFolder)) {
        report(`snippet="${reference}": ${moduleFolder} is not a Maven module listed in docs/pom.xml, so its code would not be compiled`);
        return undefined;
    }
    const fileName = path.posix.basename(filePath);
    const matches = moduleFiles(root, moduleFolder, cache, report).filter(file => path.basename(file) === fileName);
    if (matches.length !== 1) {
        report(`snippet="${reference}": ${matches.length === 0 ? 'no' : matches.length} file(s) named ${fileName} under `
            + `${SNIPPET_SOURCE_FOLDERS.map(folder => `${moduleFolder}/${folder}`).join(' or ')}`
            + (matches.length > 1 ? ` (${matches.map(match => toPosix(path.relative(root, match))).join(', ')})` : ''));
        return undefined;
    }
    if (!cache.has(matches[0])) {
        cache.set(matches[0], fs.readFileSync(matches[0], 'utf8').split(/\r?\n/));
    }
    const code = extractRegion(cache.get(matches[0]), region, reference, report);
    if (code === undefined) {
        return undefined;
    }
    if (code.every(codeLine => codeLine.trim() === '')) {
        report(`snippet="${reference}": the region is empty`);
        return undefined;
    }
    return dedent(code);
}

function moduleFiles(root, moduleFolder, cache, report) {
    const key = `module:${moduleFolder}`;
    if (!cache.has(key)) {
        const files = [];
        for (const sourceFolder of SNIPPET_SOURCE_FOLDERS) {
            const folder = path.join(root, moduleFolder, sourceFolder);
            if (fs.existsSync(folder)) {
                walk(folder, file => files.push(file), (entryPath, message) => report(`${toPosix(path.relative(root, entryPath))}: ${message}`));
            }
        }
        cache.set(key, files);
    }
    return cache.get(key);
}

function extractRegion(source, region, reference, report) {
    let start = -1;
    let end = -1;
    source.forEach((line, index) => {
        const tag = TAG.exec(line);
        if (!tag || tag[2] !== region) {
            return;
        }
        if (tag[1] === 'tag') {
            if (start !== -1) {
                report(`snippet="${reference}": tag::${region}[] appears twice`);
            }
            start = index;
        } else {
            if (end !== -1) {
                report(`snippet="${reference}": end::${region}[] appears twice`);
            }
            end = index;
        }
    });
    if (start === -1 || end === -1 || end < start) {
        report(`snippet="${reference}": region ${region} needs // tag::${region}[] followed by // end::${region}[]`);
        return undefined;
    }
    return source.slice(start + 1, end).filter(line => !TAG.test(line));
}

function dedent(code) {
    const indents = code.filter(line => line.trim() !== '').map(line => /^\s*/.exec(line)[0].length);
    const common = Math.min(...indents);
    return code.map(line => (line.trim() === '' ? '' : line.slice(common)));
}

/** Calls `onFile` for every regular file under `folder`. Symbolic links and other special files are reported. */
function walk(folder, onFile, onProblem) {
    for (const entry of fs.readdirSync(folder, { withFileTypes: true })) {
        const entryPath = path.join(folder, entry.name);
        if (entry.isDirectory()) {
            walk(entryPath, onFile, onProblem);
        } else if (entry.isFile()) {
            onFile(entryPath);
        } else {
            onProblem(entryPath, entry.isSymbolicLink() ? 'symbolic links are not supported' : 'not a regular file');
        }
    }
}

const toPosix = file => file.split(path.sep).join('/');
const isInside = (folder, parent) => {
    const relative = path.relative(parent, folder);
    return relative === '' || (!relative.startsWith('..') && !path.isAbsolute(relative));
};

/**
 * Expands every page under `src` into `out` and copies the other files. Only files whose content changed are written,
 * and files that are no longer in `src` are deleted. A page with a problem keeps its previous output.
 * Returns the problems found; when the release record has problems, nothing is written.
 */
export function expandTree({
    root,
    src,
    out,
    release,
    releasePath = 'release.json',
    bom = path.join(root, '..', 'langchain4j-bom', 'pom.xml'),
    reference = path.join(root, '.generated', 'reference'),
}) {
    [root, src, out] = [root, src, out].map(folder => path.resolve(folder));
    if (isInside(out, src) || isInside(src, out) || isInside(root, out) || !isInside(out, root)) {
        throw new Error(`refusing to write into ${out}: the output folder must be outside ${src} and inside ${root}, not ${root} itself`);
    }
    const releaseProblems = checkRelease(release, releasePath);
    if (releaseProblems.length > 0) {
        return releaseProblems;
    }
    const context = { root, release, modules: snippetModules(root), bom, reference, cache: new Map() };
    const problems = [];
    const wanted = new Map();
    const kept = new Set();
    walk(src, sourceFile => {
        const relative = path.relative(src, sourceFile);
        if (!PAGE_EXTENSIONS.has(path.extname(sourceFile))) {
            wanted.set(relative, fs.readFileSync(sourceFile));
            return;
        }
        const pagePath = toPosix(path.relative(root, sourceFile));
        const page = expandPage(fs.readFileSync(sourceFile, 'utf8'), { ...context, pagePath });
        if (page.problems.length > 0) {
            problems.push(...page.problems);
            kept.add(relative);
        } else {
            wanted.set(relative, Buffer.from(page.text, 'utf8'));
        }
    }, (entryPath, message) => problems.push(`${toPosix(path.relative(root, entryPath))}: ${message}`));
    syncFolder(out, wanted, kept);
    return problems;
}

function syncFolder(out, wanted, kept) {
    for (const [relative, content] of wanted) {
        const target = path.join(out, relative);
        if (!fs.existsSync(target) || !fs.readFileSync(target).equals(content)) {
            fs.mkdirSync(path.dirname(target), { recursive: true });
            fs.writeFileSync(target, content);
        }
    }
    if (!fs.existsSync(out)) {
        fs.mkdirSync(out, { recursive: true });
        return;
    }
    const removeStale = folder => {
        for (const entry of fs.readdirSync(folder, { withFileTypes: true })) {
            const entryPath = path.join(folder, entry.name);
            const relative = path.relative(out, entryPath);
            if (entry.isDirectory()) {
                removeStale(entryPath);
                if (fs.readdirSync(entryPath).length === 0) {
                    fs.rmdirSync(entryPath);
                }
            } else if (!wanted.has(relative) && !kept.has(relative)) {
                fs.rmSync(entryPath);
            }
        }
    };
    removeStale(out);
}

function readRelease(releaseFile) {
    try {
        return { release: JSON.parse(fs.readFileSync(releaseFile, 'utf8')) };
    } catch (error) {
        return { problem: `${path.basename(releaseFile)}: ${error.message}` };
    }
}

/** Expands the docs once, reading the release record again, and prints the result. Returns true without problems. */
export function expandDocs(paths = DOCS_PATHS) {
    const { release, problem } = readRelease(paths.release);
    const problems = problem ? [problem] : expandTree({ ...paths, release, releasePath: toPosix(path.relative(paths.root, paths.release)) });
    if (problems.length > 0) {
        console.error(problems.join('\n'));
        console.error(`${problems.length} problem(s) found`);
        return false;
    }
    console.log(`Expanded ${toPosix(path.relative(paths.root, paths.src))} into ${toPosix(path.relative(paths.root, paths.out))}`);
    return true;
}

/** Expands the docs again whenever a page, a snippet module or the release record changes. Returns a function that stops it. */
export function watchDocs(paths = DOCS_PATHS) {
    let timer;
    const rerun = () => {
        clearTimeout(timer);
        timer = setTimeout(() => expandDocs(paths), 200);
    };
    const watched = [paths.src, paths.release, paths.bom, paths.reference, ...[...snippetModules(paths.root)].map(module => path.join(paths.root, module))];
    const watchers = watched.filter(target => fs.existsSync(target)).map(target => {
        const watcher = fs.watch(target, { recursive: fs.statSync(target).isDirectory() }, rerun);
        watcher.on('error', error => console.error(`Stopped watching ${target}: ${error.message}`));
        return watcher;
    });
    return () => {
        clearTimeout(timer);
        watchers.forEach(watcher => watcher.close());
    };
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) {
    process.exitCode = expandDocs() ? 0 : 1;
}
