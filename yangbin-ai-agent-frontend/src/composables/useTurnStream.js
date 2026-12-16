import { reactive } from 'vue'

// Transient deltas never replace persisted turn state. The server's snapshot
// cursor and answer are captured together, including on a fresh subscription.
export function useTurnStream() {
  const streams = reactive(new Map())
  const active = turn => ['RUNNING', 'CANCELLING'].includes(turn?.status)
  function align(page) {
    for (const turn of page.turns || []) {
      const current = streams.get(turn.id), progress = page.streamProgress?.[turn.id]
      if (!active(turn)) { streams.delete(turn.id); continue }
      if (progress && Number.isSafeInteger(progress.seq)) {
        if (!current || page.revision > current.revision || progress.seq >= current.seq) {
          streams.set(turn.id, { text: turn.answer || '', seq: progress.seq, revision: page.revision, ttftMs: progress.ttftMs ?? current?.ttftMs })
        }
      } else if (current && page.revision > current.revision) streams.delete(turn.id)
    }
  }
  function append(page, delta) {
    const turn = page?.turns?.find(item => item.id === delta?.turnId)
    if (!active(turn) || !Number.isSafeInteger(delta.seq) || delta.seq < 1 || typeof delta.delta !== 'string') return false
    if (delta.revision != null && delta.revision < page.revision) return false
    const previous = streams.get(turn.id) || { text: turn.answer || '', seq: page.streamProgress?.[turn.id]?.seq || 0, revision: page.revision }
    if (delta.seq <= previous.seq) return false
    if (delta.seq !== previous.seq + 1 || (delta.revision != null && delta.revision > page.revision)) return 'gap'
    streams.set(turn.id, { ...previous, text: previous.text + delta.delta, seq: delta.seq, revision: delta.revision ?? page.revision, ttftMs: delta.ttftMs ?? previous.ttftMs })
    return true
  }
  return { align, append, clear: () => streams.clear(), text: turn => active(turn) ? streams.get(turn.id)?.text ?? turn.answer ?? '' : turn.answer || '', ttft: turn => streams.get(turn.id)?.ttftMs }
}
