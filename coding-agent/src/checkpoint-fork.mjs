import fs from 'node:fs/promises';
import path from 'node:path';
import { createHash, randomUUID } from 'node:crypto';
import { validatePath } from './repo-nav.mjs';

const digest = data => createHash('sha256').update(data).digest('hex');
const hex = /^[a-f0-9]{64}$/;
const maxBytes = 128 * 1024;
function id(value) {
  if (typeof value !== 'string' || !hex.test(value)) throw new Error('Invalid checkpoint ID');
  return value;
}
function label(value) {
  if (typeof value !== 'string' || !/^[\w-]{1,128}$/.test(value)) throw new Error('Invalid session or turn ID');
  return value;
}
async function directory(storeDir, create=false) {
  if (typeof storeDir !== 'string' || !storeDir.trim() || storeDir.split(/[\\/]/).includes('..')) throw new Error('Invalid store path');
  const full = path.resolve(storeDir);
  let current = path.parse(full).root;
  for (const part of full.slice(current.length).split(path.sep).filter(Boolean)) {
    current = path.join(current,part);
    if (create) {
      try { await fs.mkdir(current,{mode:0o700}); }
      catch (error) { if (error.code !== 'EEXIST') throw error; }
    }
    const stat = await fs.lstat(current);
    if (!stat.isDirectory() || stat.isSymbolicLink()) throw new Error('Invalid or linked store path');
  }
  return full;
}
function snapshot({sessionId,turnId,stepIndex,workspaceHashes,summary='',parentCheckpointId=null,reason='',nonce}) {
  label(sessionId); label(turnId);
  if (parentCheckpointId !== null) id(parentCheckpointId);
  if (!Number.isSafeInteger(stepIndex) || stepIndex < 0 || typeof summary !== 'string' || summary.length > 4096 ||
      typeof reason !== 'string' || reason.length > 512 || typeof nonce !== 'string' || !/^[a-f0-9-]{36}$/.test(nonce)) throw new Error('Invalid checkpoint metadata');
  if (!workspaceHashes || ![Object.prototype,null].includes(Object.getPrototypeOf(workspaceHashes)) || Object.keys(workspaceHashes).length > 256) throw new Error('Invalid workspace hashes');
  const hashes = Object.fromEntries(Object.keys(workspaceHashes).sort().map(file=>{
    validatePath(file,false);
    const hash = workspaceHashes[file];
    if (file.length > 512 || path.posix.normalize(file) !== file || file.endsWith('/') || typeof hash !== 'string' || !hex.test(hash)) throw new Error('Invalid workspace hash');
    return [file,hash];
  }));
  const body = {version:1,nonce,sessionId,turnId,stepIndex,workspaceHashes:Object.freeze(hashes),summary,parentCheckpointId,reason};
  const sha256 = digest(JSON.stringify(body));
  return Object.freeze({...body,checkpointId:sha256,sha256});
}
async function read(dir, checkpointId) {
  const file = path.join(dir,id(checkpointId)+'.json');
  const stat = await fs.lstat(file);
  if (!stat.isFile() || stat.isSymbolicLink() || stat.nlink !== 1 || stat.size > maxBytes) throw new Error('Invalid checkpoint file');
  const bytes = await fs.readFile(file);
  const record = snapshot(JSON.parse(bytes.toString('utf8')));
  if (record.checkpointId !== checkpointId || !bytes.equals(Buffer.from(JSON.stringify(record)))) throw new Error('Checkpoint integrity failure');
  return record;
}
async function publish(storeDir, fields) {
  const record = snapshot({...fields,nonce:randomUUID()});
  const bytes = Buffer.from(JSON.stringify(record));
  if (bytes.length > maxBytes) throw new Error('Checkpoint size limit exceeded');
  const dir = await directory(storeDir,true);
  const temp = path.join(dir,record.nonce+'.tmp');
  const handle = await fs.open(temp,'wx',0o600);
  try {
    try { await handle.writeFile(bytes); await handle.sync(); }
    finally { await handle.close(); }
    // link publishes only a complete file and fails rather than replacing an existing ID.
    await fs.link(temp,path.join(dir,record.checkpointId+'.json'));
  } finally { await fs.unlink(temp); }
  return record;
}
export async function listLineage({storeDir,checkpointId}) {
  const dir = await directory(storeDir);
  const seen = new Set(), chain = [];
  let current = id(checkpointId);
  while (current !== null) {
    if (seen.has(current)) throw new Error('Checkpoint lineage cycle');
    seen.add(current);
    const record = await read(dir,current);
    chain.push(record);
    current = record.parentCheckpointId;
  }
  return chain.reverse();
}
export async function saveCheckpoint({storeDir,sessionId,turnId,stepIndex,workspaceHashes,summary,parentCheckpointId=null}) {
  if (parentCheckpointId !== null) await listLineage({storeDir,checkpointId:parentCheckpointId});
  return publish(storeDir,{sessionId,turnId,stepIndex,workspaceHashes,summary,parentCheckpointId});
}
export async function forkFromCheckpoint({storeDir,sourceCheckpointId,newSessionId,reason=''}) {
  label(newSessionId);
  const chain = await listLineage({storeDir,checkpointId:sourceCheckpointId});
  if (chain.some(item=>item.sessionId === newSessionId)) throw new Error('Fork requires a new session');
  return publish(storeDir,{...chain.at(-1),sessionId:newSessionId,parentCheckpointId:sourceCheckpointId,reason});
}
