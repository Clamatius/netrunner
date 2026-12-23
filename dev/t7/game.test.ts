import { test } from 'node:test'
import assert from 'node:assert/strict'
import { eng, dir, menuSize, ok, hashSeat, header, rng } from './testkit.ts'
import { play, type Seat } from './game.ts'
import { readJournal, Table } from './journal.ts'
import { describeOptions } from './prompt.ts'

test('notes and reasons never reach the other seat', async () => {
  const seen: Record<string, string[]> = { corp: [], runner: [] }
  const seat = (side: string): Seat => ({ name: side, ask: async p => { seen[side].push(p); return { kind: 'answer', text: JSON.stringify({ choice: menuSize(p), why: 'WHY-' + side, notes: 'NOTE-' + side }) } } })
  await play(eng, dir(), { header: header('notes'), seats: { corp: seat('corp'), runner: seat('runner') }, maxDecisions: 60 })
  assert.ok(seen.corp.some(p => p.includes('NOTE-corp')) && seen.runner.some(p => p.includes('NOTE-runner')))
  assert.ok(!seen.corp.some(p => /(NOTE|WHY)-runner/.test(p)) && !seen.runner.some(p => /(NOTE|WHY)-corp/.test(p)))
})

test('a seat is shown every log line since its last decision', async () => {
  const prompts: Record<string, string[]> = { corp: [], runner: [] }
  const d = dir()
  await play(eng, d, { header: header('log'), seats: { corp: hashSeat(prompts.corp), runner: hashSeat(prompts.runner) }, maxDecisions: 250 })
  const j = readJournal(d), m = eng.newMatch(j.header)
  const pending: any = { corp: [...m.project('corp').log], runner: [...m.project('runner').log] }, at: any = { corp: 0, runner: 0 }
  let longest = 0
  for (const mv of j.moves) {
    if (!mv.forced) {
      const p = prompts[mv.side][at[mv.side]++]
      const section = p.split('Since your last decision:\n')[1].split('\n\n')[0]
      assert.deepEqual(section.split('\n').filter(l => l !== '(nothing new)').map(l => l.slice(2)), pending[mv.side])
      longest = Math.max(longest, pending[mv.side].length); pending[mv.side] = []
    }
    const before: any = { corp: m.project('corp').logCount, runner: m.project('runner').logCount }
    m.apply(mv.side, m.project(mv.side).actions[mv.choice].key)
    for (const s of ['corp', 'runner'] as const) { const v = m.project(s), n = v.logCount! - before[s]; if (n) pending[s].push(...v.log.slice(-n)) }
  }
  assert.ok(longest > 18, 'the game never outran the 18-line tail: ' + longest)
})

test('every prompt says whose turn it is, the window and the run; access shows card and price', async () => {
  let priced = 0, runs = 0
  const look: Seat = { name: 'look', ask: async p => {
    assert.match(p, /^Situation: turn \d+, (your|your opponent's) turn\. /m)
    if (/Trash · \d+₡/.test(p)) { priced++; assert.match(p, /You are accessing .+/); assert.match(p, /Trash · \d+₡/) }
    if (/Run in progress on (HQ|R&D|Archives|Server \d+)/.test(p)) runs++
    // Run often, so that the game reaches accesses with a price.
    const go = [...p.matchAll(/^(\d+)\. Run /gm)].map(m => Number(m[1]))
    let h = 3; for (const c of p) h = (h * 33 + c.charCodeAt(0)) >>> 0
    return ok(go.length && h % 3 ? go[h % go.length] : 1 + h % menuSize(p))
  } }
  for (let i = 0; i < 6; i++) await play(eng, dir(), { header: header('sit' + i), seats: { corp: look, runner: look } })
  assert.ok(priced > 0 && runs > 0)
})

test('the Corp is asked between Runner clicks', () => {
  // Moves come from a seed, not from the prompt, so rewording a prompt cannot change which games are played.
  const asked = { able: 0, smart: 0 }
  for (const timing of ['able', 'smart'] as const) for (let g = 0; g < 10; g++) {
    const r = rng(g + 1), table = new Table(eng, header('rez' + g, { timing }))
    while (!table.m.winner && table.n < 600) {
      const v = table.view(), o = describeOptions(eng, v)
      if (v.side === 'corp' && v.active === 'runner' && !v.run && o.some(x => x.option.kind === 'rez')) asked[timing]++
      table.apply(v, Math.floor(r() * v.actions.length))
    }
  }
  assert.ok(asked.able > 0 && asked.able > 2 * asked.smart, JSON.stringify(asked))
})
