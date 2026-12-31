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
const BOM = `<project>
    <properties><langchain4j.beta.version>1.26.0-beta36-SNAPSHOT</langchain4j.beta.version></properties>
    <dependencyManagement><dependencies>
        <dependency><groupId>dev.langchain4j</groupId><artifactId>langchain4j-open-ai</artifactId><version>\${langchain4j.stable.version}</version></dependency>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-easy-rag</artifactId>
            <version>\${langchain4j.beta.version}</version>
        </dependency>
        <!-- <dependency><groupId>dev.langchain4j</groupId><artifactId>langchain4j-commented-out</artifactId><version>\${langchain4j.beta.version}</version></dependency> -->
        <dependency><groupId>org.example</groupId><artifactId>langchain4j-foreign</artifactId><version>\${langchain4j.beta.version}</version></dependency>
        <dependency><groupId>dev.langchain4j</groupId><artifactId>langchain4j-fixed</artifactId><version>1.0.0</version></dependency>
    </dependencies></dependencyManagement>
</project>`;

const signature = (parameters, extra = {}) => ({ parameters, description: '', since: null, experimental: false, deprecated: false, ...extra });
const FIXTURE_MODEL = {
    name: 'FixtureChatModel',
    qualifiedName: 'dev.langchain4j.model.fixture.FixtureChatModel',
    implements: ['ChatModel'],
    description: 'A chat model.',
    since: null,
    experimental: true,
    deprecated: false,
    builders: [{
        factory: 'builder()',
        type: 'FixtureChatModel.Builder',
        options: [
            { name: 'baseUrl', default: 'https://fixture.example.com', defaultSource: 'code', signatures: [signature(['String'], { description: 'Sets the base URL.' })] },
            { name: 'maxRetries', default: 3, defaultSource: 'override', signatures: [signature(['Integer'], { since: '1.26.0' })] },
            { name: 'mode', default: 'FixtureMode.FAST', defaultSource: 'code', defaultExpression: true, signatures: [signature(['FixtureMode'])] },
            { name: 'modelName', default: null, defaultSource: null, signatures: [signature(['String'], { description: 'Sets the model.' }), signature(['FixtureModelName'], { description: 'Sets the model.' })] },
            { name: 'oldOption', default: null, defaultSource: null, signatures: [signature(['Boolean'], { deprecated: true, deprecatedText: 'Use newOption(Boolean) instead.', since: '1.27.0' })] },
            { name: 'sendThinking', default: false, defaultSource: 'code', signatures: [signature(['Boolean']), signature(['Boolean', 'String'], { experimental: true })] },
            { name: 'stop', default: null, defaultSource: null, signatures: [signature(['String...'], { deprecated: true, deprecatedText: 'use stop(List) instead' }), signature(['List<String>'], { since: '1.20.0' })] },
            { name: 'template', default: 'a `b` | c', defaultSource: 'code', signatures: [signature(['Map<String, List<String>>'], { description: 'Uses {{it}} in <b>a</b> | *b* [c] & d_e, see 1.26.0-beta36.', since: 'next' })] },
        ],
    }],
    capabilities: {
        tests: ['FixtureChatModelIT', 'FixtureChatModelSmallIT'],
        values: {
            supportsChatAsync: false,
            supportsImageInput: 'not-tested',
            supportsJsonResponseFormat: true,
            supportsJsonResponseFormatWithRawSchema: true,
            supportsMultipleImageInputsAsPublicURLs: 'varies',
            supportsSingleImageInputAsPublicURL: true,
            supportsStopSequencesParameter: 'varies',
        },
        notes: { supportsStopSequencesParameter: 'the tested model has none, other models | do' },
    },
};
const SAME_NAME = (qualifiedName, since = null) => ({ ...FIXTURE_MODEL, name: 'SameName', qualifiedName, since, experimental: false, builders: [{ factory: 'builder()', type: 'SameName.Builder', options: [] }], capabilities: null });
const REFERENCE = {
    '.generated/reference/index.json': JSON.stringify({
        classes: {
            'dev.langchain4j.model.a.SameName': 'langchain4j-fixture',
            'dev.langchain4j.model.b.SameName': 'langchain4j-fixture',
            'dev.langchain4j.model.fixture.FixtureChatModel': 'langchain4j-fixture',
        },
        simpleNames: {
            FixtureChatModel: ['dev.langchain4j.model.fixture.FixtureChatModel'],
            SameName: ['dev.langchain4j.model.a.SameName', 'dev.langchain4j.model.b.SameName'],
        },
    }),
    '.generated/reference/langchain4j-fixture.json': JSON.stringify({
        groupId: 'dev.langchain4j',
        artifactId: 'langchain4j-fixture',
        releaseLine: 'beta',
        stability: 'beta',
        classes: [SAME_NAME('dev.langchain4j.model.a.SameName', '1.27.0'), SAME_NAME('dev.langchain4j.model.b.SameName', '1.26.0-beta36'), FIXTURE_MODEL],
    }),
};

/** The fixture files with `type` as the only class of the fixture module (or next to the fixture model). */
function withClass(type, keepFixtureModel = true) {
    const module = JSON.parse(REFERENCE['.generated/reference/langchain4j-fixture.json']);
    module.classes = keepFixtureModel ? [type, ...module.classes.filter(entry => entry.qualifiedName !== type.qualifiedName)] : [type];
    return { ...FILES, '.generated/reference/langchain4j-fixture.json': JSON.stringify(module) };
}

const FILES = { 'pom.xml': pom('snippets/core'), 'snippets/core/pom.xml': pom(), [JAVA_FILE]: JAVA, 'bom.xml': BOM, ...REFERENCE };

function expandWith(text, files = FILES) {
    const root = docsRoot(files);
    return expandPage(text, {
        pagePath: 'docs/page.md',
        root,
        release: RELEASE,
        modules: snippetModules(root),
        bom: path.join(root, 'bom.xml'),
        reference: path.join(root, '.generated', 'reference'),
    });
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

const IMPORTS = "import Tabs from '@theme/Tabs';\nimport TabItem from '@theme/TabItem';\n\n";

test('renders a dependency block as Maven, Gradle (Groovy) and Gradle (Kotlin) tabs', () => {
    assert.equal(expand('Add:\n\n```dependency\nlangchain4j-open-ai\nlangchain4j-easy-rag scope=test\n```\n'), IMPORTS + [
        'Add:',
        '',
        '<Tabs groupId="build-tool">',
        '<TabItem value="maven" label="Maven" default>',
        '',
        '```xml',
        '<dependency>',
        '    <groupId>dev.langchain4j</groupId>',
        '    <artifactId>langchain4j-open-ai</artifactId>',
        '    <version>1.26.0</version>',
        '</dependency>',
        '<dependency>',
        '    <groupId>dev.langchain4j</groupId>',
        '    <artifactId>langchain4j-easy-rag</artifactId>',
        '    <version>1.26.0-beta36</version>',
        '    <scope>test</scope>',
        '</dependency>',
        '```',
        '',
        '</TabItem>',
        '<TabItem value="gradleGroovy" label="Gradle (Groovy)">',
        '',
        '```groovy',
        "implementation 'dev.langchain4j:langchain4j-open-ai:1.26.0'",
        "testImplementation 'dev.langchain4j:langchain4j-easy-rag:1.26.0-beta36'",
        '```',
        '',
        '</TabItem>',
        '<TabItem value="gradleKotlin" label="Gradle (Kotlin)">',
        '',
        '```kotlin',
        'implementation("dev.langchain4j:langchain4j-open-ai:1.26.0")',
        'testImplementation("dev.langchain4j:langchain4j-easy-rag:1.26.0-beta36")',
        '```',
        '',
        '</TabItem>',
        '</Tabs>',
        '',
    ].join('\n'));
});

test('takes the version of community artifacts and Spring Boot starters from their own lines', () => {
    const output = expand('```dependency\nlangchain4j-community-redis\ndev.langchain4j:langchain4j-open-ai-spring-boot-starter\nlangchain4j-community-redis-spring-boot-starter\n```\n');
    assert.match(output, /implementation 'dev\.langchain4j:langchain4j-community-redis:1\.25\.0-beta35'/);
    assert.match(output, /implementation 'dev\.langchain4j:langchain4j-open-ai-spring-boot-starter:1\.24\.0-beta34'/);
    assert.match(output, /implementation 'dev\.langchain4j:langchain4j-community-redis-spring-boot-starter:1\.25\.0-beta35'/);
    assert.match(expand('```dependency\nlangchain4j-open-ai-spring-boot4-starter\n```\n'), /implementation 'dev\.langchain4j:langchain4j-open-ai-spring-boot4-starter:1\.24\.0-beta34'/);
});

test('adds the tab imports after the front matter, once, and only the missing ones', () => {
    const block = '```dependency\nlangchain4j-open-ai\n```\n';
    const frontMatter = '---\ntitle: Page\n---\n\n# Page\n\n';
    assert.ok(expand(frontMatter + block + '\n' + block).startsWith('---\ntitle: Page\n---\n' + IMPORTS + '\n# Page\n'));
    assert.equal(expand(frontMatter + block + '\n' + block).match(/import Tabs /g).length, 1);
    const withTabs = "---\ntitle: Page\n---\n\nimport Tabs from '@theme/Tabs';\n\n" + block;
    const output = expand(withTabs);
    assert.equal(output.match(/import Tabs /g).length, 1);
    assert.ok(output.startsWith("---\ntitle: Page\n---\nimport TabItem from '@theme/TabItem';\n\n\nimport Tabs from '@theme/Tabs';"));
    assert.ok(!expand('No dependencies here.\n').includes('import'));
});

test('keeps the indentation, the fence and the CRLF line endings of a dependency block', () => {
    const output = expand('1. Add:\r\n\r\n   ~~~~dependency  \r\n   langchain4j-open-ai\r\n   ~~~~\r\n');
    assert.ok(!/[^\r]\n/.test(output), 'every line ends with CRLF');
    assert.match(output, /\r\n   <Tabs groupId="build-tool">\r\n/);
    assert.match(output, /\r\n   ~~~~groovy\r\n   implementation 'dev\.langchain4j:langchain4j-open-ai:1\.26\.0'\r\n   ~~~~\r\n/);
    assert.match(output, /\r\n\r\n   <\/TabItem>\r\n/);
    assert.ok(expand('```dependency\nlangchain4j-open-ai\n```\r\nAfter.\n').endsWith('</TabItem>\n</Tabs>\r\nAfter.\n'), 'the closing line keeps its own ending');
});

test('leaves a dependency block inside a longer fence and other info strings alone', () => {
    const nested = '````markdown\n```dependency\nlangchain4j-open-ai\n```\n````\n';
    assert.equal(expand(nested), nested);
    const other = '```dependency-tree\nlangchain4j-open-ai\n```\n';
    assert.equal(expand(other), other);
});

test('reports wrong dependency blocks at the line of the problem', () => {
    assert.deepEqual(problemsOf('```dependency\n\n```\n'), ['docs/page.md:1: a dependency block needs at least one artifact, for example langchain4j-open-ai']);
    assert.deepEqual(problemsOf([
        '```dependency',
        'langchain4j-open-ai scope=compile',
        'langchain4j:open-ai:1.0.0',
        'langchain4j-unknown',
        'org.example:langchain4j-foreign',
        'langchain4j-fixed',
        'langchain4j-easy-rag',
        'langchain4j-easy-rag scope=test',
        'langchain4j-commented-out',
        '```',
        '',
    ].join('\n')), [
        'docs/page.md:2: dependency langchain4j-open-ai: unknown option "scope=compile" (the only option is scope=test)',
        'docs/page.md:3: dependency "langchain4j:open-ai:1.0.0": expected [<group>:]<artifact>, for example langchain4j-open-ai',
        'docs/page.md:4: dependency langchain4j-unknown: not in langchain4j-bom/pom.xml, and not a community artifact or a Spring Boot starter',
        'docs/page.md:5: dependency org.example:langchain4j-foreign: only dev.langchain4j artifacts have a version in release.json',
        'docs/page.md:6: dependency langchain4j-fixed: not in langchain4j-bom/pom.xml, and not a community artifact or a Spring Boot starter',
        'docs/page.md:8: dependency langchain4j-easy-rag is listed twice',
        'docs/page.md:9: dependency langchain4j-commented-out: not in langchain4j-bom/pom.xml, and not a community artifact or a Spring Boot starter',
    ]);
});

test('reports a BOM that cannot be read', () => {
    const files = { ...FILES };
    delete files['bom.xml'];
    const problems = problemsOf('```dependency\nlangchain4j-open-ai\n```\n', files);
    assert.equal(problems.length, 1);
    assert.match(problems[0], /^docs\/page\.md:2: dependency langchain4j-open-ai: cannot read the BOM \(ENOENT/);
});

const FIXTURE_TABLES = [
    '**`FixtureChatModel` builder options** (`langchain4j-fixture`, beta, experimental)',
    '',
    '| Option | Type | Default | Description |',
    '| --- | --- | --- | --- |',
    '| `baseUrl` | `String` | `"https://fixture.example.com"` | Sets the base URL. |',
    '| `maxRetries` | `Integer` | `3` | Since 1.26.0. |',
    '| `mode` | `FixtureMode` | `FixtureMode.FAST` |  |',
    '| `modelName` | `String` or `FixtureModelName` |  | Sets the model. |',
    '| `oldOption` | `Boolean` |  | **Deprecated.** Use newOption(Boolean) instead. Not released yet. |',
    '| `sendThinking` | `Boolean` or (`Boolean`, `String`) | `false` | *Experimental* for (`Boolean`, `String`). |',
    '| `stop` | `String...` or `List<String>` |  | **Deprecated** for `String...`: use stop(List) instead '
        + 'Since 1.20.0 for `List<String>`. |',
    '| `template` | `Map<String, List<String>>` | `` "a `b` \\| c" `` | '
        + 'Uses \\{\\{it\\}\\} in &lt;b&gt;a&lt;/b&gt; \\| \\*b\\* \\[c\\] &amp; d\\_e, see 1.26.0-beta36. Since next. |',
    '',
    'An empty *Default* means that there is no single fixed default: the option may have none, or one that depends '
        + 'on other settings or on the provider. See the description.',
    '',
    '**`FixtureChatModel` contract test results (tested models)** (from the contract tests `FixtureChatModelIT`, `FixtureChatModelSmallIT`)',
    '',
    '| Capability | Result |',
    '| --- | --- |',
    '| Asynchronous chat (`chatAsync`) | ❌ No |',
    '| Image input | Not tested |',
    '| JSON mode without a schema | ✅ Yes |',
    '| JSON response format with a raw JSON schema | ✅ Yes |',
    '| One image as a public URL | ✅ Yes |',
    '| Several images as public URLs | Varies by model or configuration |',
    '| Stop sequences per request | Varies by model or configuration: the tested model has none, other models \\| do |',
    '',
    'These results come from the integration tests of LangChain4j and apply to the models and configurations that these '
        + 'tests use. *Not tested* means that no active contract test checks it.',
];

test('renders a reference block as a table of builder options and a table of contract test results, with labels, notes and a legend', () => {
    assert.equal(expand('Options:\n\n```reference\nFixtureChatModel\n```\n\nAfter.\n'),
        ['Options:', '', ...FIXTURE_TABLES, '', 'After.', ''].join('\n'));
});

test('renders several classes of one reference block, by simple or full name, and leaves out empty capabilities', () => {
    const output = expand('```reference\nFixtureChatModel\n\ndev.langchain4j.model.b.SameName\n```\n');
    assert.equal(output, [
        ...FIXTURE_TABLES,
        '',
        '**`SameName` builder options** (`langchain4j-fixture`, beta, Since 1.26.0-beta36)',
        '',
        '| Option | Type | Default | Description |',
        '| --- | --- | --- | --- |',
        '',
    ].join('\n'));
});

test('says on the class line whether the class is released', () => {
    assert.match(expand('```reference\ndev.langchain4j.model.a.SameName\n```\n'),
        /^\*\*`SameName` builder options\*\* \(`langchain4j-fixture`, beta, Not released yet\)\n/);
});

test('keeps the indentation and the CRLF line endings of a reference block', () => {
    const output = expand('1. Options:\r\n\r\n   ```reference\r\n   FixtureChatModel\r\n   ```\r\nAfter.\n');
    assert.ok(output.startsWith('1. Options:\r\n\r\n   **`FixtureChatModel` builder options**'));
    assert.match(output, /\r\n   \| `baseUrl` \| `String` \|/);
    assert.match(output, /\r\n\r\n   \| Capability \| Result \|\r\n/);
    assert.match(output, /\r\n   \| Image input \| Not tested \|\r\n/);
    assert.match(output, /other models \\\| do \|\r\n\r\n   These results come from/);
    assert.ok(output.endsWith(' *Not tested* means that no active contract test checks it.\r\n\r\nAfter.\n'));
    assert.ok(!/[^\r]\n[^]*After/.test(output), 'every line of the block ends with CRLF');
    assert.ok(expand('```reference\nFixtureChatModel\n```\r\nAfter.\n').endsWith('contract test checks it.\n\r\nAfter.\n'),
        'the closing line keeps its own ending');
});

test('adds a blank line after the tables when the next line has text, so that it is not read as a table row', () => {
    assert.ok(expand('```reference\nFixtureChatModel\n```\nAfter.\n').endsWith('contract test checks it.\n\nAfter.\n'));
    assert.ok(expand('```reference\nFixtureChatModel\n```\n\nAfter.\n').endsWith('contract test checks it.\n\nAfter.\n'));
    assert.ok(expand('```reference\nFixtureChatModel\n```').endsWith('contract test checks it.'));
});

test('leaves a reference block inside a longer fence alone, and renders a real block after it', () => {
    const nested = '````markdown\n```reference\nFixtureChatModel\n```\n````\n';
    assert.equal(expand(nested), nested);
    assert.equal(expand(`${nested}\n\u0060\u0060\u0060reference\nFixtureChatModel\n\u0060\u0060\u0060\n`), [nested, ...FIXTURE_TABLES, ''].join('\n'));
});

test('reports wrong reference blocks at the line of the problem', () => {
    const notInData = 'not in the reference data, which has the public classes that implement an integration interface '
        + '(ChatModel, EmbeddingStore, ...) and have a static builder() or ...Builder() method';
    assert.deepEqual(problemsOf('Text\n```reference\nSameName\nNoSuchModel\nnot a name\nFixtureChatModel\nFixtureChatModel\ndev.langchain4j.model.c.SameName\n```\n'), [
        'docs/page.md:5: reference "not a name": expected a class name, for example OpenAiChatModel',
        'docs/page.md:7: reference FixtureChatModel is listed twice',
        'docs/page.md:3: reference SameName: ambiguous, use the full name: dev.langchain4j.model.a.SameName or dev.langchain4j.model.b.SameName',
        `docs/page.md:4: reference NoSuchModel: ${notInData}`,
        `docs/page.md:8: reference dev.langchain4j.model.c.SameName: ${notInData}`,
    ]);
    assert.deepEqual(problemsOf('```reference\n\n```\n'), ['docs/page.md:1: a reference block needs at least one class, for example OpenAiChatModel']);
});

test('leaves out the contract test table when no capability has a value', () => {
    const files = withClass({ ...FIXTURE_MODEL, capabilities: { tests: ['FixtureChatModelIT'], values: {} } });
    const output = expand('```reference\nFixtureChatModel\n```\n', files);
    assert.ok(output.includes('**`FixtureChatModel` builder options**'));
    assert.ok(!output.includes('contract test results'));
});

test('renders one options table per builder factory, headed by the factory call, with one legend', () => {
    const option = (name, value) => ({ name, default: value, defaultSource: value === null ? null : 'code', signatures: [signature(['String'])] });
    const files = withClass({
        ...FIXTURE_MODEL,
        capabilities: null,
        builders: [
            { factory: 'builder()', type: 'FixtureChatModel.Builder', options: [option('host', null)] },
            { factory: 'datasourceBuilder()', type: 'FixtureChatModel.DatasourceBuilder', options: [option('table', 'items')] },
        ],
    });
    assert.equal(expand('```reference\nFixtureChatModel\n```\n', files), [
        '**`FixtureChatModel.builder()` options** (`langchain4j-fixture`, beta, experimental)',
        '',
        '| Option | Type | Default | Description |',
        '| --- | --- | --- | --- |',
        '| `host` | `String` |  |  |',
        '',
        '**`FixtureChatModel.datasourceBuilder()` options** (`langchain4j-fixture`, beta, experimental)',
        '',
        '| Option | Type | Default | Description |',
        '| --- | --- | --- | --- |',
        '| `table` | `String` | `"items"` |  |',
        '',
        'An empty *Default* means that there is no single fixed default: the option may have none, or one that depends '
            + 'on other settings or on the provider. See the description.',
        '',
    ].join('\n'));
});

test('reports broken reference data at the line of the class, and never throws', () => {
    const page = '```reference\nFixtureChatModel\n```\n';
    const broken = { ...FILES, '.generated/reference/langchain4j-fixture.json': '{ broken' };
    assert.match(problemsOf(page, broken)[0], /^docs\/page\.md:2: reference FixtureChatModel: cannot read .*langchain4j-fixture\.json: .*; run `npm run reference` again$/);
    const missing = { ...FILES };
    delete missing['.generated/reference/langchain4j-fixture.json'];
    assert.match(problemsOf(page, missing)[0], /^docs\/page\.md:2: reference FixtureChatModel: cannot read .*langchain4j-fixture\.json: it does not exist; /);
    assert.match(problemsOf(page, { ...FILES, '.generated/reference/langchain4j-fixture.json': '{}' })[0],
        /langchain4j-fixture\.json has no "classes" list; run `npm run reference` again$/);
    assert.deepEqual(problemsOf(page, withClass(SAME_NAME('dev.langchain4j.model.a.SameName'), false)), [
        'docs/page.md:2: reference FixtureChatModel: langchain4j-fixture.json does not have dev.langchain4j.model.fixture.FixtureChatModel, '
            + 'which index.json lists; run `npm run reference` again',
    ]);
    assert.match(problemsOf(page, { ...FILES, '.generated/reference/index.json': '{}' })[0],
        /^docs\/page\.md:1: .*index\.json has no "classes" and "simpleNames" objects; run `npm run reference` again$/);
    const malformed = { ...FIXTURE_MODEL, builders: [{ factory: 'builder()', type: 'FixtureChatModel.Builder', options: [{ name: 'x' }] }] };
    assert.match(problemsOf(page, withClass(malformed))[0],
        /^docs\/page\.md:2: reference FixtureChatModel: the reference data of langchain4j-fixture\.json cannot be read \(.*\); run `npm run reference` again$/);
});

test('finds only classes that the index lists, never names that every object has', () => {
    for (const name of ['constructor', 'toString', 'Object.prototype']) {
        assert.match(problemsOf(`\`\`\`reference\n${name}\n\`\`\`\n`)[0], /not in the reference data/);
    }
    const index = JSON.parse(REFERENCE['.generated/reference/index.json']);
    index.classes['dev.langchain4j.model.fixture.FixtureChatModel'] = '../outside';
    assert.match(problemsOf('```reference\nFixtureChatModel\n```\n', { ...FILES, '.generated/reference/index.json': JSON.stringify(index) })[0],
        /index\.json gives no valid artifact for dev\.langchain4j\.model\.fixture\.FixtureChatModel/);
});

test('reports missing reference data and says how to make it', () => {
    const files = { ...FILES };
    delete files['.generated/reference/index.json'];
    const problems = problemsOf('```reference\nFixtureChatModel\n```\n', files);
    assert.equal(problems.length, 1);
    assert.match(problems[0], /^docs\/page\.md:1: cannot read the reference data \(.*index\.json does not exist\); run `npm run reference` first \(it needs Java 17 or later\)$/);
    assert.ok(!problemsOf('```reference\nFixtureChatModel\n```\n', { ...FILES, '.generated/reference/index.json': '{ broken' })[0].includes('does not exist'));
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
