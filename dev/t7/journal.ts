// game.jsonl: a header, then one line per attempt that failed, per move, and per stop. Append-only.
import { createHash } from 'node:crypto'
import { closeSync, existsSync, fsyncSync, openSync, readFileSync, truncateSync, writeSync } from 'node:fs'
import { join } from 'node:path'
import { DatabaseSync } from 'node:sqlite'
import { isDeepStrictEqual } from 'node:util'
import type { Engine } from './engine.ts'
import { accessFacts, describeOptions, focusName, runFacts, type Option } from './prompt.ts'

export type Side = 'corp' | 'runner'
export type Header = { t: 'header'; format: 2; engine: string; seed: string; decks: Record<Side, any>; deckNames: Record<Side, string>
  seats: Record<Side, string>; effort?: string; timing: 'able' | 'smart'; started: string; tools?: Record<string, unknown> }
export type Move = { t: 'move'; n: number; side: Side; turn: number; phase: string; window?: string; run?: { server: string; step: string; ice?: number; iceServer?: string; ahead?: number; offRun?: boolean; met?: string }
  question?: string; access?: { id: string; title: string; from?: string }; focus?: string; options: Option[]; choice: number; forced: boolean
  why?: string; notes?: string; notesCut?: boolean; played: unknown; log: string[]; elapsed_s?: number; meta?: unknown; hash: string }
export type Attempt = { t: 'attempt'; n: number; side: Side; reason: 'reply' | 'rejected' | 'failed'; detail: string; meta?: unknown }
export type End = { t: 'end'; status: 'finished' | 'incomplete'; winner?: string; condition?: string; reason?: string; moves: number; decisions: Record<Side, number>
  attempts: Record<Side, number>; rejected: Record<Side, number>; turn: number; points: Record<Side, number>; hash: string }
export type Line = Header | Move | Attempt | End

export const journalPath = (dir: string) => join(dir, 'game.jsonl')

export function append(dir: string, line: Line) {
  const fd = openSync(journalPath(dir), 'a')
  // A power cut may cost cheap lines, but not a model's answer. A sync also covers every line before it.
  try { writeSync(fd, JSON.stringify(line) + '\n'); if ('meta' in line && line.meta || line.t === 'end') fsyncSync(fd) } finally { closeSync(fd) }
}

// A kill can leave half a line. Cut it off before anything is appended after it. A torn first line is left alone.
export function dropTornLine(dir: string) {
  const data = readFileSync(journalPath(dir)), end = data.lastIndexOf(10) + 1
  if (end && end < data.length) truncateSync(journalPath(dir), end)
}

export function readJournal(dir: string) {
  const text = readFileSync(journalPath(dir), 'utf8')
  const lines: Line[] = text.slice(0, text.lastIndexOf('\n') + 1).split('\n').filter(Boolean).map(l => JSON.parse(l))
  const header = lines[0] as Header
  if (!header) throw Error(`${journalPath(dir)} has no complete first line, so no game had started. Delete it to use this directory`)
  if (header.t !== 'header' || header.format !== 2) throw Error(`${journalPath(dir)} is format ${header.format}. This version reads 2`)
  const last = lines.at(-1)!
  return { header, moves: lines.filter(l => l.t === 'move') as Move[], attempts: lines.filter(l => l.t === 'attempt') as Attempt[], end: (last.t === 'end' ? last : undefined) as End | undefined }
}

// Secret bids do not show in any view, so the choice itself is part of the chain.
export const chain = (previous: string, side: Side, choice: number, omni: string) =>
  createHash('sha256').update(JSON.stringify([previous, side, choice])).update(omni).digest('hex').slice(0, 24)

const same = (a: unknown, b: unknown) => isDeepStrictEqual(a === undefined ? a : JSON.parse(JSON.stringify(a)), b)
export type Seen = Record<Side, { log: string[]; unread: number }>
const sides: Side[] = ['corp', 'runner']

// The one place a move is applied, so play, resume and replay cannot drift apart.
export class Table {
  eng: Engine; m: any; hash = 'start'; n = 0; seen: Seen
  constructor(eng: Engine, header: Header) {
    this.eng = eng; this.m = eng.newMatch(header)
    this.seen = { corp: this.first('corp'), runner: this.first('runner') }
  }
  private first(side: Side) { const log = [...this.m.project(side).log]; return { log, unread: log.length } }
  view() { return this.m.project(this.m.actingSeat) }
  apply(view: any, choice: number) {
    const side: Side = view.side, key = view.actions[choice].key
    const before = Object.fromEntries([...sides, 'omni'].map(s => [s, this.m.project(s).logCount]))
    const move = this.eng.playedMove(this.m, view, key)
    const played = this.eng.resolvedMove(move, this.m.apply(side, key))
    const news = (s: string) => { const v = this.m.project(s), n = v.logCount - before[s]; return n > 0 ? v.log.slice(-n) : [] }
    for (const s of sides) { const lines = news(s); this.seen[s].log.push(...lines); this.seen[s].unread += lines.length }
    this.hash = chain(this.hash, side, choice, JSON.stringify(this.m.project('omni'))); this.n++
    return { played, log: news('omni') as string[] }
  }
  // Everything about the decision that a reader needs without the engine.
  facts(view: any): Pick<Move, 'n' | 'side' | 'turn' | 'phase' | 'window' | 'run' | 'question' | 'focus' | 'access' | 'options' | 'forced'> {
    const run = runFacts(this.eng, view), access = accessFacts(this.eng, view), focus = focusName(this.eng, view)
    return { n: this.n + 1, side: view.side, turn: view.turn, phase: view.phase, ...(view.window && { window: view.window }), ...(run && { run }),
      ...(view.prompt && { question: view.prompt }), ...(focus && { focus }), ...(access && { access }),
      options: describeOptions(this.eng, view).map(o => o.option), forced: view.actions.length === 1 }
  }
  // Applies a recorded move after checking that the engine offers the same decision. Returns the first problem.
  redo(move: Move): string | undefined {
    if (this.m.winner) return `move ${move.n}: the game was already over`
    const view = this.view(), facts = this.facts(view)
    for (const k of ['n', 'side', 'turn', 'phase', 'window', 'run', 'question', 'focus', 'access', 'options', 'forced'] as const)
      if (!same(facts[k], move[k])) return `move ${move.n}: recorded ${k} does not match the engine's move ${facts.n}`
    if (!view.actions[move.choice]) return `move ${move.n}: no such option`
    const { log, played } = this.apply(view, move.choice)
    if (this.hash !== move.hash) return `move ${move.n}: the position after it differs`
    if (!same([log, played], [move.log, move.played])) return `move ${move.n}: the recorded result differs`
  }
}

// What a finished or stopped game adds up to, from the table and its lines alone.
export function outcome(table: Table, moves: Pick<Move, 'side' | 'forced'>[], attempts: Pick<Attempt, 'side' | 'reason'>[]) {
  const m = table.m, omni = m.project('omni')
  const count = (lines: { side: Side }[]) => ({ corp: lines.filter(l => l.side === 'corp').length, runner: lines.filter(l => l.side === 'runner').length })
  return { status: (m.winner ? 'finished' : 'incomplete') as End['status'], ...(m.winner && { winner: m.winner as string, condition: m.winCondition as string, reason: m.reason as string }),
    moves: table.n, decisions: count(moves.filter(l => !l.forced)), attempts: count(attempts), rejected: count(attempts.filter(l => l.reason === 'rejected')),
    turn: m.turn as number, points: { corp: omni.corp.points, runner: omni.runner.points } as Record<Side, number>, hash: table.hash }
}

export function replay(eng: Engine, dir: string): { problem?: string; moves: number } {
  const { header, moves, attempts, end } = readJournal(dir)
  if (header.engine !== eng.sha) return { problem: `this game needs engine ${header.engine}, not ${eng.sha}`, moves: 0 }
  const table = new Table(eng, header)
  for (const move of moves) { const problem = table.redo(move); if (problem) return { problem, moves: table.n } }
  if (!end) return { problem: 'the record has no result yet', moves: table.n }
  // No prototype, so an odd key in the file is just a missing one.
  const bare = (o: object): Record<string, unknown> => Object.assign(Object.create(null), o)
  const want = bare(outcome(table, moves, attempts)), got = bare(end)
  delete got.t
  if (want.status === 'incomplete') delete got.reason // why the driver stopped is not an engine fact
  for (const k of new Set([...Object.keys(want), ...Object.keys(got)]))
    if (!same(want[k], got[k])) return { problem: `the recorded result has the wrong ${k}`, moves: table.n }
  return { moves: table.n }
}

// SQLite is used only for its file lock. The system releases it when the process ends, however it ends.
export function lock(dir: string) {
  const db = new DatabaseSync(join(dir, 'lock.db'))
  try { db.exec('BEGIN EXCLUSIVE') } catch (e: any) {
    db.close()
    throw e.errcode === 5 ? Error(`${dir} is already being played by another process`) : e
  }
  return () => db.close()
}
