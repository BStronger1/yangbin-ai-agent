import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { PassThrough } from 'node:stream'
import { handleAcpRequest, startAcpStdio } from '../src/acp-server.mjs'

test('ACP bridge handles initialize, workspace/symbol, diff/review and unknown method fail-closed', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yb-acp-'))
  try {
    await fs.writeFile(path.join(dir, 'sample.js'), 'export function buildAgentPlan(goal) { return goal.trim(); }\n', 'utf8')

    const init = await handleAcpRequest({ jsonrpc: '2.0', id: 1, method: 'initialize', params: {} }, dir)
    assert.equal(init.result.serverInfo.name, 'yangbin-code-acp')
    assert.equal(init.result.capabilities.symbolGraph, true)

    const sym = await handleAcpRequest({ jsonrpc: '2.0', id: 2, method: 'workspace/symbol', params: { symbol: 'buildAgentPlan' } }, dir)
    assert.ok(sym.result.fileCount >= 1)
    assert.match(sym.result.subgraph.text, /sample\.js/)

    const diff = await handleAcpRequest({
      jsonrpc: '2.0',
      id: 3,
      method: 'diff/review',
      params: { diff: '+++ b/a.js\n@@ -1,1 +1,1 @@\n+eval(userInput)\n' },
    }, dir)
    assert.equal(diff.result.approvedForDraftPr, false)
    assert.equal(diff.result.comments[0].rule, 'unsafe_shell_exec')

    const unknown = await handleAcpRequest({ jsonrpc: '2.0', id: 4, method: 'unsupported/op' }, dir)
    assert.equal(unknown.error.code, -32601)
  } finally {
    await fs.rm(dir, { recursive: true, force: true })
  }
})

test('startAcpStdio processes newline-delimited JSON-RPC frames over pipes', async () => {
  const input = new PassThrough()
  const output = new PassThrough()
  let collected = ''
  output.on('data', chunk => { collected += chunk.toString('utf8') })

  const done = startAcpStdio(process.cwd(), input, output)
  input.write(JSON.stringify({ jsonrpc: '2.0', id: 10, method: 'initialize' }) + '\n')
  input.write(JSON.stringify({ jsonrpc: '2.0', id: 11, method: 'shutdown' }) + '\n')
  input.end()
  await done

  const lines = collected.trim().split(/\r?\n/).map(l => JSON.parse(l))
  assert.equal(lines.length, 2)
  assert.equal(lines[0].id, 10)
  assert.equal(lines[1].result.ok, true)
})
