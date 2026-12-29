#!/usr/bin/env node
// `npm run reference`: writes the reference data that the reference blocks of the pages show (the builder options and
// capabilities of the integration classes) into `docs/.generated/reference`, with the generator in
// `docs/tools/reference-generator`. It reads the Java sources of the repository without building them, in a few
// seconds. It needs Java 17 or later; Maven comes with the repository (`mvnw`).

import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const repository = path.dirname(path.dirname(path.dirname(fileURLToPath(import.meta.url))));
const windows = process.platform === 'win32';
const result = spawnSync(
    windows ? 'mvnw.cmd' : './mvnw',
    ['-q', '-Pdocs', '-pl', 'docs/tools/reference-generator', 'compile', 'exec:java'],
    { cwd: repository, stdio: 'inherit', shell: windows },
);
if (result.error) {
    console.error(`Could not start Maven: ${result.error.message}`);
}
process.exitCode = result.status ?? 1;
