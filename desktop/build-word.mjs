// Inline the matching HarfBuzz binary. The opaque frame cannot fetch assets.
// Wrap the module (including its top-level await) in one classic script.
import { build } from 'esbuild';
import { readFile } from 'node:fs/promises';

const notices = await Promise.all(['LICENSE', 'THIRD_PARTY_NOTICES.md', 'licenses/HarfBuzz-COPYING.txt',
  'licenses/ECMA-376.md', 'licenses/MaterialSymbols-NOTICE.md'].map(name =>
  readFile('node_modules/@docx-editor.dev/core/' + name, 'utf8')));
const header = '/*! EigenPal DOCX core, bundled for Simmis.\n' +
  notices.join('\n').replaceAll('*/', '* /') + '\n*/';
await build({
  entryPoints: ['word-editor.js'], outfile: 'target/word-editor.js',
  bundle: true, minify: true, format: 'esm', legalComments: 'inline',
  loader: {'.wasm': 'dataurl'}, define: {'import.meta.url':'location.href'},
  banner: {js: header + '\n(async()=>{'}, footer: {js: '})();'}
});
