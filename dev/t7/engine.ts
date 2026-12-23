// Loads trace-seven at one pinned commit. Its code is never copied into this repo (it has no licence).
import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join, resolve } from 'node:path'
import type { Header, Side } from './journal.ts'

export const PIN = '7ae73f0e1f21e03f19bb518222091f7965f548ab'
const REPO = process.env.T7_REPO ?? resolve(import.meta.dirname, '../../../trace-seven')
const CACHE = join(process.env.XDG_CACHE_HOME ?? join(homedir(), '.cache'), 't7')

function extract(sha: string) {
  const dest = join(CACHE, sha)
  if (existsSync(join(dest, '.complete'))) return dest
  const git = (args: string[], input?: Buffer) => execFileSync('git', ['-C', REPO, ...args], { input, maxBuffer: 2 ** 30, stdio: ['pipe', 'pipe', 'pipe'] })
  try { git(['cat-file', '-e', sha + '^{commit}']) } catch {
    throw Error(`trace-seven commit ${sha} is not in ${REPO}. Run: git -C ${REPO} fetch origin   (or set T7_REPO)`)
  }
  const files = git(['ls-tree', '-r', '--name-only', sha, 'game']).toString().split('\n')
    .filter(f => /\.(ts|json)$/.test(f) && !/^game\/(public|tests|bench)\//.test(f))
  mkdirSync(CACHE, { recursive: true })
  const tmp = mkdtempSync(join(CACHE, 'extract-'))
  execFileSync('tar', ['-x', '-C', tmp], { input: git(['archive', sha, '--', ...files]) })
  writeFileSync(join(tmp, '.complete'), '')
  // Another process may have won the race. Its copy is the same commit.
  try { renameSync(tmp, dest) } catch { rmSync(tmp, { recursive: true, force: true }); if (!existsSync(join(dest, '.complete'))) throw Error('Could not extract ' + sha) }
  return dest
}

export async function loadEngine(sha = PIN) {
  const game = join(extract(sha), 'game') + '/'
  const [{ Match }, { cards }, { library, canPair }, { choose }, { stops }, { english }, moves, { policyRoll }] = await Promise.all(
    ['engine.ts', 'catalog.ts', 'lists.ts', 'ai.ts', 'engine/timing.ts', 'engine/messages.ts', 'engine/playbackMove.ts', 'policyRoll.ts'].map(f => import(game + f)))
  const every = (policy: (s: string) => string) => ({ stops: Object.fromEntries(Object.keys(stops).map(s => [s, policy(s)])) })
  const offRun = new Set(['start-window', 'response', 'end-window'])
  // "able" asks a seat whenever it has a legal play. Outside runs the Runner keeps the engine's Smart
  // timing: 96% of the extra offers there were strength pumps that do nothing.
  const timing = { smart: undefined, able: { corp: every(() => 'able'), runner: every(s => offRun.has(s) ? 'smart' : 'able') } }
  return {
    sha, cards, library, canPair, stops, english,
    handle: (uid: string) => uid.slice(0, 6),
    newMatch: (h: Header) => new Match(h.seed, h.decks.corp, h.decks.runner, undefined, undefined, false, undefined, timing[h.timing]),
    playedMove: (m: any, view: any, key: string) => moves.playedMove(view, key, {}, view.side, m.playbackMode(view.side, key)),
    resolvedMove: moves.resolvedMove,
    // The opponent's list is withheld, so the bot knows what a model seat knows.
    bot: (h: Header, m: any, view: any, memory: object): string => choose(view, 'hard', memory, undefined, true, policyRoll(h.seed, view, m.decisionNumber)),
  }
}
export type Engine = Awaited<ReturnType<typeof loadEngine>>
export type { Side }
