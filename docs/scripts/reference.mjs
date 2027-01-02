#!/usr/bin/env node
// `npm run reference`: writes the reference data that the reference blocks of the pages show (the builder options and
// capabilities of the integration classes) into `docs/.generated/reference`, with the generator in
// `docs/tools/reference-generator`. It reads the Java sources of the repository without building them, in a few
// seconds. It needs Java 17 or later; Maven comes with the repository (`mvnw`). Arguments are passed to the generator,
// for example `npm run reference -- --verbose`.

import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const repository = path.dirname(path.dirname(path.dirname(fileURLToPath(import.meta.url))));
const windows = process.platform === 'win32';
// -am also builds the modules the generator's build needs (the parent POM and the test-retry module it inherits), so
// that a new version works before its first snapshot is published.
const build = spawnSync(
    windows ? 'mvnw.cmd' : './mvnw',
    ['-q', '-Pdocs', '-pl', 'docs/tools/reference-generator', '-am', 'compile'],
    { cwd: repository, stdio: 'inherit', shell: windows },
);
if (build.error || build.status !== 0) {
    if (build.error) {
        console.error(`Could not start Maven: ${build.error.message}`);
    }
    process.exit(build.status || 1);
}
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
const result = spawnSync(
    java,
    [
        '-cp', path.join('docs', 'tools', 'reference-generator', 'target', 'classes'),
        'dev.langchain4j.docs.reference.ReferenceGenerator',
        '--repository', '.',
        '--output', path.join('docs', '.generated', 'reference'),
        '--overrides', path.join('docs', 'reference'),
        ...process.argv.slice(2),
    ],
    { cwd: repository, stdio: 'inherit' },
);
if (result.error) {
    console.error(`Could not start Java: ${result.error.message}`);
}
process.exitCode = result.status ?? 1;
