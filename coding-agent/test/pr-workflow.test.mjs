import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { reviewUnifiedDiff, prepareIssueDraftPr } from '../src/pr-workflow.mjs'

test('reviewUnifiedDiff flags risky hunks at exact lines and approves clean patches', () => {
  const dirtyDiff = [
    '+++ b/src/app.js',
    '@@ -10,2 +10,4 @@',
    ' const a = 1',
    '+console.log("debug")',
    '+const token = "ghp_' + 'A'.repeat(24) + '"',
  ].join('\n')
  const dirty = reviewUnifiedDiff(dirtyDiff)
  assert.equal(dirty.approvedForDraftPr, false)
  assert.equal(dirty.commentCount, 2)
  assert.equal(dirty.comments[0].line, 11)
  assert.equal(dirty.comments[1].severity, 'CRITICAL')

  const cleanDiff = [
    '+++ b/src/app.js',
    '@@ -10,2 +10,2 @@',
    '-return items[0] || null',
    '+return items[0] ?? null',
  ].join('\n')
  const clean = reviewUnifiedDiff(cleanDiff)
  assert.equal(clean.approvedForDraftPr, true)
  assert.equal(clean.riskScore, 0)
})

test('prepareIssueDraftPr generates Draft PR markdown on temp git repo without auto-pushing', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yb-pr-test-'))
  try {
    execFileSync('git', ['init'], { cwd: dir })
    execFileSync('git', ['config', 'user.email', 'test@example.invalid'], { cwd: dir })
    execFileSync('git', ['config', 'user.name', 'Test'], { cwd: dir })
    await fs.writeFile(path.join(dir, 'index.js'), 'export const val = 1;\n', 'utf8')
    execFileSync('git', ['add', '.'], { cwd: dir })
    execFileSync('git', ['commit', '-m', 'init'], { cwd: dir })
    await fs.writeFile(path.join(dir, 'index.js'), 'export const val = 2;\n// TODO fix later\n', 'utf8')

    const pr = await prepareIssueDraftPr({ workspace: dir, issueNumber: 42, issueTitle: 'Fix nullish value' })
    assert.equal(pr.requiresHumanPushApproval, true)
    assert.equal(pr.review.approvedForDraftPr, true)
    assert.equal(pr.review.commentCount, 1)
    assert.match(pr.prMarkdown, /# \[Draft PR\] \(#42\) Fix nullish value/)
  } finally {
    await fs.rm(dir, { recursive: true, force: true })
  }
})
