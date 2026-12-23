// A seat backed by ~/bin/askmodel. One new, stateless session per decision.
import { execFile, execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import type { Reply, Seat } from './game.ts'

const askmodel = () => process.env.ASKMODEL ?? 'askmodel'
type Backend = 'claude' | 'codex'

// askmodel cannot switch a seat's tools off, so a reply counts only if its trace shows that none was used.
// Anything this does not recognise is refused.
export function readTrace(backend: Backend, text: string): { ok: boolean; reason?: string } {
  const no = (reason: string) => ({ ok: false, reason })
  let done = false, answered = false
  for (const line of text.split('\n').filter(Boolean)) {
    let e: any
    try { e = JSON.parse(line) } catch { return no('trace unreadable') }
    if (typeof e?.type !== 'string') return no('trace unreadable')
    if (backend === 'claude') {
      if (e.type === 'result') done = true
      else if (e.type === 'assistant' || e.type === 'user') {
        for (const c of Array.isArray(e.message?.content) ? e.message.content : [{ type: 'missing content' }])
          if (c?.type === 'text') answered ||= e.type === 'assistant' && !!c.text
          else if (!['thinking', 'redacted_thinking'].includes(c?.type)) return no(`used a tool: ${JSON.stringify(c?.name ?? c?.type)}`)
      } else if (!['system', 'rate_limit_event'].includes(e.type)) return no(`trace has an unknown event: ${e.type}`)
    } else {
      if (e.type === 'turn.completed') done = true
      else if (['item.started', 'item.updated', 'item.completed'].includes(e.type)) {
        if (e.item?.type === 'agent_message') answered ||= e.type === 'item.completed' && !!e.item.text && e.item.phase !== 'commentary'
        else if (e.item?.type !== 'reasoning') return no(`used a tool: ${JSON.stringify(e.item?.type)}`)
      }
      else if (!['thread.started', 'turn.started'].includes(e.type)) return no(`trace has an unknown event: ${e.type}`)
    }
  }
  return done && answered ? { ok: true } : no('trace incomplete')
}

const real = (p: string): string => existsSync(p) ? realpathSync(p) : join(real(dirname(p)), p.slice(dirname(p).length + 1))
// A seat's tools may write to temp directories, so its own evidence must not be kept there.
export function checkOutDir(dir: string) {
  const at = real(resolve(dir)) + '/'
  for (const t of [tmpdir(), '/tmp', '/var/tmp', process.env.TMPDIR].filter(Boolean) as string[])
    if (at.startsWith(real(t).replace(/\/$/, '') + '/')) throw Error(`${dir} is inside a temp directory (${t}), where a seat could write. Choose another --out`)
}

// macOS gives each user a private temp root. Seats get a TMPDIR of their own below it, so they cannot
// write to the shared parent and leave instructions for a later call.
function callRoot() {
  let base = tmpdir()
  if (process.platform === 'darwin') base = execFileSync('getconf', ['DARWIN_USER_TEMP_DIR']).toString().trim()
  for (let d = real(base); ; d = dirname(d)) {
    for (const f of ['CLAUDE.md', 'AGENTS.md', '.git']) if (existsSync(join(d, f))) throw Error(`${join(d, f)} would be loaded by a seat`)
    if (d === dirname(d)) break
  }
  return mkdtempSync(join(base, 't7-calls-'))
}

export function resolveSeat(name: string): { backend: Backend; model: string } {
  const [backend, model] = execFileSync(askmodel(), ['--resolve', name]).toString().trim().split('\t')
  if (backend !== 'claude' && backend !== 'codex') throw Error(`${name} runs on ${backend}. Only claude and codex seats are supported`)
  return { backend, model }
}

export function askmodelSeat(name: string, dir: string, o: { effort?: string; timeout?: number; backend: Backend; model: string }): Seat & { close: () => void } {
  const { backend, model, timeout = 180 } = o
  const calls = join(dir, 'calls'), root = callRoot()
  mkdirSync(calls, { recursive: true })
  return {
    name,
    close: () => rmSync(root, { recursive: true, force: true }),
    ask: async (prompt, { n, side, attempt }) => {
      const base = mkdtempSync(join(calls, `${String(n).padStart(4, '0')}-${side}-${attempt}-`)), out = join(base, 'answer.md')
      writeFileSync(join(base, 'prompt.md'), prompt)
      const box = mkdtempSync(join(root, 'call-')), cwd = join(box, 'cwd'), tmp = join(box, 'tmp')
      mkdirSync(cwd); mkdirSync(tmp)
      const args = [name, '--backend', backend, ...(o.effort ? ['--effort', o.effort] : []), '--timeout', String(timeout), '--prompt-file', join(base, 'prompt.md'), '-o', out]
      const problem = await new Promise<string | undefined>(done => execFile(askmodel(), args,
        { cwd, env: { ...process.env, TMPDIR: tmp + '/' }, timeout: (timeout + 60) * 1000, maxBuffer: 2 ** 26 },
        (e, stdout, stderr) => done(e ? `${e.message.split('\n')[0]} ${String(stderr || stdout).trim().slice(-300)}` : undefined)))
      rmSync(box, { recursive: true, force: true })
      const read = (f: string) => existsSync(f) ? readFileSync(f, 'utf8') : ''
      let receipt: any = {}
      try { receipt = JSON.parse(read(out + '.receipt')) } catch { /* reported below */ }
      const meta = { call: base.slice(dir.length + 1), elapsed_s: receipt.elapsed_s, model: receipt.model, cli: receipt.cli_version }
      // Tool use is judged first: a call that failed after reading files is still one that read files.
      const trace = readTrace(backend, read(out + '.trace.jsonl'))
      if (!trace.ok && /used a tool/.test(trace.reason!)) return { kind: 'rejected', reason: trace.reason!, meta }
      if (problem || !receipt.ok) return { kind: 'failed', reason: problem ?? receipt.reason ?? 'no receipt', meta }
      if (receipt.backend !== backend || receipt.model !== model) return { kind: 'rejected', reason: `ran on ${receipt.backend}/${receipt.model}, not ${backend}/${model}`, meta }
      if (!trace.ok) return { kind: 'rejected', reason: trace.reason!, meta }
      return { kind: 'answer', text: read(out), meta }
    },
  }
}
