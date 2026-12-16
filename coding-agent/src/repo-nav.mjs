import fs from 'node:fs/promises';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import vm from 'node:vm';
import { atomicReplace, fileHash } from './file-operations.mjs';

const protectedPart = part => /^\.coding-write-/i.test(part) || /^(\.git|\.ssh|\.aws|\.codex|\.pi|node_modules)$/i.test(part) || /^\.env(?:\.|$)/i.test(part) || /^(credentials|auth|secrets)(?:\.|$)/i.test(part) || /\.(pem|key|p12|pfx)$/i.test(part);
const ignored = new Set(['.git', 'node_modules', 'dist', 'target', '__pycache__']);
const bounded = (value, fallback, min, max) => Number.isFinite(Number(value)) ? Math.max(min, Math.min(max, Math.trunc(Number(value)))) : fallback;
export function validatePath(value, root = true) {
  if (typeof value !== 'string' || !value || value.startsWith('-') || value.includes('..') || value.includes('\0') || value.includes('\\') || value.includes(':') || path.isAbsolute(value)) throw new Error('Invalid relative workspace path');
  if (value.split('/').some(part => part.startsWith('-') || protectedPart(part) || /[. ]$/.test(part) && part !== '.' || /^(con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(part))) throw new Error('Protected path rejected');
  if (!root && value.split('/').every(part => !part || part === '.')) throw new Error('A workspace file path is required');
  return value;
}
export async function confined(workspace, relPath, resolve, allowMissing = false) {
  validatePath(relPath);
  const root = await fs.realpath(workspace);
  const location = path.resolve(root, relPath);
  if (location !== root && !location.startsWith(root + path.sep)) throw new Error('Workspace escape rejected');
  let current = root;
  for (const part of relPath.split('/').filter(p => p && p !== '.')) {
    current = path.join(current, part);
    let stat;
    try { stat = await fs.lstat(current); } catch(error) { if(allowMissing && error.code==='ENOENT')continue; throw error; }
    if (stat.isSymbolicLink() || !stat.isDirectory() && stat.nlink > 1) throw new Error('Linked paths are not allowed');
    const real = await fs.realpath(current);
    if (real !== root && !real.startsWith(root + path.sep)) throw new Error('Workspace escape rejected');
  }
  if (resolve && path.resolve(await resolve(relPath)) !== location) throw new Error('Workspace resolver mismatch');
  return location;
}
export async function* walk({workspace, resolve, path: relPath = '.', signal, acceptFile}) {
  const root = await fs.realpath(workspace);
  const first = await confined(root, relPath, resolve);
  async function* visit(location) {
    signal?.throwIfAborted();
    const stat = await fs.lstat(location);
    if (stat.isSymbolicLink() || !stat.isDirectory() && stat.nlink > 1) return;
    if (stat.isDirectory()) {
      const entries = await fs.readdir(location, {withFileTypes:true});
      entries.sort((a,b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
      for (const entry of entries) {
        if (protectedPart(entry.name) || ignored.has(entry.name.toLowerCase()) || entry.isSymbolicLink()) continue;
        try { yield* visit(path.join(location, entry.name)); }
        catch (error) { if (!['ENOENT','EACCES','EPERM'].includes(error.code)) throw error; }
      }
    } else if (stat.isFile() && stat.size <= 1024 * 1024) {
      const relative = path.relative(root, location).split(path.sep).join('/');
      if (acceptFile && !acceptFile(relative)) return;
      await confined(root, relative, resolve);
      const data = await fs.readFile(location);
      if (data.length <= 1024 * 1024 && !data.includes(0)) yield {path:relative, text:data.toString('utf8')};
    }
  }
  yield* visit(first);
}
function globPattern(glob) {
  if (glob == null) return null;
  if (typeof glob !== 'string' || glob.length > 256 || glob.includes('\0')) throw new Error('Invalid glob filter');
  return new RegExp('^' + glob.split('').map(c => c === '*' ? '.*' : c === '?' ? '.' : c.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&')).join('') + '$');
}
export async function codeSearch({workspace, resolve, query, path: relPath = '.', regex = false, caseSensitive = false, glob = null, maxMatches = 80, contextLines = 1, signal}) {
  if (typeof query !== 'string' || !query || query.length > (regex ? 256 : 8192)) throw new Error(regex ? 'Regex must contain 1..256 characters' : 'A nonempty search query is required (max 8192 characters)');
  const flags = caseSensitive ? '' : 'i';
  if (regex) { try { new RegExp(query, flags); } catch { throw new Error('Invalid regular expression'); } }
  const filter = globPattern(glob), max = bounded(maxMatches,80,1,200), context = bounded(contextLines,1,0,3);
  const result = {matches:[], truncated:false, filesScanned:0, matchCount:0};
  const needle = caseSensitive ? query : query.toLowerCase();
  for await (const file of walk({workspace,resolve,path:relPath,signal})) {
    if (filter && !filter.test(glob.includes('/') ? file.path : path.posix.basename(file.path))) continue;
    result.filesScanned++;
    const lines = file.text.split(/\r?\n/);
    let indices;
    if (regex) {
      // A length limit alone cannot prevent catastrophic regex backtracking.
      try { indices = vm.runInNewContext('const re = new RegExp(query, flags); lines.flatMap((text,index) => re.test(text) ? [index] : [])', {query,flags,lines}, {timeout:200}); }
      catch (error) { if (error.code === 'ERR_SCRIPT_EXECUTION_TIMEOUT') throw new Error('Regex search exceeded the per-file time budget; simplify the pattern'); throw error; }
    } else indices = lines.flatMap((text,index) => (caseSensitive ? text : text.toLowerCase()).includes(needle) ? [index] : []);
    for (const index of indices) {
      if (result.matches.length === max) { result.truncated=true; result.matchCount=result.matches.length; return result; }
      result.matches.push({path:file.path,line:index+1,text:lines[index],before:lines.slice(Math.max(0,index-context),index),after:lines.slice(index+1,index+1+context)});
    }
  }
  result.matchCount=result.matches.length;
  return result;
}
export function formatCodeSearch(result) {
  return result.matches.map(m => `${m.path}:${m.line}: ${m.text}${m.before.length ? '\n  before: '+m.before.join('\n  ') : ''}${m.after.length ? '\n  after: '+m.after.join('\n  ') : ''}`).join('\n') + `\n[${result.matchCount} matches; ${result.filesScanned} files scanned${result.truncated ? '; search truncated' : ''}]`;
}
const languages = {'.py':'Python','.js':'JavaScript','.jsx':'JavaScript','.mjs':'JavaScript','.cjs':'JavaScript','.ts':'TypeScript','.tsx':'TypeScript','.java':'Java','.go':'Go','.rs':'Rust','.c':'C','.h':'C/C++','.cc':'C++','.cpp':'C++','.hpp':'C++','.cxx':'C++'};
function symbolKind(line, language) {
  const s = line.trim();
  if (/^(\/\/|\/\*|\*|#)/.test(s)) return null;
  if (language === 'Python') return /^(?:async\s+)?def\s+\w+\s*\(/.test(s) ? 'function' : /^class\s+\w+/.test(s) ? 'class' : null;
  if (/^(JavaScript|TypeScript)$/.test(language)) {
    const match = s.match(/^(?:export\s+)?(?:default\s+)?(?:declare\s+)?(?:abstract\s+)?(class|interface|enum|type|(?:async\s+)?function)\b/);
    if (match) return match[1].includes('function') ? 'function' : match[1];
    return /^(?:export\s+)?(?:const|let|var)\s+\w+[^=]*=\s*(?:async\s+)?(?:\([^)]*\)|\w+)\s*(?::[^=]+)?=>/.test(s) ? 'function' : null;
  }
  if (language === 'Go') return /^type\s+\w+\s+(struct|interface)\b/.exec(s)?.[1] || (/^func\s/.test(s) ? 'function' : null);
  if (language === 'Rust') return /^(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:unsafe\s+)?(struct|enum|trait|impl|fn)\b/.exec(s)?.[1] || null;
  const type = /\b(class|interface|record|enum|struct)\s+\w+/.exec(s);
  if (type) return type[1];
  if (/^(?:if|for|while|switch|catch|return|throw|new|else|do)\b/.test(s) || s.split('{',1)[0].includes('=') || s.startsWith('@')) return null;
  if (/^(?:(?:public|protected|private|static|final|abstract|synchronized|native|default|inline|virtual|constexpr|extern)\s+)*(?:[\w$:<>,\[\]*&?]+\s+)+[\w$~]+\s*\([^;]*\)\s*(?:throws\s+[\w., ]+)?\s*(?:\{|;|$)/.test(s)) return 'method';
  return null;
}
export async function repoMap({workspace,resolve,path:relPath='.',maxFiles=120,maxChars=12000,signal}) {
  const fileLimit=bounded(maxFiles,120,1,1000), charLimit=bounded(maxChars,12000,1,1000000);
  const result={files:[],totalFiles:0,totalSymbols:0,truncated:false,text:''};
  const marker='[RepoMap truncated: file/character budget reached]';
  const lines=[];
  let chars=0;
  outer: for await (const file of walk({workspace,resolve,path:relPath,signal})) {
    const language=languages[path.extname(file.path).toLowerCase()];
    if (!language) continue;
    if (result.files.length===fileLimit) {result.truncated=true;break;}
    const header=`${file.path} (${language})`;
    if (chars+header.length+1+marker.length>charLimit) {result.truncated=true;break;}
    lines.push(header);chars+=header.length+1;
    const entry={path:file.path,language,symbols:[]};result.files.push(entry);
    for (const [index,line] of file.text.split(/\r?\n/).entries()) {
      const kind=symbolKind(line,language);if(!kind)continue;
      const symbol={line:index+1,kind,signature:line.trim()};
      const display=`  ${symbol.line} ${kind}: ${symbol.signature}`;
      if(chars+display.length+1+marker.length>charLimit){result.truncated=true;break outer;}
      entry.symbols.push(symbol);lines.push(display);chars+=display.length+1;result.totalSymbols++;
    }
  }
  result.totalFiles=result.files.length;
  if(result.truncated)lines.push(marker.slice(0,charLimit));
  result.text=lines.join('\n');return result;
}
function validateRef(ref) {
  if (ref == null) return;
  if (typeof ref!=='string' || !/^[A-Za-z0-9._/~^@-]{1,80}$/.test(ref) || ref.startsWith('-') || ref.includes('..') || ref.split('/').some(protectedPart)) throw new Error('Invalid or protected git ref');
}
async function git(workspace,args,signal,binary=false) {
  signal?.throwIfAborted();
  const root=await fs.realpath(workspace);
  const configCount=Number.parseInt(process.env.GIT_CONFIG_COUNT || '0',10);
  const env={...process.env,GIT_CEILING_DIRECTORIES:path.dirname(root),GIT_DISCOVERY_ACROSS_FILESYSTEM:'0',GIT_TERMINAL_PROMPT:'0',GIT_OPTIONAL_LOCKS:'0',GIT_LITERAL_PATHSPECS:'1',GIT_CONFIG_COUNT:String(configCount+1),[`GIT_CONFIG_KEY_${configCount}`]:'core.hooksPath',[`GIT_CONFIG_VALUE_${configCount}`]:process.platform==='win32'?'NUL':'/dev/null'};
  // Neither ancestor discovery nor inherited git plumbing may redirect a workspace operation.
  for(const name of ['GIT_DIR','GIT_WORK_TREE','GIT_COMMON_DIR','GIT_INDEX_FILE','GIT_OBJECT_DIRECTORY','GIT_ALTERNATE_OBJECT_DIRECTORIES','GIT_NAMESPACE'])delete env[name];
  return new Promise((resolve,reject) => execFile('git',args,{cwd:workspace,shell:false,timeout:10000,maxBuffer:1024*1024,signal,env,...(binary?{encoding:'buffer'}:{})},(error,stdout,stderr)=>{
    if(error){const failure=new Error(/not a git repository/i.test(stderr) ? 'Directory is not a git repository' : `Git operation failed: ${String(stderr || error.message).slice(0,500)}`);failure.cause=error;reject(failure);}else resolve(stdout);
  }));
}
async function assertRepositoryRoot(workspace,signal){
  const root=await fs.realpath(workspace),top=await fs.realpath((await git(root,['rev-parse','--show-toplevel'],signal)).trim());
  if(path.relative(root,top)!=='')throw new Error('Git repository root is outside the assigned workspace');
}
function cap(text,bytes=16*1024){const data=Buffer.from(text);return data.length<=bytes?text:data.subarray(0,bytes-30).toString('utf8')+'\n[Git output truncated]';}
export async function gitInspect({workspace,action,path:relPath=null,ref=null,limit=15,startLine=1,endLine=80,signal}) {
  if(!['status','diff','log','blame'].includes(action))throw new Error('Invalid git action');
  if(relPath!=null)validatePath(relPath,false);validateRef(ref);
  await assertRepositoryRoot(workspace,signal);
  if(relPath!=null)await confined(workspace,relPath,null,action==='diff' || action==='log');
  const refs=ref?[ref]:[], paths=relPath?['--',relPath]:[];
  if(action==='status')return cap(await git(workspace,['status','--short','--branch'],signal));
  if(action==='log')return cap(await git(workspace,['log','-n',String(bounded(limit,15,1,30)),'--date=short','--pretty=format:%h %ad %an %s',...refs,...paths],signal));
  if(action==='blame') {
    if(!relPath)throw new Error('git blame requires a file path');
    const source=await fs.readFile(await confined(workspace,relPath),'utf8');
    const lineCount=source ? source.split('\n').length-(source.endsWith('\n')?1:0) : 0;
    if(!lineCount)return 'Empty file: no lines to blame';
    const start=bounded(startLine,1,1,lineCount),end=bounded(endLine,Math.min(80,lineCount),start,Math.min(start+79,lineCount));
    return cap(await git(workspace,['blame','-L',`${start},${end}`,...refs,'--',relPath],signal));
  }
  // A directory pathspec can contain protected children; resolve every changed
  // file before any content-producing diff, including the no-path case.
  const changed=await git(workspace,['diff','--no-ext-diff','--no-textconv','--name-only','-z',...refs,...paths],signal);
  const safe=[];
  for(const candidate of changed.split('\0').filter(Boolean)) {
    signal?.throwIfAborted();
    try{validatePath(candidate,false);await confined(workspace,candidate,null,true);safe.push(candidate);}catch{}
  }
  if(!safe.length)return 'No unprotected changed files';
  const selected=['--',...safe];
  const stat=await git(workspace,['diff','--no-ext-diff','--no-textconv','--stat',...refs,...selected],signal);
  return cap(stat+'\n'+await git(workspace,['diff','--no-ext-diff','--no-textconv',...refs,...selected],signal));
}
export async function gitRollbackFile({workspace,resolve,path:relPath,signal,onDispatch,beforeWrite}) {
  validatePath(relPath,false);
  await assertRepositoryRoot(workspace,signal);
  const location=await confined(workspace,relPath,resolve),stat=await fs.stat(location);
  if(!stat.isFile())throw new Error('Rollback requires a tracked workspace file');
  await git(workspace,['ls-files','--error-unmatch','--',relPath],signal);
  const index=await git(workspace,['ls-files','--stage','--',relPath],signal);
  if(!/^100(?:644|755) [a-f0-9]+ 0\t[^\n]+\n?$/.test(index))throw new Error('Rollback requires a regular, unconflicted tracked file');
  const attributes=await git(workspace,['check-attr','-z','filter','--',relPath],signal);
  if(!['unspecified','unset'].includes(attributes.split('\0')[2]))throw new Error('Rollback refuses files with checkout filters');
  // Freeze the exact index blob before budgeting. A later index change cannot
  // enlarge the actual write, and no checkout filter or hook can mutate a peer.
  const objectId=index.split(' ')[1];
  const content=await git(workspace,['cat-file','blob',objectId],signal,true);
  const beforeHash=await fileHash(location);
  await beforeWrite?.(content);
  await atomicReplace({location,content,beforeHash,signal,onDispatch,resolve:()=>confined(workspace,relPath,resolve)});
  return {path:relPath,beforeHash,afterHash:createHash('sha256').update(content).digest('hex'),algorithm:'sha256'};
}
