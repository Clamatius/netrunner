.PHONY: test test-one test-shell test-behavioral check check-full clean reset resume status help compile-deps watch-corp watch-runner

# Default target
help:
	@echo "AI Development Commands:"
	@echo ""
	@echo "  make check         - Quick AI code compile check"
	@echo "                       (~1s with REPL+bb; cold start ~20s warm cache,"
	@echo "                        ~85s uncached — always cold in a worktree)"
	@echo "  make test          - Run unit tests (~2s)"
	@echo "  make test-one T=ns/test-name"
	@echo "                     - Rerun ONE test. Use this, NOT lein's printed"
	@echo "                       hint: \`lein test :only ns/name\` runs 0 tests"
	@echo "                       and exits 0 for every dev/test namespace (#316)"
	@echo "  make verify        - check + test + test-shell"
	@echo ""
	@echo "  make reset         - Fresh game (bounce REPLs, new game)"
	@echo "  make resume        - Reload code, keep game state"
	@echo "  make status        - Show current game status"
	@echo ""
	@echo "  make watch-corp    - Stream corp game events (for Monitor)"
	@echo "  make watch-runner  - Stream runner game events (for Monitor)"
	@echo ""
	@echo "  make check-full    - Full lein check (slow, entire codebase)"
	@echo "  make test-behavioral - Behavioral tests (slow, ~30s per test)"
	@echo "  make compile-deps  - AOT compile stable deps (one-time, speeds cold start)"
	@echo "  make clean         - Kill background processes"

# Quick AI-only compile check
# Fast (~1s) when REPL running + Babashka installed. Cold start otherwise:
# ~20s with a warm lein/JVM cache, ~85s without. A worktree is ALWAYS cold —
# the foreign-REPL guard in check-ai.sh refuses a REPL rooted in another tree.
check:
	@./dev/check-ai.sh

# Full lein check (slow, compiles entire Jinteki codebase)
check-full:
	@echo "Running full lein check (this takes a while)..."
	lein check

# Run unit tests
test:
	@echo "Running unit tests..."
	lein test \
	  ai-ability-legality-test \
	  ai-ability-zones-test \
	  ai-actions-sad-path-test \
	  ai-actions-test \
	  ai-advice-dispatchable-test \
	  ai-basic-actions-test \
	  ai-connection-test \
	  ai-decklist-test \
	  ai-display-test \
	  ai-encounter-identity-test \
	  ai-forced-encounter-test \
	  ai-heartbeat-test \
	  ai-heuristic-corp-test \
	  ai-heuristic-runner-test \
	  ai-hosted-runner-test \
	  ai-loop-sync-test \
	  ai-phase-window-test \
	  ai-prompt-values-test \
	  ai-prompts-test \
	  ai-pure-functions-test \
	  ai-run-corp-decisions-test \
	  ai-run-priority-repro-test \
	  ai-runs-test \
	  ai-stall-test \
	  ai-state-test \
	  ai-turn-boundary-test \
	  ai-turn-validation-test \
	  ai-wait-test \
	  ai-websocket-diff-test \
	  ai-websocket-error-recovery-test \
	  ai-wire-card-ref-test \
	  check-ai-ns-order-test \
	  check-ai-sweep-test \
	  checkout-target-test \
	  continue-run-rez-test \
	  game.ai-ability-legality-test \
	  game.ai-ability-zones-wire-test \
	  game.ai-approach-unrezzed-wire-test \
	  game.ai-corp-pass-ledger-wire-test \
	  game.ai-duplicate-continue-test \
	  game.ai-encounter-id-wire-test \
	  game.ai-end-turn-gate-test \
	  game.ai-forced-encounter-wire-test \
	  game.ai-hosted-card-ref-test \
	  game.ai-hosted-rig-wire-test \
	  game.ai-pay-all-test \
	  game.ai-pending-card-action-wire-test \
	  game.ai-phase-windows-test \
	  game.ai-prompt-values-wire-test \
	  game.ai-send-ack-wire-test \
	  game.ai-upgrade-rez-timing-test \
	  game.ai-waiting-prompt-test \
	  game.ai-zero-sub-encounter-wire-test \
	  game.core.runs-test \
	  game.core.turns-test \
	  run-window-selfadvance-test \
	  send-command-inventory-test \
	  web.ai-client-auth-test \
	  web.lobby-disconnect-test \
	  web.replay-share-test

# Rerun ONE test, in the form that cannot go green empty (#316).
#
# lein's reporter prints `lein test :only <ns>/<name>` as the rerun hint when a
# test fails. For every namespace under dev/test that command runs 0 tests and
# exits 0: `:only ns/var` is an argument to the SELECTOR, not a namespace, so
# with no namespace named lein scans :test-paths (project.clj:9), which does not
# include dev/test (that is in the :dev profile's :source-paths). The selector
# matches nothing and lein reports `lein test user` / `Ran 0 tests` / exit 0.
# Copying lein's own hint to confirm a fix "confirms" anything.
#
# Naming the namespace is necessary and NOT sufficient. THREE ways a run can
# report success having verified nothing, all of which this target refuses:
#   - a misspelled test name             -> Ran 0 tests, exit 0
#   - a test whose assertions never run  -> Ran 1 tests containing 0 assertions
#     (e.g. `(doseq [x []] (is ...))`), exit 0
#   - a zero summary preceded by a positive one, which a count of matches
#     anywhere in the log would accept
# So the verdict comes from lein's FINAL summary line and both of its numbers
# must be non-zero. Its own green cannot be empty.
#
# No temp file: lein's output is held in a shell variable. A temp file needs
# mktemp, and both r1 review seats' sandboxes denied $TMPDIR and had to shim it.
#
# The recipe reads T as "$$T" and never interpolates $(T) into its own text.
# The first draft did interpolate it, and a T of `a";touch FILE;echo "` ran the
# payload out of the recipe's own error message; the guard's case 8 caught that.
# A character allowlist was tried as the fix and was wrong twice over: it did not
# parse under make's escaping, and it would have rejected real test names in this
# tree (`can-score?-test`, `caissa-mu+`, `buffer-drive-with-light-the-fire!`).
# "$$T" needs no allowlist. make puts a command-line or environment T into the
# recipe's environment by itself, so no `export` line is needed either — one was
# tried, and it was both inert and harmful: `export T := $(T)` is expanded at
# PARSE time for every target, so an environment T containing $(shell ...) fired
# during unrelated targets like `make help`.
#
# STATED LIMIT, because no guard can sit in front of it: a COMMAND-LINE T is
# make's input before it is ever the shell's, and make expands its own syntax in
# it. Measured on this tree:
#   make test-one 'T=ns/a$(shell CMD)'   -> CMD runs (it runs on `make help` too,
#                                           a target that never uses T)
#   make test-one 'T=ns/a$b-test'        -> lein is asked for ns/a-test, so a
#                                           GREEN can name a test you did not
#   T='ns/a$b-test' make test-one        -> reaches lein with a literal $b
# So write `$$` for a literal `$` when T is on the command line. An INHERITED
# environment T is not make-expanded — the difference is real and worth knowing,
# because only one of the two routes needs the escaping. Either way T is
# something you type: it is not a trust boundary.
#
# A T that is not ONE Clojure symbol in printable ASCII is refused before lein
# runs. lein READS the :only selector and keeps only its first form, so
# `T='ns/a typo'` or `T=ns/a,ns/b` ran ns/a and went green for a selector nobody
# named (queue review 2026-12-06, r1 F1, r2 F7/F8). The gate is an ALLOWLIST
# (0x21-0x7E, under LC_ALL=C) minus the reader's ASCII terminators
# , ; ( ) [ ] { } " ` ~ ^ @ \ : the reader also ends a symbol at 0x1C-0x1F and
# at Unicode spaces (r3), which a denylist of [[:space:]] let through. It refuses
# non-ASCII symbol characters too; no deftest name in this tree has one
# (5164 checked, 2026-12-06). With this in place a T that gets past the gate
# cannot word-split, close a double-quoted string or open a substitution; the
# one expansion left is a glob (? and * are symbol characters), which case 8 pins.
#
# Guarded by dev/test/make_test_one_test.sh.
test-one:
	@if [ -z "$$T" ]; then \
	  echo "usage: make test-one T=<namespace>/<test-name>"; \
	  echo "   eg: make test-one T=ai-basic-actions-test/test-end-turn-waits-for-the-engine-before-describing-the-board"; \
	  exit 2; \
	fi
	@LC_ALL=C; case "$$T" in \
	  *[!!-~]*|*[,\;\(\)\{\}\"~^@]*|*\[*|*\]*|*\`*|*\\*) \
	     echo "error: T must be ONE <namespace>/<test-name>, a single Clojure symbol in printable ASCII:"; \
	     echo "       no whitespace, no control or non-ASCII characters, and none of  , ; ( ) [ ] { } \" \` ~ ^ @ \\"; \
	     echo "       lein reads the selector and keeps only its first form, so a green would not be the test you named."; \
	     exit 2 ;; \
	  */*) ;; \
	  *) echo "error: T must be <namespace>/<test-name>"; \
	     printf '%s\n' "       got: $$T"; \
	     echo "usage: make test-one T=<namespace>/<test-name>"; \
	     exit 2 ;; \
	esac
	@ns=`printf '%s\n' "$$T" | cut -d/ -f1`; \
	  out=`lein test "$$ns" :only "$$T" 2>&1`; rc=$$?; \
	  printf '%s\n' "$$out"; \
	  if [ $$rc -ne 0 ]; then \
	    echo ""; \
	    echo "make test-one: lein exited $$rc — its output is above."; \
	    echo "  Rerun it with the same make test-one command."; \
	    echo "  NOT with the \`lein test :only ...\` hint printed above — for a"; \
	    echo "  dev/test namespace that command runs 0 tests and exits 0 (#316)."; \
	    exit $$rc; \
	  fi; \
	  summary=`printf '%s\n' "$$out" | grep -E '^Ran [0-9]+ tests containing [0-9]+ assertions' | tail -1`; \
	  ntests=`printf '%s\n' "$$summary" | sed -E 's/^Ran ([0-9]+) tests containing ([0-9]+) assertions.*/\1/'`; \
	  nassert=`printf '%s\n' "$$summary" | sed -E 's/^Ran ([0-9]+) tests containing ([0-9]+) assertions.*/\2/'`; \
	  case "$$ntests" in ''|*[!0-9]*) ntests=0 ;; esac; \
	  case "$$nassert" in ''|*[!0-9]*) nassert=0 ;; esac; \
	  if [ "$$ntests" -lt 1 ] || [ "$$nassert" -lt 1 ]; then \
	    echo ""; \
	    echo "make test-one: Nothing was verified (#316)."; \
	    printf '%s\n' "  T=$$T"; \
	    echo "  lein exited 0, but its final summary was:"; \
	    echo "    $${summary:-(no summary line at all)}"; \
	    echo "  That is $$ntests test(s) and $$nassert assertion(s) — an empty green."; \
	    echo "  Check the namespace and test name exist and are spelled as in \`make test\`,"; \
	    echo "  and that the test's assertions actually execute."; \
	    exit 1; \
	  fi

# Run shell-level tests (fast, no REPL/server needed) — e.g. send_command output filters

# #185: no list. The eight scripts used to be named one per line, which is the
# same shape as #180 — forget a line, or lose one resolving a conflict, and the
# script silently never runs while `make verify` still reports green. It is worse
# here than in the `lein test` list, because one of those lines is the on-switch
# for the registration guard itself: a botched resolve disabled every shell test
# INCLUDING the one that would have noticed.
#
# The obvious guard (grep each basename out of `make -n test-shell`) was written,
# and removed, because commenting a line out leaves the basename in the recipe
# text and the check stays green. A substring match over uninterpreted recipe
# text answers "is this name mentioned?", not "does this run?".
#
# So: glob, and there is nothing left to forget. `dev/test/*_test.sh` is what
# runs, in shell glob order (sorted, deterministic). The trade, stated out loud:
# a new matching file is picked up with no opt-in, and the recipe can no longer
# run one script in isolation — run it directly for that.
test-shell:
	@echo "Running shell tests..."
	@set -e; \
	  found=0; \
	  for t in dev/test/*_test.sh; do \
	    [ -f "$$t" ] || continue; \
	    found=$$((found + 1)); \
	    "$$t"; \
	  done; \
	  if [ "$$found" -eq 0 ]; then \
	    echo "❌ no shell tests matched dev/test/*_test.sh — the glob is broken, not the suite empty"; \
	    exit 1; \
	  fi; \
	  echo "✅ $$found shell test scripts passed."

# Run behavioral tests (slow, requires game server)
test-behavioral:
	@echo "Running behavioral tests (slow, ~30s per test)..."
	lein test ai-behavioral-test

# Fresh game (bounce REPLs, new game, ready to play)
reset:
	@echo "Resetting game environment..."
	./dev/reset.sh

# Reload code, keep game state
resume:
	@echo "Resuming with code reload..."
	./dev/resume.sh

# Show game status
status:
	@./dev/send_command corp status 2>/dev/null || echo "No active game or REPL not running"

# Clean up background processes
clean:
	@echo "Cleaning up background processes..."
	@pkill -f "lein repl" || true
	@echo "Done"

# Watch game events (for Claude Code Monitor tool or standalone)
watch-corp:
	@./dev/watch_game.sh corp

watch-runner:
	@./dev/watch_game.sh runner

# Combo: check + test + test-shell (pre-commit quality gate)
verify: check test test-shell
	@echo "✅ All checks passed"

# AOT compile stable dependencies (one-time, speeds up cold start check)
compile-deps:
	@echo "Compiling stable dependencies (one-time)..."
	lein with-profile +aot-deps compile
	@echo "✅ Dependencies compiled to target/aot-classes/"
	@echo "   Future cold-start checks will be faster"
