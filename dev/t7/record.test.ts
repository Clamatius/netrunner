import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { eng, dir, hashSeat, header, fast } from './testkit.ts'
import { play, type Seat } from './game.ts'
import { chain, readJournal, replay, Table } from './journal.ts'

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
  // Everything a reader would take from the record, not only what the engine needs.
  for (const [k, v] of Object.entries({ window: 'x', question: 'x', focus: 'x', access: { title: 'x', from: 'HQ' }, run: { server: 'HQ', ice: 7 }, forced: true }))
    check(l => { l[i][k] = v; return l }, new RegExp('move ' + lines[i].n + '\\b'))
  for (const k of ['turn', 'reason', 'condition', 'points', 'decisions', 'attempts', 'rejected']) check(l => { l.at(-1)[k] = 99; return l }, /result/)
  check(l => { l.splice(i, 1); return l }, new RegExp('move ' + lines[i].n + '\\b'))
})

test('a hidden choice is covered by the hash', async () => {
  assert.notEqual(chain('p', 'corp', 0, 'same view'), chain('p', 'corp', 2, 'same view'))
})

test('one writer per game directory, and a killed writer leaves nothing to clear', async () => {
  const d = dir(); let inner: unknown
  const seat: Seat = { name: 's', ask: async () => { inner ??= await play(eng, d, { seats: { corp: hashSeat(), runner: hashSeat() } }).catch(e => e); return { kind: 'failed', reason: 'stop' } } }
  await play(eng, d, { header: header('lock'), seats: { corp: seat, runner: seat }, ...fast })
  assert.match(String(inner), /already being played/)
  // Another process holds the game, then dies without cleaning up.
  const other = spawn(process.execPath, ['--input-type=module', '-e', `const { lock } = await import(${JSON.stringify(new URL('./journal.ts', import.meta.url).href)}); lock(${JSON.stringify(d)}); console.log('held'); setInterval(() => {}, 1000)`], { stdio: ['ignore', 'pipe', 'inherit'] })
  await once(other.stdout, 'data')
  await assert.rejects(play(eng, d, { seats: { corp: 'bot', runner: 'bot' } }), /already being played/)
  other.kill('SIGKILL'); await once(other, 'exit')
  assert.ok((await play(eng, d, { seats: { corp: hashSeat(), runner: hashSeat() } })).winner)
})

test('an old stop line is not the result of a game that went on', async () => {
  const d = dir(), seats = { corp: hashSeat(), runner: hashSeat() }
  await play(eng, d, { header: header('stale'), seats, maxDecisions: 5 })
  assert.equal(replay(eng, d).problem, undefined)
  const file = join(d, 'game.jsonl'), stopped = readFileSync(file, 'utf8')
  writeFileSync(file, stopped.replace(/"status":"incomplete"/, '$&,"winner":"corp","condition":"agendas"'))
  assert.match(replay(eng, d).problem!, /result/)
  writeFileSync(file, stopped.replace(/"status":"incomplete"/, '$&,"toString":1'))
  assert.match(replay(eng, d).problem!, /result/)
  writeFileSync(file, stopped)
  await play(eng, d, { seats, maxDecisions: 9 })
  const lines = readFileSync(file, 'utf8').trimEnd().split('\n')
  writeFileSync(file, lines.slice(0, -1).join('\n') + '\n')
  assert.match(replay(eng, d).problem!, /no result yet/)
})

test('starting a game never changes a record that is already there', async () => {
  const seats = { corp: 'bot', runner: 'bot' } as const
  for (const held of ['{"t":"header","for', '{"t":"header"}\n{"t":"end"}']) {
    const d = dir(), file = join(d, 'game.jsonl')
    writeFileSync(file, held)
    await assert.rejects(play(eng, d, { header: header('first'), seats }), /already holds/)
    assert.equal(readFileSync(file, 'utf8'), held)
  }
  const d = dir(); writeFileSync(join(d, 'game.jsonl'), '{"t":"header","for')
  await assert.rejects(play(eng, d, { seats }), /no complete first line.*delete/i)
  assert.equal(readFileSync(join(d, 'game.jsonl'), 'utf8'), '{"t":"header","for')
  writeFileSync(join(d, 'game.jsonl'), '{"t":"header","format":1}\n')
  await assert.rejects(play(eng, d, { seats }), /format 1.*reads 2/)
})

test('the bot sees every menu, forced ones too, both live and on resume', async () => {
  const d = dir(); let asked = 0
  const counting = { ...eng, bot: (...a: Parameters<typeof eng.bot>) => { asked++; return eng.bot(...a) } }, seats = { corp: 'bot', runner: 'bot' } as const
  await play(counting, d, { header: header('count', seats), seats, maxDecisions: 40 })
  const live = asked, moves = readJournal(d).moves
  assert.equal(live, moves.length); assert.ok(moves.some(m => m.forced))
  asked = 0; await play(counting, d, { seats })
  assert.equal(asked, readJournal(d).moves.length)
})

test('limits stop bots too', async () => {
  const seats = { corp: 'bot', runner: 'bot' } as const
  const end = await play(eng, dir(), { header: header('cap', seats), seats, maxDecisions: 5 })
  assert.equal(end.status, 'incomplete'); assert.equal(end.decisions.corp + end.decisions.runner, 5)
  assert.match((await play(eng, dir(), { header: header('cap', seats), seats, maxMinutes: 1e-9 })).reason!, /minutes/)
})

test('a move that logs more lines than any tail keeps them all', () => {
  const lines = ['old'], view = (side: string) => ({ side, log: [...lines], logCount: lines.length, actions: [{ key: 'k' }] })
  const m = { actingSeat: 'corp', project: view, apply: () => { for (let i = 0; i < 30; i++) lines.push('new ' + i) } }
  const table = new Table({ newMatch: () => m, playedMove: () => ({}), resolvedMove: () => ({}) } as any, {} as any)
  table.apply(view('corp'), 0)
  assert.equal(table.seen.runner.unread, 31); assert.equal(table.seen.corp.log.at(-1), 'new 29')
})
