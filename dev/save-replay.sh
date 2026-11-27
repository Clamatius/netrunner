#!/usr/bin/env bash
# save-replay.sh [gameid] — flush + extract an OPEN-INFORMATION jinteki replay.
#
# Why this exists: the game server only writes the replay to mongo when the
# lobby tears down (close-lobby! -> stats/game-finished), which fires when the
# LAST player leaves the lobby — NOT on game-over. Our normal flow holds lobbies
# open (we resume games), so the replay never persists. This script leaves both
# seats (the 2nd leave triggers the flush), waits for the write, marks the
# replay shared (so the local viewer can serve it without a logged-in account),
# and dumps the replay JSON to dev/replays/<gameid>.json.
#
# The replay is open information — both players' hands are visible at every
# frame — which the game log can't give you. Use it for manual review and for
# move-by-move writeups.
#
# Preconditions:
#   - game was created with :save-replay true (send_command create-game default)
#   - game reached GAME-OVER (concede, agenda, decking, ...)
#   - mongod running on localhost:27017
#   - the game-server nREPL (7888) is up — mongo is reached THROUGH it
#
# NOTE: this script used to shell out to `mongosh`, with `2>/dev/null` on every
# call. `mongosh` is not installed here, so every probe returned empty, which
# has_replay read as "no" — the script reported "❌ No replay persisted" for
# replays that were sitting in mongo intact, and we wrote off at least one
# marquee game as lost on its say-so. Going through the server REPL means we use
# the connection the server itself uses, and a missing dependency fails loudly.
#
# Usage:
#   ./dev/save-replay.sh                 # uses the corp client's current gameid
#   ./dev/save-replay.sh <gameid>

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUTDIR="$SCRIPT_DIR/replays"
WEB_PORT="${WEB_SERVER_PORT:-1042}"
DB="netrunner"

GAMEID="${1:-}"
# How long to wait for the server's write after leaving (default 15). Setting it
# at all also means "the game may be one no AI client is seated in any more":
# then the script only looks for the replay instead of refusing (dev/match does
# this while it waits for a human to click Leave Game).
FLUSH_SECS="${SAVE_REPLAY_FLUSH_SECS:-15}"
[[ "$FLUSH_SECS" =~ ^[0-9]+$ ]] || { echo "❌ SAVE_REPLAY_FLUSH_SECS must be a whole number of seconds: $FLUSH_SECS" >&2; exit 1; }
FLUSH_SECS=$((10#$FLUSH_SECS))

# The gameid the seats are currently in — used as the default, and to gate the
# flush (we can only flush by leaving the lobby the clients are actually seated
# in; leaving for any other gameid would close the wrong lobby). `|| true` so a
# corp-client/connection failure falls through to the "No gameid" error below
# rather than tripping `set -e`.
# Either client can be the one seated: in a game against a human only ONE AI
# client sits, and with a human Corp it is the Runner client (#336: asking the
# corp client alone answered "the seats aren't in it" for that game). Keep each
# side's answer: the flush below leaves ONLY the sides that hold the game asked
# for, because leave-game on a client with no local gameid discovers and leaves
# whatever lobby the SERVER seats it in, which can be a different live game.
held_gameid() {
    local g
    g=$("$SCRIPT_DIR/send_command" "$1" eval '(str (:gameid @ai-state/client-state))' 2>/dev/null | tail -1 | tr -d '"\n ' || true)
    [[ "$g" == "nil" ]] && g=""
    printf '%s' "$g"
}
HELD_corp=$(held_gameid corp); HELD_runner=$(held_gameid runner)
CUR_GAMEID="${HELD_corp:-$HELD_runner}"

[[ -z "$GAMEID" ]] && GAMEID="$CUR_GAMEID"
if [[ -z "$GAMEID" ]]; then
    echo "❌ No gameid. Pass one explicitly, or run with an active corp game." >&2
    exit 1
fi
# Guard before we splice the id into mongosh --eval: gameids are UUIDs.
if [[ ! "$GAMEID" =~ ^[0-9a-fA-F-]+$ ]]; then
    echo "❌ Invalid gameid (expected a UUID): $GAMEID" >&2
    exit 1
fi

# A short prefix of the seats' CURRENT game expands to the full id (#104: the
# old path rejected the prefix while printing the very UUID that matched it).
# Prefixes of other games can't be resolved — the mongo lookup is exact-match —
# so a short id that isn't the current game's prefix needs the full UUID.
# >=8 chars: a 1-2 char prefix meant for ANOTHER game could collide with the
# current one, get rewritten, and flush (leave) the wrong lobby (guest review).
for held in "$HELD_corp" "$HELD_runner"; do
    [[ -n "$held" && ${#GAMEID} -ge 8 && "$held" == "$GAMEID"* ]] && { CUR_GAMEID="$held"; break; }
done
if [[ -n "$CUR_GAMEID" && "$GAMEID" != "$CUR_GAMEID" && ${#GAMEID} -ge 8 && "$CUR_GAMEID" == "$GAMEID"* ]]; then
    echo "ℹ️  Expanding gameid prefix $GAMEID → $CUR_GAMEID"
    GAMEID="$CUR_GAMEID"
elif [[ ${#GAMEID} -lt 36 ]]; then
    echo "❌ $GAMEID looks like a gameid prefix (full UUIDs are 36 chars) and it" >&2
    echo "   doesn't match the current game (${CUR_GAMEID:-none}) — pass the full id." >&2
    exit 1
fi

# Eval a Clojure form in the game-server REPL and echo its stdout.
# Errors are NOT swallowed: if the REPL is down or the form throws, callers see
# it (the old mongosh path hid exactly this and produced false "no replay").
repl_eval() {
    TIMEOUT=60 "$SCRIPT_DIR/ai-lein-eval.sh" server 7888 "$1" 2>&1
}

MONGO_PRELUDE='(require (quote [monger.core :as mg]) (quote [monger.collection :as mc]) (quote [clojure.java.io :as io]))'
DBCONN='(:db (mg/connect-via-uri "mongodb://localhost/'"$DB"'"))'

# Fail loudly if we cannot reach mongo through the server at all, rather than
# letting an infrastructure failure masquerade as "this game has no replay".
# NB on marker style: ai-lein-eval.sh ECHOES the form back before printing its
# output, so a bare literal marker matches the echo and every check passes
# vacuously. Each marker below is `NAME <computed-value>` — the two only appear
# adjacent in real output, never in the echoed source.
if ! repl_eval "(do $MONGO_PRELUDE (let [db $DBCONN] (println \"MONGOCOUNT\" (mc/count db \"game-logs\"))))" | grep -qE "MONGOCOUNT [0-9]+"; then
    echo "❌ Can't reach mongo through the game-server REPL (port 7888)." >&2
    echo "   Is the server up? Replay state is UNKNOWN — do not assume it is lost." >&2
    exit 1
fi

# Returns "yes" once the server has written the replay for this gameid.
has_replay() {
    if repl_eval "(do $MONGO_PRELUDE (let [db $DBCONN d (mc/find-one-as-map db \"game-logs\" {:gameid \"$GAMEID\"})] (println \"HASREPLAY\" (boolean (:has-replay d)))))" | grep -q "HASREPLAY true"; then
        echo "yes"
    else
        echo "no"
    fi
}

persisted=$(has_replay)
if [[ "$persisted" != "yes" ]]; then
    # Flushing means leaving the lobby — only valid for a side that is actually
    # seated in THIS game (leaving on any other side could close another lobby
    # and still never flush the one asked for).
    seated=()
    [[ "$HELD_corp" == "$GAMEID" ]] && seated+=(corp)
    [[ "$HELD_runner" == "$GAMEID" ]] && seated+=(runner)
    if (( ${#seated[@]} == 0 )) && [[ -z "${SAVE_REPLAY_FLUSH_SECS:-}" ]]; then
        echo "❌ No persisted replay for $GAMEID, and the seats aren't in it" \
             "(corp: ${HELD_corp:-none}, runner: ${HELD_runner:-none})." >&2
        echo "   Can't flush a game the seats have left — re-run with that game active," >&2
        echo "   or it may still be flushing from an inactivity timeout." >&2
        echo "   A human still seated in the browser keeps the lobby open: once they click" >&2
        echo "   Leave Game the replay is written, and this command then exports it." >&2
        exit 1
    fi
    if (( ${#seated[@]} > 0 )); then
        echo "🎬 Flushing replay for $GAMEID (leaving: ${seated[*]}; the last player out closes the lobby)..."
        for side in "${seated[@]}"; do
            "$SCRIPT_DIR/send_command" "$side" leave-game >/dev/null 2>&1 || true
        done
    else
        echo "🎬 No AI client is seated in $GAMEID; looking for its replay..."
    fi
    # One look, then one per second until the budget is spent. A human seated in
    # the browser keeps the lobby open until they click Leave Game.
    flush_deadline=$(( $(date +%s) + FLUSH_SECS ))
    while :; do
        persisted=$(has_replay)
        [[ "$persisted" == "yes" ]] && break
        (( $(date +%s) < flush_deadline )) || break
        sleep 1
    done
fi

if [[ "$persisted" != "yes" ]]; then
    echo "❌ No replay persisted for $GAMEID after flush." >&2
    echo "   Check: created with :save-replay true? reached GAME-OVER? both seats left?" >&2
    echo "   A human still seated in the browser keeps the lobby open: click Leave Game," >&2
    echo "   then run this again." >&2
    exit 1
fi

mkdir -p "$OUTDIR"
OUT="$OUTDIR/$GAMEID.json"

# Mark shared (so the local viewer serves it without a logged-in player) and
# write the replay straight to disk from the server — same filesystem, and it
# keeps a 150KB+ payload out of the REPL's stdout.
# The replay is stored as a JSON string, so spit it as-is (don't re-encode).
repl_eval "(do $MONGO_PRELUDE (let [db $DBCONN] (mc/update db \"game-logs\" {:gameid \"$GAMEID\"} {\"\$set\" {:replay-shared true}}) (let [d (mc/find-one-as-map db \"game-logs\" {:gameid \"$GAMEID\"}) r (:replay d)] (io/make-parents \"$OUT\") (spit \"$OUT\" (if (string? r) r (str r))) (println \"WROTEBYTES\" (.length (io/file \"$OUT\"))))))" | grep -qE "WROTEBYTES [1-9][0-9]*" || {
    echo "❌ Failed to write a non-empty replay to $OUT (see REPL output above)." >&2
    exit 1
}

BYTES=$(wc -c < "$OUT" | tr -d ' ')
FRAMES=$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(len(d.get("history",[])) if isinstance(d,dict) else "?")' "$OUT" 2>/dev/null || echo "?")

echo "✅ Replay saved: $OUT (${BYTES} bytes, ${FRAMES} frames, open information)"
echo "   Browser view:  http://localhost:${WEB_PORT}/replay/${GAMEID}"
