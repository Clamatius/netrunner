#!/usr/bin/env bash
# save_replay_test.sh — dev/save-replay.sh against stubbed clients and a stubbed
# server REPL (#336). No live stack: the tree's send_command and
# ai-lein-eval.sh are stubs driven by state files, and `sleep` is a no-op.
#
# What it pins:
#   - the seated game is found on EITHER AI client (a game against a human
#     Corp seats only the Runner client);
#   - the wait for the server's write is SAVE_REPLAY_FLUSH_SECS, not a fixed
#     15 polls: a human who leaves late still gets the replay exported;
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

# mk_tree NAME -> T, ST. State files:
#   gameid-<side>   what that client answers for its gameid (nil = not seated)
#   appear-after    the replay exists once has-replay was asked this many times
#                   AFTER every seated client left (a human leaving late)
mk_tree() {
    T="$TMP/$1"; ST="$T/state"
    mkdir -p "$T/dev/replays" "$T/bin" "$ST"
    cp "$DEV/save-replay.sh" "$T/dev/save-replay.sh"
    echo nil > "$ST/gameid-corp"; echo nil > "$ST/gameid-runner"
    echo 0 > "$ST/asked"; : > "$ST/events.log"
    cat > "$T/dev/send_command" <<'STUB'
#!/usr/bin/env bash
ST="$(cd "$(dirname "$0")/.." && pwd)/state"
side="$1"; cmd="$2"
case "$cmd" in
  eval) echo "\"$(cat "$ST/gameid-$side")\"" ;;
  leave-game) echo "leave $side" >> "$ST/events.log"; echo nil > "$ST/gameid-$side" ;;
esac
exit 0
STUB
    cat > "$T/dev/ai-lein-eval.sh" <<'STUB'
#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"; ST="$D/../state"
form="$3"
case "$form" in
  *MONGOCOUNT*) echo "MONGOCOUNT 3" ;;
  *HASREPLAY*)
    seated=0; for s in corp runner; do [[ "$(cat "$ST/gameid-$s")" == nil ]] || seated=1; done
    if (( seated )) || [[ ! -f "$ST/appear-after" ]]; then echo "HASREPLAY false"; exit 0; fi
    n=$(( $(cat "$ST/asked") + 1 )); echo "$n" > "$ST/asked"
    (( n > $(cat "$ST/appear-after") )) && echo "HASREPLAY true" || echo "HASREPLAY false" ;;
  *WROTEBYTES*)
    out=$(printf '%s' "$form" | sed -n 's/.*(spit "\([^"]*\)".*/\1/p')
    echo '{"history":[1,2]}' > "$out"; echo "WROTEBYTES 18" ;;
esac
STUB
    printf '#!/usr/bin/env bash\nexit 0\n' > "$T/bin/sleep"
    chmod +x "$T/dev/save-replay.sh" "$T/dev/send_command" "$T/dev/ai-lein-eval.sh" "$T/bin/sleep"
}
run() { OUT=$(PATH="$T/bin:$PATH" "$@" "$T/dev/save-replay.sh" "$GID" 2>&1); CODE=$?; }
eq() { [[ "$1" == "$2" ]] || { MSG="expected '$2', got '$1'"; return 1; }; }

# 1. Human Corp: only the Runner client is seated. The human leaves late (the
#    replay appears on the 20th ask, past the old fixed 15).
mk_tree humancorp
echo "$GID" > "$ST/gameid-runner"; echo 20 > "$ST/appear-after"
run env SAVE_REPLAY_FLUSH_SECS=600
check "human corp: exported" eq "$CODE" 0
check "human corp: file written" test -s "$T/dev/replays/$GID.json"
check "human corp: the seated client left" grep -qx "leave runner" "$ST/events.log"
check "human corp: reports the save" bash -c '[[ "$1" == *"✅ Replay saved: "*"/dev/replays/'"$GID"'.json (18 bytes, 2 frames"* ]]' _ "$OUT"

# 2. The wait is bounded: a human who never leaves fails, and says why.
mk_tree neverleaves
echo "$GID" > "$ST/gameid-runner"
run env SAVE_REPLAY_FLUSH_SECS=1
check "never leaves: fails" eq "$CODE" 1
check "never leaves: no file" bash -c "[[ ! -e '$T/dev/replays/$GID.json' ]]"
check "never leaves: names the seated human" bash -c '[[ "$1" == *"No replay persisted for '"$GID"' after flush."*"A human still seated in the browser keeps the lobby open: click Leave Game,"* ]]' _ "$OUT"

# 3. Both AI clients seated (model vs model), default wait: unchanged path.
mk_tree bothseated
echo "$GID" > "$ST/gameid-corp"; echo "$GID" > "$ST/gameid-runner"; echo 0 > "$ST/appear-after"
run env
check "both seated: exported" eq "$CODE" 0
check "both seated: both left" bash -c "grep -qx 'leave corp' '$ST/events.log' && grep -qx 'leave runner' '$ST/events.log'"

# 4. Already persisted and nobody seated (the human left after the launcher
#    stopped): exports without leaving anything.
mk_tree persisted
echo 0 > "$ST/appear-after"
run env
check "persisted: exported" eq "$CODE" 0
check "persisted: nothing left" bash -c "[[ ! -s '$ST/events.log' ]]"

# 5. A wait that is not a number is refused before anything is touched.
mk_tree badwait
echo "$GID" > "$ST/gameid-runner"
run env SAVE_REPLAY_FLUSH_SECS=soon
check "bad wait: refused" bash -c '[[ '"$CODE"' -eq 1 && "$1" == *"SAVE_REPLAY_FLUSH_SECS must be a whole number of seconds: soon"* ]]' _ "$OUT"
check "bad wait: nothing left" bash -c "[[ ! -s '$ST/events.log' ]]"

if [[ $fails -gt 0 ]]; then echo "❌ save_replay_test: $fails failure(s)"; exit 1; fi
echo "✅ save_replay_test: all passed"
