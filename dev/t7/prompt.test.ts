import { test } from 'node:test'
import assert from 'node:assert/strict'
import { eng, rng, header, pairs } from './testkit.ts'
import { Table } from './journal.ts'
import { buildPrompt, describeOptions } from './prompt.ts'

test('swapping cards a seat cannot see leaves its prompt byte for byte the same', () => {
  let pairs = 0, control = 0, copies = 0
  for (let g = 0; g < 8; g++) {
    const r = rng(g + 1), m = eng.newMatch(header('hid' + g))
    for (let n = 0; n < 250 && !m.winner; n++) {
      const side = m.actingSeat, v = m.project(side), other = side === 'corp' ? 'runner' : 'corp'
      const read = (view: any) => buildPrompt(eng, { view, log: view.log, unread: view.log.length, notes: '' })
      const visible = new Set<string>(), walk = (x: any) => { if (x && typeof x === 'object') { if (x.uid && (x.id || x.seenId)) visible.add(x.uid); Object.values(x).forEach(walk) } }
      walk(v)
      const installed = m.servers.flatMap((s: any) => [...s.ice, ...s.root])
      const hidden = [...(m as any)[other].hand, ...(m as any)[other].deck, ...(other === 'corp' ? installed : [])].filter((p: any) => !visible.has(p.uid) && !p.rezzed)
      if (hidden.length > 3) {
        const before = read(v), ids = hidden.map((p: any) => p.id), owner = JSON.stringify(m.project(other).corp.hand) + JSON.stringify(m.project(other).runner.hand) + JSON.stringify(m.project(other).servers)
        // Rotating also moves second copies of titles this seat has already seen.
        hidden.forEach((p: any, i: number) => { p.id = ids[(i + 7) % ids.length] })
        const after = read(m.project(side)), ownerAfter = JSON.stringify(m.project(other).corp.hand) + JSON.stringify(m.project(other).runner.hand) + JSON.stringify(m.project(other).servers)
        hidden.forEach((p: any, i: number) => { p.id = ids[i] })
        assert.equal(after, before); pairs++
        if (owner !== ownerAfter) control++
        const seen = new Set([...visible].map(u => [...v[other].discard, ...v.servers.flatMap((s: any) => [...s.ice, ...s.root]), ...v.rig].find((f: any) => f.uid === u)?.id).filter(Boolean))
        if (ids.some((id: string) => seen.has(id))) copies++
      }
      m.apply(side, v.actions[Math.floor(r() * v.actions.length)].key)
    }
  }
  assert.ok(pairs > 500 && control > pairs * 0.9 && copies > 50, JSON.stringify({ pairs, control, copies }))
})

test('no two options read the same unless they are copies in one hidden or hand pile', () => {
  let menus = 0
  const decks = [['built', 'docklands'], ['mirror', 'conduit'], ['adv-hb', 'adv-shaper'], ['adv-jinteki', 'adv-anarch'], ...pairs(14)]
  decks.forEach(([corpDeck, runnerDeck], g) => { for (let k = 0; k < 3; k++) {
    const r = rng(g * 10 + k), m = eng.newMatch(header('dup' + g + k, { corpDeck, runnerDeck }))
    for (let n = 0; n < 500 && !m.winner; n++) {
      const side = m.actingSeat, v = m.project(side), lines = describeOptions(eng, v)
      const by = new Map<string, number>()
      lines.forEach((l, i) => {
        if (by.has(l.text)) { const o = lines[by.get(l.text)!]; assert.ok(l.option.card && ['hand', 'deck'].includes(l.option.card.zone) && l.option.card.id === o.option.card?.id && l.option.card.zone === o.option.card?.zone && l.option.position === o.option.position, l.text) }
        by.set(l.text, i)
      })
      assert.ok(!/undefined|NaN|\[object/.test(buildPrompt(eng, { view: v, log: [], unread: 0, notes: '' })), 'a hole in the prompt')
      menus++
      m.apply(side, v.actions[Math.floor(r() * v.actions.length)].key)
    }
  } })
  assert.ok(menus > 3000)
})

test('ice met during an access is named, with its text', () => {
  const m = eng.newMatch(header('arch')), v = structuredClone(m.project('runner'))
  v.phase = 'encounter'; v.window = 'encounter-ice'
  v.run = { server: 'rd', phase: 'encounter', position: 0, ice: 'e1', traversal: { iceAhead: 0, reached: true }, temporaryIce: { uid: 'e1', id: 'archangel', strength: 6, rezzed: true } }
  const text = buildPrompt(eng, { view: v, log: [], unread: 0, notes: '' })
  const facts = new Table(eng, header('arch')).facts(v)
  assert.equal(facts.run!.met, 'Archangel'); assert.equal(facts.run!.ice, undefined)
  assert.match(text, /encountering Archangel #e1 \(rezzed, strength 6\)/)
  assert.ok(text.includes(eng.cards.archangel.text)); assert.ok(!text.includes('no ice left'))
})

// Seeds found in review. Each reaches a position where the obvious field names the wrong card.
const walk = (corpDeck: string, runnerDeck: string, seed: string, r: () => number, look: (v: any, text: string, facts: any) => void) => {
  const table = new Table(eng, header(seed, { corpDeck, runnerDeck }))
  while (!table.m.winner && table.n < 600) {
    const v = table.view()
    look(v, buildPrompt(eng, { view: v, log: [], unread: 0, notes: '' }), table.facts(v))
    table.apply(v, Math.floor(r() * v.actions.length))
  }
}

test('the accessed card is named even while another card asks the question', () => {
  let apart = 0
  walk('undertow', 'reboot-precon-4', 'dup14', rng(14), (v, text, facts) => {
    if (!v.accessing) return
    const { title, text: words } = eng.cards[v.accessing.id]
    assert.ok(text.includes('You are accessing ' + title)); assert.ok(text.includes(words)); assert.equal(facts.access.title, title)
    if (v.focus && v.focus.id !== v.accessing.id) { apart++; assert.ok(text.includes('This decision is about ' + eng.cards[v.focus.id].title)) }
  })
  assert.ok(apart > 0)
})

const line = (text: string, start: RegExp) => text.slice(text.indexOf('\nSituation: ') + 1).split('\n').find(l => start.test(l))

test('the run line and record follow the engine when ice is trashed or moved mid-run', () => {
  let shifted = 0; const verbs = new Set<string>()
  for (const [c, r, seed, g] of [['starter-corp', 'starter-runner', 'dup1', 1], ['mirror', 'conduit', 'run1', 2], ['adv-hb', 'adv-shaper', 'run2', 3]] as const)
    walk(c, r, seed, rng(g), (v, text, facts) => {
      if (!v.run) return
      assert.match(facts.run.server, /^(HQ|R&D|Archives|Server \d+)$/)
      const ice = v.servers.find((s: any) => s.id === v.run.server)?.ice ?? [], i = ice.findIndex((f: any) => f.uid === v.run.ice), ahead = v.run.traversal.iceAhead
      assert.deepEqual([facts.run.ice, facts.run.ahead, facts.run.step], [i < 0 ? undefined : i, ahead, v.run.phase])
      const l = line(text, /^(Run in progress on|The run on)/)!
      const verb = v.run.phase === 'approach-ice' ? 'approaching' : v.run.phase === 'encounter-ice' ? 'encountering' : 'last met'
      if (v.run.phase === 'run-end') return assert.equal(l, `The run on ${facts.run.server} is ending.`)
      if (i >= 0) { verbs.add(verb); assert.ok(l.includes(`, ${verb} ice ${i}: `) && l.includes('#' + eng.handle(v.run.ice)), l) } else assert.ok(!/approaching|encountering|last met/.test(l), l)
      assert.ok(l.includes(ahead ? `in order: ${[2, 1, 0].filter(k => k < ahead).join(', ')} (` : 'No ice left to pass.') || ahead > 3, l)
      if (v.run.position > ice.length) shifted++
    })
  assert.ok(shifted > 0 && verbs.size === 3, JSON.stringify({ shifted, verbs: [...verbs] }))
})

test('a breach or encounter outside a run is not called a run, and ice elsewhere is placed', () => {
  const m = eng.newMatch(header('off')), v = structuredClone(m.project('runner')), read = () => buildPrompt(eng, { view: v, log: [], unread: 0, notes: '' })
  const facts = () => new Table(eng, header('off')).facts(v).run!
  v.run = { server: 'archives', phase: 'breach', position: 0, traversal: null }
  assert.equal(line(read(), /Archives/), 'Breach of Archives, outside a run.'); assert.equal(facts().offRun, true)
  v.servers[1].ice = [{ uid: 'dr1', id: 'data_raven', rezzed: true }]
  v.run = { server: 'hq', phase: 'encounter-ice', position: 1, ice: 'dr1', traversal: { iceAhead: 1, reached: false } }
  const other = v.servers[1].label
  assert.ok(line(read(), /^Run in progress on HQ/)!.includes(`encountering ice 0 on ${other}: Data Raven`)); assert.equal(facts().iceServer, other); assert.equal(facts().ice, 0)
  v.run = { ...v.run, server: 'rd', position: 0, traversal: null } // as the engine builds it: the ice's own server
  v.servers.find((s: any) => s.id === 'rd').ice = [{ uid: 'dr1', id: 'data_raven', rezzed: true }]; if (v.servers[1].id !== 'rd') v.servers[1].ice = []
  assert.match(line(read(), /outside a run/)!, new RegExp(`^Encounter with ice 0 on R&D: Data Raven .*, outside a run\\.$`))
})

test('the Corp is told that the Runner is accessing, and a facedown card in question is pointed to', () => {
  let corp = 0, hidden = 0
  walk('starter-corp', 'starter-runner', 'x0', rng(100), (v, text) => { if (v.accessing) { if (v.side === 'corp') corp++; assert.match(text, v.side === 'corp' ? /^The Runner is accessing /m : /^You are accessing /m) } })
  assert.ok(corp > 0)
  walk('nrdb84103d58-eb11-4302-80dd-9a9b256241d0', 'nrdb0d0a9427-da76-4755-81d1-9f687ad938d1', 'x44', rng(144), (v, text, facts) => {
    if (v.focus && !v.focus.id) { hidden++; const at = `facedown card #${eng.handle(v.focus.uid)}`; assert.ok(text.includes(`This decision is about a ${at}`)); assert.equal(facts.focus, at) }
  })
  assert.ok(hidden > 0)
})

test('a choice between two copies of a subroutine says which', () => {
  const [c, r] = pairs(65)[44]; let seen = 0
  walk(c, r, 'dup44', rng(44), (v, text, facts) => {
    const subs = v.actions.map((a: any, i: number) => [a, facts.options[i]]).filter(([a]: any) => a.pickPurpose === 'fireSub' && typeof a.mode === 'number')
    if (subs.length > 1) { seen++; for (const [a, o] of subs) { assert.equal(o.sub, a.mode); assert.ok(text.includes(`subroutine ${a.mode + 1}`)) } }
  })
  assert.ok(seen > 0)
})
