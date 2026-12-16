/**
 * Fail-closed stdio JSON-RPC 2.0 LSP bridge with clean fallback to symbol-graph.mjs.
 */
import { spawn } from 'node:child_process'
import path from 'node:path'

const DEFAULT_ALLOWLIST = new Set([
  'typescript-language-server',
  'pyright-langserver',
  'jdtls',
  'rust-analyzer',
  'gopls',
  'clangd',
])

export function encodeLspFrame(payload) {
  const json = JSON.stringify(payload)
  const body = Buffer.from(json, 'utf8')
  const header = Buffer.from(`Content-Length: ${body.length}\r\n\r\n`, 'ascii')
  return Buffer.concat([header, body])
}

export class LspFrameParser {
  #buf = Buffer.alloc(0)
  push(chunk) {
    this.#buf = Buffer.concat([this.#buf, chunk])
    const messages = []
    while (true) {
      const sep = this.#buf.indexOf('\r\n\r\n')
      if (sep < 0) break
      const header = this.#buf.slice(0, sep).toString('ascii')
      const m = /Content-Length:\s*(\d+)/i.exec(header)
      if (!m) throw new Error('Invalid LSP frame header')
      const len = Number(m[1])
      const total = sep + 4 + len
      if (this.#buf.length < total) break
      const body = this.#buf.slice(sep + 4, total).toString('utf8')
      this.#buf = this.#buf.slice(total)
      messages.push(JSON.parse(body))
    }
    return messages
  }
}

export async function queryLspBridge({
  workspace,
  file,
  line = 0,
  character = 0,
  serverCommand = null,
  serverArgs = ['--stdio'],
  allowCustomTestServer = false,
  timeoutMs = 5000,
} = {}) {
  const absWorkspace = path.resolve(workspace || '.')
  const absFile = path.resolve(absWorkspace, file || 'index.js')
  if (!serverCommand) {
    return await fallbackSymbolGraph(absWorkspace, path.relative(absWorkspace, absFile))
  }
  const exeName = path.basename(serverCommand).replace(/\.exe$/i, '')
  if (!allowCustomTestServer && !DEFAULT_ALLOWLIST.has(exeName)) {
    throw new Error(`LSP server not in allowlist: ${exeName}`)
  }

  const child = spawn(serverCommand, serverArgs, { cwd: absWorkspace, stdio: ['pipe', 'pipe', 'pipe'], shell: false })
  const parser = new LspFrameParser()
  const pending = new Map()
  const diagnostics = []
  let nextId = 1

  const send = (method, params) => {
    const id = nextId++
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(id)
        reject(new Error(`LSP timeout on ${method}`))
      }, timeoutMs)
      pending.set(id, { resolve, reject, timer })
      child.stdin.write(encodeLspFrame({ jsonrpc: '2.0', id, method, params }))
    })
  }
  const notify = (method, params) => {
    child.stdin.write(encodeLspFrame({ jsonrpc: '2.0', method, params }))
  }

  child.stdout.on('data', chunk => {
    for (const msg of parser.push(chunk)) {
      if (msg.id != null && pending.has(msg.id)) {
        const entry = pending.get(msg.id)
        clearTimeout(entry.timer)
        pending.delete(msg.id)
        if (msg.error) entry.reject(new Error(msg.error.message || 'LSP error'))
        else entry.resolve(msg.result)
      } else if (msg.method === 'textDocument/publishDiagnostics') {
        diagnostics.push(...(msg.params?.diagnostics || []))
      }
    }
  })

  try {
    const rootUri = 'file:///' + absWorkspace.replace(/\\/g, '/').replace(/^\/+/, '')
    const docUri = 'file:///' + absFile.replace(/\\/g, '/').replace(/^\/+/, '')
    await send('initialize', { processId: process.pid, rootUri, capabilities: {} })
    notify('initialized', {})
    const [definitions, references] = await Promise.all([
      send('textDocument/definition', { textDocument: { uri: docUri }, position: { line, character } }),
      send('textDocument/references', { textDocument: { uri: docUri }, position: { line, character }, context: { includeDeclaration: true } }),
    ])
    try { await send('shutdown', null) } catch {}
    notify('exit', null)
    return {
      mode: 'lsp_stdio',
      file: path.relative(absWorkspace, absFile).replace(/\\/g, '/'),
      definitions: Array.isArray(definitions) ? definitions : definitions ? [definitions] : [],
      references: Array.isArray(references) ? references : [],
      diagnostics,
    }
  } finally {
    for (const entry of pending.values()) clearTimeout(entry.timer)
    if (child.exitCode == null) {
      child.kill()
      await new Promise(r => {
        const t = setTimeout(r, 300)
        child.once('exit', () => { clearTimeout(t); r() })
      })
    }
  }
}

async function fallbackSymbolGraph(workspace, relFile) {
  const { buildSymbolDependencyGraph, extractContextSubgraph } = await import('./symbol-graph.mjs')
  const norm = relFile.replace(/\\/g, '/')
  const graph = await buildSymbolDependencyGraph({ workspace })
  const extracted = extractContextSubgraph({ graph, seedFiles: [norm], maxChars: 4000 })
  return {
    mode: 'symbol_graph_fallback',
    file: norm,
    definitions: extracted.selectedFiles.map(f => ({ uri: f, symbolFallback: true })),
    references: [],
    diagnostics: [],
    excerpt: extracted.text,
  }
}
