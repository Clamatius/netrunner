// A readable account of a game, from its record alone.
import type { End, readJournal } from './journal.ts'

export const result = (e: End) => e.status !== 'finished' ? `unfinished: ${e.reason}` : `${e.winner === 'draw' ? 'a draw' : `${e.winner} wins`} by ${e.condition}, ${e.points.corp}-${e.points.runner} (Corp-Runner), turn ${e.turn}`

export function transcript({ header, moves, end }: ReturnType<typeof readJournal>) {
  const out = [`# ${header.seats.corp} (Corp, ${header.deckNames.corp}) vs ${header.seats.runner} (Runner, ${header.deckNames.runner})`, '',
    `Seed ${header.seed}. Engine ${header.engine.slice(0, 9)}. Timing ${header.timing}.${header.effort ? ` Effort ${header.effort}.` : ''}`]
  if (end) out.push('', `**${result(end)}**`,
    '', `Decisions: Corp ${end.decisions.corp}, Runner ${end.decisions.runner}. Failed attempts: ${end.attempts.corp}, ${end.attempts.runner}. Replies thrown away for tool use or an unreadable trace: ${end.rejected.corp}, ${end.rejected.runner}.`)
  let turn = ''
  for (const m of moves) {
    for (const l of m.log) { const t = /^Turn \d+ · \w+/.exec(l); if (t && t[0] !== turn) { turn = t[0]; out.push('', '## ' + l) } else out.push('- ' + l) }
    if (m.why) { const o = m.options[m.choice]; out.push(`  - *${m.side}, ${o.label}${o.card?.title && !o.label.includes(o.card.title) ? ` (${o.card.title})` : ''}: ${m.why.replace(/\s+/g, ' ')}*`) }
  }
  return out.join('\n') + '\n'
}
