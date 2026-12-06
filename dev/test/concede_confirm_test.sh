#!/usr/bin/env bash
# concede_confirm_test.sh — `concede` forfeits the game and must be asked for
# twice (#280 residue).
#
# Why this exists: `concede` was the ONE dispatcher arm with no help entry in
# any view, and it was held out on purpose. The hold is recorded at
# send_command_help_test.sh and named two reasons: the no-side form printed help
# and exited 0 (fixed by #279), and the arm is "an unconfirmed, irreversible
# game-ender". Documenting it without addressing the second reason would ship
# against half of the recorded reason, so the arm now requires --force.
#
# What the engine does with it, so the help entry's claims can be checked
# against source rather than belief (src/clj/game/core/winning.clj:67-72):
#
#     (system-msg state side "concedes")
#     (win state (if (= side :corp) :runner :corp) "Concede")
#
# The opponent is awarded the win with reason "Concede". There is no un-concede:
# the engine's only reversal is `clear-win`, reachable solely as the chat
# command `/clear-win` (commands.clj:508) and firing only when BOTH sides have
# sent it (winning.clj:78). So from one seat alone it cannot be taken back.
#
# NOTE what `system-msg` actually renders, because the help entry got this wrong
# first time round: it is (str username " " text ".") (say.clj:94-95), so the
# log line is "<username> concedes." — the USERNAME and a trailing period, not
# the side. AI_USERNAME defaults to "ai-$CLIENT_NAME"
# (dev/start-ai-client-repl.sh, its AI_USERNAME default), which is the only reason
# dev/orchestrator/extract-results.sh's grep for "corp concedes" matches.
#
# The gate must sit BEFORE ensure_connection, so a refusal sends nothing at all
# — not even the connection probe. The "nothing sent" assertions below are what
# pin that ordering: they count calls to the eval backend, and ensure_connection
# is itself a caller.

set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SEND_CMD="$SCRIPT_DIR/../send_command"

TMP="$(mktemp -d "${TMPDIR:-/tmp}/nr-concede-test.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
# send_command writes its invocation log and touches the per-side peer-liveness
# file BEFORE it dispatches, so a REFUSED command still leaves both. Redirect
# them at the temp dir rather than the real logs/: those heartbeat timestamps
# are what an un-babysat game reads to tell a thinking opponent from a dead
# process (same isolation as send_command_help_test.sh).
export HEARTBEAT_DIR="$TMP/heartbeats"
export SEND_COMMAND_LOG="$TMP/commands.log"

# A stub eval backend that records every call. "Nothing was sent" is asserted as
# "this file stayed empty", so the stub must record BEFORE answering.
# The form being sent does NOT arrive in argv: send_command writes it to a temp
# file and calls the backend as `--stdin <side> <port> < file` (execute() in send_command),
# so a stub that records only "$*" sees the word `--stdin` and never the concede.
# The first draft of this test did exactly that, and its positive control failed
# for that reason rather than for the behaviour. Read stdin when, and only when,
# `--stdin` was passed — reading unconditionally would block on the arms that
# pass the form in argv.
STUB="$TMP/stub-eval.sh"
cat > "$STUB" <<'EOF'
#!/usr/bin/env bash
line="ARGS: $*"
for a in "$@"; do
    if [ "$a" = "--stdin" ]; then line="$line
STDIN: $(cat)"; break; fi
done
echo "$line" >> "$STUB_CALLS"
echo '"ok"'
EOF
chmod +x "$STUB"
export STUB_CALLS="$TMP/calls"

fails=0
ok()   { echo "ok   [$1]"; }
fail() { echo "FAIL [$1]: $2"; fails=$((fails+1)); }

run() {  # args...
    : > "$STUB_CALLS"
    OUT=$(AI_EVAL="$STUB" NR_NO_AUTO_PROMPT=1 "$SEND_CMD" "$@" 2>&1) && CODE=0 || CODE=$?
    CALLS=$(cat "$STUB_CALLS")
}

echo "--- refused without --force, and NOTHING is sent ---"
# Both sides: the gate is in the shared arm, but a per-side copy would pass a
# one-side test.
for side in corp runner; do
    run "$side" concede
    if [[ "$CODE" -eq 0 ]]; then
        fail "no-flag:$side" "exited 0 — an unconfirmed concede was accepted. Output: $OUT"
    elif [[ -n "$CALLS" ]]; then
        fail "no-flag:$side" "refused but still called the eval backend: '$CALLS'"
    elif [[ "$OUT" != *"--force"* ]]; then
        fail "no-flag:$side" "the refusal does not name the flag that would work. Output: $OUT"
    else
        ok "no-flag:$side"
    fi
done

# The refusal has to say the game was NOT forfeited. "Error: concede" alone
# reads, to a seat scraping output, as though the concede failed midway.
run corp concede
if [[ "$OUT" != *"Nothing was sent"* ]]; then
    fail "no-flag-says-nothing-sent" "the refusal does not state that nothing was sent. Output: $OUT"
else
    ok "no-flag-says-nothing-sent"
fi

# The retry it suggests has to run from where the caller ran this one. Seats
# run `./dev/send_command <side> ...` from the repo root (dev/seats/
# template-*.md); the script's own usage header runs `./send_command` from
# dev/. A fixed spelling is wrong in one of them (queue review 2026-12-06: r1
# F13 found ./send_command failing from the root, r2 F3 found ./dev/send_command
# failing from dev/), so the hint echoes the path it was invoked by. Both sides,
# because a hint that names the wrong SIDE concedes the other seat (r2 F9).
REPO_ROOT="$(cd "$(dirname "$SEND_CMD")/.." && pwd)"
run_from() {  # dir invocation side
    : > "$STUB_CALLS"
    OUT=$(cd "$1" && AI_EVAL="$STUB" NR_NO_AUTO_PROMPT=1 "$2" "$3" concede 2>&1) && CODE=0 || CODE=$?
}
for side in corp runner; do
    run_from "$REPO_ROOT" ./dev/send_command "$side"
    if [[ "$OUT" != *"./dev/send_command $side concede --force"* ]]; then
        fail "retry-from-repo-root:$side" "expected './dev/send_command $side concede --force'. Output: $OUT"
    else
        ok "retry-from-repo-root:$side"
    fi
    run_from "$REPO_ROOT/dev" ./send_command "$side"
    if [[ "$OUT" != *"./send_command $side concede --force"* || "$OUT" == *"./dev/send_command"* ]]; then
        fail "retry-from-dev:$side" "expected './send_command $side concede --force'. Output: $OUT"
    else
        ok "retry-from-dev:$side"
    fi
done

echo "--- a near-miss flag is refused, not read as --force ---"
# A typo must not fall through to "no flag given" silently either; it must be
# refused with nothing sent. The danger shape is the opposite: an arm that
# ignores unknown arguments and concedes anyway.
for bad in --forse --FORCE -force force --force=true; do
    run corp concede "$bad"
    if [[ "$CODE" -eq 0 ]]; then
        fail "near-miss:$bad" "exited 0 — '$bad' was accepted as confirmation. Output: $OUT"
    elif [[ -n "$CALLS" ]]; then
        fail "near-miss:$bad" "'$bad' reached the eval backend: '$CALLS'"
    else
        ok "near-miss:$bad"
    fi
done

echo "--- an extra argument after --force is refused ---"
# `concede --force --force`, or a stray word, means the caller is not sending
# what they think they are. Refuse rather than guess.
run corp concede --force extra
if [[ "$CODE" -eq 0 ]]; then
    fail "extra-arg" "exited 0 with an unknown trailing argument. Output: $OUT"
elif [[ -n "$CALLS" ]]; then
    fail "extra-arg" "reached the eval backend: '$CALLS'"
else
    ok "extra-arg"
fi

echo "--- the refusal does not expand caller-supplied escapes ---"
# error() is `echo -e`, so interpolating the caller's argv into the message turns
# a backslash escape in that argv into real control bytes. The first draft of the
# extra-argument refusal echoed `$*` and did exactly that (od -c showed a live
# ESC). #282 is the same class for display commands. The refusal now reports a
# COUNT, not the text; assert that no ESC reaches the output, and that the
# argument's own text is not echoed either.
# NOTE a bare "contains ESC" check is WRONG here and was tried first: error()
# wraps its own message in $RED/$NC, so the output always holds control bytes of
# its own. The discriminator has to be the CALLER's payload — its literal text
# and the specific sequence it smuggled — not the presence of an escape.
run corp concede --force "$(printf 'A\033[31mPAYLOAD')"
if [[ "$CODE" -eq 0 ]]; then
    fail "escape-arg" "exited 0 — the extra argument was accepted"
elif [[ "$OUT" == *PAYLOAD* ]]; then
    fail "escape-arg" "the caller's argv was echoed back into the refusal: $OUT"
elif [[ "$OUT" == *'[31m'* ]]; then
    fail "escape-arg" "the caller's escape sequence reached the output"
else
    ok "escape-arg"
fi

echo "--- WITH --force it still concedes (differential control) ---"
# Without this, every assertion above is satisfied by an arm that refuses
# unconditionally — which would be a worse bug than the one being fixed, and
# invisible to a test that only ever checks refusals.
run corp concede --force
if [[ "$CODE" -ne 0 ]]; then
    fail "force-sends" "exit $CODE — --force did not get through. Output: $OUT"
elif [[ -z "$CALLS" ]]; then
    fail "force-sends" "--force sent nothing to the eval backend"
elif [[ "$CALLS" != *'concede'* ]]; then
    fail "force-sends" "the eval call does not mention concede: '$CALLS'"
else
    ok "force-sends"
fi

echo "--- the sideless form is still refused (#279), flag or no flag ---"
# --force must not become a way to skip naming the side: `send_command concede
# --force` would then forfeit whichever game the default port holds.
for args in "concede" "concede --force"; do
    # shellcheck disable=SC2086
    run $args
    if [[ "$CODE" -eq 0 ]]; then
        fail "sideless:$args" "exited 0. Output: $OUT"
    elif [[ "$OUT" != *"no side given: 'concede' is not runner or corp"* ]]; then
        fail "sideless:$args" "not refused as a missing side. Output: $OUT"
    elif [[ -n "$CALLS" ]]; then
        fail "sideless:$args" "reached the eval backend: '$CALLS'"
    else
        ok "sideless:$args"
    fi
done

echo
if [[ "$fails" -gt 0 ]]; then
    echo "❌ concede confirmation: $fails assertion(s) failed"
    exit 1
fi
echo "✅ concede confirmation: all assertions passed"
