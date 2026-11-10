#!/bin/bash
# `make test-one T=<ns>/<test>` — the one-test rerun that cannot go green empty (#316).
#
# THE BUG. When a dev/test test fails, lein's reporter prints a rerun hint:
#
#     lein test :only ai-basic-actions-test/test-end-turn-waits-for-the-engine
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
cat > "$TMP/bin/lein" <<'STUB' || die "writing stub lein failed"
#!/bin/bash
printf '%s\n' "$*" > "$NR316_ARGV"
[ -n "${NR316_SUMMARY:-}" ] && printf '%s\n' "$NR316_SUMMARY"
exit "${NR316_RC:-0}"
STUB
chmod +x "$TMP/bin/lein" || die "chmod stub lein failed"

# run_target <summary> <lein-rc> <make-args...> -> sets OUT, RC, ARGV
#
# `env -u T` because make takes environment variables as variable values: a T
# exported in the caller's shell otherwise supplies the "missing T" cases with
# one, and they go red from the caller's shell state rather than from the code.
run_target() {
  local summary="$1" rc="$2"; shift 2
  : > "$TMP/argv"
  OUT="$(cd "$REPO_ROOT" && env -u T PATH="$TMP/bin:$PATH" \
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
run_target "Ran 1 tests containing 3 assertions." 0 test-one T=ai-basic-actions-test/test-end-turn-waits-for-the-engine
expected="test ai-basic-actions-test :only ai-basic-actions-test/test-end-turn-waits-for-the-engine"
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
# last word. It must point back at itself instead.
case "$OUT" in
  *"make test-one T=ai-basic-actions-test/whatever"*)
    ok "a failing test is told the working rerun command" ;;
  *) nope "a failing test is told the working rerun command" "$OUT" ;;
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

# --- case 8: T cannot break out of the recipe (author finding, r1 I9) --------
# This case already earned its place: against the first draft, which pasted
# $(T) into the recipe text, the payload below RAN — out of the recipe's own
# "got: ..." error message. T now reaches the recipe through the environment,
# so the invariant is that the value is inert, whatever it contains. It is
# passed to lein verbatim (no test is named that, so the emptiness guard
# refuses the run); what must never happen is execution.
PAYLOAD_MARK="$TMP/pwned"
run_target "Ran 0 tests containing 0 assertions." 0 'test-one' 'T=ai-x-test/a";touch '"$PAYLOAD_MARK"';echo "'
if [ ! -e "$PAYLOAD_MARK" ]; then
  ok "a quote-bearing T is inert (no execution)"
else
  nope "a quote-bearing T is inert (no execution)" "$PAYLOAD_MARK was created — the value escaped the recipe"
fi
refuses_for_our_reason "a quote-bearing T still fails closed" "Nothing was verified"
case "$ARGV" in
  'test ai-x-test :only ai-x-test/a";touch '*) ok "the quote-bearing T reached lein as ONE verbatim argument" ;;
  *) nope "the quote-bearing T reached lein as ONE verbatim argument" "lein saw: $ARGV" ;;
esac

run_target "Ran 1 tests containing 1 assertions." 0 test-one 'T=ai-x-test/can-score?-test'
if [ "$RC" -eq 0 ] && [ "$ARGV" = "test ai-x-test :only ai-x-test/can-score?-test" ]; then
  ok "a legal Clojure name with ? is NOT refused"
else
  nope "a legal Clojure name with ? is NOT refused" "rc=$RC argv=$ARGV
$OUT"
fi

# --- case 9: the target is discoverable --------------------------------------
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
