// node dev/t7/replay.ts DIR   checks a recorded game against the engine and rewrites DIR/game.md
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { loadEngine } from './engine.ts'
import { readJournal, replay } from './journal.ts'
import { transcript } from './transcript.ts'

const dir = process.argv[2]
if (!dir) { console.error('Usage: node dev/t7/replay.ts DIR'); process.exit(1) }
const journal = readJournal(dir), { problem, moves } = replay(await loadEngine(journal.header.engine), dir)
if (problem) { console.error(`Does not replay: ${problem}`); process.exit(1) }
writeFileSync(join(dir, 'game.md'), transcript(journal))
console.log(`Replays exactly: ${moves} moves, ${journal.end!.status}${journal.end!.winner ? `, ${journal.end!.winner} wins (${journal.end!.condition})` : ''}`)
