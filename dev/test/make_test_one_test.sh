#!/bin/bash
# `make test-one T=<ns>/<test>` — the one-test rerun that cannot go green empty (#316).
#
# THE BUG. When a dev/test test fails, lein's reporter prints a rerun hint:
#
#     lein test :only ai-basic-actions-test/test-end-turn-waits-for-the-engine-before-describing-the-board
#
# That printed command runs 0 tests and exits 0, for every namespace under
# dev/test. `lein test :only ns/var` passes ns/var to the :only SELECTOR, not as
# a namespace; with no namespace named, lein scans :test-paths, which is
# ["test/clj" "test/cljs" "test/cljc"] (project.clj:9). dev/test is in the :dev
# profile's :source-paths (project.clj:96-98) and in no :test-path, so the scan
# never finds the namespace, the selector matches nothing, and lein reports
# `lein test user` / `Ran 0 tests` / exit 0. Copying lein's own hint to confirm
# a fix "confirms" anything. Same family as #275 and the `make test`
# registration hole next door in test_registration_test.sh: a silent zero
# behind a green exit.
#
# THREE EMPTY GREENS, NOT ONE. Supplying the namespace fixes the hint and
# nothing else. Each of these ran 0 real assertions and exited 0, and each is
# pinned below:
#   - a misspelled test name            -> Ran 0 tests                (case 3)
#   - assertions that never execute     -> Ran 1 tests / 0 assertions (case 4)
#   - a zero summary after a positive one, which a count of matches
#     anywhere in the log accepts                                     (case 5)
# The first was measured by hand on #316; the second and third were found by
# the r1 review panel, the second with a working repro against real lein.
#
# WHY A STUB LEIN. These cases test OUR recipe — the argv it builds, the
# summary line it believes, the exit code it derives — not lein's selector. A
# stub makes that deterministic and sub-second with no JVM, the same reason
# check_ai_worktree_test.sh stubs lein.
#
# WHAT IS NOT CHECKED, and why there is no real-lein case here.
#   1. That the real lein, given ns-first, runs the named test. That is lein's
#      behaviour, measured by hand on #316 (1 test / 1 assertion) and again
#      end-to-end through this target.
#   2. That lein still PRINTS `Ran N tests containing M assertions`. An earlier
#      version of this file pinned that wording by shelling out to the real
#      lein. It was removed: it cost 10.0s of the file's 10.4s, it dragged a JVM
#      and a compiling ai-core into the shell gate (cf. #265), it reported any
#      JVM or compile failure under the label "stub contract ... wording", and
#      with no lein on PATH it counted its own skip as a pass. The wording is
#      left unpinned deliberately, because the failure direction is safe: if
#      lein stops printing that line, the recipe finds no summary and refuses
#      EVERY run loudly, rather than passing one silently.

set -u
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
PASS=0; FAIL=0

ok()   { echo "ok   [$1]"; PASS=$((PASS+1)); }
nope() { echo "NOT OK [$1]"; [ -n "${2:-}" ] && echo "$2" | sed 's/^/       /'; FAIL=$((FAIL+1)); }
die()  { echo "FIXTURE BROKEN: $1" >&2; exit 2; }

TMP="$(mktemp -d)" || die "mktemp failed"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin" || die "mkdir bin failed"

# A lein that records the argv it was handed and replays a caller-chosen summary
# (which may be empty, or several lines) and exit code.
#
# It records "$@" with a | after each argument, NOT "$*". "$*" joins arguments
# with spaces, which made case 8's "ONE verbatim argument" assertion unable to
# see what it claimed: r2 showed a mutant recipe with the quotes removed around
# $T word-splitting the payload into six arguments while rc, output and the
# recorded argv all stayed byte-identical and the guard stayed green.
#
# Known limit of the delimiter (advisor NIT, left as a limit rather than fixed):
# `|` is ambiguous, because one argument `ns/a|b` records identically to the two
# arguments `ns/a` and `b`. No argument in any case below contains a `|`, so the
# boundary assertions are sound as written; a case that needs a `|` in a test
# name has to change this encoding first.
cat > "$TMP/bin/lein" <<'STUB' || die "writing stub lein failed"
#!/bin/bash
printf '%s|' "$@" > "$NR316_ARGV"
[ -n "${NR316_SUMMARY:-}" ] && printf '%s\n' "$NR316_SUMMARY"
exit "${NR316_RC:-0}"
STUB
chmod +x "$TMP/bin/lein" || die "chmod stub lein failed"

# run_target <summary> <lein-rc> <make-args...> -> sets OUT, RC, ARGV
#
# T is cleared from BOTH routes it can arrive by, because make takes a T from
# either and the "missing T" cases would then go red from the caller's state
# rather than from the code. `env -u T` alone was not enough: r2 showed that
# `make test-shell T=zz/yy` hands this script a T inside MAKEFLAGS, and both
# missing-T cases went red with lein seeing `test zz :only zz/yy`.
run_target() {
  local summary="$1" rc="$2"; shift 2
  : > "$TMP/argv"
  OUT="$(cd "$REPO_ROOT" && env -u T -u MAKEFLAGS -u MAKEOVERRIDES PATH="$TMP/bin:$PATH" \
           NR316_ARGV="$TMP/argv" NR316_SUMMARY="$summary" NR316_RC="$rc" \
           make "$@" 2>&1)"
  RC=$?
  ARGV="$(cat "$TMP/argv" 2>/dev/null || true)"
}

# refuses_for_our_reason <case> <needle> — a failure case passes only if the
# recipe REFUSED, and said so. `rc != 0` alone is satisfied by make not knowing
# the target at all ("No rule to make target"), which is how four of these cases
# passed vacuously on the first red run. The needle must also be text only the
# RECIPE emits: r1's F1 showed `0 tests` was satisfied by the stub's own summary
# line, which the recipe cats back, so case 3 was still vacuous one layer down.
refuses_for_our_reason() {
  local case="$1" needle="$2"
  if [ "$RC" -eq 0 ]; then
    nope "$case" "expected a non-zero exit, got rc=0
$OUT"; return
  fi
  case "$OUT" in
    *"No rule to make target"*)
      nope "$case" "rc=$RC came from make not knowing the target, not from the guard:
$OUT"; return ;;
  esac
  case "$OUT" in
    *"$needle"*) ok "$case" ;;
    *) nope "$case" "exited $RC but never said '$needle':
$OUT" ;;
  esac
}

# --- case 1: the argv puts the NAMESPACE FIRST (the #316 fix itself) ---------
run_target "Ran 1 tests containing 3 assertions." 0 test-one T=ai-basic-actions-test/test-end-turn-waits-for-the-engine-before-describing-the-board
expected="test|ai-basic-actions-test|:only|ai-basic-actions-test/test-end-turn-waits-for-the-engine-before-describing-the-board|"
if [ "$ARGV" = "$expected" ]; then
  ok "argv names the namespace before :only"
else
  nope "argv names the namespace before :only" \
       "expected: $expected
got:      $ARGV"
fi
[ "$RC" -eq 0 ] && ok "a non-empty run exits 0" \
  || nope "a non-empty run exits 0" "rc=$RC
$OUT"

# --- case 2: a real test failure is propagated, and points back here ---------
run_target "Ran 1 tests containing 3 assertions." 1 test-one T=ai-basic-actions-test/whatever
if [ "$RC" -ne 0 ] && [ "${OUT#*No rule to make target}" = "$OUT" ]; then
  ok "lein's own failure exit survives the wrapper"
else
  nope "lein's own failure exit survives the wrapper" "rc=$RC
$OUT"
fi
# r1 F4: on a genuine failure the recipe used to end with lein's bad hint as its
# last word. It must point back at itself instead. It used to REPRINT T as a
# single-quoted command (r2 I5: unquoted, a `?` name dies in zsh before make
# runs), and that reprint was wrong for an apostrophe in a name and for an
# inherited T holding a `$` (queue review 2026-12-06, r3 F2/F8). It now names
# no T at all: the caller's own command is the working one.
case "$OUT" in
  *"Rerun it with the same make test-one command."*)
    case "$OUT" in
      *"T="*|*"ai-basic-actions-test/whatever"*) nope "a failing test is pointed back at make test-one, T not reprinted" "the hint reprints T again: $OUT" ;;
      *) ok "a failing test is pointed back at make test-one, T not reprinted" ;;
    esac ;;
  *) nope "a failing test is pointed back at make test-one, T not reprinted" "$OUT" ;;
esac
# r2 I4: this branch fires on EVERY non-zero exit, including lein missing from
# PATH (127) and a crash before any test ran, so it may not claim a test failed.
# An absence assertion, because the true wording is a superset of the false one
# and a positive check cannot see the extra claim.
case "$OUT" in
  *"that test FAILED"*|*"test failed"*)
    nope "the non-zero branch claims no more than the exit code" \
         "it asserts a test failed, which it cannot know:
$OUT" ;;
  *) ok "the non-zero branch claims no more than the exit code" ;;
esac

# --- case 3: THE POINT — 'Ran 0 tests' with lein exit 0 must go RED ----------
run_target "Ran 0 tests containing 0 assertions." 0 test-one T=ai-basic-actions-test/test-nonexistent-typo
refuses_for_our_reason "an EMPTY run fails even though lein exited 0" "Nothing was verified"

# --- case 4: a test that ran but asserted NOTHING (r1 F6, reproduced) --------
run_target "Ran 1 tests containing 0 assertions." 0 test-one T=ai-basic-actions-test/test-asserts-nothing
refuses_for_our_reason "0 assertions fails even though 1 test ran" "Nothing was verified"

# --- case 5: the FINAL summary decides, not any summary (r1 F2) --------------
# A count of matches anywhere in the log accepts a zero summary that follows a
# positive one.
run_target "Ran 2 tests containing 7 assertions.
some later noise
Ran 0 tests containing 0 assertions." 0 test-one T=ai-basic-actions-test/test-two-summaries
refuses_for_our_reason "a trailing zero summary is not rescued by an earlier positive one" \
  "Nothing was verified"

# --- case 6: no summary line at all is also empty, not success ---------------
run_target "" 0 test-one T=ai-basic-actions-test/test-whatever
refuses_for_our_reason "no summary line at all is treated as empty" "no summary line at all"

# --- case 7: misuse is loud ---------------------------------------------------
run_target "Ran 1 tests containing 1 assertions." 0 test-one
refuses_for_our_reason "a missing T is refused" "usage:"
[ -z "$ARGV" ] && ok "a missing T never reaches lein" \
  || nope "a missing T never reaches lein" "lein saw: $ARGV"

run_target "Ran 1 tests containing 1 assertions." 0 test-one T=ai-basic-actions-test
refuses_for_our_reason "a T with no /test-name is refused" "usage:"
[ -z "$ARGV" ] && ok "a bare-namespace T never reaches lein" \
  || nope "a bare-namespace T never reaches lein" "lein saw: $ARGV"

# --- case 7b: T must be ONE Clojure symbol (queue review 2026-12-06) ---------
# lein reads the :only selector and keeps its first form, so before the gate
# 'ns/a typo' (r1 F1) and 'ns/a,ns/b' (r2 F7/F8, measured through real lein)
# ran ns/a and went GREEN for a selector nobody named. The stub reports success
# here, so a refusal can only be the gate. One case per reader terminator, so
# shrinking the refused set is seen.
for bad in ' ' "$(printf '\t')" "$(printf '\034')" "$(printf '\037')" "$(printf '\302\240')" "$(printf '\343\200\200')" ',' ';' '(' ')' '[' ']' '{' '}' '"' '`' '~' '^' '@' '\'; do
  run_target "Ran 1 tests containing 1 assertions." 0 test-one "T=ai-basic-actions-test/test-x${bad}typo"
  refuses_for_our_reason "a T containing $(printf '%q' "$bad") is refused" "a single Clojure symbol"
  [ -z "$ARGV" ] && ok "a T containing $(printf '%q' "$bad") never reaches lein" \
    || nope "a T containing $(printf '%q' "$bad") never reaches lein" "lein saw: $ARGV"
done
# ...and the gate refuses nothing a symbol may contain.
for good in "'" '#' '?' '!' '*' '+' '>' '&' '<' '=' '.' ':' '-' '_'; do
  run_target "Ran 1 tests containing 1 assertions." 0 test-one "T=ai-x-test/a${good}b"
  if [ "$RC" -eq 0 ] && [ "$ARGV" = "test|ai-x-test|:only|ai-x-test/a${good}b|" ]; then
    ok "a symbol character $(printf '%q' "$good") is NOT refused"
  else
    nope "a symbol character $(printf '%q' "$good") is NOT refused" "rc=$RC argv=$ARGV
$OUT"
  fi
done

# --- case 8: a T that passes the gate reaches lein as one, unexpanded word -
# Author finding, r1 I9. Against the first draft, which pasted $(T) into the
# recipe text, the payload below RAN — out of the recipe's own "got: ..." error
# message. The recipe now reads "$T" and the value survives as one shell word.
#
# SCOPE, narrowed after r2: this says nothing about a T containing `$`. make
# expands its own syntax in a command-line variable before the recipe ever runs,
# so `T=ns/a$(shell CMD)` runs CMD and `T=ns/a$b-test` silently becomes
# `ns/a-test`. That is make's semantics, there is no guard that precedes it, and
# it is a stated limit in the Makefile rather than something this file pretends
# to cover. The payload here deliberately contains no `$`.
# What is left to guard, now that the symbol gate (case 7b) runs first: a T
# that passes it has no whitespace, so it cannot word-split, and no " ` \ ( {,
# so it cannot close a double-quoted string or open a command substitution in
# the recipe. (The earlier payload here carried a space and a quote; once the
# gate existed it stopped there and nothing reached the sites past it, r2 F1/F5.)
# The one hazard left is PATHNAME expansion: `?` and `*` are legal in symbols,
# so an unquoted "$T" at the lein call globs against the recipe's cwd. Pin it by
# running make from a scratch cwd holding two files the glob would match.
GLOBCWD="$TMP/globcwd"
# The glob sits on BOTH sides of the slash: the namespace word lein gets is cut
# from T, so an unquoted "$ns" globs too (r3 F3).
mkdir -p "$GLOBCWD/ai-x-tesA" "$GLOBCWD/ai-x-tesB" \
  && touch "$GLOBCWD/ai-x-tesA/a1" "$GLOBCWD/ai-x-tesA/a2" "$GLOBCWD/ai-x-tesB/a1" \
  || die "could not build the glob fixture"
: > "$TMP/argv"
OUT="$(cd "$GLOBCWD" && env -u T -u MAKEFLAGS -u MAKEOVERRIDES PATH="$TMP/bin:$PATH" \
         NR316_ARGV="$TMP/argv" NR316_SUMMARY="Ran 1 tests containing 1 assertions." NR316_RC=0 \
         make -f "$REPO_ROOT/Makefile" test-one 'T=ai-x-tes?/a?' 2>&1)"
RC=$?
ARGV="$(cat "$TMP/argv" 2>/dev/null || true)"
if [ "$RC" -eq 0 ] && [ "$ARGV" = "test|ai-x-tes?|:only|ai-x-tes?/a?|" ]; then
  ok "a glob-bearing T reaches lein as ONE argument, unexpanded"
else
  nope "a glob-bearing T reaches lein as ONE argument, unexpanded" \
       "rc=$RC; expected argv test|ai-x-tes?|:only|ai-x-tes?/a?| (ai-x-tesA/a1, a2 and ai-x-tesB/a1 exist in the cwd)
got: $ARGV
$OUT"
fi

run_target "Ran 1 tests containing 1 assertions." 0 test-one 'T=ai-x-test/can-score?-test'
if [ "$RC" -eq 0 ] && [ "$ARGV" = "test|ai-x-test|:only|ai-x-test/can-score?-test|" ]; then
  ok "a legal Clojure name with ? is NOT refused"
else
  nope "a legal Clojure name with ? is NOT refused" "rc=$RC argv=$ARGV
$OUT"
fi

# --- case 9: no make-level interpolation of T, for ANY target (r2 I1) --------
# The MAJOR this round removed. A `test-one: export T := $(T)` line was added to
# carry T to the shell; it was inert (make puts a command-line or environment T
# into the recipe's environment on its own) and it was expanded at PARSE time
# for every target, so an environment T containing $(shell ...) fired on targets
# that never use T. `make help` is the witness: it must not run the payload.
#
# This is the only case here that pins the ABSENCE of a construct, so it is also
# the only one that goes red if someone reintroduces it — which is why its own
# vacuity matters. MAKEFLAGS and MAKEOVERRIDES are cleared for the same reason
# run_target clears them, and the advisor pass measured this one: under an outer
# `make test-shell T=zz/yy`, an inherited MAKEFLAGS OVERRIDES the T injected
# here, the payload is never expanded, and the case passed with the deleted
# export line restored. Third instance of the same vacuity class in this change.
PARSE_MARK="$TMP/parse_time_fired"
parseout="$(cd "$REPO_ROOT" && env -u MAKEFLAGS -u MAKEOVERRIDES \
              T='ai-x-test/a$(shell touch '"$PARSE_MARK"')' \
              make help 2>&1)" || true
if [ ! -e "$PARSE_MARK" ]; then
  ok "an environment T is not make-expanded while running an unrelated target"
else
  nope "an environment T is not make-expanded while running an unrelated target" \
       "$PARSE_MARK was created by \`make help\`, which never uses T — a parse-time
\$(T) interpolation is back in the Makefile"
fi

# --- case 10: the target is discoverable -------------------------------------
# An undiscoverable capability is not a capability: the whole point is that
# someone staring at lein's misleading hint finds this instead.
helpout="$(cd "$REPO_ROOT" && make help 2>&1)"
case "$helpout" in
  *test-one*) ok "make help advertises test-one" ;;
  *) nope "make help advertises test-one" "not in make help output" ;;
esac

echo
echo "passed $PASS, failed $FAIL"
[ "$FAIL" -eq 0 ] || exit 1
