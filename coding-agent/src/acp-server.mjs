/**
 * Minimal stdio JSON-RPC 2.0 Agent Client Protocol (ACP) bridge for IDE integrations (VS Code / JetBrains).
 * Zero third-party dependencies; routes workspace symbol graphs & unified-diff reviews cleanly over stdio.
 */
import path from 'node:path'
import readline from 'node:readline'
import { buildSymbolDependencyGraph, extractContextSubgraph } from './symbol-graph.mjs'
import { ToolRuntime } from './tools.mjs'
import { reviewUnifiedDiff } from './pr-workflow.mjs'

export async function handleAcpRequest(request, workspace = process.cwd()) {
  const id = request?.id ?? null
  const method = String(request?.method || '')
  const params = request?.params && typeof request.params === 'object' ? request.params : {}

  try {
    if (method === 'initialize') {
      return {
        jsonrpc: '2.0',
        id,
        result: {
          protocolVersion: '2026-01',
          serverInfo: { name: 'yangbin-code-acp', version: '1.1.0' },
          capabilities: {
            symbolGraph: true,
            diffReview: true,
            tools: ['workspace/symbol', 'workspace/context', 'diff/review'],
          },
          workspaceRoot: path.resolve(workspace),
        },
      }
    }

    if (method === 'workspace/symbol' || method === 'workspace/context') {
      const targetRoot = params.workspace ? path.resolve(params.workspace) : path.resolve(workspace)
      const runtime = new ToolRuntime({ workspace: targetRoot })
      await runtime.init()
      const graph = await buildSymbolDependencyGraph({
        workspace: runtime.workspace,
        resolve: runtime.resolve.bind(runtime),
      })
      const seedSymbols = params.symbol ? [String(params.symbol)] : (Array.isArray(params.seedSymbols) ? params.seedSymbols : [])
      const seedFiles = params.file ? [String(params.file)] : (Array.isArray(params.seedFiles) ? params.seedFiles : [])
      const subgraph = extractContextSubgraph({
        graph,
        seedFiles,
        seedSymbols,
        maxHops: Number.isFinite(params.maxHops) ? params.maxHops : 2,
        maxChars: Number.isFinite(params.maxChars) ? params.maxChars : 8000,
      })
      return {
        jsonrpc: '2.0',
        id,
        result: {
          fileCount: graph.files.length,
          symbolCount: Object.keys(graph.symbols || {}).length,
          subgraph,
        },
      }
    }

    if (method === 'diff/review') {
      const review = reviewUnifiedDiff(String(params.diff || ''))
      return { jsonrpc: '2.0', id, result: review }
    }

    if (method === 'shutdown') {
      return { jsonrpc: '2.0', id, result: { ok: true } }
    }

    return {
      jsonrpc: '2.0',
      id,
      error: { code: -32601, message: `Unsupported ACP method: ${method}` },
    }
  } catch (err) {
    return {
      jsonrpc: '2.0',
      id,
      error: { code: -32603, message: err?.message || String(err) },
    }
  }
}

export function startAcpStdio(workspace = process.cwd(), input = process.stdin, output = process.stdout) {
  const rl = readline.createInterface({ input, crlfDelay: Infinity })
  let pending = Promise.resolve()
  rl.on('line', line => {
    const trimmed = line.trim()
    if (!trimmed) return
    pending = pending.then(async () => {
      let resp
      try {
        const req = JSON.parse(trimmed)
        resp = await handleAcpRequest(req, workspace)
      } catch (err) {
        resp = { jsonrpc: '2.0', id: null, error: { code: -32700, message: `Parse error: ${err?.message || err}` } }
      }
      output.write(JSON.stringify(resp) + '\n')
    })
  })
  return new Promise(resolve => {
    rl.once('close', () => pending.then(resolve))
  })
}
