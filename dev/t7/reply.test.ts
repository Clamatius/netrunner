import { test } from 'node:test'
import assert from 'node:assert/strict'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { eng, dir, fixture, ok, hashSeat, header, fast } from './testkit.ts'
import { play, type Seat, type Reply } from './game.ts'
import { readJournal } from './journal.ts'
import { readTrace, checkOutDir } from './askmodel.ts'
import { parseReply } from './reply.ts'

test('bad replies are asked again, then stop the game without a move being made', async () => {
  const bad: [Reply, string][] = [
    [{ kind: 'answer', text: 'I choose 1' }, 'reply'], [ok(999), 'reply'], [ok(0), 'reply'], [ok(1.5), 'reply'],
    [{ kind: 'rejected', reason: 'used a tool: Read' }, 'rejected'], [{ kind: 'failed', reason: 'timeout' }, 'failed']]
  for (const [reply, reason] of bad) {
    const d = dir(); let calls = 0; const prompts: string[] = []
    const end = await play(eng, d, { header: header('bad'), seats: { corp: { name: 'x', ask: async p => { calls++; prompts.push(p); return reply } }, runner: hashSeat() }, ...fast })
    assert.equal(end.status, 'incomplete'); assert.equal(end.winner, undefined)
    const j = readJournal(d)
    assert.equal(j.moves.filter(m => m.side === 'corp' && !m.forced).length, 0)
    assert.equal(calls, reason === 'failed' ? 4 : 3)
    assert.equal(j.attempts.length, calls); assert.equal(j.attempts[0].reason, reason)
    if (reason === 'reply') assert.match(prompts[1], /Your last reply was not accepted/)
    // Recovers on resume, and the earlier attempts are still counted.
    const again = await play(eng, d, { seats: { corp: hashSeat(), runner: hashSeat() } })
    assert.ok(again.winner); assert.equal(again.attempts.corp, calls)
  }
})

test('notes: kept when absent, cut when long, dropped with a rejected reply', async () => {
  const prompts: string[] = []; let n = 0
  const script = [ok(1, 'FIRST'), ok(1), ok(999, 'REJECTED'), ok(1, 'L' + 'x'.repeat(3000)), ok(1)]
  const seat: Seat = { name: 's', ask: async p => { prompts.push(p); return script[n++] ?? { kind: 'failed', reason: 'done' } } }
  await play(eng, dir(), { header: header('n'), seats: { corp: seat, runner: hashSeat() }, ...fast })
  assert.match(prompts[1], /FIRST/); assert.match(prompts[2], /FIRST/)
  assert.ok(!prompts[3].includes('REJECTED')); assert.match(prompts[3], /FIRST/)
  assert.match(prompts[4], /cut to 1,?500/); assert.ok(prompts[4].match(/Lx+/)![0].length === 1500)
})

test('decks are checked before a match exists', () => {
  assert.throws(() => header('x', { corpDeck: 'docklands', runnerDeck: 'built' }), /side/)
  assert.throws(() => header('x', { corpDeck: 'starter-corp' }), /cannot be paired/)
  assert.throws(() => header('x', { corpDeck: 'nope' }), /No deck/)
})

test('trace readers: real traces, with and without tools, and anything unknown', () => {
  assert.deepEqual(readTrace('claude', fixture('claude-clean')), { ok: true })
  assert.deepEqual(readTrace('codex', fixture('codex-clean')), { ok: true })
  assert.match(readTrace('claude', fixture('claude-tools')).reason!, /used a tool: Read/)
  assert.match(readTrace('codex', fixture('codex-tools')).reason!, /used a tool/)
  for (const b of ['claude', 'codex'] as const) {
    assert.match(readTrace(b, '').reason!, /incomplete/)
    assert.match(readTrace(b, fixture(b + '-clean') + 'not json\n').reason!, /unreadable/)
    assert.match(readTrace(b, fixture(b + '-clean') + '{"type":"novel.event"}\n').reason!, /unknown/)
    assert.match(readTrace(b, fixture(b + '-clean').trimEnd().split('\n').slice(0, -1).join('\n')).reason!, /incomplete/)
  }
})

test('a model game may not live where a seat can write', () => {
  assert.throws(() => checkOutDir(join(tmpdir(), 'x')), /temp/)
  assert.throws(() => checkOutDir('/tmp/x'), /temp/)
  assert.doesNotThrow(() => checkOutDir(new URL('./games/x', import.meta.url).pathname))
})

test('replies parse with or without a fence', () => {
  assert.equal(parseReply('```json\n{"choice": 2, "why": "a {b}"}\n```', 3).choice, 1)
  assert.equal(parseReply('Sure.\n{"choice":1,"why":"x"}', 3).choice, 0)
  assert.match(parseReply('{"choice":"2"}', 3).error!, /whole number/)
})
