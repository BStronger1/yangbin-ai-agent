import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {randomUUID, createHash} from 'node:crypto';
import {nativeDirectory} from '../native-directory.mjs';
import {CandidateWorkspace} from '../candidate-workspace.mjs';
import {LocalDirectory} from '../../yangbin-ai-agent-frontend/src/local-directory.js';

const hash = value => createHash('sha256').update(value).digest('hex');
async function fixture(t) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'wave13-policy-bridge-'));
  t.after(() => fs.rm(root, {recursive:true, force:true}));
  const repo = path.join(root, 'repo'); await fs.mkdir(repo);
  const directory = await nativeDirectory(repo);
  return {root, repo, directory};
}
test('actual local policy snapshot is bounded, read-only and rejects linked policy', async t => {
  const {repo,directory} = await fixture(t);
  assert.deepEqual(JSON.parse(await directory.execute('policy_snapshot')), {version:1,missing:true});
  const policy = '{"protectedPaths":["部署/**"],"maxFilesModifiedPerTurn":2}';
  const file = path.join(repo,'.yangbin-policy.json'); await fs.writeFile(file,policy);
  assert.equal(Buffer.from(JSON.parse(await directory.execute('policy_snapshot')).contentBase64,'base64').toString(),policy);
  assert.equal(directory.observed.size,0);
  await fs.writeFile(file,' '.repeat(32769));
  await assert.rejects(directory.execute('policy_snapshot'),/32 KiB/);
  await fs.unlink(file); await fs.writeFile(path.join(repo,'source.json'),'{}');
  await fs.link(path.join(repo,'source.json'),file);
  await assert.rejects(directory.execute('policy_snapshot'),/Linked/);
  await fs.unlink(file);
  await fs.symlink(repo,file,'junction');
  await assert.rejects(directory.execute('policy_snapshot'),/Linked/);
});
test('browser file-handle bridge previews exact bytes without observing and refuses stale write', async t => {
  const {repo,directory:native} = await fixture(t);
  const directory = new LocalDirectory(native.handle);
  await fs.writeFile(path.join(repo,'a.txt'),'中文 old');
  const args={path:'a.txt',oldText:'old',newText:'新'};
  const prepared=JSON.parse(await directory.execute('policy_prepare',{operation:'edit',arguments:args}));
  assert.equal(prepared.bytesWritten,Buffer.byteLength('中文 新'));
  assert.equal(prepared.beforeHash,hash('中文 old'));
  assert.equal(directory.observed.size,0);
  await directory.read('a.txt');
  await fs.writeFile(path.join(repo,'a.txt'),'external');
  await assert.rejects(directory.execute('edit',{...args,policyBeforeHash:prepared.beforeHash}),error=>error.mutationReceipt?.effect==='NO_EFFECT');
  const fresh=JSON.parse(await directory.execute('policy_prepare',{operation:'write',arguments:{path:'new.txt',content:'hello'}}));
  assert.equal(fresh.beforeHash,null); assert.equal(fresh.bytesWritten,5);
  assert.deepEqual((await fs.readdir(repo)).sort(),['a.txt']);
});
test('native ranged edit preview counts whole UTF-8 output and enforces its version', async t => {
  const {repo,directory}=await fixture(t);
  const before='前'.repeat(30000)+'\nold old';
  await fs.writeFile(path.join(repo,'large.txt'),before);
  await directory.execute('read',{path:'large.txt',paged:true,offset:1});
  const args={path:'large.txt',offset:1,charOffset:4,oldText:'old',newText:'新'};
  const prepared=JSON.parse(await directory.execute('policy_prepare',{operation:'edit',arguments:args}));
  assert.equal(prepared.bytesWritten,Buffer.byteLength('前'.repeat(30000)+'\nold 新'));
  await directory.execute('edit',{...args,policyBeforeHash:prepared.beforeHash});
  assert.equal(await fs.readFile(path.join(repo,'large.txt'),'utf8'),'前'.repeat(30000)+'\nold 新');
  await assert.rejects(directory.execute('edit',{...args,policyBeforeHash:prepared.beforeHash}),error=>error.mutationReceipt?.effect==='NO_EFFECT');
});
test('candidate previews use staged content and create no journal; stale versions have NO_EFFECT', async t => {
  const {root,repo,directory}=await fixture(t);
  const candidate=new CandidateWorkspace({state:path.join(root,'state'),identity:['owner','turn'],directory});
  await fs.writeFile(path.join(repo,'a.txt'),'original'); await candidate.read({path:'a.txt'});
  const args={path:'a.txt',content:'staged'};
  const prepare=JSON.parse(await candidate.policyPrepare({operation:'write',arguments:args}));
  assert.equal(await fs.stat(candidate.root).catch(()=>null),null);
  await candidate.propose('write',{...args,policyBeforeHash:prepare.beforeHash},randomUUID(),async()=>{});
  const edit={path:'a.txt',oldText:'staged',newText:'修订'};
  const second=JSON.parse(await candidate.policyPrepare({operation:'edit',arguments:edit}));
  assert.equal(second.beforeHash,hash('staged')); assert.equal(second.bytesWritten,6);
  await assert.rejects(candidate.propose('edit',{...edit,policyBeforeHash:prepare.beforeHash},randomUUID(),async()=>{}),error=>error.mutationReceipt?.effect==='NO_EFFECT');
  await candidate.propose('edit',{...edit,policyBeforeHash:second.beforeHash},randomUUID(),async()=>{});
  assert.equal(await candidate.read({path:'a.txt'}),'修订');
  assert.equal(await fs.readFile(path.join(repo,'a.txt'),'utf8'),'original');
});
