import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createStdioMcpBridge, STDIO_MCP_PRESETS } from '../src/stdio-mcp-bridge.mjs'

const server = String.raw`
const lines = require('node:readline').createInterface({input:process.stdin})
let ready = false
lines.on('line', line => {
  const {id, method, params, jsonrpc} = JSON.parse(line)
  if (jsonrpc !== '2.0') process.exit(2)
  const send = result => console.log(JSON.stringify({jsonrpc, id, result}))
  if (method === 'initialize') return send({protocolVersion: params.protocolVersion, capabilities:{tools:{}}})
  if (method === 'notifications/initialized' && id === undefined) { ready = true; return }
  if (!ready) process.exit(3)
  if (method === 'tools/list') return send({tools:[{name:'echo'}]})
  if (method !== 'tools/call') process.exit(4)
  switch(params.name) {
    case 'env': return send({safe:process.env.MCP_VISIBLE, hidden:'MCP_HIDDEN' in process.env,
      sensitive:['OPENAI_API_KEY','DASHSCOPE_API_KEY','MY_TOKEN'].some(n => n in process.env)})
    case 'large': return process.stdout.write('界'.repeat(100000))
    case 'timeout': return
    case 'bad': return console.log('not json')
    case 'exit': return process.exit(1)
    case 'error': return console.log(JSON.stringify({jsonrpc,id,error:{code:-32602,message:'server detail'}}))
    case 'slow': return setTimeout(() => send(params.arguments), 50)
    case 'split': {
      const bytes = Buffer.from(JSON.stringify({jsonrpc,id,result:'中文'})+'\r\n')
      const at = bytes.indexOf('中') + 1
      process.stdout.write(bytes.subarray(0,at)); return setTimeout(() => process.stdout.write(bytes.subarray(at)), 12)
    }
    default: return send(params.arguments)
  }
})`
const options = { command: process.execPath, allowedCommands: [process.execPath], args: ['-e', server], cwd: process.cwd() }
const gone = pid => assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' })
function bridge(t, config) {
  const client = createStdioMcpBridge({ ...options, ...config })
  t.after(async () => { await client.close(); gone(client.pid) })
  return client
}
test('commands require an explicit exact match', () => {
  for (const allowedCommands of [[], ['node'], ['*']])
    assert.throws(() => createStdioMcpBridge({ ...options, allowedCommands }), /not allowed/)
})
test('shell and composite commands rejected even when listed', () => {
  for (const command of ['cmd.exe', 'sh', 'node -v', 'node && echo'])
    assert.throws(() => createStdioMcpBridge({ command, allowedCommands: [command] }), /not allowed/)
})
test('invalid bounds rejected before spawn', () => {
  for (const config of [{timeoutMs:0},{maxResponseBytes:Infinity},{args:'-e'}])
    assert.throws(() => createStdioMcpBridge({ ...options, ...config }), TypeError)
})
test('initialize, initialized notification, list and call', async t => {
  const c = bridge(t)
  await assert.rejects(c.listTools(), /not initialized/)
  assert.ok((await c.initialize()).protocolVersion)
  assert.deepEqual((await c.listTools()).tools, [{name:'echo'}])
  const data = {text:'中文 & | ;\n第二行'}
  assert.deepEqual(await c.callTool('echo',data), data)
})
test('safe env only, credential names blocked even if explicitly requested', async t => {
  const saved = process.env
  let c
  try {
    process.env = { MCP_VISIBLE:'yes', MCP_HIDDEN:'no', OPENAI_API_KEY:'fixture', DASHSCOPE_API_KEY:'fixture', MY_TOKEN:'fixture' }
    c = bridge(t, { envAllowlist:['MCP_VISIBLE','OPENAI_API_KEY','DASHSCOPE_API_KEY','MY_TOKEN'] })
  } finally { process.env = saved }
  await c.initialize()
  assert.deepEqual(await c.callTool('env'), {safe:'yes',hidden:false,sensitive:false})
})
test('split UTF-8 and CRLF', async t => {
  const c = bridge(t); await c.initialize()
  assert.equal(await c.callTool('split'), '中文')
})
test('concurrent out of order calls resolve by id', async t => {
  const c = bridge(t); await Promise.all([c.initialize(),c.initialize()])
  assert.deepEqual(await Promise.all([c.callTool('slow',{i:1}),c.callTool('echo',{i:2})]), [{i:1},{i:2}])
})
test('RPC errors do not expose server messages or poison later calls', async t => {
  const c = bridge(t); await c.initialize()
  await assert.rejects(c.callTool('error'), {message:'MCP JSON-RPC error'})
  await c.listTools()
})
for (const [name, reason] of [['large',/byte limit/],['timeout',/timeout/],['bad',/Invalid MCP frame/],['exit',/exited/]]) {
  test(`${name} rejects and reaps the child`, async t => {
    const c = bridge(t, {timeoutMs: name === 'timeout' ? 1000 : 4000}); await c.initialize()
    await assert.rejects(c.callTool(name), reason)
    gone(c.pid)
  })
}
test('custom byte limit applies to UTF-8 bytes, not JS characters', async t => {
  const c = bridge(t, {maxResponseBytes:256}); await c.initialize()
  await assert.rejects(c.callTool('echo',{text:'界'.repeat(100)}), /byte limit/)
  gone(c.pid)
})
test('failed spawn settles initialization and close', async () => {
  const command = 'missing-stdio-mcp-fixture-iter13'
  const client = createStdioMcpBridge({command,allowedCommands:[command]})
  await assert.rejects(client.initialize(), /transport failed/)
  await client.close()
})
test('close is idempotent and settles pending calls', async t => {
  const c = bridge(t); await c.initialize()
  const pending = assert.rejects(c.callTool('timeout'), /closed/)
  await Promise.all([pending,c.close(),c.close()]); gone(c.pid)
  await assert.rejects(c.listTools(), /closed/)
})
test('readonly descriptions are immutable and grant no execution', () => {
  assert.ok(Object.isFrozen(STDIO_MCP_PRESETS))
  assert.deepEqual(Object.keys(STDIO_MCP_PRESETS), ['filesystem-readonly','git-readonly','sqlite-readonly'])
})
