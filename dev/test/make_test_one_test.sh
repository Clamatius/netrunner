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
# TWO HOLES, NOT ONE. Supplying the namespace fixes the hint, but a MISSPELLED
# test name still runs nothing and still exits 0 — measured on #316. So
# ns-first is necessary and not sufficient; the wrapper has to assert that the
# run was non-empty. Both halves are pinned below (cases 1 and 3).
#
# WHY A STUB LEIN. These cases test OUR recipe — the argv it builds and the exit
# code it derives — not lein's selector. A stub makes that deterministic and
# sub-second with no JVM, the same reason check_ai_worktree_test.sh stubs lein.
# The stub's CONTRACT (it prints a `Ran N tests` summary line and exits with a
# code) is lein's observable surface here, and case 0 pins that contract against
# the real lein's wording so this file cannot drift into testing a fiction.
#
# WHAT IS NOT CHECKED. That the real lein, given ns-first, actually runs the
# named test — that is lein's behaviour and #316 measured it by hand (1 test /
# 1 assertion). A stub cannot witness it, and reaching for the real one would
# put an ~10s JVM in `make test-shell`.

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
# line and exit code. NR316_SUMMARY may be empty, for the no-summary case.
cat > "$TMP/bin/lein" <<'STUB' || die "writing stub lein failed"
#!/bin/bash
printf '%s\n' "$*" > "$NR316_ARGV"
[ -n "${NR316_SUMMARY:-}" ] && printf '%s\n' "$NR316_SUMMARY"
exit "${NR316_RC:-0}"
STUB
chmod +x "$TMP/bin/lein" || die "chmod stub lein failed"

# run_target <summary> <lein-rc> <make-args...> -> sets OUT, RC, ARGV
run_target() {
  local summary="$1" rc="$2"; shift 2
  : > "$TMP/argv"
  OUT="$(cd "$REPO_ROOT" && env PATH="$TMP/bin:$PATH" \
           NR316_ARGV="$TMP/argv" NR316_SUMMARY="$summary" NR316_RC="$rc" \
           make "$@" 2>&1)"
  RC=$?
  ARGV="$(cat "$TMP/argv" 2>/dev/null || true)"
}

# refuses_for_our_reason <case> <needle> — a failure case passes only if the
# recipe REFUSED. `rc != 0` alone is satisfied by make not knowing the target at
# all ("No rule to make target"), which is how four of these cases passed
# vacuously on the first red run. Each one must fail for its own stated reason.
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

# --- case 0: the stub's contract matches the real lein's wording -------------
# If lein ever stops printing "Ran N tests", every case below would pass against
# a summary line that no longer exists. Pin the shape to the real binary's own
# help/output vocabulary rather than trusting this file's fiction.
if command -v lein >/dev/null 2>&1; then
  # The wording is asserted against a REAL run in #316's table; here we only
  # confirm the phrase this file keys on is the phrase lein emits, via the
  # already-registered fast namespace.
  real="$(cd "$REPO_ROOT" && lein test ai-pure-functions-test \
            :only ai-pure-functions-test/test-normalize-side-nil 2>&1)" || true
  case "$real" in
    *"Ran 1 tests containing"*)
      ok "stub contract: real lein prints 'Ran N tests containing ...'" ;;
    *)
      nope "stub contract: real lein prints 'Ran N tests containing ...'" \
           "real lein output did not contain the phrase this guard keys on:
$real" ;;
  esac
else
  echo "ok   [stub contract: SKIPPED, no lein on PATH]"
  PASS=$((PASS+1))
fi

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

# --- case 2: a real test failure is propagated, not masked -------------------
run_target "Ran 1 tests containing 3 assertions." 1 test-one T=ai-basic-actions-test/whatever
if [ "$RC" -ne 0 ] && [ "${OUT#*No rule to make target}" = "$OUT" ]; then
  ok "lein's own failure exit survives the wrapper"
else
  nope "lein's own failure exit survives the wrapper" "rc=$RC
$OUT"
fi

# --- case 3: THE POINT — 'Ran 0 tests' with lein exit 0 must go RED ----------
run_target "Ran 0 tests containing 0 assertions." 0 test-one T=ai-basic-actions-test/test-nonexistent-typo
refuses_for_our_reason "an EMPTY run fails even though lein exited 0" "0 tests"

# --- case 4: no summary line at all is also empty, not success ---------------
# A lein that dies before printing a summary (bad :test-paths, reader error on
# the namespace) exits 0 in some shapes. Absence of a count is not a pass.
run_target "" 0 test-one T=ai-basic-actions-test/test-whatever
refuses_for_our_reason "no summary line at all is treated as empty" "0 tests"

# --- case 5: misuse is loud ---------------------------------------------------
run_target "Ran 1 tests containing 1 assertions." 0 test-one
refuses_for_our_reason "a missing T is refused" "T="
[ -z "$ARGV" ] && ok "a missing T never reaches lein" \
  || nope "a missing T never reaches lein" "lein saw: $ARGV"

run_target "Ran 1 tests containing 1 assertions." 0 test-one T=ai-basic-actions-test
refuses_for_our_reason "a T with no /test-name is refused" "T="
[ -z "$ARGV" ] && ok "a bare-namespace T never reaches lein" \
  || nope "a bare-namespace T never reaches lein" "lein saw: $ARGV"

# --- case 6: the target is discoverable --------------------------------------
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
