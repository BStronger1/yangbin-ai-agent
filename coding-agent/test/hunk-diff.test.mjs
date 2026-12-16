import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {sha256} from '../src/file-operations.mjs';
import {parseUnifiedDiffHunks as parse, previewSelectiveHunkApply as preview, applySelectiveHunks as apply, rollbackHunkApply as rollback} from '../src/hunk-diff.mjs';

const diffText = `diff --git a/a.txt b/a.txt
--- a/a.txt
+++ b/a.txt
@@ -1,2 +1,3 @@ top
 line
-old
+new
+extra
@@ -4 +4,0 @@
-last
--- a/b.txt
+++ b/b.txt
@@ -1 +1 @@
-B
+C
`;
const ids = parse(diffText).map(h => h.hunkId);
const a = 'line\nold\nkeep\nlast\n', b = 'B\n';
const git = (cwd,...args) => execFileSync('git',args,{cwd,encoding:'utf8',env:Object.fromEntries(Object.entries(process.env).filter(([k])=>!/^GIT_/i.test(k)))}).trim();
async function setup(t) {
  const workspace = await fs.mkdtemp(path.join(os.tmpdir(),'hunk-'));
  t.after(()=>fs.rm(workspace,{recursive:true,force:true}));
  const file = name => path.join(workspace,name);
  const write = (name,text) => fs.writeFile(file(name+'.txt'),text);
  const read = name => fs.readFile(file(name+'.txt'),'utf8');
  await write('a',a); await write('b',b);
  return {workspace,file,read,write,diffText,acceptedHunkIds:ids,expectedBeforeHashes:{'a.txt':sha256(a),'b.txt':sha256(b)}};
}
function repo(root) {
  git(root,'init');
  git(root,'symbolic-ref','HEAD','refs/heads/main');
  git(root,'-c','core.autocrlf=false','add','a.txt','b.txt');
  git(root,'-c','user.name=Fixture','-c','user.email=fixture@example.invalid','-c','commit.gpgSign=false','commit','-m','fixture');
}
test('stable per-file IDs, metadata and deletion risk',()=>{
  const h = parse(diffText);
  assert.deepEqual(parse(diffText.replaceAll('\n','\r\n')),h);
  assert.deepEqual(h.map(x=>[x.filePath,x.oldStart,x.newStart,x.addedCount,x.removedCount]),[['a.txt',1,1,2,1],['a.txt',4,4,0,1],['b.txt',1,1,1,1]]);
  assert.match(ids[1],/^a\.txt#1:[a-f0-9]{8}$/); assert.deepEqual(h[1].riskFlags,['PURE_DELETE']);
  assert.notEqual(parse(diffText.replace('+new','+NEW'))[0].hunkId,ids[0]);
});
test('large hunk flagged',()=>assert.ok(parse(diffText.replace('+new','+'+'x'.repeat(66000)))[0].riskFlags.includes('LARGE_HUNK')));
test('protected, absolute, traversal, aliases and mismatched metadata fail closed',()=>{
  for (const name of ['.git/config','.env.local','a/b.KEY','../oops','C:/out','/root','dir\\name','CON','foo/.yangbin-policy.json','a//b'])
    assert.throws(()=>parse(diffText.replaceAll('a.txt',name)));
  assert.throws(()=>parse(diffText.replace('a/a.txt','a/wrong')));
});
test('reject truncated, overlapping and duplicate file sections',()=>{
  for (const d of [diffText.slice(0,-4),diffText.replace('-4 +4','-1 +2'),diffText+diffText]) assert.throws(()=>parse(d));
});
test('preview is read-only and does not shift later block when first is skipped',async t=>{
  const f=await setup(t), result=await preview({...f,acceptedHunkIds:[ids[1]]});
  assert.equal(result.files[0].content,'line\nold\nkeep\n'); assert.equal(result.files[0].afterSha256,sha256(result.files[0].content)); assert.equal(await f.read('a'),a);
});
test('apply only selected blocks, preserve rejected bytes and hashes',async t=>{
  const f=await setup(t), r=await apply({...f,acceptedHunkIds:[ids[0]]});
  assert.equal(r.effect,'COMMITTED'); assert.deepEqual(r.rejectedHunkIds,ids.slice(1)); assert.equal(await f.read('a'),'line\nnew\nextra\nkeep\nlast\n'); assert.equal(await f.read('b'),b);
  assert.equal(r.files[0].beforeSha256,sha256(a)); assert.equal(r.files[0].afterSha256,sha256(await f.read('a')));
});
test('empty selection is inert; unknown or duplicated IDs rejected',async t=>{
  const f=await setup(t); assert.equal((await apply({...f,acceptedHunkIds:[]})).effect,'NO_EFFECT');
  for (const acceptedHunkIds of [['fake'],[ids[0],ids[0]]]) await assert.rejects(apply({...f,acceptedHunkIds}));
});
test('context mismatch identifies exact block',async t=>{
  const f=await setup(t); await f.write('a',a.replace('line','LINE'));
  const r=await preview({...f,expectedBeforeHashes:undefined}); assert.equal(r.conflict,true); assert.deepEqual(r.conflictHunkIds,[ids[0]]);
});
test('later file removal mismatch writes nothing',async t=>{
  const f=await setup(t); await f.write('b','wrong\n'); const r=await apply({...f,expectedBeforeHashes:undefined});
  assert.equal(r.effect,'NO_EFFECT'); assert.deepEqual(r.conflictHunkIds,[ids[2]]); assert.equal(await f.read('a'),a); assert.equal(await f.read('b'),'wrong\n');
});
test('external drift outside hunk between preview and apply vetoes whole batch and branch',async t=>{
  const f=await setup(t); repo(f.workspace); assert.equal((await preview(f)).conflict,false); await f.write('b',b+'external\n');
  const r=await apply({...f,createBranchName:'fix/review'}); assert.equal(r.effect,'NO_EFFECT'); assert.deepEqual(r.conflictHunkIds,[ids[2]]); assert.equal(await f.read('a'),a); assert.equal(git(f.workspace,'branch','--list'),'* main');
});
test('isolated checkout and byte-exact rollback without committing changes',async t=>{
  const f=await setup(t); repo(f.workspace); const head=git(f.workspace,'rev-parse','HEAD');
  const receipt=await apply({...f,createBranchName:'review/iter-04'});
  assert.equal(receipt.branchCreated,'review/iter-04'); assert.equal(git(f.workspace,'branch','--show-current'),receipt.branchCreated); assert.equal(git(f.workspace,'rev-parse','HEAD'),head);
  assert.equal(await f.read('a'),'line\nnew\nextra\nkeep\n'); assert.equal(await f.read('b'),'C\n');
  assert.equal((await rollback({...f,receipt})).effect,'COMMITTED'); assert.equal(await f.read('a'),a); assert.equal(await f.read('b'),b);
  await assert.rejects(rollback({...f,receipt}));
});
test('rollback prechecks every after hash and rejects tampered receipts',async t=>{
  const f=await setup(t), receipt=await apply(f), current=await f.read('a'); await f.write('b','external');
  await assert.rejects(rollback({...f,receipt:{...receipt,files:[]}}));
  assert.equal((await rollback({...f,receipt})).conflict,true); assert.equal(await f.read('a'),current); assert.equal(await f.read('b'),'external');
});
test('invalid and protected branch names',async t=>{
  const f=await setup(t); for(const createBranchName of ['main','MASTER','-f','a..b','a b','x;echo','x/'.repeat(33),'a//b','.bad','foo.lock','']) await assert.rejects(apply({...f,createBranchName}),/branch/);
});
test('existing branch not overwritten',async t=>{
  const f=await setup(t); repo(f.workspace); git(f.workspace,'branch','existing'); await assert.rejects(apply({...f,createBranchName:'existing'})); assert.equal(await f.read('a'),a);
});
test('nested directory cannot use parent repository',async t=>{
  const f=await setup(t); repo(f.workspace); const workspace=f.file('child'); await fs.mkdir(workspace);
  for(const name of ['a.txt','b.txt']) await fs.copyFile(f.file(name),path.join(workspace,name));
  await assert.rejects(apply({...f,workspace,createBranchName:'review'}),/root/); assert.equal(git(f.workspace,'branch','--show-current'),'main');
});
test('hardlinked file refused',async t=>{
  const f=await setup(t); await fs.link(f.file('b.txt'),f.file('alias')); await assert.rejects(apply(f),/Linked/); assert.equal(await f.read('a'),a);
});
test('zero count insertion, CRLF and missing final newline',async t=>{
  const f=await setup(t); await f.write('a','one\r\ntwo');
  const diffText='--- a/a.txt\n+++ b/a.txt\n@@ -0,0 +1 @@\n+zero\n@@ -2 +3 @@\n-two\n\\ No newline at end of file\n+end\n\\ No newline at end of file\n';
  await apply({workspace:f.workspace,diffText,acceptedHunkIds:parse(diffText).map(h=>h.hunkId)}); assert.equal(await f.read('a'),'zero\r\none\r\nend');
});
test('creation and deletion round trip',async t=>{
  const f=await setup(t), diffText='--- /dev/null\n+++ b/c.txt\n@@ -0,0 +1 @@\n+hello\n--- a/b.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-B\n';
  const receipt=await apply({workspace:f.workspace,diffText,acceptedHunkIds:parse(diffText).map(h=>h.hunkId)}); assert.equal(await f.read('c'),'hello\n'); await assert.rejects(f.read('b'));
  await rollback({...f,receipt}); assert.equal(await f.read('b'),b); await assert.rejects(f.read('c'));
});

test('a no-newline marker may not silently join unrelated source lines',async t=>{
  const f=await setup(t);
  const diffText='--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-line\n+edited\n\\ No newline at end of file\n';
  const result=await apply({...f,diffText,acceptedHunkIds:[parse(diffText)[0].hunkId]});
  assert.equal(result.conflict,true); assert.equal(await f.read('a'),a);
  assert.throws(()=>parse(diffText+'@@ -2 +2 @@\n-old\n+new\n'));
});
test('conflicting file and directory creations are rejected before checkout',async t=>{
  const f=await setup(t);
  const diffText=['fresh','fresh/child'].map(name=>`--- /dev/null\n+++ b/${name}\n@@ -0,0 +1 @@\n+text\n`).join('');
  await assert.rejects(apply({workspace:f.workspace,diffText,acceptedHunkIds:parse(diffText).map(h=>h.hunkId)}));
  await assert.rejects(fs.stat(f.file('fresh')), {code:'ENOENT'});
});
test('Git redirects and a changed checkout cannot redirect rollback',async t=>{
  const f=await setup(t); repo(f.workspace);
  const receipt=await apply({...f,createBranchName:'review/scope'});
  git(f.workspace,'checkout','-q','main');
  await assert.rejects(rollback({...f,receipt}),/branch changed/);
  assert.equal(await f.read('b'),'C\n');
});
