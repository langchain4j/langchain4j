import { after, before, test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { cutSnapshot } from './snapshot.mjs';

const EXPAND = fs.readFileSync(path.join(path.dirname(fileURLToPath(import.meta.url)), 'expand.mjs'));
const RELEASE = { versions: { core: '1.27.0', beta: '1.27.0-beta37', community: '1.27.0-beta37', spring: '1.27.0-beta37' } };

const roots = [];
after(() => roots.forEach(root => fs.rmSync(root, { recursive: true, force: true })));

// The tests must not depend on the git configuration of the machine (line ending conversion, signing, hooks).
before(() => {
    process.env.GIT_CONFIG_GLOBAL = '/dev/null';
    process.env.GIT_CONFIG_NOSYSTEM = '1';
});

function git(repo, ...args) {
    return execFileSync('git', ['-C', repo, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', ...args], { encoding: 'utf8' });
}

function write(repo, files) {
    for (const [file, content] of Object.entries(files)) {
        const target = path.join(repo, file);
        if (content === null) {
            fs.rmSync(target);
        } else {
            fs.mkdirSync(path.dirname(target), { recursive: true });
            fs.writeFileSync(target, content);
        }
    }
}

function commit(repo, files, message) {
    write(repo, files);
    git(repo, 'add', '-A');
    git(repo, 'commit', '-q', '-m', message);
    return git(repo, 'rev-parse', 'HEAD').trim();
}

const page = version => `---\r\nstableVersion: ${version}\r\n---\r\n# Get Started\r\n\r\n<version>${version}</version>\r\n`;

// A repository with a released tag, the commit that updated the versions in the pages after it, and a page that was
// added on main after the release.
function repository() {
    const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'snapshot-test-'));
    roots.push(repo);
    git(repo, 'init', '-q', '-b', 'main');
    commit(repo, {
        'docs/scripts/expand.mjs': EXPAND,
        'docs/release.json': JSON.stringify({ versions: { ...RELEASE.versions, core: '1.26.0', beta: '1.26.0-beta36' } }),
        'docs/docs/get-started.md': page('1.26.0'),
        'docs/docs/intro.md': '# Intro\n\nSee [Get Started](get-started.md).\n',
        'docs/docs/versions.md': 'Core {{version core}}\n',
        'docs/snippets/core/src/main/java/FirstCall.java': 'class FirstCall {}\n',
        'docs/pom.xml': '<project/>\n',
        'docs/snippets/core/pom.xml': '<project><artifactId>snippets</artifactId></project>\n',
        'langchain4j-bom/pom.xml': '<project><artifactId>langchain4j-bom</artifactId></project>\n',
    }, 'first');
    git(repo, 'tag', '1.27.0');
    const bump = commit(repo, { 'docs/docs/get-started.md': page('1.27.0') }, 'docu: update versions to 1.27.0');
    commit(repo, { 'docs/docs/unreleased.md': '# Not released yet\n' }, 'a feature after the release');
    return { repo, docsRoot: path.join(repo, 'docs'), bump };
}

// Does what `docusaurus docs:version` does with the expanded pages, without loading Docusaurus.
function fakeDocusaurus(calls = []) {
    return (args, cwd) => {
        calls.push({ args, cwd });
        const label = args[1];
        const versions = path.join(cwd, 'versions.json');
        if (fs.existsSync(versions) && JSON.parse(fs.readFileSync(versions, 'utf8')).includes(label)) {
            throw new Error(`[docs]: this version already exists: ${label}`);
        }
        fs.cpSync(path.join(cwd, '.generated', 'next'), path.join(cwd, 'versioned_docs', `version-${label}`), { recursive: true });
        write(cwd, {
            [`versioned_sidebars/version-${label}-sidebars.json`]: '{}\n',
            'versions.json': JSON.stringify([label]),
        });
    };
}

const VERSIONED = ['versioned_docs', 'versioned_sidebars', 'versioned_inputs', 'versions.json'];

const read = (root, file) => fs.readFileSync(path.join(root, file), 'utf8');
const worktrees = repo => git(repo, 'worktree', 'list', '--porcelain').split('\n').filter(line => line.startsWith('worktree ')).length;

test('cuts the snapshot from the tag, with the page changes of the applied commit', () => {
    const { repo, docsRoot, bump } = repository();
    const calls = [];

    const label = cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus(calls) });

    assert.equal(label, '1.27');
    assert.deepEqual(calls.map(call => call.args), [['docs:version', '1.27']]);
    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/get-started.md'), page('1.27.0'));
    assert.ok(fs.existsSync(path.join(docsRoot, 'versioned_docs/version-1.27/intro.md')));
    assert.ok(!fs.existsSync(path.join(docsRoot, 'versioned_docs/version-1.27/unreleased.md')));
    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/versions.md'), 'Core 1.27.0\n');
    assert.equal(read(docsRoot, 'versioned_inputs/1.27/docs/versions.md'), 'Core {{version core}}\n');
    assert.ok(fs.existsSync(path.join(docsRoot, 'versioned_sidebars/version-1.27-sidebars.json')));
    assert.deepEqual(JSON.parse(read(docsRoot, 'versions.json')), ['1.27']);
});

test('keeps the inputs of the snapshot', () => {
    const { docsRoot, bump } = repository();

    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus() });

    const inputs = 'versioned_inputs/1.27';
    assert.equal(read(docsRoot, `${inputs}/docs/get-started.md`), page('1.27.0'));
    assert.ok(!fs.existsSync(path.join(docsRoot, `${inputs}/docs/unreleased.md`)));
    assert.equal(read(docsRoot, `${inputs}/snippets/core/src/main/java/FirstCall.java`), 'class FirstCall {}\n');
    assert.equal(read(docsRoot, `${inputs}/pom.xml.txt`), '<project/>\n');
    assert.equal(read(docsRoot, `${inputs}/snippets/core/pom.xml.txt`), '<project><artifactId>snippets</artifactId></project>\n');
    assert.equal(read(docsRoot, `${inputs}/langchain4j-bom/pom.xml.txt`), '<project><artifactId>langchain4j-bom</artifactId></project>\n');
    const poms = fs.readdirSync(path.join(docsRoot, inputs), { recursive: true }).filter(file => path.basename(file) === 'pom.xml');
    assert.deepEqual(poms, []);
    assert.deepEqual(JSON.parse(read(docsRoot, `${inputs}/release.json`)), RELEASE);
});

test('replaces the snapshot of the previous release', () => {
    const { docsRoot, bump } = repository();
    write(docsRoot, {
        'versioned_docs/version-1.26/intro.md': '# Old\n',
        'versioned_sidebars/version-1.26-sidebars.json': '{}\n',
        'versioned_inputs/1.26/release.json': '{}\n',
        'versions.json': '["1.26"]\n',
    });

    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus() });

    assert.deepEqual(fs.readdirSync(path.join(docsRoot, 'versioned_docs')), ['version-1.27']);
    assert.deepEqual(fs.readdirSync(path.join(docsRoot, 'versioned_sidebars')), ['version-1.27-sidebars.json']);
    assert.deepEqual(fs.readdirSync(path.join(docsRoot, 'versioned_inputs')), ['1.27']);
    assert.deepEqual(JSON.parse(read(docsRoot, 'versions.json')), ['1.27']);
});

test('cuts a patch release into the same version', () => {
    const { repo, docsRoot, bump } = repository();
    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus() });
    commit(repo, { 'docs/docs/intro.md': '# Intro, fixed\n' }, 'a fix');
    git(repo, 'tag', '1.27.1');
    const patchBump = commit(repo, { 'docs/docs/get-started.md': page('1.27.1') }, 'docu: update versions to 1.27.1');

    const release = { versions: { ...RELEASE.versions, core: '1.27.1' } };
    const label = cutSnapshot({ docsRoot, tag: '1.27.1', release, apply: [patchBump], docusaurus: fakeDocusaurus() });

    assert.equal(label, '1.27');
    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/intro.md'), '# Intro, fixed\n');
    assert.deepEqual(JSON.parse(read(docsRoot, 'versioned_inputs/1.27/release.json')), release);
});

test('writes nothing when the page changes do not apply to the tag', () => {
    const { repo, docsRoot } = repository();
    const conflicting = commit(repo, { 'docs/docs/unreleased.md': '# Changed after the release\n' }, 'edits a page the tag does not have');

    assert.throws(
        () => cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [conflicting], docusaurus: fakeDocusaurus() }),
        new RegExp(`The page changes of ${conflicting} do not apply to 1.27.0`));
    VERSIONED.forEach(file => assert.ok(!fs.existsSync(path.join(docsRoot, file)), file));
    assert.equal(worktrees(repo), 1);
});

test('writes nothing when the pages of the tag do not expand', () => {
    const { repo, docsRoot } = repository();
    commit(repo, { 'docs/docs/intro.md': '# Intro\n\nSee [Get Started](/get-started).\n' }, 'absolute link');
    git(repo, 'tag', '1.27.1');
    const calls = [];

    assert.throws(
        () => cutSnapshot({ docsRoot, tag: '1.27.1', release: RELEASE, docusaurus: fakeDocusaurus(calls) }),
        /Expanding the pages of 1\.27\.1 failed/);
    assert.equal(calls.length, 0);
    VERSIONED.forEach(file => assert.ok(!fs.existsSync(path.join(docsRoot, file)), file));
    assert.equal(worktrees(repo), 1);
});

test('rejects an invalid release record, an unknown tag and a commit that changes no page', () => {
    const { repo, docsRoot, bump } = repository();
    const other = commit(repo, { 'README.md': 'readme\n' }, 'no page');
    const cut = options => () => cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, docusaurus: fakeDocusaurus(), ...options });

    assert.throws(cut({ release: { versions: { ...RELEASE.versions, beta: '1.27.0' } } }), /versions\.beta is "1\.27\.0", expected X\.Y\.Z-betaN/);
    assert.throws(cut({ tag: '9.9.9' }), /Unknown tag: 9\.9\.9/);
    assert.throws(cut({ apply: ['no-such-commit'] }), /Unknown commit: no-such-commit/);
    assert.throws(cut({ apply: [bump, other] }), new RegExp(`${other} changes no page in docs/docs`));
    VERSIONED.forEach(file => assert.ok(!fs.existsSync(path.join(docsRoot, file)), file));
    assert.equal(worktrees(repo), 1);
});

test('rejects a tag whose pages cannot be expanded', () => {
    const { repo, docsRoot } = repository();
    commit(repo, { 'docs/scripts/expand.mjs': null }, 'no expansion');
    git(repo, 'tag', 'old');

    assert.throws(
        () => cutSnapshot({ docsRoot, tag: 'old', release: RELEASE, docusaurus: fakeDocusaurus() }),
        /old has no docs\/scripts\/expand\.mjs/);
    assert.equal(worktrees(repo), 1);
});

test('removes the temporary worktree and leaves the linked node_modules alone', () => {
    const { repo, docsRoot, bump } = repository();
    write(docsRoot, { 'node_modules/marker/index.js': 'keep\n' });
    const calls = [];

    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus(calls) });

    assert.ok(!fs.existsSync(calls[0].cwd));
    assert.equal(read(docsRoot, 'node_modules/marker/index.js'), 'keep\n');
    assert.equal(worktrees(repo), 1);
});

test('applies several commits in order, and only their page changes', () => {
    const { repo, docsRoot, bump } = repository();
    const second = commit(repo, {
        'docs/docs/intro.md': '# Intro, fixed after the release\n',
        'docs/snippets/core/src/main/java/FirstCall.java': 'class FirstCall { /* changed on main */ }\n',
    }, 'docs-only fix, with a snippet change');

    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump, second], docusaurus: fakeDocusaurus() });

    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/get-started.md'), page('1.27.0'));
    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/intro.md'), '# Intro, fixed after the release\n');
    assert.equal(read(docsRoot, 'versioned_inputs/1.27/snippets/core/src/main/java/FirstCall.java'), 'class FirstCall {}\n');
});

test('rejects a snapshot whose Get Started page shows other versions than the release', () => {
    const { repo, docsRoot } = repository();

    assert.throws(
        () => cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, docusaurus: fakeDocusaurus() }),
        /stableVersion is 1\.26\.0, but the core release is 1\.27\.0\nPass the commit that updated the versions/);
    VERSIONED.forEach(file => assert.ok(!fs.existsSync(path.join(docsRoot, file)), file));
    assert.equal(worktrees(repo), 1);
});

test('rejects a revision that is not a tag', () => {
    const { repo, docsRoot } = repository();

    assert.throws(() => cutSnapshot({ docsRoot, tag: 'main', release: RELEASE, docusaurus: fakeDocusaurus() }), /Unknown tag: main/);
    assert.equal(worktrees(repo), 1);
});

test('keeps the previous snapshot when docusaurus does not create the new one', () => {
    const { repo, docsRoot, bump } = repository();
    const previous = {
        'versioned_docs/version-1.26/intro.md': '# Old\n',
        'versioned_sidebars/version-1.26-sidebars.json': '{}\n',
        'versioned_inputs/1.26/release.json': '{}\n',
        'versions.json': '["1.26"]\n',
    };
    write(docsRoot, previous);
    const withoutSidebar = (args, cwd) => {
        fakeDocusaurus()(args, cwd);
        fs.rmSync(path.join(cwd, 'versioned_sidebars'), { recursive: true });
    };

    assert.throws(
        () => cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: withoutSidebar }),
        /docusaurus docs:version did not create versioned_sidebars\/version-1\.27-sidebars\.json/);
    Object.entries(previous).forEach(([file, content]) => assert.equal(read(docsRoot, file), content, file));
    assert.ok(!fs.existsSync(path.join(docsRoot, 'versioned_docs/version-1.27')));
    assert.equal(worktrees(repo), 1);
});

test('keeps the line endings of the tag when git converts them on checkout', () => {
    const { repo, docsRoot, bump } = repository();
    git(repo, 'config', 'core.autocrlf', 'true');

    cutSnapshot({ docsRoot, tag: '1.27.0', release: RELEASE, apply: [bump], docusaurus: fakeDocusaurus() });

    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/intro.md'), '# Intro\n\nSee [Get Started](get-started.md).\n');
    assert.equal(read(docsRoot, 'versioned_docs/version-1.27/get-started.md'), page('1.27.0'));
});

test('the command line needs a tag and valid release versions', () => {
    const script = path.join(path.dirname(fileURLToPath(import.meta.url)), 'snapshot.mjs');
    const run = args => spawnSync(process.execPath, [script, ...args], { encoding: 'utf8' });

    const noTag = run(['--core', '1.27.0']);
    assert.equal(noTag.status, 1);
    assert.match(noTag.stderr, /--tag is required/);

    const noBeta = run(['--tag', '1.27.0', '--core', '1.27.0', '--community', '1.27.0-beta37', '--spring', '1.27.0-beta37']);
    assert.equal(noBeta.status, 1);
    assert.match(noBeta.stderr, /versions\.beta is undefined, expected X\.Y\.Z-betaN/);
});
