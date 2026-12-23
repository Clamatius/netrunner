// The only code that turns a position into text for a seat. It takes that seat's own View and nothing
// from the match, the omniscient view or the other seat.
import { readFileSync } from 'node:fs'
import type { Engine } from './engine.ts'

const brief = readFileSync(new URL('./brief.md', import.meta.url), 'utf8').trim()
export const NOTES_LIMIT = 1500
const LOG_TAIL = 40

// `ice` counts outward from the server, starting at 0, as NAN does.
export type Place = { uid: string; id?: string; title?: string; zone: string; server?: string; ice?: number; host?: string }
export type Option = { kind: string; label: string; server?: string; card?: Place; target?: Place; credits?: number; mode?: unknown; sub?: number; position?: number }

const serverName = (view: any, id: string) => id === 'new' ? 'a new remote' : view.servers.find((s: any) => s.id === id)?.label ?? id.replace(/^remote/, 'Server ') // a remote can vanish mid-run

function places(eng: Engine, view: any) {
  const found = new Map<string, Place>()
  const add = (faces: any[], at: (i: number) => Omit<Place, 'uid'>) => faces.forEach((f, i) => {
    const id = f.id ?? f.seenId
    found.set(f.uid, { uid: f.uid, ...(id && { id, title: eng.cards[id]?.title }), ...at(i) })
    if (f.hosted) add(f.hosted, () => ({ zone: 'hosted', host: f.uid }))
  })
  for (const side of ['corp', 'runner']) {
    const p = view[side]
    add([p.identity], () => ({ zone: 'identity' }))
    add(p.hand, () => ({ zone: 'hand' }))
    add(p.discard, () => ({ zone: 'discard' }))
    add(p.scored, () => ({ zone: 'score' }))
    add(p.other, () => ({ zone: 'other' }))
  }
  add(view.rig, () => ({ zone: 'rig' }))
  for (const s of view.servers) {
    add(s.ice, i => ({ zone: 'ice', server: s.label, ice: i }))
    add(s.root, () => ({ zone: 'root', server: s.label }))
  }
  return found
}

export function describeOptions(eng: Engine, view: any): { text: string; option: Option }[] {
  const found = places(eng, view)
  const place = (uid?: string, id?: string): Place | undefined => uid === undefined ? undefined
    : found.get(uid) ?? { uid, ...(id && { id, title: eng.cards[id]?.title }), zone: 'deck' }
  const where = (p: Place): string => {
    const name = p.title ?? 'facedown card'
    if (p.zone === 'hand') return `${name}, in hand`
    if (p.zone === 'deck') return `${name}, not on the table`
    const spot = p.zone === 'ice' ? `ice ${p.ice} on ${p.server}` : p.zone === 'root' ? `in ${p.server}`
      : p.zone === 'hosted' ? `hosted on ${place(p.host)?.title ?? 'a facedown card'} #${eng.handle(p.host!)}`
      : { rig: 'in the rig', discard: 'in the discard pile', score: 'in a score area', identity: 'identity', other: 'set aside' }[p.zone]
    return `${name} #${eng.handle(p.uid)}, ${spot}`
  }
  return view.actions.map((a: any) => {
    // A choice about the card in focus (an access, an ability's question) names it only in the view.
    const card = place(a.card ?? a.accessUid, a.id)
    const target = place(a.target)
    const server = a.server ?? a.fixedServer
    const sub: number | undefined = a.subIndex ?? (a.pickPurpose === 'fireSub' && typeof a.mode === 'number' ? a.mode : undefined)
    const credits = a.creditCost ?? a.installCost ?? undefined
    const option: Option = { kind: a.kind, label: a.label, ...(server && { server: serverName(view, server) }), ...(card && { card }), ...(target && { target }),
      ...(credits !== undefined && { credits }), ...(a.mode !== undefined && { mode: a.mode }),
      ...(sub !== undefined && { sub }), ...(a.deckPosition !== undefined && { position: a.deckPosition }) }
    const extra = [card && where(card), target && 'target: ' + where(target), option.server && !a.label.includes(option.server) && 'server: ' + option.server,
      credits !== undefined && !a.label.includes('₡') && `costs ${credits}₡`,
      a.terms && [a.terms.cost, a.terms.effect, a.terms.detail].filter(Boolean).map((m): string => eng.english(m)).filter((t: string) => !a.label.includes(t)).join(' → '),
      sub !== undefined && `subroutine ${sub + 1}`, a.deckPosition !== undefined && `position ${a.deckPosition} from the top`, a.playWarning].filter(Boolean)
    return { option, text: a.label + (extra.length ? ` [${extra.join('; ')}]` : '') }
  })
}

function face(eng: Engine, f: any): string {
  const id = f.id ?? f.seenId
  const notes = [
    f.rezzed && 'rezzed', id && (f.facedown || !f.id) && 'facedown',
    f.strength !== undefined && `strength ${f.strength}`, f.advancement && `${f.advancement} advancement`,
    ...Object.entries(f.counters ?? {}).filter(([, n]) => n).map(([k, n]) => `${n} ${k}`),
    f.suppressed && 'abilities blanked',
    f.subs?.some((s: any) => s.broken || s.fired) && 'subroutines: ' + f.subs.map((s: any, i: number) => `${i + 1} ${s.broken ? 'broken' : s.fired ? 'resolved' : 'pending'}`).join(', '),
  ].filter(Boolean)
  return `${id ? eng.cards[id].title : 'facedown card'} #${eng.handle(f.uid)}${notes.length ? ` (${notes.join(', ')})` : ''}`
    + (f.hosted?.length ? ` hosting [${f.hosted.map((h: any) => face(eng, h)).join('; ')}]` : '')
}

// The engine's own answers. `position` and `focus` look like them, but a card trashed mid-run or an ability that
// interrupts an access makes them name something else.
export function runFacts(eng: Engine, view: any) {
  const r = view.run
  if (!r) return
  // A card can force an encounter with ice that protects another server.
  const home = view.servers.find((s: any) => s.ice.some((f: any) => f.uid === r.ice))
  return { server: serverName(view, r.server), step: r.phase as string, ...(home && { ice: home.ice.findIndex((f: any) => f.uid === r.ice) as number }), ...(home && home.id !== r.server && { iceServer: home.label as string }),
    ...(r.traversal ? { ahead: r.traversal.iceAhead as number } : { offRun: true }), ...(r.temporaryIce && { met: eng.cards[r.temporaryIce.id].title as string }) }
}
export const focusName = (eng: Engine, view: any): string | undefined => !view.focus ? undefined
  : view.focus.id ? eng.cards[view.focus.id].title : view.focus.uid ? `facedown card #${eng.handle(view.focus.uid)}` : undefined
export function accessFacts(eng: Engine, view: any) {
  const a = view.accessing
  return a && { id: a.id as string, title: eng.cards[a.id].title as string, ...(a.from && { from: serverName(view, a.from) }) }
}

function situation(eng: Engine, view: any) {
  const mine = view.active === view.side
  const out = [`Situation: turn ${view.turn}, ${mine ? 'your' : "your opponent's"} turn. Phase: ${view.phase}.`]
  if (view.window) out.push(`Window: ${eng.stops[view.window]}.`)
  const run = runFacts(eng, view), access = accessFacts(eng, view)
  if (run) {
    const at = run.met ? face(eng, view.run.temporaryIce) : run.ice === undefined ? undefined
      : `ice ${run.ice}${run.iceServer || run.offRun ? ` on ${run.iceServer ?? run.server}` : ''}: ${face(eng, view.servers.find((s: any) => s.ice.some((f: any) => f.uid === view.run.ice)).ice[run.ice])}`
    const verb = run.met || run.step === 'encounter-ice' ? 'encountering' : run.step === 'approach-ice' ? 'approaching' : 'last met'
    if (run.offRun) out.push(at ? `Encounter with ${at}, outside a run.` : `Breach of ${run.server}, outside a run.`)
    else if (run.step === 'run-end') out.push(`The run on ${run.server} is ending.`)
    else {
      const left = Array.from({ length: run.ahead! }, (_, i) => run.ahead! - 1 - i)
      out.push(`Run in progress on ${run.server}${at ? `, ${verb} ${at}` : ''}. ${left.length ? `Ice still to pass, in order: ${left.join(', ')} (0 is closest to the server).` : 'No ice left to pass.'}${view.run.credits ? ` Run credits: ${view.run.credits}.` : ''}`)
    }
  }
  if (access) out.push(`${view.side === 'runner' ? 'You are' : 'The Runner is'} accessing ${access.title} (${view.accessing.index}${view.accessing.total ? ` of ${view.accessing.total}` : ''})${access.from ? ` from ${access.from}` : ''}.`)
  const focus = focusName(eng, view)
  if (focus && !(access && view.focus.id === access.id)) out.push(`This decision is about ${view.focus.id ? '' : 'a '}${focus}.`)
  if (view.prompt) out.push(`Question: ${view.prompt}`)
  for (const k of ['traceBid', 'psiBid', 'incomingDamage']) if (view[k]) out.push(`${k}: ${JSON.stringify(view[k])}`)
  return out.join('\n')
}

export type PromptInput = { view: any; log: string[]; unread: number; notes: string; notesCut?: boolean; error?: string }

export function buildPrompt(eng: Engine, { view, log, unread, notes, notesCut, error }: PromptInput): string {
  const me = view.side, them = me === 'corp' ? 'runner' : 'corp'
  const list = (faces: any[], none = 'none') => faces.map(f => face(eng, f)).join('; ') || none
  const player = (side: string) => {
    const p = view[side]
    return `${side === 'corp' ? 'Corp' : 'Runner'}${side === me ? ' (you)' : ''}: ${face(eng, p.identity)}. ${p.points}/${p.goal} agenda points, ${p.credits} credits, ${p.clicks} clicks, `
      + `${p.hand.length} cards in hand (maximum ${p.handSize}), ${p.deck} in deck`
      + (side === 'runner' ? `, ${p.tags ?? 0} tags, memory ${p.memory ?? 0}/${p.maxMemory ?? '?'}` : `, ${p.badPub ?? 0} bad publicity`)
      + `.\n  Score area: ${list(p.scored)}\n  Discard pile: ${list(p.discard)}` + (p.other.length ? `\n  Set aside: ${list(p.other)}` : '')
  }
  const known = view[them].hand.filter((f: any) => f.id)
  const ids = new Set<string>()
  const collect = (x: any) => { if (x && typeof x === 'object') { for (const id of [x.id, x.seenId]) if (typeof id === 'string' && eng.cards[id]) ids.add(id); Object.values(x).forEach(collect) } }
  collect([view.corp, view.runner, view.rig, view.servers, view.run?.temporaryIce, view.accessing, view.focus, view.actions])
  for (const id of Object.keys(view.decklist ?? {})) ids.add(id)
  const cardText = (id: string) => {
    const c = eng.cards[id]
    const stats = [['cost', c.cost], ['strength', c.strength], ['memory', c.memory], ['trash cost', c.trash], ['advancement requirement', c.advancement], ['agenda points', c.points]]
      .filter(([, v]) => v !== null && v !== undefined).map(([k, v]) => `${k} ${v}`)
    return `- ${c.title}: ${[c.type, ...(c.subtypes ?? [])].join(', ')}${stats.length ? '; ' + stats.join(', ') : ''}. ${c.text}`
  }
  const older = log.slice(Math.max(0, log.length - unread - LOG_TAIL), log.length - unread), fresh = unread ? log.slice(-unread) : []
  const options = describeOptions(eng, view)
  return [
    brief,
    `You are the ${me === 'corp' ? 'Corp' : 'Runner'}.`,
    'Your decklist: ' + Object.entries(view.decklist ?? {}).map(([id, n]) => `${n} ${eng.cards[id].title}`).join(', '),
    'Card text (cards you can see, and your deck):\n' + [...ids].sort().map(cardText).join('\n'),
    player('corp') + '\n' + player('runner'),
    `Your hand: ${list(view[me].hand, 'empty')}` + (known.length ? `\nCards revealed in the other hand: ${list(known)}` : ''),
    `Runner's rig: ${list(view.rig, 'empty')}`,
    'Servers (ice is listed from the server outward, so the last is met first):\n' + view.servers.map((s: any) =>
      `- ${s.label}\n` + (s.ice.map((f: any, i: number) => `    ice ${i}: ${face(eng, f)}\n`).join('') || '    no ice\n') + (s.root.map((f: any) => `    root: ${face(eng, f)}`).join('\n') || '    root: empty')).join('\n'),
    'Earlier log:\n' + (older.map(l => '- ' + l).join('\n') || '(nothing)'),
    'Since your last decision:\n' + (fresh.map(l => '- ' + l).join('\n') || '(nothing new)'),
    'Your notes:\n' + (notes || '(none yet)') + (notesCut ? `\n(Your notes were too long and were cut to ${NOTES_LIMIT} characters.)` : ''),
    situation(eng, view),
    'Options:\n' + options.map((o, i) => `${i + 1}. ${o.text}`).join('\n'),
    (error ? `Your last reply was not accepted. ${error}\n` : '')
      + `Reply with one JSON object and nothing else. "choice" is a number from 1 to ${options.length}:\n{"choice": <number>, "why": "<one or two sentences>", "notes": "<up to ${NOTES_LIMIT} characters, or leave out to keep your notes>"}`,
  ].join('\n\n') + '\n'
}
