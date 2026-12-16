import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { OperationJournal } from '../operation-journal.mjs'

async function fixture(t, options) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yb-journal-'))
  t.after(() => fs.rm(dir, { recursive: true, force: true }))
  return new OperationJournal(path.join(dir, 'nested', 'operations.ndjson'), options)
}

test('empty replay does not create a file', async t => {
  const j = await fixture(t)
  assert.deepEqual(await j.replay(), [])
  await assert.rejects(fs.stat(j.file), { code: 'ENOENT' })
})
test('persists ordered Unicode and embedded newlines across restart', async t => {
  const j = await fixture(t)
  const entries = [{ operation: '工作区\n切换' }, { operation: 'edit', ok: true }]
  for (const entry of entries) await j.append(entry)
  assert.deepEqual(await new OperationJournal(j.file).replay(), entries)
  assert.equal((await fs.readFile(j.file, 'utf8')).split('\n').length, 3)
})
test('standard CRC32 of {}', async t => {
  const j = await fixture(t)
  await j.append({})
  assert.equal(JSON.parse(await fs.readFile(j.file, 'utf8')).crc32, 'a3a6bf43')
})
test('nested mixed-case secrets never reach disk or mutate the caller', async t => {
  const j = await fixture(t)
  const entry = { Token: 'sensitive1', credentials: 'sensitive2', args: [{ apiKey: 'sensitive3', PASSWORD: 'sensitive4', safe: 2 }] }
  await j.append(entry)
  assert.doesNotMatch(await fs.readFile(j.file, 'utf8'), /sensitive/)
  assert.equal(entry.args[0].PASSWORD, 'sensitive4')
  assert.equal((await j.replay())[0].args[0].safe, 2)
})
for (const tail of ['{bad}\n', '{"crc32":"', Buffer.from([0xe4,0xb8])]) {
  test(`truncates damaged tail of ${tail.length} bytes exactly once`, async t => {
    const j = await fixture(t)
    await j.append({ operation: '切换' })
    const before = await fs.readFile(j.file)
    await fs.appendFile(j.file, tail)
    assert.equal(await j.recoverCorruptedTail(), tail.length)
    assert.deepEqual(await fs.readFile(j.file), before)
    assert.equal(await j.recoverCorruptedTail(), 0)
  })
}
test('automatic replay rejects valid JSON with mismatched CRC', async t => {
  const j = await fixture(t)
  await j.append({ id: 1 }); await j.append({ id: 2 })
  await fs.writeFile(j.file, (await fs.readFile(j.file,'utf8')).replace('"id":2', '"id":7'))
  assert.deepEqual(await j.replay(), [{ id: 1 }])
})
test('append heals incomplete last record after restart', async t => {
  const j = await fixture(t)
  await j.append({ id: 1 }); await fs.appendFile(j.file, '{')
  await new OperationJournal(j.file).append({ id: 2 })
  assert.deepEqual(await j.replay(), [{ id: 1 }, { id: 2 }])
})
test('interior damage fails closed without deleting valid suffix', async t => {
  const j = await fixture(t)
  await j.append({}); await fs.appendFile(j.file, 'bad\n{}\n')
  const before = await fs.readFile(j.file)
  await assert.rejects(j.append({}), /Interior/)
  assert.deepEqual(await fs.readFile(j.file), before)
})
test('byte limit retains newest whole records through concurrent rotations', async t => {
  const j = await fixture(t, { maxBytes: 150 })
  const rows = Array.from({ length: 20 }, (_, id) => ({ id, operation: '写入' }))
  await Promise.all(rows.map(row => j.append(row)))
  assert.ok((await fs.stat(j.file)).size <= 150)
  assert.deepEqual(await j.replay(), rows.slice(-2))
})
test('oversize rejection preserves history and future writes', async t => {
  const j = await fixture(t, { maxBytes: 120 })
  await j.append({ id: 1 })
  await assert.rejects(j.append({ text: '界'.repeat(60) }), RangeError)
  await j.append({ id: 2 })
  assert.deepEqual(await j.replay(), [{ id: 1 }, { id: 2 }])
})
test('multiple instances share ordered append and read queue', async t => {
  const a = await fixture(t), b = new OperationJournal(a.file)
  const rows = Array.from({ length: 60 }, (_, id) => ({ id }))
  const pending = rows.map(row => (row.id % 2 ? a : b).append(row))
  const read = a.replay()
  await Promise.all(pending)
  assert.deepEqual(await read, rows)
})
test('summary counts only retained operations', async t => {
  const j = await fixture(t)
  for (const operation of ['edit','write','edit']) await j.append({ operation })
  assert.deepEqual(await j.summarize(), { count: 3, bytes: (await fs.stat(j.file)).size, operations: { edit: 2, write: 1 } })
})
test('same-length tail corruption is recovered before the next append', async t => {
  const j = await fixture(t)
  await j.append({ id: 1 }); await j.append({ id: 2 })
  await fs.writeFile(j.file, (await fs.readFile(j.file,'utf8')).replace('"id":2', '"id":3'))
  await fs.utimes(j.file, 1, 1)
  await j.append({ id: 4 })
  assert.deepEqual(await j.replay(), [{ id: 1 }, { id: 4 }])
})
