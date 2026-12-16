import test from 'node:test';
import assert from 'node:assert/strict';
import {extractPatchFeatures,scorePatchCandidate,rankPatchCandidates} from '../src/patch-verifier.mjs';

const diff=(file='src/main.js',before='export const value = 1;',after='export const value = 2;')=>`diff --git a/${file} b/${file}\n--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-${before}\n+${after}\n`;
const good=(id='good')=>({id,diff:diff(),status:'SUCCEEDED',verification:{status:'PASSED',testsRun:3,failures:0,errors:0,assertionFailures:0,executionFailures:0},receipts:[{effect:'COMMITTED'}],visualCheck:{passed:true,issueCount:0},telemetry:{requestCount:2}});

test('empty patch is always REJECT and at most 15 even with perfect claimed evidence',()=>{
  for(const empty of ['', ' \n\t']){const r=scorePatchCandidate({...good(),diff:empty});assert.ok(r.score<=15);assert.equal(r.tier,'REJECT');assert.equal(r.recommended,false);assert.match(r.warnings.join(),/补丁为空/);}
});
test('extracts unified diff counts without counting file headers as additions',()=>{
  const f=extractPatchFeatures({diff:diff()+diff('test/main.test.mjs','assert.equal(value, 1);','assert.equal(value, 2);')});
  assert.equal(f.fileCount,2);assert.equal(f.addedLines,2);assert.equal(f.deletedLines,2);assert.equal(f.hunkCount,2);assert.equal(f.testFileCount,1);assert.equal(f.touchesTests,1);
  assert.ok(Object.values(f).every(n=>typeof n==='number'&&Number.isFinite(n)));
});
test('valid current execution evidence receives a transparent HIGH recommendation',()=>{
  const r=scorePatchCandidate(good());assert.equal(r.verifierVersion,'exec-verifier-v1');assert.equal(r.score,85);assert.equal(r.tier,'HIGH');assert.equal(r.recommended,true);assert.deepEqual(r.warnings,[]);assert.ok(r.signals.some(s=>s.includes('目标测试通过')));
});
test('failed tests and assertion/execution error counts override a claimed passed status',()=>{
  for(const key of ['failures','errors','assertionFailures','executionFailures']){
    const r=scorePatchCandidate({...good(),verification:{status:'PASSED',testsRun:5,[key]:1}});
    assert.ok(r.score<=35);assert.equal(r.recommended,false);assert.equal(r.features.testsFailed,1);assert.match(r.warnings.join(),/测试失败/);
  }
});
test('UNKNOWN and malformed write receipts cannot be outweighed by peer consensus',()=>{
  for(const receipt of [{effect:'UNKNOWN'}, {}, {status:'unexpected'}]){
    const c={...good(),receipts:[receipt]},r=scorePatchCandidate(c,[good('a'),good('b')]);
    assert.ok(r.score<=30);assert.equal(r.recommended,false);assert.match(r.warnings.join(),/UNKNOWN/);
  }
});
test('NO_EFFECT is visible and does not claim a committed mutation',()=>{
  const r=scorePatchCandidate({...good(),receipts:[{effect:'NO_EFFECT'}]});assert.equal(r.features.noEffectReceipts,1);assert.equal(r.features.committedReceipts,0);assert.match(r.warnings.join(),/NO_EFFECT/);
});
test('visual failure and contradictory positive issue counts are penalized',()=>{
  for(const visualCheck of [{passed:false,issueCount:2},{passed:true,overflowCount:1,consoleErrorCount:2,brokenImageCount:3}]){
    const r=scorePatchCandidate({...good(),visualCheck});assert.ok(r.score<=40);assert.equal(r.recommended,false);assert.match(r.warnings.join(),/视觉检查失败/);
  }
});
test('latest visual self-heal evidence is used with historical compatibility',()=>{
  const c=good();delete c.visualCheck;c.visualSelfHeal={before:{passed:false,issueCount:3},after:{passed:true,overflowCount:0,consoleErrorCount:0,brokenImageCount:0}};
  assert.equal(scorePatchCandidate(c).features.visualPassed,1);delete c.visualSelfHeal.after;assert.equal(scorePatchCandidate(c).features.visualPassed,0);
});
test('obligations aggregate counts and refuse stale, skipped or unstable test evidence',()=>{
  const c=good();c.verification={status:'PASSED',obligations:[{status:'PASSED',testsRun:2},{status:'PASSED',testsRun:4}]};assert.equal(scorePatchCandidate(c).features.testsRun,6);
  for(const status of ['UNVERIFIED','STALE','SKIPPED','TEST_CHANGED','UNSTABLE','NO_TESTS','BLOCKED']){
    c.verification.obligations[1].status=status;assert.equal(scorePatchCandidate(c).features.testsPassed,0);assert.equal(scorePatchCandidate(c).recommended,false);
  }
});
test('file Jaccard and exact SHA-256 votes are arm-blind and symmetric',()=>{
  const a=good('a'),b=good('b'),c={...good('c'),diff:diff('other.js')};
  const r=scorePatchCandidate(a,[a,b,c]);assert.equal(r.features.peerCount,2);assert.equal(r.features.fileJaccardMean,.5);assert.equal(r.features.identicalPatchVotes,2);
  assert.deepEqual(scorePatchCandidate(a,[b,c]),r);
  assert.deepEqual(scorePatchCandidate({...a,arm:'gold',model:'perfect',resolved:true,label:1},[b,c]),r);
});
test('ranking has deterministic hash and ID tie breaks and never mutates inputs',()=>{
  const candidates=[good('b'),good('a'),{...good('failed'),verification:{status:'FAILED',testsRun:1,failures:1}}];const original=JSON.stringify(candidates);
  const expected=rankPatchCandidates(candidates).map(c=>c.id);assert.deepEqual(expected,['a','b','failed']);
  assert.deepEqual(rankPatchCandidates([...candidates].reverse()).map(c=>c.id),expected);assert.equal(JSON.stringify(candidates),original);
});
test('legacy missing fields remain conservative and null inputs are supported',()=>{
  const legacy={id:'legacy',patch_diff:diff()};const r=scorePatchCandidate(legacy);assert.equal(r.score,45);assert.equal(r.recommended,false);assert.equal(r.features.testEvidencePresent,0);
  assert.equal(scorePatchCandidate(null).tier,'REJECT');assert.deepEqual(rankPatchCandidates(null),[]);
});
test('bracket analysis is explicitly a lexical heuristic and ignores strings/comments',()=>{
  const ok=scorePatchCandidate({...good(),diff:diff('src/a.js','const x = "("; // }','const x = "]"; /* { */')});assert.equal(ok.features.lexicalBalanceOk,1);assert.equal(ok.features.lexicalHeuristic,1);
  const bad=scorePatchCandidate({...good(),diff:diff('src/a.js','const x = 1;','function x() {')});assert.equal(bad.features.lexicalBalanceOk,0);assert.match(bad.warnings.join(),/lexical heuristic/);
});
test('deletion-only and oversized patches remain advisory risks without recommendation',()=>{
  const removed={...good(),diff:'--- a/a.js\n+++ /dev/null\n@@ -1 +0,0 @@\n-export default 1;\n'};
  const r=scorePatchCandidate(removed);assert.equal(r.features.allDeletion,1);assert.equal(r.recommended,false);assert.match(r.warnings.join(),/删除/);
  const large=scorePatchCandidate({...good(),diff:Array.from({length:21},(_,i)=>diff(`src/a${i}.js`)).join('')});assert.equal(large.features.oversized,1);assert.equal(large.recommended,false);
});
test('denied requests, exceptions and abnormal outcomes are visible',()=>{
  const r=scorePatchCandidate({...good(),status:'INTERRUPTED',telemetry:{requestCount:5,denialCount:2,exceptionCount:1,unknownRequests:1}});
  assert.equal(r.features.requestCount,5);assert.equal(r.features.denialCount,2);assert.equal(r.recommended,false);assert.ok(r.score<=40);assert.match(r.warnings.join(),/执行异常/);
});
test('unavailable snapshots force rejection and malformed text is not a valid diff',()=>{
  const r=scorePatchCandidate({...good(),snapshotUnavailable:true});assert.equal(r.score,0);assert.equal(r.tier,'REJECT');assert.equal(r.recommended,false);
  const invalid=scorePatchCandidate({...good(),diff:'This is not a patch'});assert.ok(invalid.score<=35);assert.equal(invalid.recommended,false);
});
test('header-like changed lines remain content inside a hunk',()=>{
  const f=extractPatchFeatures({diff:'--- a/doc.txt\n+++ b/doc.txt\n@@ -1 +1 @@\n--- prior\n+++ next\n'});assert.equal(f.fileCount,1);assert.equal(f.addedLines,1);assert.equal(f.deletedLines,1);
});
test('non-numeric hostile telemetry never creates NaN or out-of-range scores',()=>{
  const r=scorePatchCandidate({...good(),verification:{status:'PASSED',testsRun:'5',failures:-1},telemetry:{requestCount:Infinity,denialCount:NaN}});
  assert.ok(Number.isInteger(r.score)&&r.score>=0&&r.score<=100);assert.equal(r.recommended,false);assert.ok(Object.values(r.features).every(Number.isFinite));
});
test('top-level test failures cannot be hidden by successful obligation summaries',()=>{
  const r=scorePatchCandidate({...good(),verification:{status:'PASSED',failures:1,obligations:[{status:'PASSED',testsRun:3,failures:0}]}});
  assert.equal(r.features.failures,1);assert.equal(r.features.testsPassed,0);assert.equal(r.recommended,false);
});
test('anonymous tied candidates use arm-blind telemetry for deterministic ordering',()=>{
  const a=good(),b=good();delete a.id;delete b.id;a.telemetry.requestCount=3;b.telemetry.requestCount=2;
  assert.deepEqual(rankPatchCandidates([a,b]),rankPatchCandidates([b,a]));
});
test('PARTIAL completion and pending recovery can never be recommended',()=>{
  const partial=scorePatchCandidate({...good(),status:'PARTIAL'});assert.equal(partial.features.abnormalStatus,1);assert.ok(partial.score<=40);assert.equal(partial.recommended,false);
  const recovery=scorePatchCandidate({...good(),recoveryRequired:true});assert.equal(recovery.features.recoveryRequired,1);assert.equal(recovery.score,0);assert.equal(recovery.tier,'REJECT');assert.equal(recovery.recommended,false);assert.match(recovery.warnings.join(),/恢复核对/);
});
test('stale visual evidence loses success credit without inventing a visual failure',()=>{
  const stale=scorePatchCandidate({...good(),visualCheck:{passed:true,issueCount:0,stale:true}});
  assert.equal(stale.features.visualStale,1);assert.equal(stale.features.visualPassed,0);assert.equal(stale.recommended,false);assert.match(stale.warnings.join(),/视觉证据早于最终快照/);assert.ok(stale.score>40);assert.ok(!stale.warnings.some(w=>w.includes('视觉检查失败')));
});
