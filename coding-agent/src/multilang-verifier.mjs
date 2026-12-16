import fs from 'node:fs/promises';
import { stripVTControlCharacters } from 'node:util';
import { confined, validatePath } from './repo-nav.mjs';

const markers = {
  pytest: /^(?:pyproject\.toml|pytest\.ini)$/,
  'maven-surefire': /^pom\.xml$/,
  'node --test': /^package\.json$/,
  frontend: /^vite\.config\.[a-z0-9]+$/i,
};

/** Check names and file metadata only, never the contents of the workspace. */
export async function detectProjectEcosystems(workspace) {
  const entries = await fs.readdir(workspace, {withFileTypes:true});
  const result = [];
  for (const [ecosystem, pattern] of Object.entries(markers)) {
    for (const entry of entries) {
      if (!pattern.test(entry.name) || !entry.isFile()) continue;
      try {
        if (!(await fs.lstat(await confined(workspace, entry.name))).isFile()) continue;
      } catch { continue; } // disappeared, protected or linked
      result.push(ecosystem);
      break;
    }
  }
  return result;
}

const limit = 512 * 1024;
const number = value => Number(value ?? 0);
function counts(passed=0, failed=0, errors=0, skipped=0) {
  return {tests:passed+failed+errors+skipped, passed, failed, errors, skipped};
}
function location(match) {
  if (!match) return {};
  return {file:match[1], line:Number(match[2]), column:match[3] ? Number(match[3]) : null};
}
function safeFile(file) {
  try { return validatePath(file?.replaceAll('\\','/'), false); } catch { return null; }
}
function failure(target, kind, error, where, summary, rerun=[]) {
  return {target, kind, error, file:null, line:null, column:null, ...where,
    summary:summary.trim().slice(0,300), rerun};
}

function pytest(text) {
  const targets = [];
  const lines = text.split('\n');
  const traces = new Map();
  let name = '', current = {}, last;
  for (const line of lines) {
    const heading = line.match(/^_+ (?:ERROR at (?:setup|teardown) of )?(.+?) _+$/);
    if (heading) { name=heading[1]; current={}; traces.set(name,current); }
    const frame = line.match(/^\s*([^\n]+?\.py):(\d+)(?::(\d+))?:/) ?? line.match(/File "([^"]+\.py)", line (\d+)/);
    if (frame) { Object.assign(current,location(frame)); last=current; }
    const error = line.match(/\b(AssertionError|ImportError|ModuleNotFoundError|SyntaxError|[A-Za-z]+Error)\b/)?.[1];
    if (error) current.error=error;
    const row = line.match(/^(FAILED|ERROR) (.+?\.py(?:::.+?)?)(?: - (.*))?$/);
    if (!row) continue;
    const [, , id, detail=''] = row;
    const [file,...parts] = id.split('::');
    const trace = traces.get(parts.join('.')) ?? traces.get(parts.at(-1)) ?? (last?.file===file ? last : {});
    const type = error ?? (/^assert\b/.test(detail) ? 'AssertionError' : trace.error);
    const kind = type==='SyntaxError' ? 'compile' : type==='AssertionError' ? 'assertion' : 'execution';
    targets.push(failure(id,kind,type ?? 'Error',{file,...trace},detail || type || row[1],safeFile(file)?['pytest',id]:[]));
  }
  const tail = lines.at(-1).replace(/^=+\s*|\s*=+$/g,'').replace(/\s+in \d+(?:\.\d+)?s(?: \([\d:]+\))?$/,'');
  const totals = new Map();
  for (const part of tail.split(/,\s*/)) {
    const match = part.match(/^(\d+) (passed|failed|errors?|skipped|xfailed|xpassed|warnings?|deselected)$/);
    if (!match) return {targets};
    const key = match[2].replace(/^error$/, 'errors');
    if (totals.has(key)) return {targets};
    totals.set(key, Number(match[1]));
  }
  const get = key => totals.get(key) ?? 0;
  const c = counts(get('passed'),get('failed'),get('errors'),get('skipped')+get('xfailed')+get('xpassed'));
  return {targets, c, compile: /\bSyntaxError:/.test(text),
    invalid:targets.length>c.failed+c.errors || (!c.failed&&!c.errors && /^(?:E\s+|.*\b(?:FAILED|ERROR)\s+\[)/m.test(text))};
}

function maven(text) {
  const targets=[];
  const summaries = [...text.matchAll(/^(?:\[(?:INFO|ERROR|WARNING)\]\s*)?Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)(?:, Time elapsed: .*)?$/gm)];
  const total=summaries.at(-1);
  const compile=/\bCOMPILATION (?:ERROR|FAILURE)\b/i.test(text);
  if (compile) {
    for (const line of text.split('\n')) {
      const frame=line.match(/^(?:\[ERROR\]\s*)?(.+?\.java):\[(\d+),(\d+)\]\s*(.*)/);
      if (frame) targets.push(failure(frame[1],'compile','COMPILATION ERROR',location(frame),frame[4]));
    }
  }
  const seen=new Set();
  for (const block of text.split(/\n(?=\[ERROR\])/)) {
    const test=block.match(/^\[ERROR\]\s+([\w.$]+)\.([\w$]+)(?:\([^\n]*?\))?[^\n]*?<<< (FAILURE|ERROR)!/m)
      ?? block.match(/^\[ERROR\]\s+([\w.$]+)\.([\w$]+):(\d+)\s+(.*)/m);
    if (!test) continue;
    const [,cls,method,role]=test;
    const simple=cls.split('.').at(-1), id=`${simple}#${method}`;
    if (seen.has(id)) continue;
    seen.add(id);
    const error=block.match(/\b(AssertionFailedError|AssertionError|ComparisonFailure|[\w$]+(?:Exception|Error))\b/)?.[1];
    const assertion=role==='FAILURE'||/^(?:Assertion|Comparison)/.test(error) || (!error && /expected:/i.test(block));
    const frame=block.split('\n').find(line=>line.includes(`.${method}(`) && line.includes('.java:'));
    const where=frame ? location(frame.match(/\(([^()]+\.java):(\d+)\)/)) : /^\d+$/.test(role)?{file:`${simple}.java`,line:Number(role)}:{};
    targets.push(failure(id,assertion?'assertion':'execution',error??(assertion?'AssertionError':'Error'),where,
      block.split('\n')[1] || test[0],['mvn','test',`-Dtest=${id}`]));
  }
  if (compile) return {targets,compile,c:counts(),invalid:/BUILD SUCCESS/.test(text)};
  if (!total) return {targets};
  const [,run,failed,errors,skipped]=total.map(Number);
  const c=counts(run-failed-errors-skipped,failed,errors,skipped);
  const success=/^(?:\[INFO\]\s*)?BUILD SUCCESS\s*$/m.test(text);
  const bad=failed+errors>0;
  return {targets,c, assertions:failed, invalid:bad ? success : !success || /BUILD FAILURE|<<< (?:FAILURE|ERROR)!|^\[ERROR\]/m.test(text)
    || targets.length>0 || summaries.some(s=>+s[2] || +s[3])};
}

function nodeTests(text) {
  const targets=[];
  const totals=new Map();
  for (const [,key,n] of text.matchAll(/^[#ℹ]\s+(tests|pass|fail|cancelled|skipped|todo)\s+(\d+)\s*$/gm)) {
    if (totals.has(key)) return {targets};
    totals.set(key,Number(n));
  }
  // Spec prints failures twice: terse progress and then a detailed failure section.
  const detail=text.split(/^✖ failing tests:\s*$/m).at(-1);
  let where={};
  for (const block of detail.split(/\n(?=\s*(?:not ok |✖ |test at ))/)) {
    const start=block.match(/^\s*test at (.+?):(\d+):(\d+)/);
    if (start) {where=location(start);continue;}
    const row=block.match(/^\s*(?:not ok \d+\s*-?\s*|✖ )(.+?)(?: \([\d.]+m?s\))?$/m);
    if (!row || / # (TODO|SKIP)\b/i.test(row[1])) continue;
    const frame=block.match(/location:\s*['"]?([^'"\n]+?):(\d+):(\d+)/) ?? block.match(/\((?:file:\/\/)?([^()\n]+?):(\d+):(\d+)\)/);
    const loc=frame?location(frame):where;
    where={};
    const error=block.match(/\b(ERR_ASSERTION|AssertionError|SyntaxError|TypeError|ReferenceError|RangeError|[A-Z_]+_ERROR)\b/)?.[1] ?? 'Error';
    const kind=/ERR_ASSERTION|AssertionError/.test(error)?'assertion':error==='SyntaxError'?'compile':'execution';
    const pattern=row[1].replace(/[.*+?^${}()|[\]\\]/g,'\\$&');
    const file=safeFile(loc.file);
    targets.push(failure(row[1],kind,error,loc,block.match(/(?:error:|\w+Error:)\s*([^\n]+)/)?.[1]??error,
      ['node','--test',`--test-name-pattern=^${pattern}$`,...(file?[file]:[])]));
  }
  if (!['tests','pass','fail','skipped'].every(k=>totals.has(k))) return {targets};
  const c=counts(totals.get('pass'),totals.get('fail'),number(totals.get('cancelled')),totals.get('skipped')+number(totals.get('todo')));
  return {targets,c,compile:targets.some(t=>t.kind==='compile'),invalid:c.tests!==totals.get('tests') ||
    /Bail out!/i.test(text) || (!c.failed&&!c.errors && (targets.length>0 || /\b(?:ERR_ASSERTION|SyntaxError:|TypeError:)/.test(text)))};
}

function frontend(text) {
  const targets=[];
  for (const line of text.split('\n')) {
    const match=line.match(/^(?:\[.*?\]\s*|file:\s*)?(.+?\.[\w]+)(?:\(|:)(\d+)[,:](\d+)\)?\s*:?\s*(.*)$/);
    const missing=/cannot find module|failed to resolve import|could not resolve|failed to resolve entry|module not found|TS2307\b/i.test(line);
    if (!match && !missing && !/SyntaxError:|unexpected token|error TS\d+:/i.test(line)) continue;
    const file=match?.[1] ?? line.match(/\bfrom\s+["']([^"']+)["']/)?.[1];
    const error=missing?'MODULE_NOT_FOUND':line.match(/TS\d+/)?.[0]??'SyntaxError';
    targets.push(failure(file??'build','compile',error,match?location(match):{file:file??null},match?.[4]||line));
  }
  const success=/^(?:✓\s*built in [\d.]+m?s|created .+ in [\d.]+m?s|Found 0 errors\.?|.*Found 0 errors\. Watching for file changes\.)$/m.test(text);
  const failed=/build failed|error during build|\[!\] (?:Rollup)?Error|transform failed/i.test(text);
  return {targets,c:counts(),compile:targets.length>0,failed,success,invalid:success&&(failed||targets.length>0)};
}

const adapters = {pytest,'maven-surefire':maven,'node --test':nodeTests,frontend};
/** UnifiedVerificationParse: suggestedRerun and each target's rerun are argv data, never shell commands. */
export function parseVerificationLog(ecosystem, log, options={}) {
  const text=typeof log==='string'?stripVTControlCharacters(log.slice(0,limit)).replace(/\r\n?/g,'\n').trim():'';
  const truncated=options.truncated===true || log?.length>limit || /\b(?:output |log )?truncated\b|已截断/i.test(text);
  const parsed=Object.hasOwn(adapters,ecosystem) ? adapters[ecosystem](text) : {};
  const {c=counts(),targets=[]}=parsed;
  const invalid=truncated || !parsed.c || parsed.invalid || Object.values(c).some(n=>!Number.isSafeInteger(n)||n<0);
  let status='UNKNOWN';
  if (!invalid) {
    if (parsed.compile) status='COMPILE_ERROR';
    else if (parsed.failed || c.failed+c.errors) status='FAILED';
    else if ((parsed.success || c.passed>0) && (options.exitCode===undefined || options.exitCode===0)) status='PASSED';
  }
  const assertionFailures=parsed.assertions ?? targets.filter(t=>t.kind==='assertion').length;
  const executionFailures=Math.max(0,c.failed+c.errors-assertionFailures,targets.filter(t=>t.kind!=='assertion').length,
    status==='COMPILE_ERROR'||parsed.failed?1:0);
  const validCounts=invalid?counts():c;
  return {ecosystem,status,counts:validCounts,assertionFailures,executionFailures,failedTargets:targets,
    suggestedRerun:targets.find(t=>t.rerun.length)?.rerun??[],truncated,
    testsRun:validCounts.tests-validCounts.skipped,failures:validCounts.failed,errors:validCounts.errors};
}

export const parsePytestLog = (log,options) => parseVerificationLog('pytest',log,options);
export const parseMavenLog = (log,options) => parseVerificationLog('maven-surefire',log,options);
export const parseNodeTestLog = (log,options) => parseVerificationLog('node --test',log,options);
export const parseFrontendLog = (log,options) => parseVerificationLog('frontend',log,options);
