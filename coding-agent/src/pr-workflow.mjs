/**
 * Hunk-anchored automated code review & Issue-to-Draft-PR preparation (no auto-push without approval).
 */
import { execFile } from 'node:child_process'
import path from 'node:path'
import { promisify } from 'node:util'

const execFileAsync = promisify(execFile)

const RISK_PATTERNS = [
  { rule: 'unsafe_shell_exec', severity: 'HIGH', regex: /\b(?:execSync|eval|Function)\s*\(/, message: '避免非沙箱动态代码执行或同步 shell 调用' },
  { rule: 'debug_leftover', severity: 'LOW', regex: /\bconsole\.(?:log|debug)\s*\(/, message: '生产代码中存在调试日志输出，请确认是否移除' },
  { rule: 'todo_marker', severity: 'LOW', regex: /\b(?:TODO|FIXME|XXX)\b/, message: '改动中包含未关闭的 TODO/FIXME 标记' },
  { rule: 'broad_catch', severity: 'MEDIUM', regex: /catch\s*\([^)]*\)\s*\{\s*\}/, message: '空 catch 块可能吞掉异常并破坏 fail-closed 行为' },
  { rule: 'secret_hint', severity: 'CRITICAL', regex: new RegExp('(?:sk' + '-[A-Za-z0-9_-]{8,}|ghp' + '_[A-Za-z0-9]{8,}|-----BEGIN ' + 'PRIVATE' + ' KEY-----)'), message: '疑似凭据或私钥字面量，禁止合入 PR' },
]

export function reviewUnifiedDiff(diffText) {
  const comments = []
  let currentFile = 'unknown'
  let currentHunk = '@@ -1,1 +1,1 @@'
  let afterLine = 1
  for (const rawLine of String(diffText || '').split(/\r?\n/)) {
    if (rawLine.startsWith('+++ b/')) {
      currentFile = rawLine.slice(6).trim()
    } else if (rawLine.startsWith('@@ ')) {
      currentHunk = rawLine.trim()
      const m = /\+(\d+)/.exec(rawLine)
      afterLine = m ? Number(m[1]) : 1
    } else if (rawLine.startsWith('+') && !rawLine.startsWith('+++')) {
      const code = rawLine.slice(1)
      for (const p of RISK_PATTERNS) {
        if (p.regex.test(code)) {
          comments.push({
            file: currentFile,
            hunk: currentHunk,
            line: afterLine,
            severity: p.severity,
            rule: p.rule,
            message: p.message,
          })
        }
      }
      afterLine++
    } else if (!rawLine.startsWith('-')) {
      afterLine++
    }
  }
  const hasCritical = comments.some(c => c.severity === 'CRITICAL' || c.severity === 'HIGH')
  const riskScore = Math.min(100, comments.reduce((s, c) => s + ({ CRITICAL: 50, HIGH: 30, MEDIUM: 15, LOW: 5 }[c.severity] || 5), 0))
  return {
    approvedForDraftPr: !hasCritical,
    riskScore,
    commentCount: comments.length,
    comments,
  }
}

export async function prepareIssueDraftPr({ workspace, issueTitle, issueNumber = 1, branchName = '', baseRef = 'HEAD' } = {}) {
  const cwd = path.resolve(workspace || '.')
  const git = async args => (await execFileAsync('git', ['-C', cwd, ...args], { timeout: 10000 })).stdout
  const cleanIssue = String(issueTitle || 'Issue fix').trim().slice(0, 120)
  const slug = cleanIssue.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 32) || 'fix'
  const branch = branchName || `fix/issue-${issueNumber}-${slug}`

  const statusOut = (await git(['status', '--porcelain'])).trim()
  const diffOut = await git(['diff', baseRef])
  const review = reviewUnifiedDiff(diffOut)
  const currentBranch = (await git(['branch', '--show-current'])).trim() || baseRef

  const markdown = [
    `# [Draft PR] (#${issueNumber}) ${cleanIssue}`,
    '',
    `- **Source Branch:** \`${branch}\` (base: \`${currentBranch}\`)`,
    `- **Risk Score:** \`${review.riskScore}/100\` (${review.approvedForDraftPr ? 'READY_FOR_REVIEW' : 'BLOCKED_HIGH_RISK'})`,
    `- **Hunk Findings:** ${review.commentCount}`,
    '',
    '## Automated Hunk Review Comments',
    ...(review.comments.length
      ? review.comments.map(c => `- **[${c.severity}]** \`${c.file}:${c.line}\` (${c.rule}): ${c.message}`)
      : ['- No risky diff hunks detected.']),
    '',
    '## Human Gate',
    '- Explicit user approval is required before `git push` or opening an external PR.',
  ].join('\n')

  return {
    issueNumber,
    issueTitle: cleanIssue,
    suggestedBranch: branch,
    baseBranch: currentBranch,
    dirtyFileCount: statusOut ? statusOut.split(/\r?\n/).length : 0,
    requiresHumanPushApproval: true,
    review,
    prMarkdown: markdown,
  }
}
