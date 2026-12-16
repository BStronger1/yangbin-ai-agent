import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { buildSymbolDependencyGraph as build, extractContextSubgraph as extract } from '../src/symbol-graph.mjs';
import { saveCheckpoint, forkFromCheckpoint, listLineage } from '../src/checkpoint-fork.mjs';

async function fixture(t,files={}) {
  const workspace = await fs.mkdtemp(path.join(os.tmpdir(),'iter05-'));
  t.after(()=>fs.rm(workspace,{recursive:true,force:true}));
  for (const [name,text] of Object.entries(files)) {
    const file = path.join(workspace,name);
    await fs.mkdir(path.dirname(file),{recursive:true});
    await fs.writeFile(file,text);
  }
  return {workspace,storeDir:path.join(workspace,'checkpoints')};
}
const chain = {
  'src/page.ts': `import {render} from './view.js';\nexport function page() { return render(); }`,
  'src/view.ts': `export {format as render} from '../lib';`,
  'lib/index.js': `import './base.mjs';\nexport const format = () => 1;`,
  'lib/base.mjs': `export class Base {}`,
  'other.ts': `export const unrelated = 0;`,
};

test('ES imports, TS remapping, index, reexports and reverse links',async t=>{
  const graph = await build(await fixture(t,chain));
  assert.deepEqual(graph.imports['src/page.ts'],['src/view.ts']);
  assert.deepEqual(graph.importedBy['lib/index.js'],['src/view.ts']);
  assert.deepEqual(graph.symbols.format,['lib/index.js']);
  assert.equal(graph.edgeCount,3);
});
test('quoted examples do not add edges and requested names win tight budgets',async t=>{
  const graph = await build(await fixture(t,{
    'x.js':`const a = "import z from './z.js'"; export const target = 42;`, 'z.js':'export const z = 1;',
  }));
  assert.equal(graph.edgeCount,0);
  assert.equal(extract({graph,seedSymbols:['target'],maxChars:15}).text,'[0] x.js target');
});
test('Python absolute, relative, multi-import and alias',async t=>{
  const graph = await build(await fixture(t,{
    'pkg/a.py':'from . import b\nfrom pkg.c import run\nimport d as test, pkg.b',
    'pkg/b.py':'class Foo: pass','pkg/c.py':'async def run(): pass','d.py':'def helper(): pass',
  }));
  assert.deepEqual(graph.imports['pkg/a.py'],['d.py','pkg/b.py','pkg/c.py']);
  assert.deepEqual(graph.symbols.run,['pkg/c.py']);
});
test('Java package, explicit type, static import, ignoring literals and comments',async t=>{
  const graph = await build(await fixture(t,{
    'Root.java':'package a; import com.yangbin.Box; import static util.Math.sum; class Root { Peer p; String s="Other"; /* Other */ }',
    'Peer.java':'package a; record Peer() {}','Other.java':'package a; class Other {}',
    'Box.java':'package com.yangbin; public class Box {}','Math.java':'package util; public class Math { public static int sum() {return 1;} }',
  }));
  assert.deepEqual(graph.imports['Root.java'],['Box.java','Math.java','Peer.java']);
  assert.deepEqual(graph.symbols.sum,['Math.java']);
});
test('Go package and Rust module edges',async t=>{
  const graph = await build(await fixture(t,{
    'main.go':'package main\nimport (\n "example.org/foo/util"\n)\nfunc main() {}',
    'util/bar.go':'package util\nfunc Bar() {}','src/main.rs':'mod helper;\nuse crate::helper::foo;',
    'src/helper.rs':'pub fn foo() {}',
  }));
  assert.deepEqual(graph.imports['main.go'],['util/bar.go']);
  assert.deepEqual(graph.imports['src/main.rs'],['src/helper.rs']);
  assert.deepEqual(graph.symbols.foo,['src/helper.rs']);
});
test('BFS from symbols selects just two hops, repeatable compact text',async t=>{
  const graph = await build(await fixture(t,chain));
  const view = extract({graph,seedSymbols:['page']});
  assert.deepEqual(view.selectedFiles,['src/page.ts','src/view.ts','lib/index.js']);
  assert.deepEqual(view.omittedFiles,['lib/base.mjs','other.ts']);
  assert.deepEqual(view.hopDistribution,{0:1,1:1,2:1});
  assert.equal(view.edgeCount,2);
  assert.match(view.text,/format/);
  assert.deepEqual(view,extract({graph,seedFiles:['./src/page.ts']}));
  assert.equal(view.compressionRatio,1-Buffer.byteLength(view.text)/graph.sourceBytes);
});
test('bidirectional cycles, high in-degree first, zero-hop and absent seeds',async t=>{
  const graph = await build(await fixture(t,{
    'a.js':`import './b.js'; import './z.js'`,'b.js':`import './a.js'`,
    'z.js':'export const hub=1','c.js':`import './z.js'`,
  }));
  const seedFiles = ['a.js'];
  assert.deepEqual(extract({graph,seedFiles}).selectedFiles,['a.js','z.js','b.js','c.js']);
  assert.deepEqual(extract({graph,seedFiles,maxHops:0}).selectedFiles,seedFiles);
  assert.equal(extract({graph,seedSymbols:['unknown']}).text,'');
});
test('all small UTF-8 budgets preserve whole code points and byte bounds',async t=>{
  const graph = await build(await fixture(t,{'中文🌟.ts':'export const 你好 = 1;'}));
  for (let maxChars=0;maxChars<45;maxChars++) {
    const {text} = extract({graph,seedSymbols:['你好'],maxChars});
    assert.ok(Buffer.byteLength(text)<=maxChars);
    assert.ok(text.isWellFormed() && !text.includes('�'));
    if (maxChars===44) assert.match(text,/你好/);
  }
});
test('confined traversal skips protected, generated, non-source and binary files',async t=>{
  const scope = await fixture(t,{'a.py':'pass','target/a.js':'x','.ssh/b.py':'x','secrets.ts':'x','node_modules/c.ts':'x','d.java':'\0','x.txt':'x','z.ts':'x'});
  assert.deepEqual((await build(scope)).files,['a.py','z.ts']);
  assert.deepEqual((await build({...scope,maxFiles:1})).files,['a.py']);
  await assert.rejects(build({...scope,path:'../bad'}));
  await assert.rejects(build({...scope,path:'.ssh'}));
  await assert.rejects(build({...scope,resolve:()=>scope.workspace}),/resolver mismatch/);
  await assert.rejects(build({...scope,signal:AbortSignal.abort()}),{name:'AbortError'});
});
test('junctions and multiply linked files cannot enter the index',async t=>{
  const {workspace} = await fixture(t,{'src/index.js':'x','other/z.py':'x'});
  await fs.symlink(path.join(workspace,'other'),path.join(workspace,'src','alias'),'junction');
  await fs.link(path.join(workspace,'src','index.js'),path.join(workspace,'src','clone.js'));
  assert.deepEqual((await build({workspace,path:'src'})).files,[]);
  await assert.rejects(build({workspace,path:'src/alias'}),/Linked/);
  await assert.rejects(build({workspace:path.join(workspace,'src/alias')}),/Linked/);
});
test('model-free CLI graph accepts seed, rejects traversal and missing seed',async t=>{
  const {workspace} = await fixture(t,chain);
  const cli = fileURLToPath(new URL('../bin/yangbin-code.mjs',import.meta.url));
  const run = (...args)=>promisify(execFile)(process.execPath,[cli,'graph',...args,workspace]);
  const {stdout} = await run('--seed','src/page.ts');
  assert.match(stdout,/lib\/index.js format/);
  assert.doesNotMatch(stdout,/other.ts/);
  await assert.rejects(run('--seed','../page.ts'));
  await assert.rejects(run());
});

const input = {sessionId:'main',turnId:'t1',stepIndex:5,summary:'已验证',workspaceHashes:{'src/a.js':'a'.repeat(64)}};
const save = (storeDir,extra={})=>saveCheckpoint({storeDir,...input,...extra});
const fork = (storeDir,sourceCheckpointId,newSessionId='branch')=>forkFromCheckpoint({storeDir,sourceCheckpointId,newSessionId,reason:'test'});
const filename = (dir,record)=>path.join(dir,record.checkpointId+'.json');
test('atomic immutable checkpoint, no temporary files after concurrent saves',async t=>{
  const {storeDir} = await fixture(t);
  const records = await Promise.all(Array.from({length:6},()=>save(storeDir)));
  assert.equal(new Set(records.map(r=>r.checkpointId)).size,6);
  assert.equal((await fs.readdir(storeDir)).length,6);
  for (const r of records) {
    assert.match(r.sha256,/^[0-9a-f]{64}$/);
    assert.deepEqual(JSON.parse(await fs.readFile(filename(storeDir,r))),r);
    assert.throws(()=>{r.workspaceHashes.x='other';});
  }
});
test('fork and continuation preserve original bytes and resume root-to-tip',async t=>{
  const {storeDir} = await fixture(t);
  const root = await save(storeDir);
  const bytes = await fs.readFile(filename(storeDir,root));
  const child = await fork(storeDir,root.checkpointId);
  const tip = await save(storeDir,{sessionId:'branch',parentCheckpointId:child.checkpointId,stepIndex:6});
  assert.deepEqual(await fs.readFile(filename(storeDir,root)),bytes);
  assert.deepEqual(child.workspaceHashes,root.workspaceHashes);
  assert.equal(child.parentCheckpointId,root.checkpointId);
  assert.equal(child.sessionId,'branch');
  assert.deepEqual(await listLineage({storeDir,checkpointId:tip.checkpointId}),[root,child,tip]);
  await assert.rejects(fork(storeDir,tip.checkpointId,'main'));
});
test('modified ancestor blocks fork and lineage, including bogus self-cycle',async t=>{
  const {storeDir} = await fixture(t);
  const root = await save(storeDir), child = await fork(storeDir,root.checkpointId);
  await fs.writeFile(filename(storeDir,root),JSON.stringify({...root,parentCheckpointId:root.checkpointId}));
  await assert.rejects(listLineage({storeDir,checkpointId:child.checkpointId}),/integrity/);
  await assert.rejects(fork(storeDir,child.checkpointId,'other'),/integrity/);
  assert.equal((await fs.readdir(storeDir)).length,2);
});
test('missing source, byte changes and substituted records fail closed',async t=>{
  const {storeDir} = await fixture(t);
  const root = await save(storeDir);
  await assert.rejects(fork(storeDir,'0'.repeat(64)),{code:'ENOENT'});
  await fs.appendFile(filename(storeDir,root),' ');
  await assert.rejects(fork(storeDir,root.checkpointId),/integrity/);
  await fs.writeFile(filename(storeDir,root),JSON.stringify(await save(storeDir)));
  await assert.rejects(fork(storeDir,root.checkpointId),/integrity/);
});
test('path traversal and invalid state rejected before publication',async t=>{
  const {storeDir} = await fixture(t);
  for (const extra of [{sessionId:'../x'},{turnId:'bad/name'},{stepIndex:-1},{workspaceHashes:{'../a':'a'.repeat(64)}},{workspaceHashes:{a:'bad'}}]) await assert.rejects(save(storeDir,extra));
  await assert.rejects(fork(storeDir,'../x'));
  await assert.rejects(save(storeDir,{parentCheckpointId:'../x'}));
  await assert.rejects(fs.stat(storeDir),{code:'ENOENT'});
});
test('reject linked store directories and linked records',async t=>{
  const {storeDir,workspace} = await fixture(t);
  const root = await save(storeDir);
  const alias = path.join(workspace,'alias');
  await fs.symlink(storeDir,alias,'junction');
  await assert.rejects(save(alias),/linked/);
  await fs.link(filename(storeDir,root),path.join(workspace,'copy'));
  await assert.rejects(fork(storeDir,root.checkpointId),/Invalid checkpoint file/);
});
