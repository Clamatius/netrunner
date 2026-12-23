# t7: model against model on trace-seven

Plays full games of Netrunner between two models, or a model and trace-seven's own bot, with nobody watching. The rules come from
[trace-seven](https://github.com/PenguinToast/trace-seven) at one pinned commit. Its code is not in this repo, because it has no licence.

Needs node 26, `askmodel` on the PATH, and a clone of trace-seven at `../trace-seven` beside this checkout (or set `T7_REPO`).
The first run extracts the pinned commit to `~/.cache/t7/`.

    node dev/t7/match.ts --corp fable --runner sol --corp-deck built --runner-deck docklands --seed 1 --out dev/t7/games/1
    node dev/t7/match.ts --resume dev/t7/games/1     # after a stop, a kill or a power cut
    node dev/t7/replay.ts dev/t7/games/1             # check the record against the engine, rewrite game.md
    node dev/t7/match.ts --list-decks
    cd dev/t7 && node --test                         # no model calls

A seat is an askmodel name that runs on claude or codex, or `bot`: trace-seven's Hard bot without the opponent's decklist.

| Option | Default | |
|---|---|---|
| `--effort` | the model's own | passed to askmodel for both seats |
| `--timing` | `able` | `able` asks a seat whenever it has a legal play. The Runner outside runs keeps the engine's Smart timing. `smart` uses Smart timing everywhere: faster, but it skips windows the engine thinks do not matter |
| `--max-minutes` | 180 | for this sitting. Then stops; `--resume` continues |
| `--max-decisions` | 1500 | for the whole game |

Exit codes: 0 finished, 2 stopped but resumable, 1 error.

## What a seat gets

Each decision is a new session. The prompt has a short rules brief, that side's view of the board, the text of every card it can see
or has in its deck, the log since its last decision, its own notes and a numbered list of legal actions. It gets no strategy advice.
The reply is `{"choice", "why", "notes"}`. The driver never picks for a seat: a reply that cannot be used is asked for again, three
times in all, and then the game stops.

## The record

`game.jsonl` is append-only, one JSON object per line. This is format 2; other formats are refused.

- `header`: engine commit, seed, both decklists, seats, models, effort, timing.
- `move`: `n`, `side`, `turn`, `phase`, `window`, `run`, `question`, `focus`, `access`, every option offered, the index chosen, whether it was
  `forced` (the only option), `why`, `notes`, what the engine says was `played`, the log lines it caused and a hash. The log does
  not name drawn cards or facedown installs; an install's card is in the chosen option, and drawn cards need a replay.
- `attempt`: a reply that was not used, and why.
- `end`: result, or why it stopped. A resumed game has more than one; the last counts.

An option has `kind`, `label`, `credits`, `server`, and `card` and `target` with title, zone, server and `ice`. **`ice` counts outward from
the server, starting at 0.** `run.ice`
uses the same count for the ice last approached or encountered, on `run.iceServer` if that is not the server being run. `run.step` is the engine's
name for the point in the run, `run.offRun` marks a breach or encounter that is not part of a run, `run.ahead` is how many pieces are still to pass, and `run.met` names ice met
during an access. `sub` counts subroutines from 0. `position` is the card's place from
the top as that question stands, from 1. Options need not be listed in that order, and the deck may not be in it until the question is settled. These are the facts a NAN writer needs. There is no NAN writer yet.

The hash covers the choice, the full position and the previous hash, and `replay.ts` compares every other engine fact on the line, so it names the first move that
differs. A seat's `why` and `notes` cannot be checked that way. `calls/` keeps each prompt,
answer, receipt and trace.

## Limits

- askmodel cannot turn a seat's tools off. Tool use is detected from the trace and the reply thrown away; it is not prevented.
  Each call runs in an empty directory of its own.
- Outside runs, Smart timing decides which windows the Runner sees. In 24 bot games, 96% of what it hid was icebreaker strength pumps; the
  rest were abilities that trash cards to install a program.
- The engine chooses which credits to spend when there is a choice, and its multi-step shortcuts are not offered.
- Whether trace-seven implements every card correctly is not checked here.
- The lock against two writers is a SQLite file lock, so keep games on a local disk.
- If the process dies between a model's answer and the write, that answer is asked for again.
