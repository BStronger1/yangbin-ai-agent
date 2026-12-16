import {createHash} from 'node:crypto';

/** Arm-blind, CPU-only advisory scoring. Never reads or writes a workspace.
 * Keep this contract in sync with PatchVerifierScore.java. Bracket balance is a
 * lexical heuristic on partial diff lines, NOT a parser or proof of correctness.
 */
export const VERIFIER_VERSION = 'exec-verifier-v1';
const object = value => value && typeof value === 'object' && !Array.isArray(value) ? value : {};
const array = value => Array.isArray(value) ? value : [];
const count = value => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? Math.min(1_000_000, Math.floor(value)) : 0;
const text = value => typeof value === 'string' ? value : '';
const upper = value => text(value).toUpperCase();
const flag = value => value ? 1 : 0;
const patch = c => text(c.diff ?? c.patchDiff ?? c.patch_diff);
const hash = value => createHash('sha256').update(value).digest('hex');
const order = (a,b) => a < b ? -1 : a > b ? 1 : 0;
const featureKey = features => Object.keys(features).sort().map(key=>`${key}=${features[key]}`).join('|');

function path(value) {
  let p = value.split('\t')[0].trim().replace(/^"|"$/g, '').split(/\s+\d{4}-\d\d-\d\d/)[0];
  return /^[ab]\//.test(p) ? p.slice(2) : p;
}
function parseDiff(diff) {
  const files = new Set(), additions = [], removals = [];
  let old = '', hunks = 0, inHunk = false, remainingOld = 0, remainingNew = 0;
  for (const line of diff.split(/\r\n|\n|\r/)) {
    if (line.startsWith('diff --git ')) {
      const match = /^diff --git a\/(.*?) b\/(.*)$/.exec(line);
      if (match) files.add(path(`b/${match[2]}`));
      inHunk = false;
    } else if (!inHunk && line.startsWith('--- ')) old = path(line.slice(4));
    else if (!inHunk && line.startsWith('+++ ')) {
      const next = path(line.slice(4)), file = next === '/dev/null' ? old : next;
      if (file && file !== '/dev/null') files.add(file);
    } else if (line.startsWith('@@')) {
      const match = /^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@/.exec(line);
      if (match) { hunks++; inHunk = true; remainingOld = Number(match[1] ?? 1); remainingNew = Number(match[2] ?? 1); }
      else inHunk = false;
    } else if (inHunk && line.startsWith('+')) { additions.push(line.slice(1)); remainingNew--; }
    else if (inHunk && line.startsWith('-')) { removals.push(line.slice(1)); remainingOld--; }
    else if (inHunk && line.startsWith(' ')) { remainingOld--; remainingNew--; }
    if (inHunk && remainingOld <= 0 && remainingNew <= 0) inHunk = false;
  }
  return {files, additions, removals, hunks};
}
function balanced(lines) {
  const source = lines.join('\n'), stack = [], pairs = {')':'(', ']':'[', '}':'{'};
  let quote = '', block = false, comment = false, escaped = false;
  for (let i=0; i<source.length; i++) {
    const c = source[i], next = source[i+1];
    if (comment) { if (c === '\n') comment = false; continue; }
    if (block) { if (c === '*' && next === '/') { block = false; i++; } continue; }
    if (quote) { if (escaped) escaped=false; else if (c === '\\') escaped=true; else if (c === quote) quote=''; continue; }
    if (c === '#' || c === '/' && next === '/') { comment=true; continue; }
    if (c === '/' && next === '*') { block=true; i++; continue; }
    if (c === '"' || c === "'" || c === '`') { quote=c; continue; }
    if ('([{'.includes(c)) stack.push(c);
    else if (pairs[c] && stack.pop() !== pairs[c]) return false;
  }
  return stack.length === 0 && !quote && !block;
}
function inspect(candidate) {
  const c = object(candidate), diff = patch(c), d = parseDiff(diff);
  const v = object(c.verification ?? c.repairVerification), obligations = array(v.obligations ?? v.targets);
  const checks = obligations.length ? obligations.map(object) : [v];
  const sum = key => checks.reduce((n,item) => n+count(item[key]),0);
  // A contradictory aggregate must not hide a nonzero failure in either layer.
  const testsRun = sum('testsRun'), failures = Math.max(sum('failures'),count(v.failures)), errors = Math.max(sum('errors'),count(v.errors));
  const assertionFailures = Math.max(sum('assertionFailures'),count(v.assertionFailures)), executionFailures = Math.max(sum('executionFailures'),count(v.executionFailures));
  const failedStatus = ['FAILED','UNSTABLE','TEST_CHANGED'].includes(upper(v.status)) || checks.some(i=>['FAILED','UNSTABLE','TEST_CHANGED'].includes(upper(i.status)));
  const testFailed = failedStatus || failures+errors+assertionFailures+executionFailures > 0;
  const testPassed = !testFailed && testsRun > 0 && upper(v.status) === 'PASSED' && checks.every(i=>upper(i.status)==='PASSED');
  const receipts = array(c.receipts).map(object);
  for (const key of ['receipt','mutationReceipt']) if (c[key]) receipts.push(object(c[key]));
  const effects = receipts.map(r=>upper(r.effect ?? r.status));
  const visual = object(c.visualCheck ?? c.ui_visual_check ?? object(c.visualSelfHeal).after ?? object(c.visualSelfHeal).before);
  const issues = Math.max(count(visual.issueCount), count(visual.overflowCount)+count(visual.consoleErrorCount)+count(visual.brokenImageCount));
  const visualPresent = typeof visual.passed === 'boolean' || Object.hasOwn(visual,'issueCount');
  const t = object(c.telemetry ?? c.exec_telemetry);
  const testFiles = [...d.files].filter(p=>/(^|\/)(tests?|__tests__)(\/|_|\.)|(^|\/)[^/]*(?:[._-](?:test|spec)\.[^/]+|Test\.java)$/i.test(p)).length;
  const nonempty = diff.trim().length > 0, bytes = Buffer.byteLength(diff);
  const features = {
    nonempty:flag(nonempty), patchBytes:bytes, fileCount:d.files.size, addedLines:d.additions.length, deletedLines:d.removals.length, hunkCount:d.hunks,
    testFileCount:testFiles, touchesTests:flag(testFiles>0), oversized:flag(bytes>262144 || d.files.size>20 || d.additions.length+d.removals.length>2000),
    allDeletion:flag(d.removals.length>0 && d.additions.length===0), lexicalBalanceOk:flag(balanced(d.additions)&&balanced(d.removals)), lexicalHeuristic:1,
    validUnifiedDiff:flag(d.files.size>0 && d.hunks>0 && d.additions.length+d.removals.length>0),
    testEvidencePresent:flag(Object.keys(v).length>0), testsRun, failures, errors, assertionFailures, executionFailures,
    testsPassed:flag(testPassed), testsFailed:flag(testFailed),
    committedReceipts:effects.filter(e=>e==='COMMITTED').length, noEffectReceipts:effects.filter(e=>e==='NO_EFFECT').length,
    unknownReceipts:effects.filter(e=>!['COMMITTED','NO_EFFECT'].includes(e)).length,
    visualPresent:flag(visualPresent), visualPassed:flag(visualPresent && visual.stale!==true && visual.passed===true && issues===0), visualIssueCount:issues, visualStale:flag(visual.stale===true),
    requestCount:count(t.requestCount ?? t.actual_requests), denialCount:count(t.denialCount ?? t.denial_count),
    exceptionCount:count(t.exceptionCount ?? t.executionFailures), unknownRequests:count(t.unknownRequests ?? t.unknown_requests),
    abnormalStatus:flag(['FAILED','ERROR','CANCELLED','INTERRUPTED','UNKNOWN','PARTIAL'].includes(upper(c.status))),
    snapshotUnavailable:flag(c.snapshotUnavailable===true),
    recoveryRequired:flag(c.recoveryRequired===true),
    peerCount:0, fileJaccardMean:0, identicalPatchVotes:nonempty?1:0,
  };
  return {candidate:c, diff, hash:hash(diff), files:d.files, features};
}

export function extractPatchFeatures(candidate) { return inspect(candidate).features; }

function scored(current, others) {
  const f = {...current.features};
  const js = others.map(other=>{
    const union = new Set([...current.files,...other.files]);
    return union.size ? [...current.files].filter(p=>other.files.has(p)).length / union.size : 0;
  }).sort((a,b)=>a-b);
  f.peerCount=others.length;
  f.fileJaccardMean=js.length?Math.round(js.reduce((a,b)=>a+b,0)/js.length*1e6)/1e6:0;
  f.identicalPatchVotes=f.nonempty?1+others.filter(other=>other.hash===current.hash).length:0;
  const signals=['基础评分 +20'], warnings=[];
  let score=20, cap=100;
  const add=(points,label)=>{score+=points;signals.push(`${label} ${points>=0?'+':''}${points}`);};
  if(f.nonempty)add(20,'补丁非空'); else {add(-20,'空补丁');cap=15;warnings.push('补丁为空，不推荐采用。');}
  if(f.validUnifiedDiff)add(10,'有效 Unified Diff 修改');else if(f.nonempty){add(-20,'未识别有效修改');cap=Math.min(cap,35);warnings.push('未识别到有效 Unified Diff 修改，请核对候选快照。');}
  if(f.touchesTests)add(5,'包含测试文件修改');
  if(f.testsPassed)add(20,`目标测试通过（${f.testsRun} 项）`);
  else if(f.testsFailed){add(-45,'目标测试失败');cap=Math.min(cap,35);warnings.push('目标测试失败或不稳定，不推荐采用；请修复断言或执行异常。');}
  else {add(-5,'缺少当前候选通过的测试证据');warnings.push('未取得当前候选的有效通过测试，评分不代表功能正确。');}
  if(f.committedReceipts)add(10,'写入回执 COMMITTED');
  if(f.noEffectReceipts){add(-10,'存在 NO_EFFECT 回执');warnings.push('存在 NO_EFFECT 回执，部分操作未产生改动。');}
  if(f.unknownReceipts){add(-40,'存在 UNKNOWN 写入回执');cap=Math.min(cap,30);warnings.push('存在 UNKNOWN 写入回执，需人工核对工作区；不得自动重放写入。');}
  if(f.visualPassed)add(5,'视觉检查通过');
  else if(f.visualStale){add(-5,'视觉证据已过期');warnings.push('视觉证据早于最终快照或仅有 before 检查，请在最终改动后重新检查。');}
  else if(f.visualPresent){add(-30,'视觉检查失败');cap=Math.min(cap,40);warnings.push(`视觉检查失败（${f.visualIssueCount} 项问题），请检查页面。`);}
  if(f.oversized){add(-10,'补丁规模过大');warnings.push('补丁规模过大，建议拆分后逐项验证。');}
  if(f.allDeletion){add(-20,'补丁仅包含删除');warnings.push('补丁仅包含删除行，存在功能移除风险。');}
  if(!f.lexicalBalanceOk){add(-4,'词法括号启发式未通过');warnings.push('括号平衡仅为 lexical heuristic；局部 Diff 可能误报，请结合编译和测试判断。');}
  if(f.denialCount)add(-Math.min(10,f.denialCount*2),'请求被拒绝');
  if(f.exceptionCount || f.unknownRequests){add(-20,'执行异常或请求状态未知');warnings.push('存在执行异常或未知请求状态，证据不完整。');}
  if(f.abnormalStatus){add(-25,'任务异常结束');cap=Math.min(cap,40);warnings.push('任务异常结束，需人工核对候选完整性。');}
  if(f.snapshotUnavailable){add(-100,'候选快照不可用');cap=0;warnings.push('候选快照不可用，无法审查或推荐。');}
  if(f.recoveryRequired){add(-100,'工作区仍需恢复核对');cap=0;warnings.push('工作区仍需恢复核对，禁止推荐或自动重放写入。');}
  if(f.nonempty && f.peerCount){add(Math.round(f.fileJaccardMean*5),'组内修改文件共识');if(f.identicalPatchVotes>1)add(Math.min(5,(f.identicalPatchVotes-1)*2),'相同补丁 SHA-256 共识');}
  score=Math.min(cap,Math.max(0,Math.round(score)));
  const tier=!f.nonempty||f.snapshotUnavailable?'REJECT':score>=75?'HIGH':score>=55?'MEDIUM':score>=25?'LOW':'REJECT';
  const recommended=score>=70 && f.validUnifiedDiff===1 && f.testsPassed===1 && !f.unknownReceipts && !f.abnormalStatus && !f.allDeletion && !f.oversized && !f.exceptionCount && !f.unknownRequests && !f.visualStale && !f.recoveryRequired && !(f.visualPresent&&!f.visualPassed);
  return {verifierVersion:VERIFIER_VERSION,score,tier,recommended,signals,warnings,features:f};
}
export function scorePatchCandidate(candidate, peers=[]) {
  const current=inspect(candidate);
  let excluded=false;
  const others=array(peers).filter(p=>{
    if(!excluded && (p===candidate || current.candidate.id && object(p).id===current.candidate.id)){excluded=true;return false;}
    return true;
  }).map(inspect);
  return scored(current,others);
}
/** Returns copies sorted by score, SHA-256, ID, then arm-blind features; never mutates input. */
export function rankPatchCandidates(candidates) {
  const all=array(candidates).map(inspect);
  return all.map((item,index)=>({item,verifierScore:scored(item,all.filter((_,i)=>i!==index))}))
    .sort((a,b)=>b.verifierScore.score-a.verifierScore.score || order(a.item.hash,b.item.hash) || order(text(a.item.candidate.id),text(b.item.candidate.id)) || order(featureKey(a.verifierScore.features),featureKey(b.verifierScore.features)))
    .map(({item,verifierScore})=>({...item.candidate,verifierScore}));
}
