// node dev/t7/match.ts --corp fable --runner sol --corp-deck built --runner-deck docklands --seed S --out DIR
import { parseArgs } from 'node:util'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { loadEngine } from './engine.ts'
import { newHeader, play, type Seat } from './game.ts'
import { askmodelSeat, checkOutDir, resolveSeat } from './askmodel.ts'
import { readJournal, type Side } from './journal.ts'
import { transcript } from './transcript.ts'

const { values: o } = parseArgs({ options: {
  corp: { type: 'string' }, runner: { type: 'string' }, 'corp-deck': { type: 'string' }, 'runner-deck': { type: 'string' }, seed: { type: 'string' }, effort: { type: 'string' },
  timing: { type: 'string' }, out: { type: 'string' }, resume: { type: 'string' }, 'max-minutes': { type: 'string' }, 'max-decisions': { type: 'string' }, 'list-decks': { type: 'boolean' }, help: { type: 'boolean' } } })
const need = (k: keyof typeof o) => { if (!o[k]) throw Error(`--${k} is required. See dev/t7/README.md`); return o[k] as string }
const number = (k: 'max-minutes' | 'max-decisions') => { if (o[k] === undefined) return; const n = Number(o[k]); if (!(n > 0)) throw Error(`--${k} must be a positive number`); return n }

async function main() {
  if (o.help) return console.log(readFileSync(new URL('./README.md', import.meta.url), 'utf8'))
  if (o['list-decks']) { const { library } = await loadEngine(); for (const [k, d] of Object.entries<any>(library)) console.log(`${d.side.padEnd(7)}${k.padEnd(24)}${d.format}  ${d.name}`); return }
  const dir = resolve(o.resume ?? need('out'))
  if (o.resume && !existsSync(resolve(dir, 'game.jsonl'))) throw Error('No game to resume in ' + dir)
  const old = o.resume ? readJournal(dir).header : undefined
  if (old) for (const k of ['corp', 'runner', 'corp-deck', 'runner-deck', 'seed', 'effort', 'timing'] as const) if (o[k]) throw Error(`--${k} is fixed when a game starts, so it cannot be used with --resume`)
  if (o.timing && o.timing !== 'able' && o.timing !== 'smart') throw Error('--timing is able or smart')
  const eng = await loadEngine(old?.engine)
  const names: Record<Side, string> = old ? { ...old.seats } : { corp: need('corp'), runner: need('runner') }
  const models: Record<string, ReturnType<typeof resolveSeat>> = {}
  for (const s of ['corp', 'runner'] as Side[]) if (names[s] !== 'bot' && !(old && names[s] === 'hard-closed')) {
    checkOutDir(dir); models[s] = resolveSeat(names[s])
    // A bare name follows the newest model, which must not change under a game in progress.
    const was = (old?.tools as any)?.[s]?.model
    if (was && was !== models[s].model) throw Error(`${names[s]} now means ${models[s].model}, but this game was played by ${was}`)
  }
  const header = old ? undefined : newHeader(eng, { seed: need('seed'), corpDeck: need('corp-deck'), runnerDeck: need('runner-deck'), ...names, effort: o.effort, timing: o.timing as any, tools: models })
  const made: { close: () => void }[] = []
  const seat = (s: Side): Seat | 'bot' => { if (!models[s]) return 'bot'; const made1 = askmodelSeat(names[s], dir, { effort: old?.effort ?? o.effort, ...models[s] }); made.push(made1); return made1 }
  try {
    const end = await play(eng, dir, { header, seats: { corp: seat('corp'), runner: seat('runner') }, maxMinutes: number('max-minutes'), maxDecisions: number('max-decisions'), onMove: l => console.log(l) })
    writeFileSync(resolve(dir, 'game.md'), transcript(readJournal(dir)))
    console.log(JSON.stringify(end))
    if (end.status !== 'finished') { console.error(`Stopped: ${end.reason}. Continue with: node dev/t7/match.ts --resume ${dir}${/ decisions$/.test(end.reason!) ? ' --max-decisions <a larger number>' : ''}`); process.exitCode = 2 }
  } finally { made.forEach(m => m.close()) }
}
main().catch(e => { console.error(e.message); process.exitCode = 1 })
