#!/usr/bin/env node
// `npm run start`: expands the pages, starts the Docusaurus dev server on the expanded pages, and expands them again
// whenever a page, a snippet module or docs/release.json changes, so the browser shows every change live.

import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import { expandDocs, watchDocs } from './expand.mjs';

expandDocs();
const stopWatching = watchDocs();
const docusaurus = createRequire(import.meta.url).resolve('@docusaurus/core/bin/docusaurus.mjs');
const server = spawn(process.execPath, [docusaurus, 'start', ...process.argv.slice(2)], { stdio: 'inherit' });
for (const signal of ['SIGINT', 'SIGTERM']) {
    process.on(signal, () => server.kill(signal));
}
server.on('exit', (code, signal) => {
    stopWatching();
    process.exitCode = code ?? (signal ? 1 : 0);
});
