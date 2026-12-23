// Plays one game between two seats and records it.
import { existsSync, mkdirSync } from 'node:fs'
import { setTimeout as sleep } from 'node:timers/promises'
import type { Engine } from './engine.ts'
import { append, dropTornLine, journalPath, lock, readJournal, Table, type Attempt, type End, type Header, type Side } from './journal.ts'
import { buildPrompt, NOTES_LIMIT } from './prompt.ts'
import { parseReply } from './reply.ts'

export type Reply =
  | { kind: 'answer'; text: string; meta?: unknown }
  | { kind: 'rejected' | 'failed'; reason: string; meta?: unknown } // rejected: broke the no-tools rule or cannot be shown not to have
export type Seat = { name: string; ask: (prompt: string, at: { n: number; side: Side; attempt: number }) => Promise<Reply> }
export type Options = { header?: Header; seats: Record<Side, Seat | 'bot'>; maxDecisions?: number; maxMinutes?: number; retryDelays?: number[]; onMove?: (line: string) => void }

const ASKS = 3
const sides: Side[] = ['corp', 'runner']

export function newHeader(eng: Engine, o: { seed: string; corpDeck: string; runnerDeck: string; corp: string; runner: string; effort?: string; timing?: 'able' | 'smart'; tools?: Record<string, unknown> }): Header {
  const decks = {} as Header['decks']
  for (const side of sides) {
    const name = side === 'corp' ? o.corpDeck : o.runnerDeck
    if (!Object.hasOwn(eng.library, name)) throw Error(`No deck called ${name}. Try --list-decks`)
    decks[side] = eng.library[name]
    if (decks[side].side !== side) throw Error(`${name} is on the wrong side: it is a ${decks[side].side} deck`)
  }
  if (!eng.canPair(decks.corp, decks.runner)) throw Error(`${o.corpDeck} and ${o.runnerDeck} cannot be paired`)
  return { t: 'header', format: 1, engine: eng.sha, seed: o.seed, decks, deckNames: { corp: o.corpDeck, runner: o.runnerDeck },
    seats: { corp: o.corp === 'bot' ? 'hard-closed' : o.corp, runner: o.runner === 'bot' ? 'hard-closed' : o.runner },
    ...(o.effort && { effort: o.effort }), timing: o.timing ?? 'able', started: new Date().toISOString(), ...(o.tools && { tools: o.tools }) }
}

export async function play(eng: Engine, dir: string, opts: Options): Promise<End> {
  const { seats, maxDecisions = 1500, maxMinutes = 180, retryDelays = [5000, 20000, 60000] } = opts
  mkdirSync(dir, { recursive: true })
  const unlock = lock(dir)
  try {
    const fresh = !existsSync(journalPath(dir))
    if (fresh) { if (!opts.header) throw Error('No game to resume in ' + dir); append(dir, opts.header) }
    else if (opts.header) throw Error(`${dir} already holds a game. Use --resume`)
    else dropTornLine(dir)

    const past = readJournal(dir), header = past.header
    if (header.engine !== eng.sha) throw Error(`This game needs engine ${header.engine}`)
    if (past.end?.status === 'finished') return past.end
    const table = new Table(eng, header), memory = { corp: {}, runner: {} }
    const mind = { corp: { notes: '', cut: false }, runner: { notes: '', cut: false } }
    const count = () => ({ corp: 0, runner: 0 })
    const decisions = count(), attempts = count(), rejected = count()
    const failed = (a: Attempt) => { attempts[a.side]++; if (a.reason === 'rejected') rejected[a.side]++ }
    past.attempts.forEach(failed)
    // Called before the move is applied: what the seat's own move causes is news for its next decision.
    const settle = (side: Side, forced: boolean) => { if (!forced) { decisions[side]++; table.seen[side].unread = 0 } }

    for (const move of past.moves) {
      // The bot also remembers menus with one option, so it sees every one again.
      if (seats[move.side] === 'bot') { const v = table.view(); const key = eng.bot(header, table.m, v, memory[move.side]); if (v.actions[move.choice]?.key !== key) throw Error(`Cannot resume: the bot no longer makes move ${move.n}`) }
      settle(move.side, move.forced)
      const problem = table.redo(move)
      if (problem) throw Error('Cannot resume: ' + problem)
      if (move.notes !== undefined) mind[move.side] = { notes: move.notes, cut: !!move.notesCut }
    }

    const stop = (status: End['status'], reason?: string): End => {
      const m = table.m, omni = m.project('omni')
      const end: End = { t: 'end', status, ...(m.winner && { winner: m.winner, condition: m.winCondition }), reason: reason ?? m.reason, moves: table.n, decisions, attempts, rejected,
        turn: m.turn, points: { corp: omni.corp.points, runner: omni.runner.points }, hash: table.hash }
      append(dir, end)
      return end
    }

    const began = Date.now()
    while (!table.m.winner) {
      const view = table.view(), side: Side = view.side, seat = seats[side], options = view.actions.length, forced = options === 1
      let choice = 0, extra: object = {}
      if (seat === 'bot') {
        // Asked once per menu: every call updates its memory.
        const key = eng.bot(header, table.m, view, memory[side])
        choice = view.actions.findIndex((a: any) => a.key === key)
        if (choice < 0) throw Error(`The bot chose something that is not on the menu at move ${table.n + 1}`)
      }
      else if (!forced) {
        if (decisions.corp + decisions.runner >= maxDecisions) return stop('incomplete', `stopped after ${maxDecisions} decisions`)
        const start = Date.now()
        let error: string | undefined, asks = 0, failures = 0
        for (let attempt = 1; ; attempt++) {
          if (Date.now() - began > maxMinutes * 60000) return stop('incomplete', `stopped after ${maxMinutes} minutes`)
          const { log, unread } = table.seen[side], { notes, cut } = mind[side]
          const reply = await seat.ask(buildPrompt(eng, { view, log, unread, notes, notesCut: cut, error }), { n: table.n + 1, side, attempt })
          const parsed = reply.kind === 'answer' ? parseReply(reply.text, options) : undefined
          if (parsed && !parsed.error) {
            choice = parsed.choice!
            if (parsed.notes !== undefined) mind[side] = { notes: parsed.notes.slice(0, NOTES_LIMIT), cut: parsed.notes.length > NOTES_LIMIT }
            extra = { why: parsed.why, ...(parsed.notes !== undefined && { notes: mind[side].notes, ...(mind[side].cut && { notesCut: true }) }), elapsed_s: (Date.now() - start) / 1000, meta: reply.meta }
            break
          }
          const line: Attempt = { t: 'attempt', n: table.n + 1, side, reason: parsed ? 'reply' : reply.kind as 'rejected' | 'failed', detail: parsed?.error ?? (reply as { reason: string }).reason, meta: reply.meta }
          append(dir, line); failed(line)
          if (line.reason === 'failed') {
            if (failures === retryDelays.length) return stop('incomplete', `${side} seat failed: ${line.detail}`)
            await sleep(retryDelays[failures++])
          } else {
            error = line.reason === 'reply' ? line.detail : 'Do not use any tools. Everything you may know is in this message.'
            if (++asks === ASKS) return stop('incomplete', `${side} seat gave no usable reply: ${line.detail}`)
          }
        }
      }
      settle(side, forced)
      const facts = table.facts(view), { played, log } = table.apply(view, choice)
      append(dir, { t: 'move', ...facts, choice, forced, ...extra, played, log, hash: table.hash })
      opts.onMove?.(`${facts.n} t${facts.turn} ${side}: ${facts.options[choice].label}${facts.options[choice].card?.title ? ` (${facts.options[choice].card!.title})` : ''}`)
    }
    return stop('finished')
  } finally { unlock() }
}
