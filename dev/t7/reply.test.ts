import { test } from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { eng, dir, fixture, ok, hashSeat, header, fast } from './testkit.ts'
import { play, type Seat, type Reply } from './game.ts'
import { readJournal } from './journal.ts'
import { askmodelSeat, readTrace, checkOutDir } from './askmodel.ts'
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
  assert.match(readTrace('claude', fixture('claude-tools')).reason!, /used a tool: "Read"/)
  assert.match(readTrace('codex', fixture('codex-tools')).reason!, /used a tool/)
  for (const b of ['claude', 'codex'] as const) {
    for (const odd of ['null', '3', '{}', '{"type":"assistant","message":{"content":[null]}}', '{"type":"item.completed"}', '{"type":"item.novel","item":{"type":"agent_message"}}', '{"type":"assistant","message":{"content":[{"type":"tool_use","name":{"toString":1}}]}}']) assert.equal(readTrace(b, odd + '\n' + fixture(b + '-clean')).ok, false, odd)
    assert.match(readTrace(b, '').reason!, /incomplete/)
    assert.match(readTrace(b, fixture(b + '-clean').trimEnd().split('\n').at(-1)!).reason!, /incomplete/)
    assert.match(readTrace(b, fixture(b + '-clean') + 'not json\n').reason!, /unreadable/)
    assert.match(readTrace(b, fixture(b + '-clean') + '{"type":"novel.event"}\n').reason!, /unknown/)
    assert.match(readTrace(b, fixture(b + '-clean').trimEnd().split('\n').slice(0, -1).join('\n')).reason!, /incomplete/)
  }
})

test('only a completed answer from the model counts as an answer', () => {
  const j = (...l: object[]) => l.map(x => JSON.stringify(x)).join('\n')
  assert.match(readTrace('claude', j({ type: 'user', message: { content: [{ type: 'text', text: 'x' }] } }, { type: 'result' })).reason!, /incomplete/)
  assert.match(readTrace('codex', j({ type: 'item.started', item: { type: 'agent_message', text: 'x' } }, { type: 'turn.completed' })).reason!, /incomplete/)
  assert.match(readTrace('codex', j({ type: 'item.completed', item: { type: 'agent_message', text: 'x', phase: 'commentary' } }, { type: 'turn.completed' })).reason!, /incomplete/)
  // askmodel hands over the last message, so that is the one that has to be the answer.
  const said = (phase: string) => ({ type: 'item.completed', item: { type: 'agent_message', text: 'x', phase } })
  assert.match(readTrace('codex', j(said('final_answer'), said('commentary'), { type: 'turn.completed' })).reason!, /incomplete/)
  assert.ok(readTrace('codex', j(said('commentary'), said('final_answer'), { type: 'turn.completed' })).ok)
  assert.match(readTrace('codex', j({ type: 'item.completed', item: { type: 'agent_message' } }, { type: 'turn.completed' })).reason!, /incomplete/)
  assert.match(readTrace('claude', j({ type: 'assistant', message: { content: [{ type: 'text' }] } }, { type: 'result' })).reason!, /incomplete/)
})

test('a model game may not live where a seat can write', () => {
  assert.throws(() => checkOutDir(join(tmpdir(), 'x')), /temp/)
  assert.throws(() => checkOutDir('/tmp/x'), /temp/)
  assert.doesNotThrow(() => checkOutDir('/usr/local/t7-games/x'))
})

test('replies parse with or without a fence', () => {
  assert.equal(parseReply('```json\n{"choice": 2, "why": "a {b}"}\n```', 3).choice, 1)
  assert.equal(parseReply('Sure.\n{"choice":1,"why":"x"}', 3).choice, 0)
  assert.match(parseReply('{"choice":"2"}', 3).error!, /whole number/)
})

test('a seat accepts a reply only from the backend and model it asked for, in its own scratch directories', async t => {
  const box = dir(), fake = join(box, 'askmodel'), old = process.env.ASKMODEL
  t.after(() => { if (old === undefined) delete process.env.ASKMODEL; else process.env.ASKMODEL = old })
  process.env.ASKMODEL = fake
  const out = dir()
  const run = async (receipt: object, trace: string, exit = 0) => {
    writeFileSync(fake, `#!/bin/sh
while [ $# -gt 0 ]; do [ "$1" = -o ] && o="$2"; shift; done
echo '{"choice":1,"why":"x"}' > "$o"
pwd > "${box}/cwd"; echo "$TMPDIR" > "${box}/tmp"
cat > "$o.receipt" <<'X'
${JSON.stringify(receipt)}
X
cat > "$o.trace.jsonl" <<'X'
${trace}
X
exit ${exit}
`, { mode: 0o755 })
    const seat = askmodelSeat('sol', out, { backend: 'codex', model: 'gpt' })
    try { return await seat.ask('hello', { n: 1, side: 'corp', attempt: 1 }) } finally { seat.close() }
  }
  const good = { ok: true, backend: 'codex', model: 'gpt' }, clean = fixture('codex-clean').trimEnd()
  assert.equal((await run(good, clean)).kind, 'answer')
  const cwd = readFileSync(join(box, 'cwd'), 'utf8').trim(), tmp = readFileSync(join(box, 'tmp'), 'utf8').trim()
  assert.match(cwd, /t7-calls-.*cwd$/); assert.match(tmp, /t7-calls-.*tmp\/$/); assert.ok(!existsSync(cwd) && !existsSync(tmp))
  assert.match((await run({ ...good, model: 'other' }, clean) as any).reason, /ran on codex\/other/)
  assert.match((await run({ ...good, backend: 'devin' }, clean) as any).reason, /ran on devin/)
  assert.equal((await run({ ...good, ok: false, reason: 'quota' }, clean, 1)).kind, 'failed')
  assert.match((await run({ ...good, ok: false }, fixture('codex-tools').trimEnd(), 1) as any).reason, /used a tool/)
})
