// Keep acceptance-build artifacts inside the explicitly authorized experiment directory.
// The production config's compressor hardcodes dist/, so replace only that hook.
import base from '../vite.config.js';
import { readdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { gzipSync } from 'node:zlib';

const receiptRoot = fileURLToPath(new URL('../../../../experiments/rag-hmmem/runs/phase1_benchmark_20261130/', import.meta.url));
let output;
export default {
  ...base,
  cacheDir: path.join(receiptRoot, 'vite-cache'),
  build: { ...base.build, outDir: path.join(receiptRoot, 'frontend-dist'), emptyOutDir: false },
  plugins: [
    ...base.plugins.filter(plugin => plugin.name !== 'precompress-static-assets'),
    {
      name: 'acceptance-precompress-static-assets',
      apply: 'build',
      configResolved(config) { output = path.resolve(config.root, config.build.outDir, 'assets'); },
      async closeBundle() {
        await Promise.all((await readdir(output)).filter(name => /\.(js|css)$/.test(name)).map(async name => {
          await writeFile(path.join(output, name + '.gz'), gzipSync(await readFile(path.join(output, name)), { level: 9 }));
        }));
      }
    }
  ]
};
