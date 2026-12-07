#!/usr/bin/env bash
# seat_command_spelling_test.sh — one spelling for the command seats run (#347).
#
# Seats are told, by every seat brief in dev/seats/, to run
# `./dev/send_command <side> ...` from the REPO ROOT. From there the bare
# `./send_command` does not exist, so a seat that copies a hint spelling it that
# way gets exit 127 and no game action. On 2026-12-06 dev/send_command spelled
# 25 of its EMITTED strings that way (and 4 of its comments) against 7 correct
# ones, and dev/instructions/player_instructions.md — the packet every model
# seat is handed, assembled by dev/instructions/package.py — contradicted itself:
# one `./dev/send_command` at its top and seven bare ones below.
#
# Same class as #323: no seat-facing text may advise a command the seat cannot
# run. #280's lesson is the narrower one and does not apply here — a hint that
# says "redo what you typed" must not reconstruct a path at all, but a hint or
# an example that names a DIFFERENT command has to spell something, and there is
# exactly one spelling that works from where seats are.
#
# No exception for comments. The header comments in dev/send_command describe
# usage from inside dev/, which is true but is not where any seat or any brief
# stands, and keeping an exception means the check has to tell a comment from a
# string — which it cannot do for an inline `#` inside a quoted string. One
# spelling everywhere needs no parsing, so the check is a flat scan.
#
# TWO rules, because one needle was not enough and the second needle I wrote
# first was the wrong mechanism.
#
# The first draft looked only for `./send_command`, and 40 emitted strings in the
# dispatcher spelled the command with NO PATH AT ALL (`error "Usage:
# send_command $CLIENT_NAME card-text <card-name>"`), plus 2 in
# ai_basic_actions.clj and 1 in ai_core.clj. A seat copying one of those from the
# repo root gets the same exit 127 the first rule was written for.
#
# My second draft answered that with a needle carrying a hand-maintained list of
# side arguments ($CLIENT_NAME, runner, corp, <side> …). It missed FIVE live
# strings on day one — `send_command $1 prompt` twice, `send_command $OPPONENT
# status`, and `send_command help` in two playbooks — while its header claimed,
# "measured", that no such string existed. A detector with a list is the wrong
# shape for this, so the list is gone.
#
# Rule 2 is now a rule with nothing to maintain, scoped to the dispatcher: strip
# dev/send_command's full-line comments, then forbid the token `send_command`
# anywhere in what is left unless a `/` precedes it. Four occurrences existed
# before this change (three hints and one line of emitted prose) and all four are
# repaired; nothing in the dispatcher needs the bare token, so the rule needs no
# exception.
#
# THREE BOUNDS, stated rather than implied, because the header that claimed more
# than it checked is the failure this file exists to prevent:
#   1. "Bare" means NOT PRECEDED BY `/`. `$SCRIPT_DIR/send_command` is a live
#      non-comment token and is correct; `dev/send_command` in prose is correct
#      too.
#   2. Stripping full-line `#` comments also strips `#`-leading lines INSIDE the
#      three help heredocs (send_command:505, :574, :860), which ARE emitted. No
#      bare token lives there today, and this rule cannot see one if it appears.
#   3. Rule 2 does not extend to dev/src/clj. A token rule cannot go there: 20 of
#      its `send_command` mentions are prose in comments and docstrings naming
#      the tool, and forcing those to change is churn in files this defect does
#      not touch. The three pathless hints a round-1 seat found there are instead
#      pinned ONE BY ONE below, which covers the known strings and does not
#      pretend to cover unknown ones.

# SCOPE, also stated. This guards the dispatcher, the code that prints to seats,
# and the seat-facing documents:
#   - dev/send_command
#   - dev/src/clj/*.clj             (where most seat-facing hints are printed —
#                                    rule 1 only; see bound 3 above)
#   - dev/instructions/**.md, *.txt  (the packet package.py assembles, README
#                                    included — round 1 caught the *.md-only glob)
#   - dev/seats/*.md                (the seat briefs)
#   - dev/netrunner-eval/runner-playbook.md  (the eval harness's copy)
# It deliberately does NOT scan:
#   - dev/test/*.sh — harness comments, read by developers in dev/test/, and 16
#     of them carry the bare form today.
#   - dev/netrunner-eval/model_answers/ — recorded model output. That is
#     evidence of what a seat said; rewriting it would falsify the record.

set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"   # dev/
REPO="$(cd "$ROOT/.." && pwd)"

fails=0
ok()   { echo "ok   [$1]"; }
fail() { echo "FAIL [$1]: $2"; fails=$((fails+1)); }

TMPDIR_PROBE="$(mktemp -d "${TMPDIR:-/tmp}/nr-spelling-test.XXXXXX")"
trap 'rm -rf "$TMPDIR_PROBE"' EXIT

# The corpus, as explicit paths. A glob that matched nothing would make every
# assertion below vacuously true, so each file is checked to exist and the
# total is asserted non-zero.
FILES=("$ROOT/send_command" "$ROOT/netrunner-eval/runner-playbook.md")
while IFS= read -r f; do FILES+=("$f"); done < <(find "$ROOT/instructions" -name '*.md' -o -name '*.txt' | sort)
while IFS= read -r f; do FILES+=("$f"); done < <(find "$ROOT/seats" -name '*.md' | sort)
while IFS= read -r f; do FILES+=("$f"); done < <(find "$ROOT/src/clj" -name '*.clj' | sort)

echo "--- the corpus exists (a missing file must not read as a clean one) ---"
missing=0
for f in "${FILES[@]}"; do
    [[ -f "$f" ]] || { fail "corpus-exists" "not a file: $f"; missing=1; }
done
if [[ "${#FILES[@]}" -lt 10 ]]; then
    fail "corpus-size" "only ${#FILES[@]} files in the corpus — the find globs are broken, not the tree empty"
elif [[ "$missing" -eq 0 ]]; then
    ok "corpus-exists (${#FILES[@]} files)"
fi

echo "--- no seat-facing text spells the command ./send_command (#347) ---"
# `\./send_command` cannot match inside `./dev/send_command`: there the byte
# before /send_command is `v`, not a dot. So the two spellings are disjoint and
# this needle finds only the broken one.
for f in "${FILES[@]}"; do
    [[ -f "$f" ]] || continue
    rel="${f#$REPO/}"
    if hits=$(grep -n '\./send_command' "$f"); then
        fail "spelling:$rel" "spells the command as ./send_command, which exits 127 from the repo root where seats run:
$hits"
    else
        ok "spelling:$rel"
    fi
done

echo "--- no bare send_command token in the dispatcher or the packet (#347 r1/r2/r4) ---"
# No list to maintain: strip full-line comments, then any `send_command` token
# not preceded by `/` is a failure. `[^_[:alnum:]]` after the token keeps
# send_command_help_test.sh and friends out of it.
#
# The PACKET is in this rule as of round 4. It was left to the ./send_command
# needle, which cannot see a pathless form, and a seat showed that restoring one
# `send_command runner status` in it passes the whole file — in the one document
# every model seat is handed. Its single prose mention of the tool by name now
# reads `dev/send_command`, so the strict rule applies there with no exception.
# (The other documents keep the one needle: see bound 3.)
# `#` starts a comment in the dispatcher and a HEADING in markdown. Stripping
# `#` lines from the packet hid a bare command in a visible `### Recovery:`
# heading — I drove the advisor's case and the guard stayed green (0 failures).
# So the strip applies to the shell file only, and the packet is scanned whole;
# its single prose mention of the tool reads `dev/send_command`, so it needs no
# comment concept at all.
for rel in send_command instructions/player_instructions.md; do
    if [[ "$rel" == send_command ]]; then
        STRIPPED=$(sed 's/^[[:space:]]*#.*$//' "$ROOT/$rel")
    else
        STRIPPED=$(cat "$ROOT/$rel")
    fi
    BARE=$(printf '%s\n' "$STRIPPED" \
        | grep -nE '(^|[^/_[:alnum:]])send_command([^_[:alnum:]]|$)' || true)
    if [[ -n "$BARE" ]]; then
        fail "bare-token:$rel" "names the command with no path outside a comment, which exits 127 from the repo root where seats run (line numbers are of the comment-stripped text):
$BARE"
    else
        ok "bare-token:$rel"
    fi
done

echo "--- rule 2 is not blind (positive control, both directions) ---"
# A rule that matched nothing would make the assertion above vacuous. Feed it
# the exact strings round 1 and round 2 reproduced exit 127 from, and the forms
# it must NOT flag.
probe_rule2 () {  # text -> exit 0 if flagged
    printf '%s\n' "$1" | sed 's/^[[:space:]]*#.*$//' \
        | grep -qE '(^|[^/_[:alnum:]])send_command([^_[:alnum:]]|$)'
}
for bad in 'error "Usage: send_command $CLIENT_NAME card-text <card-name>"' \
           'error "... Check: send_command $1 prompt"' \
           'error "... Check: send_command $OPPONENT status"' \
           'echo "see send_command help"'; do
    if probe_rule2 "$bad"; then ok "rule2-flags:${bad:0:34}"
    else fail "rule2-flags:${bad:0:34}" "rule 2 does not flag a string a seat cannot run: $bad"; fi
done
for good in '# send_command writes its invocation log before it dispatches' \
            'SELF="$SCRIPT_DIR/send_command"' \
            'echo "  ./dev/send_command corp status"' \
            '# census in send_command_help_test.sh requires every arm'; do
    if probe_rule2 "$good"; then
        fail "rule2-ignores:${good:0:34}" "rule 2 flags a correct or non-invocation line: $good"
    else ok "rule2-ignores:${good:0:34}"; fi
done

echo "--- every PATHLESS string a review seat found stays repaired (bound 3) ---"
# Pinned one by one, because rule 2 cannot be extended outside the dispatcher: a
# token rule cannot run over dev/src/clj (20 prose mentions) or over markdown
# (where the tool's name appears in backticks as often as an invocation does).
# These are the exact strings rounds 1 and 2 found spelled with no path. A
# pin that no longer matches is a prompt to re-pin, not to delete: the string
# moving is how the next regression would hide.
#
# EMITTED strings only. One round-3 pin matched a source COMMENT, so rewording a
# comment failed this guard and the failure told the maintainer to put the
# comment back — a guard over seat-facing text must pin seat-facing text (seat
# finding, round 4).
#
# The last two pins are a different shape: hints that print an ARGUMENT with no
# command at all (`fix-credits +5`, `run "R&D"`). No token rule can see those —
# there is nothing to match — so they are pinned by the repaired text. A seat
# reproduced both: copied from the repo root they look for a program called
# `fix-credits` and exit 127.
while IFS='|' read -r file needle; do
    if grep -q -- "$needle" "$ROOT/$file"; then
        ok "pathless-pin:$file"
    else
        fail "pathless-pin:$file" "the repaired string is gone or changed shape; if it moved, re-pin it here rather than dropping it: $needle"
    fi
done <<'PINS'
src/clj/ai_basic_actions.clj|Example: ./dev/send_command <side> end-turn --force
src/clj/ai_core.clj|Usage: ./dev/send_command <side> resync <game-id>
instructions/extras/runner-playbook.md|commands (see `./dev/send_command help`)
netrunner-eval/runner-playbook.md|commands (see `./dev/send_command help`)
send_command|<amount>: 10 sets credits to 10; +5 adds 5; -3 subtracts 3
send_command|run \\"R&D\\""
PINS

echo "--- the correct spelling is actually PRESENT (not just the wrong one absent) ---"
# Without this, deleting every example would satisfy the check above. The two
# documents that must carry runnable invocations are the dispatcher's help and
# the packet's command interface.
for rel in send_command instructions/player_instructions.md; do
    n=$(grep -c '\./dev/send_command' "$ROOT/$rel" || true)
    if [[ "$n" -lt 5 ]]; then
        fail "present:$rel" "only $n occurrences of ./dev/send_command — the examples were removed rather than corrected"
    else
        ok "present:$rel ($n)"
    fi
done

echo
if [[ "$fails" -gt 0 ]]; then
    echo "❌ seat command spelling: $fails assertion(s) failed"
    exit 1
fi
echo "✅ seat command spelling: all assertions passed"
