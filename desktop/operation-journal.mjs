import fs from 'node:fs/promises'
import path from 'node:path'
import { randomUUID } from 'node:crypto'
import { crc32 } from 'node:zlib'

// One writer per file in the Electron main process, including across instances.
const queues = new Map()
const sensitive = /token|key|password|passwd|secret|authorization|cookie|credential/i
const checksum = bytes => crc32(bytes).toString(16).padStart(8, '0')

function encode(entry) {
  if (!entry || typeof entry !== 'object' || Array.isArray(entry)) throw new TypeError('Expected an entry object')
  const payload = JSON.stringify(entry, (key, value) => sensitive.test(key) ? '[REDACTED]' : value)
  if (!payload?.startsWith('{')) throw new TypeError('Expected JSON object')
  return Buffer.from(`{"crc32":"${checksum(payload)}","entry":${payload}}\n`)
}

// Check the original bytes, not a re-serialization. Newline commits a record.
function decode(bytes) {
  const header = bytes.subarray(0, 28).toString('utf8')
  const match = /^\{"crc32":"([a-f0-9]{8})","entry":/.exec(header)
  if (!match || bytes.at(-1) !== 125) throw new Error('Invalid journal envelope')
  const body = bytes.subarray(match[0].length, -1)
  if (checksum(body) !== match[1]) throw new Error('CRC mismatch')
  const entry = JSON.parse(body.toString('utf8'))
  if (!entry || typeof entry !== 'object' || Array.isArray(entry)) throw new Error('Invalid entry')
  return entry
}

export class OperationJournal {
  #knownRevision
  async #revision() {
    try {
      const { ino, size, mtimeNs, ctimeNs } = await fs.stat(this.file, { bigint: true })
      return { size: Number(size), revision: `${ino}:${size}:${mtimeNs}:${ctimeNs}` }
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
      return { size: 0, revision: 'missing' }
    }
  }
  constructor(file, { maxBytes = 1024 * 1024 } = {}) {
    if (!Number.isSafeInteger(maxBytes) || maxBytes < 1) throw new RangeError('Invalid maxBytes')
    this.file = path.resolve(file)
    this.maxBytes = maxBytes
  }

  #run(action) {
    const id = process.platform === 'win32' ? this.file.toLowerCase() : this.file
    const result = (queues.get(id) ?? Promise.resolve()).then(action)
    const done = () => { if (queues.get(id) === tail) queues.delete(id) }
    const tail = result.then(done, done)
    queues.set(id, tail)
    return result
  }

  async #scan() {
    let data
    try { data = await fs.readFile(this.file) }
    catch (error) {
      if (error.code !== 'ENOENT') throw error
      data = Buffer.alloc(0)
    }
    let offset = 0
    const entries = [], starts = []
    while (offset < data.length) {
      const end = data.indexOf(10, offset)
      if (end < 0) break
      try { entries.push(decode(data.subarray(offset, end))) }
      catch {
        // Never silently discard later records to repair an interior error.
        if (end + 1 !== data.length) throw new Error(`Interior journal corruption at byte ${offset}`)
        break
      }
      starts.push(offset)
      offset = end + 1
    }
    const truncatedBytes = data.length - offset
    if (truncatedBytes) await fs.truncate(this.file, offset)
    this.#knownRevision = (await this.#revision()).revision
    return { entries, starts, data: data.subarray(0, offset), truncatedBytes }
  }

  async append(entry) {
    const line = encode(entry)
    if (line.length > this.maxBytes) throw new RangeError('Entry exceeds maxBytes')
    return this.#run(async () => {
      await fs.mkdir(path.dirname(this.file), { recursive: true })
      const { size, revision } = await this.#revision()
      if (revision !== this.#knownRevision || size + line.length > this.maxBytes) {
        const { data, starts } = await this.#scan()
        if (data.length + line.length > this.maxBytes) {
          const from = starts.find(start => data.length - start + line.length <= this.maxBytes) ?? data.length
          const rolled = Buffer.concat([data.subarray(from), line])
          const temp = `${this.file}.${randomUUID()}.tmp`
          try {
            await fs.writeFile(temp, rolled, { flag: 'wx', mode: 0o600, flush: true })
            await fs.rename(temp, this.file)
          } finally { await fs.rm(temp, { force: true }) }
          this.#knownRevision = (await this.#revision()).revision
          return
        }
      }
      await fs.appendFile(this.file, line, { mode: 0o600, flush: true })
      this.#knownRevision = (await this.#revision()).revision
    })
  }

  replay() { return this.#run(async () => (await this.#scan()).entries) }
  recoverCorruptedTail() { return this.#run(async () => (await this.#scan()).truncatedBytes) }
  summarize() {
    return this.#run(async () => {
      const { entries, data } = await this.#scan()
      const counts = new Map()
      for (const { operation } of entries) {
        const name = typeof operation === 'string' ? operation : 'unknown'
        counts.set(name, (counts.get(name) ?? 0) + 1)
      }
      return { count: entries.length, bytes: data.length, operations: Object.fromEntries(counts) }
    })
  }
}