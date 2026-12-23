// Shared by the tests: fake seats that never call a model.
import { mkdtempSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { loadEngine } from './engine.ts'
import { newHeader, type Reply, type Seat } from './game.ts'

export const eng = await loadEngine()
export const dir = () => mkdtempSync(join(tmpdir(), 't7-test-'))
export const fixture = (n: string) => readFileSync(new URL(`./fixtures/${n}.jsonl`, import.meta.url), 'utf8')
export function rng(s: number) { return () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 2 ** 32 } }
export const menuSize = (prompt: string) => Number(/Reply .*1 to (\d+)/.exec(prompt)![1])
export const ok = (choice: number, notes?: string): Reply => ({ kind: 'answer', text: JSON.stringify({ choice, why: 'because ' + choice, ...(notes !== undefined && { notes }) }) })
// Deterministic in the prompt alone, so an interrupted game can be compared with an uninterrupted one.
export const hashSeat = (prompts?: string[], notes = true): Seat => ({ name: 'fake', ask: async p => {
  prompts?.push(p)
  let h = 7; for (const c of p) h = (h * 31 + c.charCodeAt(0)) >>> 0
  return ok(1 + h % menuSize(p), notes ? 'n' + h : undefined)
} })
export const header = (seed = 's', over = {}) => newHeader(eng, { seed, corpDeck: 'built', runnerDeck: 'docklands', corp: 'fake', runner: 'fake', ...over })
export const fast = { retryDelays: [0, 0, 0] }

// Deck pairs spread across the whole library.
export function pairs(count: number): [string, string][] {
  const names = Object.keys(eng.library), corps = names.filter(n => eng.library[n].side === 'corp'), out: [string, string][] = []
  for (let i = 0; i < count; i++) {
    const c = corps[Math.floor(i * corps.length / count)], fits = names.filter(n => eng.library[n].side === 'runner' && eng.canPair(eng.library[c], eng.library[n]))
    if (fits.length) out.push([c, fits[i * 7 % fits.length]])
  }
  return out
}
