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

const serverName = (view: any, id: string) => id === 'new' ? 'a new remote' : view.servers.find((s: any) => s.id === id)?.label ?? id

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
    const credits = a.creditCost ?? a.installCost ?? undefined
    const option: Option = { kind: a.kind, label: a.label, ...(server && { server: serverName(view, server) }), ...(card && { card }), ...(target && { target }),
      ...(credits !== undefined && { credits }), ...(a.mode !== undefined && { mode: a.mode }),
      ...(a.subIndex !== undefined && { sub: a.subIndex }), ...(a.deckPosition !== undefined && { position: a.deckPosition }) }
    const extra = [card && where(card), target && 'target: ' + where(target), option.server && !a.label.includes(option.server) && 'server: ' + option.server,
      credits !== undefined && !a.label.includes('₡') && `costs ${credits}₡`,
      a.terms && [a.terms.cost, a.terms.effect, a.terms.detail].filter(Boolean).map((m): string => eng.english(m)).filter((t: string) => !a.label.includes(t)).join(' → '),
      a.subIndex !== undefined && `subroutine ${a.subIndex + 1}`, a.deckPosition !== undefined && `position ${a.deckPosition} from the top`, a.playWarning].filter(Boolean)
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

function situation(eng: Engine, view: any) {
  const mine = view.active === view.side
  const out = [`Situation: turn ${view.turn}, ${mine ? 'your' : "your opponent's"} turn. Phase: ${view.phase}.`]
  if (view.window) out.push(`Window: ${eng.stops[view.window]}.`)
  const r = view.run
  if (r) {
    const s = view.servers.find((x: any) => x.id === r.server), at = r.position ? s?.ice[r.position - 1] : undefined
    out.push(`Run in progress on ${s?.label ?? r.server}, ${r.temporaryIce ? `encountering ${face(eng, r.temporaryIce)}` : at ? `at ice ${r.position - 1} of ${s.ice.length} (0 is closest to the server): ${face(eng, at)}` : 'no ice left to pass'}.${r.credits ? ` Run credits: ${r.credits}.` : ''}`)
  }
  if (view.accessing) out.push(`You are accessing ${view.focus?.id ? eng.cards[view.focus.id].title : 'a card'} (${view.accessing.index}${view.accessing.total ? ` of ${view.accessing.total}` : ''}) from ${serverName(view, view.accessing.from)}.`)
  else if (view.focus?.id) out.push(`This decision is about ${eng.cards[view.focus.id].title}.`)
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
  collect([view.corp, view.runner, view.rig, view.servers, view.run?.temporaryIce, view.focus, view.actions])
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
