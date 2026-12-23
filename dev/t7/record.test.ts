import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { eng, dir, hashSeat, header, fast } from './testkit.ts'
import { play, type Seat } from './game.ts'
import { replay, chain } from './journal.ts'

test('killed after any move, torn or whole, the game resumes to the same end', async () => {
  for (const seats of [{ corp: 'fake', runner: 'fake' }, { corp: 'bot', runner: 'fake' }, { corp: 'fake', runner: 'bot' }] as const) {
    const make = (p: string[]) => ({ corp: seats.corp === 'bot' ? 'bot' as const : hashSeat(p), runner: seats.runner === 'bot' ? 'bot' as const : hashSeat(p) })
    const d = dir(), full: string[] = []
    const end = await play(eng, d, { header: header('kill', seats), seats: make(full) })
    const lines = readFileSync(join(d, 'game.jsonl'), 'utf8').split('\n')
    for (const at of [1, 40, Math.floor(lines.length / 2), lines.length - 4]) for (const torn of ['', '{"t":"move","n":']) {
      const e = dir(), rest: string[] = []
      writeFileSync(join(e, 'game.jsonl'), lines.slice(0, at).join('\n') + '\n' + torn)
      const again = await play(eng, e, { seats: make(rest) })
      assert.equal(again.hash, end.hash)
      assert.deepEqual(rest, full.slice(full.length - rest.length))
      assert.equal(replay(eng, e).problem, undefined)
    }
  }
})

test('replay names the first difference', async () => {
  const d = dir()
  await play(eng, d, { header: header('edit', { corp: 'bot', runner: 'bot' }), seats: { corp: 'bot', runner: 'bot' } })
  const file = join(d, 'game.jsonl'), lines = readFileSync(file, 'utf8').trimEnd().split('\n').map(l => JSON.parse(l))
  const check = (edit: (l: any[]) => any[], want: RegExp) => { const e = dir(); writeFileSync(join(e, 'game.jsonl'), edit(structuredClone(lines)).map(l => JSON.stringify(l)).join('\n') + '\n'); assert.match(replay(eng, e).problem ?? 'none', want) }
  const i = lines.findIndex(l => l.t === 'move' && l.n > 30 && l.options.length > 1)
  check(l => { l[i].choice = (l[i].choice + 1) % l[i].options.length; return l }, new RegExp('move ' + lines[i].n + '\\b'))
  check(l => { l[i].options[0].label = 'Gain 99'; return l }, new RegExp('move ' + lines[i].n + '\\b'))
  check(l => { l.at(-1).winner = l.at(-1).winner === 'corp' ? 'runner' : 'corp'; return l }, /result/)
  check(l => { l[i].hash = 'x' + l[i].hash.slice(1); return l }, new RegExp('move ' + lines[i].n + '\\b'))
  check(l => { l.splice(i, 1); return l }, new RegExp('move ' + lines[i].n + '\\b'))
})

test('a hidden choice is covered by the hash', async () => {
  assert.notEqual(chain('p', 'corp', 0, 'same view'), chain('p', 'corp', 2, 'same view'))
})

test('one writer per game directory', async () => {
  const d = dir(); let inner: unknown
  const seat: Seat = { name: 's', ask: async () => { inner ??= await play(eng, d, { seats: { corp: hashSeat(), runner: hashSeat() } }).catch(e => e); return { kind: 'failed', reason: 'stop' } } }
  await play(eng, d, { header: header('lock'), seats: { corp: seat, runner: seat }, ...fast })
  assert.match(String(inner), /already being played/)
})

test('an old stop line is not the result of a game that went on', async () => {
  const d = dir(), seats = { corp: hashSeat(), runner: hashSeat() }
  await play(eng, d, { header: header('stale'), seats, maxDecisions: 5 })
  assert.equal(replay(eng, d).problem, undefined)
  await play(eng, d, { seats, maxDecisions: 9 })
  const file = join(d, 'game.jsonl'), lines = readFileSync(file, 'utf8').trimEnd().split('\n')
  writeFileSync(file, lines.slice(0, -1).join('\n') + '\n')
  assert.match(replay(eng, d).problem!, /no result yet/)
})
