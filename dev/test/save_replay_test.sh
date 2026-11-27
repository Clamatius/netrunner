#!/usr/bin/env bash
# save_replay_test.sh — dev/save-replay.sh against stubbed clients and a stubbed
# server REPL (#336). No live stack: the tree's send_command and
# ai-lein-eval.sh are stubs driven by state files, and `sleep` is a no-op.
#
# What it pins:
#   - the seated game is found on EITHER AI client (a game against a human
#     Corp seats only the Runner client);
#   - only a client that holds THIS game is told to leave (leave-game on a
#     client with no local gameid leaves whatever lobby the server seats it in);
#   - the wait for the server's write is SAVE_REPLAY_FLUSH_SECS on the clock
#     (`date` is a stub that advances one second per call), not a fixed count;
#   - with the wait set explicitly, a game no client is seated in is looked
#     for instead of refused (dev/match waiting for a human to leave);
#   - a replay that never appears fails, saying a seated human blocks it.

set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEV="$SCRIPT_DIR/.."
TMP="$(cd "$(mktemp -d "${TMPDIR:-/tmp}/nr-save-replay-test.XXXXXX")" && pwd)"
trap 'rm -rf "$TMP"' EXIT

fails=0
ok()   { echo "ok   [$1]"; }
fail() { echo "FAIL [$1]: $2"; fails=$((fails+1)); }
check() { local name="$1"; shift; if "$@"; then ok "$name"; else fail "$name" "${MSG:-condition false}"; fi; MSG=""; }
MSG=""
GID="5ca1ab1e-0000-4000-8000-000000000001"

OTHER="0ther000-0000-4000-8000-000000000002"

# mk_tree NAME -> T, ST. State files:
#   gameid-<side>   the gameid that client holds; EMPTY = none (a client that
#                   left prints the empty string, as (str nil) does)
#   appear-after    the replay exists once has-replay was asked more than this
#                   many times with no client seated in the game (a human
#                   leaving late); no file = it never appears
mk_tree() {
    T="$TMP/$1"; ST="$T/state"
    mkdir -p "$T/dev/replays" "$T/bin" "$ST"
    cp "$DEV/save-replay.sh" "$T/dev/save-replay.sh"
    : > "$ST/gameid-corp"; : > "$ST/gameid-runner"
    echo 0 > "$ST/asked"; echo 1000 > "$ST/clock"; : > "$ST/events.log"
    cat > "$T/dev/send_command" <<'STUB'
#!/usr/bin/env bash
ST="$(cd "$(dirname "$0")/.." && pwd)/state"
side="$1"; cmd="$2"
case "$cmd" in
  eval) echo "\"$(cat "$ST/gameid-$side")\"" ;;
  leave-game) echo "leave $side $(cat "$ST/gameid-$side")" >> "$ST/events.log"; : > "$ST/gameid-$side" ;;
esac
exit 0
STUB
    cat > "$T/dev/ai-lein-eval.sh" <<'STUB'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"; ST="$D/../state"
form="$3"
gid=$(printf '%s' "$form" | sed -n 's/.*{:gameid "\([^"]*\)"}.*/\1/p')
case "$form" in
  *MONGOCOUNT*) echo "MONGOCOUNT 3" ;;
  *HASREPLAY*)
    seated=0; for s in corp runner; do [[ "$(cat "$ST/gameid-$s")" == "$gid" ]] && seated=1; done
    if (( seated )) || [[ ! -f "$ST/appear-after" ]]; then echo "HASREPLAY false"; exit 0; fi
    n=$(( $(cat "$ST/asked") + 1 )); echo "$n" > "$ST/asked"
    (( n > $(cat "$ST/appear-after") )) && echo "HASREPLAY true" || echo "HASREPLAY false" ;;
  *WROTEBYTES*)
    out=$(printf '%s' "$form" | sed -n 's/.*(spit "\([^"]*\)".*/\1/p')
    echo '{"history":[1,2]}' > "$out"; echo "WROTEBYTES 18" ;;
esac
STUB
    printf '#!/usr/bin/env bash\nexit 0\n' > "$T/bin/sleep"
    # The clock: every `date +%%s` is one second later than the last.
    cat > "$T/bin/date" <<STUB
#!/usr/bin/env bash
[[ "\$1" == "+%s" ]] || exec /bin/date "\$@"
n=\$(( \$(cat "$ST/clock") + 1 )); echo "\$n" > "$ST/clock"; echo "\$n"
STUB
    chmod +x "$T/dev/save-replay.sh" "$T/dev/send_command" "$T/dev/ai-lein-eval.sh" "$T/bin/sleep" "$T/bin/date"
}
run() { OUT=$(PATH="$T/bin:$PATH" "$@" "$T/dev/save-replay.sh" "$GID" 2>&1); CODE=$?; }
eq() { [[ "$1" == "$2" ]] || { MSG="expected '$2', got '$1'"; return 1; }; }
events() { tr '\n' ';' < "$ST/events.log"; }

# 1. Human Corp: only the Runner client is seated, and the human leaves late
#    (the replay is there on the 21st look, 20 s into a 30 s wait).
mk_tree humancorp
echo "$GID" > "$ST/gameid-runner"; echo 20 > "$ST/appear-after"
run env SAVE_REPLAY_FLUSH_SECS=30
check "human corp: exported" eq "$CODE" 0
check "human corp: file written" test -s "$T/dev/replays/$GID.json"
check "human corp: ONLY the client seated in this game left" eq "$(events)" "leave runner $GID;"
check "human corp: reports the save" bash -c '[[ "$1" == *"✅ Replay saved: "*"/dev/replays/'"$GID"'.json (18 bytes, 2 frames"* ]]' _ "$OUT"

#    The same late human against a 10 s wait: the wait is the bound.
mk_tree humancorpshort
echo "$GID" > "$ST/gameid-runner"; echo 20 > "$ST/appear-after"
run env SAVE_REPLAY_FLUSH_SECS=10
check "wait shorter than the human: fails" eq "$CODE" 1
check "wait shorter than the human: looked 10 times, not 21" eq "$(cat "$ST/asked")" 10

# 2. A human who never leaves: fails, no file, and says why. A zero wait is one look.
mk_tree neverleaves
echo "$GID" > "$ST/gameid-runner"; echo 1000000 > "$ST/appear-after"
run env SAVE_REPLAY_FLUSH_SECS=0
check "never leaves: fails" eq "$CODE" 1
check "never leaves: no file" bash -c "[[ ! -e '$T/dev/replays/$GID.json' ]]"
check "never leaves: zero wait is exactly one look after leaving" eq "$(cat "$ST/asked")" 1
check "never leaves: names the seated human" bash -c '[[ "$1" == *"No replay persisted for '"$GID"' after flush."*"A human still seated in the browser keeps the lobby open: click Leave Game,"* ]]' _ "$OUT"

# 3. Both AI clients seated (model vs model), default wait: both leave.
mk_tree bothseated
echo "$GID" > "$ST/gameid-corp"; echo "$GID" > "$ST/gameid-runner"; echo 0 > "$ST/appear-after"
run env
check "both seated: exported" eq "$CODE" 0
check "both seated: both left" eq "$(events)" "leave corp $GID;leave runner $GID;"

# 4. The other client holds a DIFFERENT live game: it is not told to leave.
mk_tree otherlobby
echo "$OTHER" > "$ST/gameid-corp"; echo "$GID" > "$ST/gameid-runner"; echo 0 > "$ST/appear-after"
run env
check "other lobby: exported" eq "$CODE" 0
check "other lobby: the client in the other game stays seated" eq "$(events)/$(cat "$ST/gameid-corp")" "leave runner $GID;/$OTHER"

# 5. Already persisted and nobody seated: exports without leaving anything.
mk_tree persisted
echo 0 > "$ST/appear-after"
run env
check "persisted: exported" eq "$CODE" 0
check "persisted: nothing left" eq "$(events)" ""

# 6. Nobody seated, nothing persisted. Default: refused at once, nobody leaves.
mk_tree nobody
echo 3 > "$ST/appear-after"
run env
check "nobody seated, default: refused" bash -c '[[ '"$CODE"' -eq 1 && "$1" == *"No persisted replay for '"$GID"', and the seats aren'"'"'t in it (corp: none, runner: none)."* ]]' _ "$OUT"
check "nobody seated, default: looked once, nobody left" eq "$(cat "$ST/asked")/$(events)" "1/"
#    With the wait set, the same state is looked for (the human leaves on the 4th look).
mk_tree nobodywait
echo 3 > "$ST/appear-after"
run env SAVE_REPLAY_FLUSH_SECS=08
check "nobody seated, wait set (08 = 8 s): exported" eq "$CODE" 0
check "nobody seated, wait set: nobody left" eq "$(events)" ""

# 7. A wait that is not a number is refused before anything is touched.
mk_tree badwait
echo "$GID" > "$ST/gameid-runner"
run env SAVE_REPLAY_FLUSH_SECS=soon
check "bad wait: refused" bash -c '[[ '"$CODE"' -eq 1 && "$1" == *"SAVE_REPLAY_FLUSH_SECS must be a whole number of seconds: soon"* ]]' _ "$OUT"
check "bad wait: nothing left" eq "$(events)" ""

if [[ $fails -gt 0 ]]; then echo "❌ save_replay_test: $fails failure(s)"; exit 1; fi
echo "✅ save_replay_test: all passed"
