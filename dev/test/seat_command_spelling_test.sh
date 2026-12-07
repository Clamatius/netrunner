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
# TWO needles, because round 1 showed one was not enough. The first draft looked
# only for `./send_command`, and 40 emitted strings in the dispatcher spelled the
# command with NO PATH AT ALL (`error "Usage: send_command $CLIENT_NAME
# card-text <card-name>"`), plus 2 in ai_basic_actions.clj and 1 in ai_core.clj.
# A seat copying one of those from the repo root gets the same exit 127 the
# first needle was written for — a reviewer reproduced it, and the mutation it
# ran (rewrite the one fixed hint to the pathless form) left the guard green
# while its header claimed "one spelling everywhere". A header that claims more
# than the check does is the failure this file exists to prevent.
#
# BOUND OF THE SECOND NEEDLE, stated rather than implied. It matches
# `send_command` with no leading `/` only when a SIDE ARGUMENT follows
# ($CLIENT_NAME, $side, runner, corp, <side>, <runner|corp>, corp|runner) —
# the invocation shape. That is deliberate: comments and prose name the tool
# ("dev/send_command writes its invocation log") and must not be forced to stop.
# What it therefore CANNOT see: a pathless hint whose next token is something
# else, e.g. `send_command --help`. No such string exists today (measured, and
# the count above is of every match of the needle, not a sample).
#
# SCOPE, also stated. This guards the dispatcher, the code that prints to seats,
# and the seat-facing documents:
#   - dev/send_command
#   - dev/src/clj/*.clj             (where most seat-facing hints are printed —
#                                    12 correct invocations live there today, so
#                                    the corpus is not vacuous)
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

echo "--- nor PATHLESS, which exits 127 the same way (#347 round 1) ---"
# The invocation shape: `send_command` with no leading `/` and a side argument
# next. The bound of this needle is in the header. grep -E, and the leading
# [^/] class rather than a lookbehind, because BSD grep has no PCRE: the
# alternative start-of-line branch keeps a match at column 1 visible.
PATHLESS='(^|[^/])send_command[[:space:]]+(\$\{?CLIENT_NAME\}?|\$side|runner|corp|<side>|<runner\|corp>|corp\|runner)'
for f in "${FILES[@]}"; do
    [[ -f "$f" ]] || continue
    rel="${f#$REPO/}"
    if hits=$(grep -nE "$PATHLESS" "$f"); then
        fail "pathless:$rel" "spells the command with no path, which exits 127 from the repo root where seats run:
$hits"
    else
        ok "pathless:$rel"
    fi
done

echo "--- the pathless needle itself is not blind (positive control) ---"
# A needle that matched nothing would make every assertion above vacuous. Feed
# it the exact string round 1 reproduced, and a prose mention it must NOT flag.
PROBE="$TMPDIR_PROBE/probe.txt"
printf '%s\n' 'error "Usage: send_command $CLIENT_NAME card-text <card-name>"' > "$PROBE"
if grep -qE "$PATHLESS" "$PROBE"; then
    ok "needle-sees-the-reproduced-string"
else
    fail "needle-sees-the-reproduced-string" "the needle does not match the string a reviewer reproduced exit 127 from"
fi
printf '%s\n' '# dev/send_command writes its invocation log before it dispatches' > "$PROBE"
printf '%s\n' './dev/send_command corp status' >> "$PROBE"
if grep -qE "$PATHLESS" "$PROBE"; then
    fail "needle-ignores-prose-and-correct-form" "the needle flags a prose mention or the CORRECT spelling: $(grep -nE "$PATHLESS" "$PROBE")"
else
    ok "needle-ignores-prose-and-correct-form"
fi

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
