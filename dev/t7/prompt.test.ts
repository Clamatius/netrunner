import { test } from 'node:test'
import assert from 'node:assert/strict'
import { eng, rng, header } from './testkit.ts'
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
  for (let g = 0; g < 30; g++) {
    const r = rng(g + 99), m = eng.newMatch(header('dup' + g))
    for (let n = 0; n < 500 && !m.winner; n++) {
      const side = m.actingSeat, v = m.project(side), lines = describeOptions(eng, v)
      const by = new Map<string, number>()
      lines.forEach((l, i) => {
        if (by.has(l.text)) { const o = lines[by.get(l.text)!]; assert.ok(l.option.card && ['hand', 'deck'].includes(l.option.card.zone) && l.option.card.id === o.option.card?.id && l.option.card.zone === o.option.card?.zone, l.text) }
        by.set(l.text, i)
      })
      menus++
      m.apply(side, v.actions[Math.floor(r() * v.actions.length)].key)
    }
  }
  assert.ok(menus > 3000)
})
