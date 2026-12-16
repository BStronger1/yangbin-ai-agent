import readline from 'node:readline';
import { runAgent } from './agent.mjs';
import { sandboxStatus } from './sandbox.mjs';
import { createRedactor } from './model-transport.mjs';
import { KnowledgeSearchChannel } from './knowledge-tool.mjs';
import { SkillLookupChannel } from './skill-tool.mjs';
import { ExternalMcpChannel } from './external-mcp-tool.mjs';

if (process.argv.includes('--check')) {
  try {
    const [major, minor] = process.versions.node.split('.').map(Number);
    if (major < 22 || (major === 22 && minor < 19)) throw new Error('Requires Node >=22.19');
    const sdk = await import('@earendil-works/pi-coding-agent');
    await import('typebox'); await import('@earendil-works/pi-ai');
    if (!sdk.createAgentSession) throw new Error('Incompatible pi SDK');
    process.stdout.write(JSON.stringify({ ok: true, protocolVersion: 1, engine: 'pi', sdkVersion: '1.3.0', node: process.versions.node, sandbox: await sandboxStatus() }) + '\n');
    process.exit(0);
  } catch (error) { process.stdout.write(JSON.stringify({ ok: false, error: error.message }) + '\n'); process.exit(1); }
}
// stdout is an exclusive JSONL protocol channel. SDK diagnostics go to stderr.
const secretRedactor = createRedactor(process.env.CODING_MODEL_API_KEY || '');
const send = value => process.stdout.write(secretRedactor.text(JSON.stringify(value)) + '\n');
const diagnostic = console.error.bind(console);
console.error = (...args) => diagnostic(...args.map(value => secretRedactor.text(value)));
console.log = (...args) => console.error(...args);
const input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const abort = new AbortController();
const knowledge = new KnowledgeSearchChannel({send, signal:abort.signal});
const skills = new SkillLookupChannel({send, signal:abort.signal});
const externalMcp = new ExternalMcpChannel({send, signal:abort.signal});
let active = false, finished = false, tools, session, gate, team;
const allTools=new Set(), allSessions=new Set(), allGates=new Set();
const redact = text => String(text).replaceAll(process.env.CODING_MODEL_API_KEY || '\0never', '[redacted]').slice(0, 12000);
const emit = event => send({ type: 'event', event });
input.on('line', line => {
  let command;
  try { if (line.length > 3 * 700000 + 256000) throw new Error('Command too large'); command = JSON.parse(line); if (command.type !== 'start' && line.length > 256000) throw new Error('Command too large'); }
  catch { send({ type: 'response', ok: false, error: 'Invalid JSON command' }); return; }
  if (command.type === 'knowledge_search_result') {
    knowledge.accept(command);
  } else if (command.type === 'skill_lookup_result') {
    skills.accept(command);
  } else if (command.type === 'external_mcp_result') {
    externalMcp.accept(command);
  } else if (command.type === 'local_fs_result') {
    for(const t of allTools)t.localResult?.(command);
  } else if (command.type === 'work_permission') {
    for(const t of allTools)t.workPermissions.get(command.requestId)?.(command.approved);
  } else if (command.type === 'model_permission') {
    for(const g of allGates)g.permission(command);
  } else if (command.type === 'approve') {
    try { if (typeof command.approved !== 'boolean') throw new Error('approved must be boolean'); const target=[...allTools].find(t=>t.pending.has(command.approvalId));target?.approve(command.approvalId, command.approved); if (!target) throw new Error('No active approval'); send({ type: 'response', id: command.id, ok: true }); }
    catch (e) { send({ type: 'response', id: command.id, ok: false, error: redact(e.message) }); }
  } else if (command.type === 'cancel_task') {
    try {if(!team)throw new Error('No active team');team.cancel(command.taskId);send({type:'response',id:command.id,ok:true});}catch(e){send({type:'response',id:command.id,ok:false,error:redact(e.message)});}
  } else if (command.type === 'cancel') {
    abort.abort(new Error('User cancelled')); for(const t of allTools)t.cancel();for(const s of allSessions)void s.abort();
    send({ type: 'response', id: command.id, ok: true });
  } else if (command.type === 'start' && !active) {
    active = true;
    knowledge.configure(command.hostCapabilities?.knowledgeSearch);
    skills.configure(command.hostCapabilities?.skillLookupSupported);
    externalMcp.configure(command.hostCapabilities?.externalMcpCall);
    const timeout = setTimeout(() => abort.abort(new Error('Turn exceeded 15 minute limit')), 900000);
    runAgent(command, { emit, signal: abort.signal, knowledgeSearch:knowledge.search.bind(knowledge), skillLookup:skills.lookup.bind(skills), externalMcpCall:externalMcp.call.bind(externalMcp), onTools: value => { tools = value;allTools.add(value); }, onSession: value => { session = value;allSessions.add(value); }, onGate: value => { gate = value;allGates.add(value); },onTeam:value=>{team=value;} })
      .then(() => send({ type: 'response', id: command.id, ok: true }))
      .catch(error => { const status = abort.signal.aborted ? 'CANCELLED' : 'FAILED'; emit({ type: 'status', status }); emit({ type: 'error', message: redact(error.message) }); send({ type: 'response', id: command.id, ok: false, error: redact(error.message) }); })
      .finally(() => { finished = true; clearTimeout(timeout); knowledge.cancel(); skills.cancel(); externalMcp.cancel(); input.close(); process.stdin.pause(); });
  } else send({ type: 'response', id: command.id, ok: false, error: 'Unknown command or turn already started' });
});
input.on('close', () => { if (!finished) abort.abort(new Error('Input connection closed')); });
process.on('SIGTERM', () => abort.abort(new Error('Process terminated')));
process.on('SIGINT', () => abort.abort(new Error('Process interrupted')));
send({ type: 'ready', protocolVersion: 1 });
