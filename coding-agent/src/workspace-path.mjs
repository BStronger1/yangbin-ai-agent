import fs from 'node:fs/promises';
import path from 'node:path';

export const protectedPart = part => /^\.coding-write-/i.test(part) || /^(\.git|\.ssh|\.aws|\.codex|\.pi|node_modules)$/i.test(part) || /^\.env(?:\.|$)/i.test(part) || /^(credentials|auth|secrets)(?:\.|$)/i.test(part) || /\.(pem|key|p12|pfx)$/i.test(part);

// Shared by ordinary coding tools and the read-only visual auditor. The caller
// supplies its canonical workspace root; every existing path component is checked.
export async function resolveWorkspacePath(workspace, input, allowMissing = false) {
  if (typeof input !== 'string' || !input || input.includes('\0')) throw new Error('A relative workspace path is required');
  if (path.isAbsolute(input) || /^[a-zA-Z]:/.test(input) || input.includes(':') || input.includes('\\')) throw new Error('Only relative paths with / separators are allowed');
  const parts = input.split('/').filter(x => x && x !== '.');
  if (parts.some(x => x === '..' || /[. ]$/.test(x) || /^(con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(x) || protectedPart(x))) throw new Error('Protected path or workspace escape rejected');
  const result = path.resolve(workspace, ...parts);
  if (result !== workspace && !result.startsWith(workspace + path.sep)) throw new Error('Workspace escape rejected');
  let current = workspace;
  for (const part of parts) {
    current = path.join(current, part);
    try {
      const stat = await fs.lstat(current);
      if (stat.isSymbolicLink() || (!stat.isDirectory() && stat.nlink > 1)) throw new Error('Linked paths are not allowed');
      const real = await fs.realpath(current);
      if (real !== workspace && !real.startsWith(workspace + path.sep)) throw new Error('Workspace escape rejected');
    } catch (e) { if (!(allowMissing && e.code === 'ENOENT')) throw e; }
  }
  return result;
}
