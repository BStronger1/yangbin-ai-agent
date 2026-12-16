// The solver receives only a disposable repository, a public issue and its model settings.
// The grader calls a separate entry point after both deliveries have been frozen.
import { appendFileSync } from 'node:fs';
import fs from 'node:fs/promises';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { performance } from 'node:perf_hooks';
import { runAgent } from '../../coding-agent/src/agent.mjs';
import { copySafeSnapshot, runIsolatedCommand, runTargetTests, sandboxStatus, workspaceHash } from '../../coding-agent/src/sandbox.mjs';

async function preflight() {
  const sandbox = await sandboxStatus({ refresh: true });
  if (!sandbox.available) throw new Error(sandbox.reason);
  const work = await fs.mkdtemp(path.join(os.tmpdir(), 'repair-preflight-'));
  try {
    const version = await runIsolatedCommand({workspace: work, command: 'python3 -I -B -m pytest --version && python3 --version'});
    if (!version.startsWith('Exit code: 0\npytest ')) throw new Error('pytest unavailable in sandbox: ' + version);
    return {sandbox, node: process.version, platform: process.platform, kernel: os.release(),
      pytest: version.split('\n')[1], python: version.split('\n')[2]};
  } finally {
    await fs.rm(work, {recursive: true, force: true});
  }
}

// The smoke model provides tool calls only. All edits, test execution, continuation
// decisions and independent grading still use the ordinary product/runtime paths.
async function scriptedModel(script) {
  const verify = {name: 'verify_tests', args: {runner: 'pytest', target: 'test_public.py'}};
  const write = content => ({name: 'write', args: {path: 'subject.py', content}});
  const steps = [verify, write(script.first), verify, null];
  if (script.second) steps.push(write(script.second), verify, null);
  let count = 0;
  const server = http.createServer(async (req, res) => {
    for await (const _ of req) { /* consume the SDK request */ }
    if (count >= steps.length) { res.writeHead(409); res.end('Unexpected fixture request'); return; }
    const action = steps[count++];
    const delta = action ? {role: 'assistant', tool_calls: [{
      index: 0, id: 'step_' + count, type: 'function',
      function: {name: action.name, arguments: JSON.stringify(action.args)}
    }]} : {role: 'assistant', content: 'Current patch is ready.'};
    const chunk = (delta, finish_reason) => 'data: ' + JSON.stringify({
      id: 'replay_' + count, object: 'chat.completion.chunk', model: 'scripted-replay',
      choices: [{index: 0, delta, finish_reason}]
    }) + '\n\n';
    res.writeHead(200, {'Content-Type': 'text/event-stream'});
    res.end(chunk(delta, null) + chunk({}, action ? 'tool_calls' : 'stop') + 'data: [DONE]\n\n');
  });
  await new Promise((resolve, reject) => {server.on('error', reject); server.listen(0, '127.0.0.1', resolve);});
  return {
    url: 'http://127.0.0.1:' + server.address().port + '/v1',
    close() { server.closeAllConnections(); return new Promise(resolve => server.close(resolve)); }
  };
}

async function solve({workspace, output, prompt, mode, script, limits, caseId}) {
  const fixture = mode === 'replay' ? await scriptedModel(script) : null;
  const env = {
    CODING_MODEL_MODEL: fixture ? 'scripted-replay' : process.env.REPAIR_EVAL_MODEL,
    CODING_MODEL_BASE_URL: fixture ? fixture.url : process.env.REPAIR_EVAL_BASE_URL,
    CODING_MODEL_API_KEY: fixture ? 'fixture-only' : process.env.REPAIR_EVAL_API_KEY,
    CODING_MODEL_ALLOW_PRIVATE: fixture ? 'true' : process.env.REPAIR_EVAL_ALLOW_PRIVATE,
    CODING_MODEL_PROVIDER: fixture ? undefined : process.env.REPAIR_EVAL_PROVIDER,
    CODING_OUTPUT_TOKENS: String(limits.outputTokens),
    CODING_GOVERNANCE_REQUIRED: 'true',
    CODING_LONG_TERM_MEMORY: 'off'
  };
  const started = performance.now();
  let overhead = 0, gate, latest = null;
  const requests = new Map();
  function emit(event) {
    const elapsedMs = Math.round(performance.now() - started - overhead);
    let record;
    if (event.type === 'model_request') {
      requests.set(event.requestId, {id: event.requestId, startMs: elapsedMs, status: 'STARTED'});
      record = {type: event.type, id: event.requestId, reservedTokens: event.reservedTokens};
    } else if (event.type === 'model_usage') {
      record = {type: event.type, id: event.requestId, inputTokens: event.inputTokens, outputTokens: event.outputTokens, status: event.status};
      Object.assign(requests.get(event.requestId), {endMs: elapsedMs, ...record});
    } else if (event.type === 'repair_verification') {
      latest = event;
      record = event;
    } else if (event.type === 'tool_start' || event.type === 'tool_end') {
      record = {type: event.type, tool: event.toolName, id: event.toolCallId, ok: event.ok};
    } else {
      return;
    }
    appendFileSync(path.join(output, 'events.jsonl'), JSON.stringify({...record, elapsedMs}) + '\n');
    if (event.type === 'model_request') gate.permission({requestId: event.requestId, approved: true});
  }
  async function freeze(arm, shouldCorrect = null) {
    const begin = performance.now();
    const atDelivery = Math.round(begin - started - overhead);
    const dest = path.join(output, arm);
    const files = path.join(dest, 'files');
    await fs.mkdir(dest);
    await fs.mkdir(files);
    await copySafeSnapshot(workspace, files);
    const calls = [...requests.values()];
    const known = calls.every(r => Number.isInteger(r.inputTokens) && Number.isInteger(r.outputTokens));
    const receipt = {
      snapshot: await workspaceHash(workspace), verification: latest, shouldCorrect,
      elapsedMs: atDelivery, calls: calls.length,
      inputTokens: known ? calls.reduce((n, r) => n + r.inputTokens, 0) : null,
      outputTokens: known ? calls.reduce((n, r) => n + r.outputTokens, 0) : null
    };
    // A receipt is published only after the candidate has been copied completely.
    await fs.writeFile(path.join(dest, 'receipt.tmp'), JSON.stringify(receipt, null, 2));
    await fs.rename(path.join(dest, 'receipt.tmp'), path.join(dest, 'receipt.json'));
    overhead += performance.now() - begin;
  }
  try {
    const identity = {accountId:'repair-eval', projectId:caseId, sessionId:'paired', taskId:'solve', agentId:'solver'};
    await runAgent({
      workspace, sessionDir: path.join(path.dirname(workspace), 'session'), prompt, approvalMode:'allow', allowShell:true,
      execution: {mode:'check', identity, limits: {maxRequests: limits.requests, maxTokens: limits.tokens}}
    }, {
      signal: AbortSignal.timeout(limits.seconds * 1000), emit, onTools() {}, onGate: value => { gate = value; },
      onFirstDelivery: ({shouldCorrect}) => freeze('first', shouldCorrect)
    }, env);
    await freeze('final');
    return {status:'finished'};
  } finally {
    await fixture?.close();
  }
}

async function main() {
  const action = process.argv[2];
  if (action === 'preflight') return preflight();
  let body = '';
  for await (const chunk of process.stdin) body += chunk;
  const input = JSON.parse(body);
  if (action === 'solve') return solve(input);
  if (action === 'public-control') {
    return runTargetTests({workspace: input.workspace, runner: 'pytest', target: 'test_public.py'});
  }
  if (action === 'grade') {
    // Only this fixed, supervisor-owned driver is invoked. Expected answers live in Python outside bwrap.
    return {transcript: await runIsolatedCommand({
      workspace: input.workspace, command: 'exec python3 -I -B driver.py', timeoutSeconds: 10
    })};
  }
  throw new Error('Unknown repair evaluation action');
}

try {
  process.stdout.write(JSON.stringify(await main()) + '\n');
} catch (err) {
  // Never persist provider error bodies or credentials in evaluation reports.
  let message = String(err.message);
  if (process.env.REPAIR_EVAL_API_KEY) message = message.replaceAll(process.env.REPAIR_EVAL_API_KEY, '[redacted]');
  process.stderr.write(message.slice(0, 1000) + '\n');
  process.exitCode = 1;
}
