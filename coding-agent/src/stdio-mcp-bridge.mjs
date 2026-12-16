import { spawn } from 'node:child_process'
import { isAbsolute, basename } from 'node:path'

// Descriptions only: no auto-install, implicit command grant or server-side permission claim.
export const STDIO_MCP_PRESETS = Object.freeze({
  'filesystem-readonly': '仅列出和读取已授权目录中的文件',
  'git-readonly': '仅查看本地 Git 状态、日志和差异',
  'sqlite-readonly': '仅以只读连接查看 SQLite 表结构和查询结果',
})

const sensitive = /key|token|secret|pass|auth|credential|cookie|session|bearer|private|connection|(?:database|redis|mongo)_url|dsn|proxy|signature|(?:^|_)pwd(?:$|_)|^node_|^ld_|^dyld_/i
const shells = /^(?:cmd|powershell|pwsh|sh|bash|zsh|dash|fish|csh|wscript|cscript)(?:\.exe)?$|\.(?:cmd|bat|ps1)$/i

/** Trusted local configuration only. Tool arguments travel as JSON, never as process arguments. */
export function createStdioMcpBridge({ command, args = [], cwd, allowedCommands = [], timeoutMs = 10000,
  maxResponseBytes = 256 * 1024, envAllowlist = [] } = {}) {
  if (!Array.isArray(allowedCommands) || typeof command !== 'string' || !command || !allowedCommands.includes(command)
      || /[\0\r\n|&;`<>$]/.test(command) || (!isAbsolute(command) && !/^[\w.-]+$/.test(command)) || shells.test(basename(command))) {
    throw new Error('MCP command not allowed')
  }
  if (!Array.isArray(args) || args.some(arg => typeof arg !== 'string' || arg.includes('\0')) || !Array.isArray(envAllowlist)
      || !Number.isSafeInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 2147483647
      || !Number.isSafeInteger(maxResponseBytes) || maxResponseBytes < 1 || maxResponseBytes > 16 * 1024 * 1024) {
    throw new TypeError('Invalid MCP configuration')
  }
  const env = Object.create(null)
  for (const name of envAllowlist) {
    if (typeof name !== 'string' || !/^[A-Za-z_][A-Za-z0-9_]*$/.test(name)) throw new TypeError('Invalid environment name')
    if (!sensitive.test(name) && Object.hasOwn(process.env, name)) env[name] = process.env[name]
  }
  const child = spawn(command, args, { cwd, env, shell: false, windowsHide: true, stdio: ['pipe', 'pipe', 'ignore'] })
  const pending = new Map()
  // Reuse one byte-bounded frame even if stdout arrives one byte at a time.
  const frame = Buffer.allocUnsafe(maxResponseBytes)
  let used = 0, sequence = 0, initialization, ready = false, failure
  function killChild() {
    if (child.pid && child.exitCode === null && child.signalCode === null) child.kill('SIGKILL')
  }
  process.once('exit', killChild)
  const closed = new Promise(resolve => child.once('close', () => {
    process.off('exit', killChild)
    failure ??= new Error('MCP process exited')
    for (const entry of pending.values()) { clearTimeout(entry.timer); entry.reject(failure) }
    pending.clear()
    resolve()
  }))
  function stop(reason) {
    if (!failure) {
      failure = reason
      child.stdin.destroy()
      child.stdout.destroy()
      killChild()
    }
    return closed
  }
  const broken = () => stop(new Error('MCP transport failed'))
  child.once('error', broken)
  child.stdin.on('error', broken)
  child.stdout.on('error', broken)
  function receive(line) {
    const msg = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(line))
    if (msg?.jsonrpc !== '2.0') throw new Error()
    if (!Object.hasOwn(msg, 'id') && typeof msg.method === 'string') return // notification
    const entry = pending.get(msg.id)
    if (!entry || 'method' in msg || ('result' in msg) === ('error' in msg)) throw new Error()
    pending.delete(msg.id)
    clearTimeout(entry.timer)
    if ('error' in msg) entry.reject(new Error('MCP JSON-RPC error'))
    else entry.resolve(msg.result)
  }
  child.stdout.on('data', chunk => {
    let start = 0
    while (start < chunk.length && !failure) {
      const end = chunk.indexOf(10, start)
      const part = chunk.subarray(start, end < 0 ? chunk.length : end)
      if (used + part.length > maxResponseBytes) return stop(new Error('MCP response exceeds byte limit'))
      used += part.copy(frame, used)
      if (end < 0) break
      try { if (used) receive(frame.subarray(0, used)) } catch { return stop(new Error('Invalid MCP frame')) }
      used = 0
      start = end + 1
    }
  })
  function send(message) {
    child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n')
  }
  async function request(method, params) {
    if (failure) throw failure
    if (!ready && method !== 'initialize') throw new Error('MCP not initialized')
    if (pending.size >= 32) throw new Error('MCP pending limit')
    const id = ++sequence
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => stop(new Error('MCP request timeout')), timeoutMs)
      pending.set(id, { resolve, reject, timer })
      try { send({ id, method, params }) } catch (error) { clearTimeout(timer); pending.delete(id); reject(error) }
    })
  }
  async function initialize() {
    if (failure) throw failure
    initialization ??= request('initialize', { protocolVersion: '2025-06-18', capabilities: {},
      clientInfo: { name: 'yangbin-local', version: '1.0.0' } }).then(result => {
      if (!result?.protocolVersion || failure) throw new Error('Invalid MCP handshake')
      send({ method: 'notifications/initialized' })
      ready = true
      return result
    }).catch(async error => { await stop(error); throw error })
    return initialization
  }
  return Object.freeze({
    pid: child.pid, initialize,
    listTools: (params = {}) => request('tools/list', params),
    callTool: (name, args = {}) => request('tools/call', { name, arguments: args }),
    close: () => stop(new Error('MCP bridge closed')),
  })
}
