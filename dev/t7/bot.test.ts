import { test } from 'node:test'
import assert from 'node:assert/strict'
import { eng, dir, header } from './testkit.ts'
import { play } from './game.ts'
import { readJournal, replay } from './journal.ts'

test('a bot game finishes, replays, and carries what a NAN move names', async () => {
  const pairs = [['built', 'docklands'], ['mirror', 'conduit'], ['adv-hb', 'adv-shaper'], ['adv-jinteki', 'adv-anarch'], ['starter-corp', 'starter-runner']]
  const kinds = new Set<string>()
  for (let i = 0; i < 50; i++) {
    const [corpDeck, runnerDeck] = pairs[i % pairs.length], d = dir()
    const end = await play(eng, d, { header: header('bot' + i, { corpDeck, runnerDeck, corp: 'bot', runner: 'bot' }), seats: { corp: 'bot', runner: 'bot' } })
    assert.ok(end.winner, d)
    if (i < 15) assert.equal(replay(eng, d).problem, undefined)
    for (const m of readJournal(d).moves) {
      const o = m.options[m.choice]
      if (['install', 'play', 'rez', 'advance', 'score'].includes(o.kind) && !o.card) assert.fail('no card: ' + JSON.stringify(o))
      if (o.kind === 'rez') { assert.ok(o.card!.title && o.card!.server); kinds.add('rez') }
      if (o.kind === 'run') { assert.ok(o.server); kinds.add('run') }
      if (m.phase === 'access') { assert.ok(m.access?.title, 'access without a card'); kinds.add('access') }
      if (o.card?.zone === 'ice') { assert.equal(typeof o.card.ice, 'number'); kinds.add('ice') }
    }
  }
  assert.deepEqual([...kinds].sort(), ['access', 'ice', 'rez', 'run'])
})
