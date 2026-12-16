import fs from 'node:fs/promises';
import path from 'node:path/posix';
import { validatePath, walk } from './repo-nav.mjs';

const js = ['.js','.jsx','.mjs','.cjs','.ts','.tsx','.mts','.cts'];
const extensions = new Set([...js, '.py', '.java', '.go', '.rs']);
const compare = (a,b) => a < b ? -1 : a > b ? 1 : 0;
const sorted = items => [...new Set(items)].sort(compare);
const captures = (text, pattern) => Array.from(text.matchAll(pattern), m => m[1]);
function sourceFile(file) {
  if (!extensions.has(path.extname(file).toLowerCase()) || /[\r\n]/.test(file)) return false;
  try { validatePath(file, false); return true; } catch { return false; }
}

// Keep import literals, but mask comments and strings for identifier matching.
function parse(file, source) {
  const ext = path.extname(file).toLowerCase();
  const literals = ext === '.py' ? /"""[\s\S]*?"""|'''[\s\S]*?'''|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|#[^\n]*/g
    : /"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|`(?:\\[\s\S]|[^`\\])*`|\/\/[^\n]*|\/\*[\s\S]*?\*\//g;
  const blank = value => value.replace(/[^\n]/g,' ');
  const text = source.replace(literals, s => /^['"]/.test(s) && !s.startsWith('"""') && !s.startsWith("'''") ? s : blank(s));
  const code = text.replace(literals, blank);
  const dir = path.dirname(file);
  const refs = [];
  let names, pkg, types, identifiers;
  if (js.includes(ext)) {
    names = captures(code, /(?:^|[;}])\s*(?:export\s+)?(?:default\s+)?(?:declare\s+)?(?:abstract\s+|async\s+)?(?:class|interface|enum|type|function(?:\s*\*)?|const|let|var)\s+([\p{L}_$][\p{L}\p{N}_$]*)/gmu);
    const specs = new Set();
    for (const match of text.matchAll(/\b(?:from\s*|import\s*|require\s*\(\s*)['"](\.{1,2}\/[^'"\r\n]+)['"]/g)) {
      if (code[match.index] !== ' ') specs.add(match[1]);
    }
    for (const spec of specs) {
      const base = path.join(dir,spec);
      refs.push([base,...js.map(e=>base+e),...js.map(e=>base+'/index'+e),
        ...(/\.m?js$/.test(base) ? [base.replace(/js$/,'ts'),base.replace(/js$/,'tsx')] : [])]);
    }
  } else if (ext === '.py') {
    names = captures(code,/^(?:async\s+)?(?:class|def)\s+([\p{L}_][\p{L}\p{N}_]*)/gmu);
    const module = name => {
      const dots = name.match(/^\.*/)[0].length;
      const base = path.join(dots ? dir : '', '../'.repeat(Math.max(0,dots-1)), name.slice(dots).replaceAll('.','/'));
      refs.push([base+'.py',path.join(base,'__init__.py')]);
      return base;
    };
    for (const [,from,list] of code.matchAll(/^\s*(?:from\s+([.\w]+)\s+)?import\s+(\([^)]*\)|[^\n;]+)/gm)) {
      const base = from && module(from);
      for (const item of list.replace(/[()]/g,'').split(',')) {
        const name = item.trim().split(/\s+/)[0];
        if (!name || name === '*') continue;
        if (!from) module(name);
        else refs.push([path.join(base,name+'.py'),path.join(base,name,'__init__.py')]);
      }
    }
  } else if (ext === '.java') {
    pkg = code.match(/\bpackage\s+([\w.]+)\s*;/)?.[1] ?? '';
    types = captures(code,/\b(?:class|interface|enum|record)\s+([\w$]+)/g);
    const methods = captures(code,/\b(?:public|private|protected|static|final|abstract|default)\b([\w$<>,.\[\] \t?]{1,512})\(/g);
    names = [...types,...methods.map(head=>head.trim().split(/\s+/).at(-1)).filter(Boolean)];
    for (const spec of captures(code,/\bimport\s+(?:static\s+)?([\w$.*]+)\s*;/g)) refs.push(spec);
    identifiers = new Set(code.replace(/\b(?:package|import)\s+[^;]+;/g,'').match(/[\w$]+/g));
  } else if (ext === '.go') {
    names = captures(code,/^\s*(?:func|type|const|var)\s+(?:\([^)]*\)\s*)?(\w+)/gm);
    for (const block of captures(text,/^\s*import\s+(\([^)]*\)|[^\n]+)/gm)) refs.push(...captures(block,/"([^"\n]+)"/g));
  } else {
    names = captures(code,/^\s*(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:unsafe\s+)?(?:fn|struct|enum|trait|type|const|static)\s+(\w+)/gm);
    for (const [,kind,name] of code.matchAll(/\b(mod\s+|use\s+(?:crate|self)::)(\w+)/g)) {
      const bases = kind.includes('crate') ? ['src','.'] : [dir,file.slice(0,-3)];
      refs.push(bases.flatMap(base=>[path.join(base,name+'.rs'),path.join(base,name,'mod.rs')]));
    }
  }
  return {file, ext, names:sorted(names), refs, pkg, types, identifiers};
}

export async function buildSymbolDependencyGraph({workspace, resolve, path: relPath='.', maxFiles=200, signal}) {
  const limit = Math.min(1000,Math.max(0,Math.trunc(Number(maxFiles)) || 0));
  const nodes = new Map();
  let sourceBytes = 0;
  signal?.throwIfAborted();
  validatePath(relPath);
  if ((await fs.lstat(workspace)).isSymbolicLink()) throw new Error('Linked workspace rejected');
  if (limit) for await (const {path:file,text} of walk({workspace,resolve,path:relPath,signal,acceptFile:sourceFile})) {
    signal?.throwIfAborted();
    nodes.set(file,parse(file,text));
    sourceBytes += Buffer.byteLength(text);
    if (nodes.size === limit) break;
  }
  const files = [...nodes.keys()].sort(compare);
  const table = () => Object.fromEntries(files.map(file=>[file,[]]));
  const imports = table(), importedBy = table(), definitions = table(), symbols = Object.create(null);
  const java = new Map(), go = new Map();
  for (const file of files) {
    const node = nodes.get(file);
    definitions[file] = node.names;
    for (const name of node.names) (symbols[name] ??= []).push(file);
    if (node.ext === '.java') {
      if (!java.has(node.pkg)) java.set(node.pkg,new Map());
      for (const type of node.types) java.get(node.pkg).set(type,file);
    }
    if (node.ext === '.go') {
      const dir = path.dirname(file);
      if (!go.has(dir)) go.set(dir,[]);
      go.get(dir).push(file);
    }
  }
  let edgeCount = 0;
  for (const file of files) {
    const {ext,refs,pkg,identifiers} = nodes.get(file);
    const targets = new Set();
    if (ext === '.java') {
      const referenced = group => {
        for (const [name,target] of java.get(group) ?? []) if (identifiers.has(name)) targets.add(target);
      };
      referenced(pkg);
      for (const spec of refs) {
        const parts = spec.split('.');
        while (parts.length > 1) {
          const name = parts.pop(), group = parts.join('.');
          if (name === '*') referenced(group);
          const target = java.get(group)?.get(name);
          if (target) { targets.add(target); break; }
        }
      }
    } else if (ext === '.go') {
      for (const spec of refs) {
        const match = [...go.keys()].filter(dir=>spec===dir || spec.endsWith('/'+dir)).sort((a,b)=>b.length-a.length)[0];
        for (const target of go.get(match) ?? []) targets.add(target);
      }
    } else {
      for (const candidates of refs) {
        const target = candidates.find(candidate=>nodes.has(candidate));
        if (target) targets.add(target);
      }
    }
    targets.delete(file);
    imports[file] = sorted(targets);
    edgeCount += targets.size;
    for (const target of targets) importedBy[target].push(file);
  }
  return {files,imports,importedBy,definitions,symbols,edgeCount,sourceBytes};
}

export function extractContextSubgraph({graph,seedFiles=[],seedSymbols=[],maxHops=2,maxChars=12000}) {
  const budget = Math.max(0,Math.trunc(Number(maxChars)) || 0);
  const hops = Math.max(0,Math.trunc(Number(maxHops)) || 0);
  const known = new Set(graph.files);
  const requested = new Set(seedSymbols);
  const seeds = seedFiles.map(file=>path.normalize(validatePath(file,false)));
  for (const name of requested) if (Object.hasOwn(graph.symbols,name)) seeds.push(...graph.symbols[name]);
  const queue = sorted(seeds.filter(file=>known.has(file)));
  const distance = new Map(queue.map(file=>[file,0]));
  for (let i=0;i<queue.length;i++) {
    const file = queue[i], next = distance.get(file)+1;
    if (next > hops) continue;
    for (const other of [...graph.imports[file],...graph.importedBy[file]]) {
      if (!distance.has(other)) { distance.set(other,next); queue.push(other); }
    }
  }
  queue.sort((a,b)=>distance.get(a)-distance.get(b) || graph.importedBy[b].length-graph.importedBy[a].length || compare(a,b));
  // Pack whole identifiers and paths, never slice a UTF-8 sequence or invent a partial symbol.
  const selected = new Map(), hopDistribution = {};
  let used = 0, edgeCount = 0;
  const fits = value => used + Buffer.byteLength(value) <= budget;
  for (const file of queue) {
    const hop = distance.get(file);
    let line = `[${hop}] ${file}`;
    if (!fits((selected.size ? '\n' : '')+line)) break;
    used += Buffer.byteLength(line) + (selected.size ? 1 : 0);
    const names = graph.definitions[file];
    const ordered = hop === 0 && requested.size ? [...names].sort((a,b)=>Number(requested.has(b))-Number(requested.has(a))) : names;
    for (const name of ordered) {
      if (!fits(' '+name)) break;
      line += ' '+name; used += Buffer.byteLength(' '+name);
    }
    selected.set(file,line);
    hopDistribution[hop] = (hopDistribution[hop] ?? 0)+1;
  }
  for (const [file,line] of selected) {
    let edges = '';
    for (const target of graph.imports[file]) {
      if (!selected.has(target)) continue;
      const token = (edges ? ',':' -> ')+target;
      if (!fits(token)) continue;
      edges += token; used += Buffer.byteLength(token); edgeCount++;
    }
    selected.set(file,line+edges);
  }
  return {selectedFiles:[...selected.keys()], omittedFiles:graph.files.filter(file=>!selected.has(file)),
    edgeCount,hopDistribution,compressionRatio:graph.sourceBytes ? 1-used/graph.sourceBytes : 0,
    text:[...selected.values()].join('\n')};
}
