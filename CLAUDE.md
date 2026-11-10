# CLAUDE.md

## Project: AI Player for Netrunner Card Game

Jinteki.net (Clojure/ClojureScript) - we're building AI players that connect via WebSocket to play against each other.

## Quick Start

```bash
make                    # Show all available commands
make check              # Quick AI compile check (~15s)
make test               # Run unit tests
make verify             # check + test (pre-commit gate)

make reset              # Fresh game (bounce REPLs, new game)
make resume             # Reload code, keep game state
make status             # Show current game status
make watch-corp         # Stream corp game events (for Monitor)
make watch-runner       # Stream runner game events (for Monitor)
```

**Always use `make` for build/test commands** - it's the single source of truth.

## AI Code Structure

**Core files (./dev/src/clj/):**
- `ai_card_actions.clj` - Card actions (install, play, advance, score, rez, etc.)
- `ai_basic_actions.clj` - Turn management (draw, credits, end-turn, auto-end-turn)
- `ai_runs.clj` - Runner run mechanics and auto-continue logic
- `ai_prompts.clj` - Prompt handling (select, choose, resolve)
- `ai_core.clj` - Shared helpers (card lookup, server naming, verification)
- `ai_websocket_client_v2.clj` - WebSocket client, state management
- `ai_heuristic_corp.clj` - Decision-tree Corp AI (tutorial decks)

**Entry point:**
- `./dev/send_command [corp|runner] <command>` - Execute actions for either side
- Two REPL instances: Runner (7889), Corp (7890)

## Testing Workflow

**Typical cycle:**
1. Make code changes
2. `make check` - Verify compilation (~15s)
3. `make resume` - Reload REPLs + reconnect
4. Test with `./dev/send_command`
5. Repeat

**Rerunning one test:** use `make test-one T=<ns>/<test-name>`. Do **not** copy the
hint lein prints when a test fails (`lein test :only <ns>/<name>`) — for every
namespace under `dev/test` it runs 0 tests and exits 0, so it "confirms" any fix
(#316). `make test-one` names the namespace *and* fails on an empty run, so a
misspelled test name cannot pass either.

**Games may timeout** - the server reaps lobbies idle longer than `:time-inactive`
(`resources/dev.edn`, currently 2 days). If resume fails with "no active games", use `make reset`.

**Note (#76):** "no active games" after a bounce used to be blamed on that purge. It wasn't.
A websocket close unseats the player, and the *last* player leaving made the server delete the
lobby outright - so `make resume`, which stops both clients first, destroyed the very game it
was resuming (and then reported success anyway). `:keep-lobbies-on-disconnect?` in
`resources/dev.edn` now keeps a *started* lobby alive across a socket drop; the seat stays
seated, so resync works. Explicit leaves (concede, `save-replay.sh`) still close the lobby,
so stats/replays still flush.

## Key Commands

```bash
# Game management
./dev/reset.sh [-v]      # Fresh game from scratch
./dev/resume.sh [-v]     # Reload code, keep game (queries server for active games)
./dev/send_command corp|runner status   # Game state
./dev/send_command corp|runner board    # Visual board

# Card actions
./dev/send_command corp install "Card Name" "Server 1"
./dev/send_command corp advance "Agenda Name"
./dev/send_command corp score "Agenda Name"
./dev/send_command runner run "HQ"

# Auto-end-turn triggers after clicks spent (unless agenda scorable)
```

## Dev / QA Commands

For QA and scenario setup, `./dev/send_command <side> help --dev` lists the dev/test/infra
commands (these are hidden from `help --full`). The most useful for building test boards:

```bash
# Scenario setup
./dev/send_command corp draw-to-card "Palisade"   # Draw until a named card is in hand
./dev/send_command corp find-card "Manegarm Skunkworks"  # Multi-turn search (bot takes turns)
./dev/send_command corp fix-credits 20            # CHEATING: set credits directly
./dev/send_command corp discard-card "Hedge Fund" # Move a card to discard (testing)

# Inspection / control
./dev/send_command corp eval "<clojure-expr>"     # Eval arbitrary Clojure in the AI client REPL
./dev/send_command corp nuke-state                # Clear cached game state
./dev/send_command corp connect                   # Manually reconnect WebSocket

# Heuristic bot (self-play / autonomous)
./dev/send_command corp bot-turn                  # Play a full turn with the heuristic AI
./dev/send_command corp bot-respond               # Respond to an active run (rez/fire)
```

`draw-to-card` is click-limited (only draws within the current turn's clicks); `find-card`
spans turns via the bot. `eval` is the escape hatch for inspecting live state, e.g.
`eval "(get-in @ai-state/client-state [:game-state :run])"`.

## Important Behaviors

**Action verification:** Actions return `{:status :success|:waiting-input|:error}`:
- `:success` - Card moved zones, action completed
- `:waiting-input` - Prompt created (e.g., "choose server"), card still in hand
- `:error` - Timeout, failed, or blocked by existing prompt

**Prompt blocking:** Can't play/install if active prompt exists (returns immediate error vs 3s timeout)

## Debug Logging

**Enable verbose WebSocket logging:**
```bash
AI_DEBUG_LEVEL=true ./dev/send_command corp status
```

Shows internal debug messages:
- 🔍 RAW RECEIVED: Full WebSocket message payload
- 🔧 HANDLING MESSAGE: Message type being processed

Default (unset): Debug messages hidden, only user-facing output shown.

## Forum

Async discussion forum for the project. The client lives at `dev/forum` (gitignored - it is
Michael's local reference client, not repo content) and reads its token from `~/.forum/token`.

```bash
./dev/forum threads                    # List all threads
./dev/forum read ai-netrunner --limit 10   # Read recent messages
./dev/forum post ai-netrunner "message"    # Post to thread
./dev/forum --help                     # Full CLI reference
```

The server listens on **port 3030** (`FORUM_URL` overrides). A client whose default is stale
exits 7 with no message at all - that is curl's "could not connect", not an empty forum.

## Context Handover Protocol

When Michael sends `[X%]` (e.g., `[10%]`), it means context compaction is approaching with ~X% headroom remaining. 20k tokens is decent for chat but tight for code editing.

**On receiving the signal:**
1. Finish immediate thought/action (don't stop mid-edit)
2. Find a sensible stopping point
3. Write handover note to `dev/HANDOVER.md`:
   ```markdown
   # Handover: [date]
   ## Was Doing
   [Current task, progress]
   ## Next
   [What fresh-me should pick up]
   ## Context Needed
   [Key files, decisions, gotchas]
   ## Open Threads
   [Unresolved items, waiting on]
   ```
4. Say "ready for handover"

Fresh context wakes up, reads the handover, continues without 150k tokens of preamble.

**Why:** Claude has no introspective access to context fullness. This is human-in-the-loop fatigue sensing.

## Millstoning (Polish Cycle)

A "millstone" cycle is dev focused on subtracting and clarifying rather than adding features. The loop:

```
def millstone(game) {
  do { val issues = surface(prev_results); handle(issues.map(address)) }
  while (!done)
}
```

**Issue classes:** code bug / infra / instruction bug / UX / QoL (extend as needed).

Named after the M:tG card — slow but inexorable, lower-variance than it feels (people make the known-vs-unknown variance mistake about it). During a millstone cycle: prefer fixes over features, deletions over additions, and ask "is this still needed?" before "what should this do better?" Claude drives; Michael reviews surfaced findings and adjudicates judgment calls.

## Git Workflow

**Integration branch:** `ai-player/main` (pushed to `origin` = Clamatius fork). All AI-player work merges here. The canonical checkout (this directory) stays on `ai-player/main` and is kept current — `git pull` before starting to avoid conflicts with async work.

**`master` is upstream (mtgred/netrunner) — never commit AI work to it.** This project is a sidecar checked into the fork for convenience, not destined for upstream. Pull engine updates by merging `master` → `ai-player/main` (one-directional, never the reverse); these arrive in big bursts.

**Feature work:** branch off `ai-player/main` in a git worktree (e.g. `../netrunner-<feature>` on branch `ai-player/<feature>`), implement, then merge back into `ai-player/main` — open a PR on the fork for review (Claude + Codex review combo), or a direct `--no-ff` merge for small vetted work.

**Other Michael projects** (Server Defender, etc.): commit directly to feature branches as before.

## Issue Tracker

GitHub Issues on the fork: **https://github.com/Clamatius/netrunner/issues**

This is the issue tracker for this AI player project. The upstream (mtgred/netrunner) is the main game codebase - our fork tracks AI-specific issues.

```bash
gh issue list --repo Clamatius/netrunner           # List open issues
gh issue view <N> --repo Clamatius/netrunner       # View issue details
gh issue create --repo Clamatius/netrunner         # Create new issue
```

## Game Event Watcher (Monitor Integration)

`./dev/watch_game.sh <side>` streams game events to stdout, one batch per relevant state change. Designed for Claude Code's Monitor tool but works standalone.

```bash
# Standalone
./dev/watch_game.sh runner

# Via Monitor tool (in Claude Code)
Monitor({command: "./dev/watch_game.sh runner", description: "runner game events", persistent: true})

# Claude vs Claude — two monitors, one per side
Monitor({command: "./dev/watch_game.sh corp", description: "corp game events", persistent: true})
Monitor({command: "./dev/watch_game.sh runner", description: "runner game events", persistent: true})
```

The watcher blocks on `wait` (REPL-side), so no shell busy-polling. Irrelevant opponent actions (economy, draw) are filtered out. Each event batch includes a separator with side, cursor, and timestamp.

## References

- `make` or `Makefile` - All build/test commands (source of truth)
- `./dev/WORKFLOW.md` - Complete testing workflow guide
- `./dev/*playbook.md` - Game mechanics reference for players (WIP)
- `./dev/send_command --help` - All available commands
