import { after, test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { checkRelease, compareVersions, expandDocs, expandPage, expandTree, snippetModules } from './expand.mjs';

// Each line has its own version, so a token that reads the wrong line fails.
const RELEASE = { versions: { core: '1.26.0', beta: '1.26.0-beta36', community: '1.25.0-beta35', spring: '1.24.0-beta34' } };

const roots = [];
after(() => roots.forEach(root => fs.rmSync(root, { recursive: true, force: true })));

function docsRoot(files) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'expand-test-'));
    roots.push(root);
    for (const [file, content] of Object.entries(files)) {
        fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
        fs.writeFileSync(path.join(root, file), content);
    }
    return root;
}

const pom = (...modules) => `<project><modules>${modules.map(module => `<module>${module}</module>`).join('')}</modules></project>`;

const JAVA = [
    'package dev.langchain4j.docs.snippets.core;',
    '',
    'class FirstCall {',
    '    void run() {',
    '        // tag::method[]',
    '        ChatModel model = MockChatModel.thatResponds("Hi");',
    '        // tag::call[]',
    '        String answer = model.chat("Hello");',
    '        // end::call[]',
    '        // end::method[]',
    '        // tag::empty[]',
    '        // end::empty[]',
    '        // end::backwards[]',
    '        // tag::backwards[]',
    '        // tag::twice[]',
    '        // tag::twice[]',
    '        // end::twice[]',
    '    }',
    '}',
    '',
].join('\n');

const JAVA_FILE = 'snippets/core/src/main/java/dev/langchain4j/docs/snippets/core/FirstCall.java';
const FILES = { 'pom.xml': pom('snippets/core'), 'snippets/core/pom.xml': pom(), [JAVA_FILE]: JAVA };

function expandWith(text, files = FILES) {
    const root = docsRoot(files);
    return expandPage(text, { pagePath: 'docs/page.md', root, release: RELEASE, modules: snippetModules(root) });
}

function expand(text, files) {
    const { text: output, problems } = expandWith(text, files);
    assert.deepEqual(problems, []);
    return output;
}

function problemsOf(text, files) {
    const { problems } = expandWith(text, files);
    assert.ok(problems.length > 0, 'expected problems');
    return problems;
}

const snippet = reference => '```java snippet="' + reference + '"\n```';

test('pastes a region and drops the snippet attribute', () => {
    assert.equal(expand('Text\n\n' + snippet('snippets/core/FirstCall.java#call') + '\n'),
        'Text\n\n```java\nString answer = model.chat("Hello");\n```\n');
});

test('pastes an outer region without the tag lines of an inner region, and keeps other attributes', () => {
    assert.equal(expand('```java title="FirstCall.java" snippet="snippets/core/FirstCall.java#method"\n```'), [
        '```java title="FirstCall.java"',
        'ChatModel model = MockChatModel.thatResponds("Hi");',
        'String answer = model.chat("Hello");',
        '```',
    ].join('\n'));
});

test('keeps CRLF line endings of the page', () => {
    assert.equal(expand('A\r\n```java snippet="snippets/core/FirstCall.java#call"\r\n```\r\n'),
        'A\r\n```java\r\nString answer = model.chat("Hello");\r\n```\r\n');
});

test('keeps the line ending of every line, also in a page with mixed line endings', () => {
    const page = 'A\r\nB\n```java snippet="snippets/core/FirstCall.java#method"\r\n```\nC\r\n{{version core}}\n';
    assert.equal(expand(page), 'A\r\nB\n```java\r\nChatModel model = MockChatModel.thatResponds("Hi");\r\n'
        + 'String answer = model.chat("Hello");\r\n```\nC\r\n1.26.0\n');
});

test('keeps the indentation of a snippet block inside a list', () => {
    assert.equal(expand('- step\n\n    ```java snippet="snippets/core/FirstCall.java#call"\n    ```'),
        '- step\n\n    ```java\n    String answer = model.chat("Hello");\n    ```');
});

test('reports a malformed snippet reference', () => {
    for (const reference of [
        'snippets/core/FirstCall.java',
        'snippets/core/FirstCall.java#call#more',
        '../outside/FirstCall.java#call',
        '/etc/FirstCall.java#call',
        'snippets/core/FirstCall.kt#call',
        'FirstCall.java#call',
    ]) {
        assert.match(problemsOf(snippet(reference))[0], /docs\/page\.md:1: .*expected <module>\/<File>\.java#<region>/, reference);
    }
});

test('reports a missing region, file, an empty region and a non-empty block', () => {
    assert.match(problemsOf(snippet('snippets/core/FirstCall.java#nope'))[0], /region nope needs \/\/ tag::nope\[\]/);
    assert.match(problemsOf(snippet('snippets/core/Missing.java#call'))[0],
        /no file\(s\) named Missing\.java under snippets\/core\/src\/main\/java or snippets\/core\/src\/test\/java/);
    assert.match(problemsOf(snippet('snippets/core/FirstCall.java#empty'))[0], /the region is empty/);
    assert.match(problemsOf(snippet('snippets/core/FirstCall.java#backwards'))[0], /needs \/\/ tag::backwards\[\] followed by/);
    assert.match(problemsOf(snippet('snippets/core/FirstCall.java#twice'))[0], /tag::twice\[\] appears twice/);
    assert.match(problemsOf('```java snippet="snippets/core/FirstCall.java#call"\nold code\n```')[0], /must be empty/);
});

test('accepts snippets only from Maven modules listed in pom.xml, nested ones too', () => {
    const files = {
        'pom.xml': '<project><modules><module>sample-app</module><!-- <module>snippets/old</module> --></modules></project>',
        'sample-app/pom.xml': pom('step-01'),
        'sample-app/step-01/src/main/java/Step.java': '// tag::a[]\nint step = 1;\n// end::a[]\n',
        'snippets/old/src/main/java/Old.java': '// tag::a[]\nint old = 1;\n// end::a[]\n',
        'snippets/core/src/main/java/Unlisted.java': '// tag::a[]\nint unlisted = 1;\n// end::a[]\n',
    };
    assert.equal(expand(snippet('sample-app/step-01/Step.java#a'), files), '```java\nint step = 1;\n```');
    assert.match(problemsOf(snippet('snippets/old/Old.java#a'), files)[0], /snippets\/old is not a Maven module listed in docs\/pom\.xml/);
    assert.match(problemsOf(snippet('snippets/core/Unlisted.java#a'), files)[0], /snippets\/core is not a Maven module/);
});

test('searches only src/main/java and src/test/java, and reports duplicates there', () => {
    const resources = { ...FILES, 'snippets/core/src/main/resources/FirstCall.java': JAVA };
    assert.equal(expand(snippet('snippets/core/FirstCall.java#call'), resources), '```java\nString answer = model.chat("Hello");\n```');
    const duplicate = { ...FILES, 'snippets/core/src/test/java/FirstCall.java': JAVA };
    assert.match(problemsOf(snippet('snippets/core/FirstCall.java#call'), duplicate)[0],
        /2 file\(s\) named FirstCall\.java .*\(snippets\/core\/src\/main\/java\/.*FirstCall\.java, snippets\/core\/src\/test\/java\/FirstCall\.java\)/);
});

test('reports a symbolic link in a snippet module', t => {
    const root = docsRoot(FILES);
    const outside = docsRoot({ 'Secret.java': '// tag::a[]\nsecret\n// end::a[]\n' });
    try {
        fs.symlinkSync(path.join(outside, 'Secret.java'), path.join(root, 'snippets/core/src/main/java/Secret.java'));
    } catch {
        t.skip('symbolic links are not available');
        return;
    }
    const { problems } = expandPage(snippet('snippets/core/Secret.java#a'), { pagePath: 'docs/page.md', root, release: RELEASE, modules: snippetModules(root) });
    assert.ok(problems.some(problem => /Secret\.java: symbolic links are not supported/.test(problem)), problems.join('\n'));
    assert.ok(problems.some(problem => /no file\(s\) named Secret\.java/.test(problem)), problems.join('\n'));
});

test('reports a code block that is not closed', () => {
    assert.match(problemsOf('Text\n```java\ncode')[0], /docs\/page\.md:2: code block is not closed/);
});

test('reports every problem of a page, not only the first', () => {
    assert.equal(problemsOf(snippet('snippets/core/FirstCall.java#a') + '\n\n' + snippet('snippets/core/FirstCall.java#b')).length, 2);
});

test('replaces version tokens of each line and since markers', () => {
    assert.equal(expand('{{version core}} {{version beta}} {{version community}} {{version spring}}'),
        '1.26.0 1.26.0-beta36 1.25.0-beta35 1.24.0-beta34');
    assert.equal(expand('```xml\n<version>{{ version community }}</version>\n```'), '```xml\n<version>1.25.0-beta35</version>\n```');
    assert.equal(expand('```xml title="pom.xml ({{version core}})"\n```'), '```xml title="pom.xml (1.26.0)"\n```');
    assert.equal(expand('```java title="{{version core}}" snippet="snippets/core/FirstCall.java#call"\n```'),
        '```java title="1.26.0"\nString answer = model.chat("Hello");\n```');
    assert.equal(expand('Option ({{since 1.25.0}}).'), 'Option (Since 1.25.0).');
    assert.equal(expand('Option ({{since 1.26.0}}).'), 'Option (Since 1.26.0).');
    assert.equal(expand('Option ({{since 1.27.0}}).'), 'Option (Not released yet).');
    assert.equal(expand('Option ({{since 1.26.0-beta36}}).'), 'Option (Since 1.26.0-beta36).');
    assert.equal(expand('Option ({{since 1.27.0-beta37}}).'), 'Option (Not released yet).');
    assert.equal(expand('Option ({{since community 1.25.0-beta35}}).'), 'Option (Since 1.25.0-beta35).');
    assert.equal(expand('Option ({{since community 1.26.0-beta36}}).'), 'Option (Not released yet).');
    assert.equal(expand('Option ({{since spring 1.24.0-beta34}}).'), 'Option (Since 1.24.0-beta34).');
});

test('leaves prompt template variables alone', () => {
    const page = '```java\n@UserMessage("Tell me about {{topic}} {{version}} {{ since }}")\n```\nText {{version}}';
    assert.equal(expand(page), page);
});

test('does not replace markers inside snippet code', () => {
    const files = { ...FILES, 'snippets/core/src/main/java/Template.java': '// tag::a[]\nString t = "{{version core}}";\n// end::a[]\n' };
    assert.equal(expand(snippet('snippets/core/Template.java#a'), files), '```java\nString t = "{{version core}}";\n```');
});

test('reports wrong tokens once each', () => {
    const cases = {
        '{{version quarkus}}': /unknown release line "quarkus"/,
        '{{since next}}': /expected \{\{since <version>\}\} or \{\{since <line> <version>\}\}/,
        '{{since core 1.27.0 extra}}': /expected \{\{since <version>\}\}/,
        '{{since core 1.27.0-beta37}}': /does not belong to the core line \(1\.26\.0\); name the line/,
        '{{since 1.27.0': /marker is not closed/,
    };
    for (const [page, message] of Object.entries(cases)) {
        const problems = problemsOf(page);
        assert.equal(problems.length, 1, `${page}: ${problems.join('\n')}`);
        assert.match(problems[0], message, page);
    }
});

test('rejects absolute links to docs pages in every link form', () => {
    for (const page of [
        'See [AI Services](/tutorials/ai-services#memory).',
        'See [AI Services](/tutorials/ai-services "AI Services").',
        '[ai-services]: /tutorials/ai-services',
        '<a href="/tutorials/ai-services">AI Services</a>',
        "<Link to='/tutorials/ai-services'>AI Services</Link>",
        'See [AI Services](https://docs.langchain4j.dev/tutorials/ai-services).',
        'See [embedding models](https://docs.langchain4j.dev/category/embedding-models).',
    ]) {
        const problems = problemsOf(page);
        assert.equal(problems.length, 1, page);
        assert.match(problems[0], /docs\/page\.md:1: absolute link .*: link to the page file with a relative path/, page);
    }
});

test('allows relative links, non-doc routes, the site root and links in code', () => {
    const page = [
        '[page](ai-services.md#memory), [category](../category/embedding-models/), [anchor](#memory)',
        '[Javadoc](/apidocs/index.html), [blog](/blog), [image](/img/logo.svg), [llms](/llms.txt)',
        '[Javadoc](https://docs.langchain4j.dev/apidocs/index.html), [home](https://docs.langchain4j.dev/), [site](https://docs.langchain4j.dev)',
        'Use `[x](/tutorials/tools)` in Markdown.',
        '```md',
        '[x](/tutorials/tools)',
        '```',
    ].join('\n');
    assert.equal(expand(page), page);
});

test('compares versions within a line', () => {
    assert.equal(compareVersions('1.26.0', '1.26.0'), 0);
    assert.equal(compareVersions('1.9.0', '1.26.0'), -1);
    assert.equal(compareVersions('1.26.0-beta40', '1.26.0-beta36'), 1);
});

test('checks the release record', () => {
    assert.deepEqual(checkRelease(RELEASE, 'release.json'), []);
    assert.match(checkRelease({}, 'release.json')[0], /release\.json: expected \{"versions"/);
    const problems = checkRelease({ versions: { core: '1.26.0-beta36', beta: '1.26.0', community: 'bogus' } }, 'release.json');
    assert.deepEqual(problems, [
        'release.json: versions.core is "1.26.0-beta36", expected X.Y.Z',
        'release.json: versions.beta is "1.26.0", expected X.Y.Z-betaN',
        'release.json: versions.community is "bogus", expected X.Y.Z-betaN',
        'release.json: versions.spring is undefined, expected X.Y.Z-betaN',
    ]);
});

function tree(files) {
    const root = docsRoot({ ...FILES, ...files });
    return { root, src: path.join(root, 'docs'), out: path.join(root, '.generated', 'next'), release: RELEASE };
}

const read = (folder, file) => fs.readFileSync(path.join(folder, file), 'utf8');

test('expands a tree, copies other files and reports the problems of every page', () => {
    const paths = tree({
        'docs/intro.md': snippet('snippets/core/FirstCall.java#call'),
        'docs/tutorials/_category_.json': '{"label":"Tutorials"}',
        'docs/tutorials/bad.md': '[x](/intro)',
        'docs/tutorials/worse.md': 'ok\n{{version quarkus}}',
    });
    const problems = expandTree(paths);
    assert.deepEqual(problems.map(problem => problem.replace(/: .*/, '')).sort(), ['docs/tutorials/bad.md:1', 'docs/tutorials/worse.md:2']);
    assert.equal(read(paths.out, 'intro.md'), '```java\nString answer = model.chat("Hello");\n```');
    assert.equal(read(paths.out, 'tutorials/_category_.json'), '{"label":"Tutorials"}');
    assert.ok(!fs.existsSync(path.join(paths.out, 'tutorials/bad.md')));
});

test('keeps the last good output of a page with a problem, rewrites only changed files and deletes stale ones', () => {
    const paths = tree({ 'docs/intro.md': 'Intro {{version core}}', 'docs/other.md': 'Other', 'docs/old/gone.md': 'Gone' });
    assert.deepEqual(expandTree(paths), []);
    const past = new Date('2020-01-01T00:00:00Z');
    fs.utimesSync(path.join(paths.out, 'other.md'), past, past);

    fs.writeFileSync(path.join(paths.src, 'intro.md'), 'Intro {{version quarkus}}');
    fs.rmSync(path.join(paths.src, 'old'), { recursive: true });
    assert.equal(expandTree(paths).length, 1);

    assert.equal(read(paths.out, 'intro.md'), 'Intro 1.26.0');
    assert.equal(fs.statSync(path.join(paths.out, 'other.md')).mtime.getTime(), past.getTime());
    assert.ok(!fs.existsSync(path.join(paths.out, 'old')));
});

test('writes nothing when the release record is wrong', () => {
    const paths = tree({ 'docs/intro.md': 'Intro' });
    assert.deepEqual(expandTree({ ...paths, release: { versions: { ...RELEASE.versions, core: 'bogus' } } }),
        ['release.json: versions.core is "bogus", expected X.Y.Z']);
    assert.ok(!fs.existsSync(paths.out));
});

test('refuses an output folder that overlaps the page sources or is outside the docs root', () => {
    const paths = tree({ 'docs/intro.md': 'Intro' });
    for (const out of [paths.src, path.join(paths.src, 'out'), paths.root, path.dirname(paths.root), path.join(os.tmpdir(), 'elsewhere')]) {
        assert.throws(() => expandTree({ ...paths, out }), /refusing to write into/, out);
    }
    assert.throws(() => expandTree({ ...paths, src: path.join(paths.out, 'docs') }), /refusing to write into/);
    assert.equal(read(paths.src, 'intro.md'), 'Intro');
});

test('expandDocs reads the release record on every run and reports a broken one', t => {
    const paths = { ...tree({ 'docs/intro.md': '{{version core}}', 'release.json': JSON.stringify(RELEASE) }) };
    paths.release = path.join(paths.root, 'release.json');
    const errors = t.mock.method(console, 'error', () => {});
    t.mock.method(console, 'log', () => {});

    assert.equal(expandDocs(paths), true);
    assert.equal(read(paths.out, 'intro.md'), '1.26.0');
    fs.writeFileSync(paths.release, JSON.stringify({ versions: { ...RELEASE.versions, core: '1.27.0' } }));
    assert.equal(expandDocs(paths), true);
    assert.equal(read(paths.out, 'intro.md'), '1.27.0');

    fs.writeFileSync(paths.release, '{ not json');
    assert.equal(expandDocs(paths), false);
    assert.match(errors.mock.calls[0].arguments[0], /^release\.json: /);
});
