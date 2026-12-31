#!/usr/bin/env node
// Cuts the documentation snapshot of a release, which the site serves at `/` (main is served at `/next/`).
//
// The snapshot is made from the release tag, never from main, so it describes only what was released:
// 1. The tag is checked out into a temporary git worktree.
// 2. The page changes of each `--apply` commit are applied to it, for example the commit that updated the version
//    coordinates in the pages after the release (the tag still has the versions of the release before). If a change
//    does not apply cleanly, nothing is written.
// 3. `docs/release.json` is written with the released versions, the pages are expanded with the tag's own
//    `scripts/expand.mjs`, and `docusaurus docs:version <major.minor>` copies the expanded pages into a version.
// 4. That version replaces the one in this checkout: `versioned_docs`, `versioned_sidebars` and `versions.json`
//    hold only the latest release. The inputs it was made from (page sources, snippet modules, release record and
//    `langchain4j-bom/pom.xml`) go to `versioned_inputs/<major.minor>`, so the snapshot can be checked and made again
//    later. Their Maven files are saved as `pom.xml.txt`, so that tools that look for `pom.xml` files in the
//    repository (Renovate, the GitHub dependency graph, Dependabot alerts) do not treat the old copies as part of the
//    build.
//
// Usage: node scripts/snapshot.mjs --tag 1.26.0 --core 1.26.0 --beta 1.26.0-beta36 --community 1.26.0-beta36
//          --spring 1.26.0-beta36 [--apply <commit>]...

import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { checkRelease } from './expand.mjs';

const DOCS_ROOT = path.dirname(path.dirname(fileURLToPath(import.meta.url)));

const VERSIONED_FOLDERS = ['versioned_docs', 'versioned_sidebars', 'versioned_inputs'];
const INPUTS = ['docs', 'snippets', 'pom.xml', 'release.json', path.join('..', 'langchain4j-bom', 'pom.xml')];
const SAVED_POM = 'pom.xml.txt';

/**
 * Cuts the snapshot of `tag` into `docsRoot` (the `docs` folder of a checkout) and returns its version label.
 * `release` is the release record (`{versions: {core, beta, community, spring}}`), `apply` the commits whose page
 * changes are applied to the tag, and `docusaurus(args, cwd)` runs the Docusaurus CLI. Throws on any problem; this
 * checkout is changed only after every step in the tag copy has worked.
 */
export function cutSnapshot({ docsRoot = DOCS_ROOT, tag, release, apply = [], docusaurus = runDocusaurus }) {
    const problems = checkRelease(release, 'release');
    if (problems.length > 0) {
        throw new Error(problems.join('\n'));
    }
    const label = release.versions.core.split('.').slice(0, 2).join('.');
    const repo = git(docsRoot, 'rev-parse', '--show-toplevel').trim();
    const docsFolder = toPosix(path.relative(repo, docsRoot));
    const tagCommit = resolveCommit(repo, tag, 'tag');
    const patches = apply.map(commit => pageChanges(repo, resolveCommit(repo, commit, 'commit'), commit, docsFolder));

    const worktree = fs.mkdtempSync(path.join(os.tmpdir(), 'docs-snapshot-'));
    const tagDocs = path.join(worktree, docsFolder);
    const linkedModules = path.join(tagDocs, 'node_modules');
    try {
        git(repo, 'worktree', 'add', '--detach', worktree, tagCommit);
        if (!fs.existsSync(path.join(tagDocs, 'scripts', 'expand.mjs'))) {
            throw new Error(`${tag} has no ${docsFolder}/scripts/expand.mjs, so its pages cannot be expanded`);
        }
        for (const { commit, patch } of patches) {
            const result = spawnSync('git', ['-C', worktree, 'apply', '--whitespace=nowarn', '-'], { input: patch });
            if (result.status !== 0) {
                throw new Error(`The page changes of ${commit} do not apply to ${tag}:\n${result.stderr.toString().trim()}`);
            }
        }
        fs.writeFileSync(path.join(tagDocs, 'release.json'), `${JSON.stringify(release, null, 2)}\n`);
        for (const folder of [...VERSIONED_FOLDERS, 'versions.json']) {
            fs.rmSync(path.join(tagDocs, folder), { recursive: true, force: true });
        }
        fs.symlinkSync(path.join(docsRoot, 'node_modules'), linkedModules, 'dir');
        run(process.execPath, [path.join(tagDocs, 'scripts', 'expand.mjs')], tagDocs, `Expanding the pages of ${tag}`);
        docusaurus(['docs:version', label], tagDocs);

        for (const folder of [...VERSIONED_FOLDERS, 'versions.json']) {
            fs.rmSync(path.join(docsRoot, folder), { recursive: true, force: true });
        }
        copy(tagDocs, docsRoot, path.join('versioned_docs', `version-${label}`));
        copy(tagDocs, docsRoot, path.join('versioned_sidebars', `version-${label}-sidebars.json`));
        fs.writeFileSync(path.join(docsRoot, 'versions.json'), `${JSON.stringify([label], null, 2)}\n`);
        const inputs = path.join(docsRoot, 'versioned_inputs', label);
        for (const input of INPUTS.filter(input => fs.existsSync(path.join(tagDocs, input)))) {
            fs.cpSync(path.join(tagDocs, input), path.join(inputs, input.replace(/^(\.\.[\\/])+/, '')), { recursive: true });
        }
        renamePoms(inputs);
        return label;
    } finally {
        if (fs.lstatSync(linkedModules, { throwIfNoEntry: false })?.isSymbolicLink()) {
            fs.unlinkSync(linkedModules);
        }
        spawnSync('git', ['-C', repo, 'worktree', 'remove', '--force', worktree]);
        fs.rmSync(worktree, { recursive: true, force: true });
        spawnSync('git', ['-C', repo, 'worktree', 'prune']);
    }
}

function pageChanges(repo, sha, commit, docsFolder) {
    const patch = git(repo, 'diff', '--binary', `${sha}^`, sha, '--', `${docsFolder}/docs`);
    if (patch.length === 0) {
        throw new Error(`${commit} changes no page in ${docsFolder}/docs`);
    }
    return { commit, patch };
}

function resolveCommit(repo, ref, kind) {
    const result = spawnSync('git', ['-C', repo, 'rev-parse', '--verify', '--quiet', `${ref}^{commit}`]);
    if (result.status !== 0) {
        throw new Error(`Unknown ${kind}: ${ref}`);
    }
    return result.stdout.toString().trim();
}

function renamePoms(folder) {
    for (const entry of fs.readdirSync(folder, { withFileTypes: true })) {
        const file = path.join(folder, entry.name);
        if (entry.isDirectory()) {
            renamePoms(file);
        } else if (entry.name === 'pom.xml') {
            fs.renameSync(file, path.join(folder, SAVED_POM));
        }
    }
}

function copy(fromRoot, toRoot, relative) {
    const from = path.join(fromRoot, relative);
    if (!fs.existsSync(from)) {
        throw new Error(`docusaurus docs:version did not create ${toPosix(relative)}`);
    }
    fs.cpSync(from, path.join(toRoot, relative), { recursive: true });
}

function git(cwd, ...args) {
    return execFileSync('git', ['-C', cwd, ...args], { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });
}

function run(command, args, cwd, what) {
    const result = spawnSync(command, args, { cwd, stdio: 'inherit' });
    if (result.status !== 0) {
        throw new Error(`${what} failed (exit code ${result.status ?? result.signal})`);
    }
}

function runDocusaurus(args, cwd) {
    const docusaurus = createRequire(path.join(cwd, 'package.json')).resolve('@docusaurus/core/bin/docusaurus.mjs');
    run(process.execPath, [docusaurus, ...args], cwd, `docusaurus ${args.join(' ')}`);
}

function toPosix(file) {
    return file.split(path.sep).join('/');
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) {
    const { values } = parseArgs({
        options: {
            tag: { type: 'string' },
            core: { type: 'string' },
            beta: { type: 'string' },
            community: { type: 'string' },
            spring: { type: 'string' },
            apply: { type: 'string', multiple: true, default: [] },
        },
    });
    try {
        if (!values.tag) {
            throw new Error('--tag is required');
        }
        const { tag, apply, ...versions } = values;
        const label = cutSnapshot({ tag, release: { versions }, apply });
        console.log(`Cut the ${label} snapshot from ${tag}`);
    } catch (error) {
        console.error(error.message);
        process.exitCode = 1;
    }
}
