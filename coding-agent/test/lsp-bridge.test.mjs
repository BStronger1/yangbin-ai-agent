import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { queryLspBridge } from '../src/lsp-bridge.mjs'

test('queryLspBridge rejects unapproved LSP executables fail-closed', async () => {
  await assert.rejects(
    () => queryLspBridge({ workspace: '.', file: 'package.json', serverCommand: 'bash', allowCustomTestServer: false }),
    /not in allowlist/i,
  )
})

test('queryLspBridge executes stdio JSON-RPC initialize, definition, references & diagnostics against mock server', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yb-lsp-test-'))
  try {
    const serverScript = path.join(dir, 'mock-lsp.mjs')
    await fs.writeFile(serverScript, `
      let buf = Buffer.alloc(0);
      function send(obj) {
        const b = Buffer.from(JSON.stringify(obj), 'utf8');
        process.stdout.write('Content-Length: ' + b.length + '\\r\\n\\r\\n');
        process.stdout.write(b);
      }
      process.stdin.on('data', chunk => {
        buf = Buffer.concat([buf, chunk]);
        while (true) {
          const sep = buf.indexOf('\\r\\n\\r\\n');
          if (sep < 0) break;
          const m = /Content-Length:\\s*(\\d+)/i.exec(buf.slice(0, sep).toString('ascii'));
          const len = Number(m[1]);
          if (buf.length < sep + 4 + len) break;
          const msg = JSON.parse(buf.slice(sep + 4, sep + 4 + len).toString('utf8'));
          buf = buf.slice(sep + 4 + len);
          if (msg.method === 'initialize') {
            send({ jsonrpc: '2.0', id: msg.id, result: { capabilities: { definitionProvider: true } } });
            send({ jsonrpc: '2.0', method: 'textDocument/publishDiagnostics', params: { diagnostics: [{ message: 'Unused import', severity: 2 }] } });
          } else if (msg.method === 'textDocument/definition') {
            send({ jsonrpc: '2.0', id: msg.id, result: [{ uri: msg.params.textDocument.uri, range: { start: { line: 4, character: 2 } } }] });
          } else if (msg.method === 'textDocument/references') {
            send({ jsonrpc: '2.0', id: msg.id, result: [{ uri: msg.params.textDocument.uri, range: { start: { line: 10, character: 0 } } }] });
          } else if (msg.method === 'shutdown') {
            send({ jsonrpc: '2.0', id: msg.id, result: null });
          } else if (msg.method === 'exit') {
            process.exit(0);
          }
        }
      });
    `, 'utf8')

    const res = await queryLspBridge({
      workspace: dir,
      file: 'demo.mjs',
      line: 4,
      character: 2,
      serverCommand: process.execPath,
      serverArgs: [serverScript],
      allowCustomTestServer: true,
    })
    assert.equal(res.mode, 'lsp_stdio')
    assert.equal(res.definitions.length, 1)
    assert.equal(res.references.length, 1)
    assert.equal(res.diagnostics.length, 1)
    assert.equal(res.diagnostics[0].message, 'Unused import')
  } finally {
    await fs.rm(dir, { recursive: true, force: true, maxRetries: 6, retryDelay: 50 })
  }
})

test('queryLspBridge falls back cleanly to symbol-graph when no LSP binary is configured', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yb-lsp-fb-'))
  try {
    await fs.writeFile(path.join(dir, 'main.js'), 'export function ping() { return "pong"; }\n', 'utf8')
    const res = await queryLspBridge({ workspace: dir, file: 'main.js' })
    assert.equal(res.mode, 'symbol_graph_fallback')
    assert.ok(res.definitions.length >= 1)
  } finally {
    await fs.rm(dir, { recursive: true, force: true, maxRetries: 6, retryDelay: 50 })
  }
})
