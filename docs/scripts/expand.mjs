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
const BOM_LINES = { '${langchain4j.stable.version}': 'core', '${langchain4j.beta.version}': 'beta' };
const TABS_IMPORTS = [
    { name: 'Tabs', pattern: /^import\s+Tabs\s+from\s+['"]@theme\/Tabs['"]/m, line: "import Tabs from '@theme/Tabs';" },
    { name: 'TabItem', pattern: /^import\s+TabItem\s+from\s+['"]@theme\/TabItem['"]/m, line: "import TabItem from '@theme/TabItem';" },
];

/**
 * Expands one page. Returns the expanded text and the problems found (`<pagePath>:<line>: <message>`).
 * `context` holds `pagePath` (used in messages), `root` (the docs root), `release` (the parsed release record),
 * `modules` (the Maven module folders that may hold snippets, relative to `root`), `bom` (the path of
 * `langchain4j-bom/pom.xml`, read only when the page has a dependency block) and an optional `cache`.
 */
export function expandPage(text, { pagePath, root, release, modules, bom, cache = new Map() }) {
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
export function expandTree({ root, src, out, release, releasePath = 'release.json', bom = path.join(root, '..', 'langchain4j-bom', 'pom.xml') }) {
    [root, src, out] = [root, src, out].map(folder => path.resolve(folder));
    if (isInside(out, src) || isInside(src, out) || isInside(root, out) || !isInside(out, root)) {
        throw new Error(`refusing to write into ${out}: the output folder must be outside ${src} and inside ${root}, not ${root} itself`);
    }
    const releaseProblems = checkRelease(release, releasePath);
    if (releaseProblems.length > 0) {
        return releaseProblems;
    }
    const context = { root, release, modules: snippetModules(root), bom, cache: new Map() };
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
    const watched = [paths.src, paths.release, paths.bom, ...[...snippetModules(paths.root)].map(module => path.join(paths.root, module))];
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
