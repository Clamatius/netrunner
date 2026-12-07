(ns ai-state-test
  "Tests for defensive gamestate accessors in ai-state"
  (:require [clojure.test :refer :all]
            [ai-state :as state]
            [test-helpers :refer [mock-client-state with-mock-state]]))

;; ============================================================================
;; UUID Normalization Tests
;; ============================================================================

(deftest test-normalize-gameid
  (testing "converts string UUID to UUID object"
    (let [result (state/normalize-gameid "123e4567-e89b-12d3-a456-426614174000")]
      (is (instance? java.util.UUID result))))

  (testing "passes through UUID objects unchanged"
    (let [uuid (java.util.UUID/randomUUID)
          result (state/normalize-gameid uuid)]
      (is (= uuid result))))

  (testing "returns nil for nil input"
    (is (nil? (state/normalize-gameid nil)))))

;; ============================================================================
;; Hand Accessor Tests
;; ============================================================================

(deftest test-corp-hand
  (testing "returns cards when present"
    (with-mock-state (mock-client-state
                       :side "corp"
                       :hand [{:cid 1 :title "Hedge Fund"}
                              {:cid 2 :title "Ice Wall"}])
      (let [hand (state/corp-hand)]
        (is (= 2 (count hand)))
        (is (= "Hedge Fund" (:title (first hand)))))))

  (testing "returns empty vector when nil"
    (with-mock-state {:game-state {:corp {:hand nil}}}
      (is (= [] (state/corp-hand)))))

  (testing "returns empty vector when game-state is nil"
    (with-mock-state {:game-state nil}
      (is (= [] (state/corp-hand))))))

(deftest test-runner-hand
  (testing "returns cards when present"
    (with-mock-state (mock-client-state
                       :side "runner"
                       :hand [{:cid 1 :title "Sure Gamble"}])
      (let [hand (state/runner-hand)]
        (is (= 1 (count hand)))
        (is (= "Sure Gamble" (:title (first hand)))))))

  (testing "returns empty vector when nil"
    (with-mock-state {:game-state {:runner {:hand nil}}}
      (is (= [] (state/runner-hand))))))

(deftest test-hand-for-side
  (testing "returns corp hand for :corp"
    (with-mock-state (mock-client-state
                       :game-state {:corp {:hand [{:title "Test"}]}
                                   :runner {:hand []}})
      (is (= [{:title "Test"}] (state/hand-for-side :corp)))))

  (testing "returns runner hand for :runner"
    (with-mock-state (mock-client-state
                       :game-state {:corp {:hand []}
                                   :runner {:hand [{:title "Test2"}]}})
      (is (= [{:title "Test2"}] (state/hand-for-side :runner)))))

  (testing "accepts string side names"
    (with-mock-state (mock-client-state
                       :game-state {:corp {:hand [{:title "Test"}]}
                                   :runner {:hand []}})
      (is (= [{:title "Test"}] (state/hand-for-side "corp"))))))

;; ============================================================================
;; Installed Cards Accessor Tests
;; ============================================================================

(deftest test-corp-servers
  (testing "returns servers map when present"
    (with-mock-state (mock-client-state
                       :servers {:hq {:content [{:title "Adonis"}]}
                                :remote1 {:ices [{:title "Ice Wall"}]}})
      (let [servers (state/corp-servers)]
        (is (map? servers))
        (is (contains? servers :hq))
        (is (contains? servers :remote1)))))

  (testing "returns empty map when nil"
    (with-mock-state {:game-state {:corp {:servers nil}}}
      (is (= {} (state/corp-servers))))))

(deftest test-server-ice
  (testing "returns ICE list for server"
    (with-mock-state (mock-client-state
                       :servers {:hq {:ices [{:title "Ice Wall"} {:title "Enigma"}]}})
      (let [ice (state/server-ice :hq)]
        (is (= 2 (count ice)))
        (is (= "Ice Wall" (:title (first ice)))))))

  (testing "returns empty vector for missing server"
    (with-mock-state (mock-client-state :servers {:hq {}})
      (is (= [] (state/server-ice :remote99))))))

(deftest test-runner-rig
  (testing "returns rig map when present"
    (with-mock-state (mock-client-state
                       :installed {:program [{:title "Corroder"}]
                                  :hardware [{:title "Console"}]
                                  :resource []})
      (let [rig (state/runner-rig)]
        (is (map? rig))
        (is (= [{:title "Corroder"}] (:program rig))))))

  (testing "returns default rig when nil"
    (with-mock-state {:game-state {:runner {:rig nil}}}
      (let [rig (state/runner-rig)]
        (is (= [] (:program rig)))
        (is (= [] (:hardware rig)))
        (is (= [] (:resource rig)))))))

(deftest test-runner-programs
  (testing "returns programs from rig"
    (with-mock-state (mock-client-state
                       :installed {:program [{:title "Corroder"} {:title "Mimic"}]
                                  :hardware []
                                  :resource []})
      (is (= 2 (count (state/runner-programs))))))

  (testing "returns empty vector when no programs"
    (with-mock-state {:game-state {:runner {:rig {:program []}}}}
      (is (= [] (state/runner-programs))))))

;; ============================================================================
;; Run State Accessor Tests
;; ============================================================================

(deftest test-current-run
  (testing "returns run map when in run"
    (with-mock-state {:game-state {:run {:server [:hq] :position 1 :phase :approach-ice}}}
      (let [run (state/current-run)]
        (is (some? run))
        (is (= [:hq] (:server run))))))

  (testing "returns nil when no run"
    (with-mock-state {:game-state {:run nil}}
      (is (nil? (state/current-run))))))

(deftest test-run-server
  (testing "extracts server keyword from run"
    (with-mock-state {:game-state {:run {:server [:remote1]}}}
      (is (= :remote1 (state/run-server)))))

  (testing "returns nil when no run"
    (with-mock-state {:game-state {}}
      (is (nil? (state/run-server))))))

(deftest test-run-phase
  (testing "returns phase keyword"
    (with-mock-state {:game-state {:run {:phase :encounter-ice}}}
      (is (= :encounter-ice (state/run-phase)))))

  (testing "returns nil when no run"
    (with-mock-state {:game-state {}}
      (is (nil? (state/run-phase))))))

;; ============================================================================
;; Game Log Accessor Tests
;; ============================================================================

(deftest test-game-log
  (testing "returns log entries"
    (with-mock-state {:game-state {:log [{:text "Entry 1"} {:text "Entry 2"}]}}
      (let [log (state/game-log)]
        (is (= 2 (count log)))
        (is (= "Entry 1" (:text (first log)))))))

  (testing "returns empty vector when nil"
    (with-mock-state {:game-state {:log nil}}
      (is (= [] (state/game-log))))))

(deftest test-recent-log
  (testing "returns last n entries"
    (with-mock-state {:game-state {:log [{:text "1"} {:text "2"} {:text "3"} {:text "4"}]}}
      (let [recent (state/recent-log 2)]
        (is (= 2 (count recent)))
        (is (= "3" (:text (first recent))))
        (is (= "4" (:text (second recent)))))))

  (testing "handles request for more than available"
    (with-mock-state {:game-state {:log [{:text "Only"}]}}
      (is (= 1 (count (state/recent-log 10)))))))

;; ============================================================================
;; Game-Over Detection Tests
;; ============================================================================

(deftest test-get-turn-status-game-over
  (testing "detects winner and reports game-over"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :game-state {:active-player "corp"
                                   :turn 27
                                   :winner :corp
                                   :loser :runner
                                   :winning-user "ai-corp"
                                   :reason "Agenda"
                                   :end-time "2026-01-01T00:00:00Z"
                                   :corp {:click 0 :agenda-point 7}
                                   :runner {:click 0 :agenda-point 0}})
      (let [status (state/get-turn-status)]
        (is (true? (:game-over? status)))
        (is (= :corp (:winner status)))
        (is (false? (:can-act? status)))
        (is (= "🏁" (:status-emoji status)))
        (is (= "Corp wins" (:status-text status))))))

  (testing "detects tie (reason + end-time, no winner)"
    (with-mock-state (mock-client-state
                      :side "runner"
                      :game-state {:active-player "runner"
                                   :turn 12
                                   :reason "Mutual destruction"
                                   :end-time "2026-01-01T00:00:00Z"
                                   :corp {:click 0}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (true? (:game-over? status)))
        (is (nil? (:winner status)))
        (is (false? (:can-act? status)))
        (is (= "Game over (tie)" (:status-text status))))))

  (testing "no game-over during normal play"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "corp"
                      :game-state {:active-player "corp"
                                   :turn 5
                                   :corp {:click 3}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:game-over? status)))
        (is (nil? (:winner status)))))))

(deftest test-get-turn-status-waiting-to-start
  ;; The turn boundary (end-turn flagged, or both sides at 0 clicks) is a clean
  ;; "next player to start" state, NOT a stall. get-turn-status must expose this
  ;; via :waiting-to-start? plus :next-player so machine consumers (umpire) can
  ;; tell it apart from a mid-turn spin.
  (testing "corp ended turn -> waiting-to-start?, next-player=runner"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "corp"
                      :game-state {:active-player "corp"
                                   :turn 5
                                   :end-turn true
                                   :corp {:click 0}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (true? (:waiting-to-start? status)))
        (is (= "runner" (:next-player status))))))

  ;; #117 INVERTED. This case used to assert that both sides at 0 clicks, with
  ;; no :end-turn flag, is a boundary owed to the Corp. It isn't — it is the
  ;; Runner's turn, out of clicks, not yet ended. The engine only ever ends a
  ;; turn by setting :end-turn (game.core.turns/end-turn-continue), so "both at
  ;; 0 clicks" cannot distinguish a boundary from a turn whose owner has simply
  ;; run out, and this assertion is what licensed every surface to name the
  ;; wrong player. See ai-turn-boundary-test for the full shape.
  (testing "both at 0 clicks with no end-turn flag -> NOT a boundary (#117)"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "runner"
                      :game-state {:active-player "runner"
                                   :turn 6
                                   :corp {:click 0}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:waiting-to-start? status))
            "the runner's turn has not ended; nobody is owed a start-turn")
        (is (false? (:can-act? status))
            "and the corp cannot act - my-turn-to-act? is false for BOTH sides"))))

  (testing "mid-turn (active player has clicks) -> not waiting-to-start?"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "corp"
                      :game-state {:active-player "corp"
                                   :turn 5
                                   :corp {:click 3}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:waiting-to-start? status))))))

  ;; A run started with the runner's last click leaves BOTH sides at 0 clicks
  ;; (corp is 0 during the runner's turn) but is mid-resolution, not a turn
  ;; boundary. An active run must NOT be reported as waiting-to-start, else a
  ;; wedged last-click run gets the patient boundary stall budget.
  (testing "mid-run at 0 clicks -> not waiting-to-start?"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "runner"
                      :game-state {:active-player "runner"
                                   :turn 6
                                   :run {:server [:hq] :position 1}
                                   :corp {:click 0}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:waiting-to-start? status)))))))

(deftest test-get-turn-status-waiting-prompt
  ;; The WIRE value of :prompt-type is the STRING "waiting", not the keyword
  ;; :waiting (see ai-stall comment + ai-core both-form match). A waiting
  ;; prompt on our OWN turn (e.g. waiting for a corp rez decision mid-run)
  ;; must report not-actable, not fall through to "your turn to act".
  (testing "wire-string \"waiting\" prompt on own turn -> not actable"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "corp"
                      :game-state {:active-player "corp"
                                   :turn 5
                                   :corp {:click 2
                                          :prompt-state {:prompt-type "waiting"
                                                         :msg "Waiting for Runner to resolve"}}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:can-act? status)))
        (is (= "⏳" (:status-emoji status))))))

  (testing "keyword :waiting prompt on own turn -> not actable (legacy form)"
    (with-mock-state (mock-client-state
                      :side "corp"
                      :active-player "corp"
                      :game-state {:active-player "corp"
                                   :turn 5
                                   :corp {:click 2
                                          :prompt-state {:prompt-type :waiting
                                                         :msg "Waiting"}}
                                   :runner {:click 0}})
      (let [status (state/get-turn-status)]
        (is (false? (:can-act? status)))
        (is (= "⏳" (:status-emoji status)))))))

(deftest test-waiting-prompt-type?-predicate
  (testing "matches both wire-string and keyword forms"
    (is (true? (boolean (state/waiting-prompt-type? "waiting"))))
    (is (true? (boolean (state/waiting-prompt-type? :waiting)))))
  (testing "does not match non-waiting prompt types"
    (is (false? (boolean (state/waiting-prompt-type? "select"))))
    (is (false? (boolean (state/waiting-prompt-type? :select))))
    (is (false? (boolean (state/waiting-prompt-type? nil))))))

(deftest test-select-prompt-type?-predicate
  (testing "matches both wire-string and keyword forms"
    (is (true? (boolean (state/select-prompt-type? "select"))))
    (is (true? (boolean (state/select-prompt-type? :select)))))
  (testing "does not match non-select prompt types"
    (is (false? (boolean (state/select-prompt-type? "waiting"))))
    (is (false? (boolean (state/select-prompt-type? :waiting))))
    (is (false? (boolean (state/select-prompt-type? "run"))))
    (is (false? (boolean (state/select-prompt-type? nil))))))

(deftest test-game-over?-predicate
  ;; THIS TEST PINNED THE BUG, and is changed in the open rather than quietly.
  ;;
  ;; It used to assert that `{:reason "Decked"}` with no :end-time is NOT game
  ;; over, with the comment "e.g. a mid-game annotation". There is no such
  ;; annotation: the engine writes a TOP-LEVEL :reason in exactly two places,
  ;; `win` (game/core/winning.clj:30) and `tie` (:49) — grep for a top-level
  ;; writer and those are the only two hits in src/clj/game and none in
  ;; src/clj/web. So the state the old assertion called "live" is a FINISHED
  ;; GAME.
  ;;
  ;; And it is the only shape a tie can have on the wire. `tie` sets :reason AND
  ;; :end-time, but :end-time is not in the serializer's `state-keys`
  ;; (game/core/diffs.clj), so it never reaches a client. A review seat drove it:
  ;; WIRE after a tie carries {:reason "Tie"} and no :end-time. Every consumer of
  ;; this predicate — status, the bot loops, `wait`'s wake logic, sync-verdict! —
  ;; therefore read a tied game as still in progress, and #346's `concede!` could
  ;; overwrite a recorded tie with a win by Concede (round-2 CRITICAL).
  ;;
  ;; The suite agreed with the bug because every tie fixture in it (here and in
  ;; ai_display_test, ai_wait_test) was written by hand WITH an :end-time, which
  ;; `strip-state` would have removed. Build a wire fixture through the
  ;; serializer, or at least without the keys the serializer drops.
  (testing "winner set -> game over"
    (is (true? (state/game-over? {:winner "runner"})))
    (is (true? (state/game-over? {:winner "corp" :reason "Flatline"}))))
  (testing "a top-level :reason is game over, with or without :end-time"
    (is (true? (state/game-over? {:reason "Decked" :end-time "2026-06-20T00:00:00Z"})))
    (is (true? (state/game-over? {:reason "Tie"}))
        "a tie on the WIRE is :reason with no :end-time — the shape the old assertion called live")
    (is (true? (state/game-over? {:reason "Concede"}))))
  (testing "live game -> not over"
    (is (false? (state/game-over? {:active-player "runner" :turn 5})))
    ;; :end-time alone cannot reach a client (not in state-keys), so this is
    ;; kept only as a nil-safety case, not as a reachable state.
    (is (false? (state/game-over? {:end-time "2026-06-20T00:00:00Z"})))
    (is (false? (state/game-over? nil))))
  (testing "zero-arg form reads current client game-state"
    (with-mock-state {:connected true :side "corp"
                      :game-state {:winner "runner" :turn 10}}
      (is (true? (state/game-over?))))
    (with-mock-state {:connected true :side "corp"
                      :game-state {:turn 5 :active-player "corp"}}
      (is (false? (state/game-over?))))))

;; ============================================================================
;; Hosted Run-Spendable Credits (issue #21)
;; ============================================================================

(deftest test-runner-hosted-credits
  (testing "no hosted credits -> total 0, empty sources"
    (is (= {:total 0 :sources []}
           (state/runner-hosted-credits {:runner {:rig {}}})))
    ;; cards present but none carry a credit counter
    (is (= {:total 0 :sources []}
           (state/runner-hosted-credits
             {:runner {:rig {:program [{:title "Leech" :counter {:virus 2}}]
                             :hardware [{:title "Cyberdelia"}]}}}))))

  (testing "Overclock parks credits in the play-area during a run"
    (let [gs {:runner {:rig {}
                       :play-area [{:title "Overclock" :counter {:credit 5}}]}}
          {:keys [total sources]} (state/runner-hosted-credits gs)]
      (is (= 5 total))
      (is (= [{:title "Overclock" :credits 5}] sources))))

  (testing "sums across rig zones and play-area"
    (let [gs {:runner {:rig {:resource [{:title "Ghost Runner" :counter {:credit 3}}]
                             :hardware [{:title "Cyberdelia" :counter {:credit 1}}]
                             :program [{:title "Leech" :counter {:virus 2}}]}
                       :play-area [{:title "Overclock" :counter {:credit 5}}]}}
          {:keys [total sources]} (state/runner-hosted-credits gs)]
      (is (= 9 total))
      (is (= 3 (count sources)))
      (is (= #{"Ghost Runner" "Cyberdelia" "Overclock"}
             (set (map :title sources))))))

  (testing "recurses into hosted cards (e.g. credits on a hosted card)"
    (let [gs {:runner {:rig {:hardware [{:title "Console"
                                         :hosted [{:title "Hosted Econ" :side "Runner"
                                                   :installed true :counter {:credit 2}}]}]}}}
          {:keys [total sources]} (state/runner-hosted-credits gs)]
      (is (= 2 total))
      (is (= [{:title "Hosted Econ" :credits 2}] sources))))

  (testing "zero credit counter is not surfaced"
    (is (= {:total 0 :sources []}
           (state/runner-hosted-credits
             {:runner {:play-area [{:title "Spent Overclock" :counter {:credit 0}}]}})))))


;; ============================================================================
;; #127: the side derivation is hand-rolled all over the client — RATCHET
;; ============================================================================
;; #125 fixed three display surfaces, #126 named `my-side-kw` the authority, and
;; #127 called check-auto-end-turn! "a THIRD hand-rolled copy". That premise is
;; wrong by an order of magnitude: hand-rolling is the house style here and
;; `my-side-kw` is the exception. Two distinct defects ride on the family —
;;
;;   nil    `(keyword nil)` is nil and does NOT throw, so the NPE always lands
;;          downstream at the first `(name side)` or arithmetic. Whether a site
;;          is dangerous depends on its callers, which is why this keeps
;;          resurfacing as a "new" bug (#109 end-turn, #125 display, #127
;;          check-auto-end-turn! / smart-end-turn! / start-turn!).
;;   case   almost none of them lowercase. `reconnect-game!`
;;          (ai_connection.clj:329, the `make resume` path) writes
;;          `:side "Corp"`/"Runner" capitalized, because
;;          detect-side-from-username returns the case the SERVER matches on,
;;          and `set-full-state!` only normalizes when the resync full-state
;;          lands. :Runner misses every [:game-state side …] lookup. This one is
;;          SILENT — no throw, just a seat reading 0 clicks off a live board.
;;
;; The behavioural guard is ai-actions-sad-path-test/
;; test-no-action-surface-throws-on-a-sideless-state, which invokes the action
;; surfaces. THIS test is the containment guard: it stops the family spreading.
;;
;; Guest-panel catch (GPT-5.6) on the first cut: that cut matched only the
;; literal `(keyword (:side` on a single line, which could not have detected the
;; very bug this issue fixed — pre-patch `end-turn!` spelled it
;; `side (:side client-state)` then `side-kw (keyword side)` on the next line.
;; A ratchet blind to the shape it exists for is decoration. The matcher below
;; is whitespace-normalized (so a line break cannot hide a form) and also
;; catches `(keyword <symbol-containing-side>)`.
;;
;; KNOWN HOLE, stated rather than papered over: these are per-file COUNTS, so
;; removing one site and adding another in the same file nets zero and passes.
;; Counts are what survives line-number churn; the behavioural sweep is the
;; backstop for anything that slips through.

(def ^:private hand-rolled-side-budget
  "file -> hand-rolled keyword-of-side derivations remaining. Shrink these; a
   file appearing here that is not listed is a failure.

   The count deliberately mixes two populations, because the matcher cannot
   tell them apart and the SAFE-looking one is not actually safe:
     - `(keyword (:side client-state))` — the defect proper, both bugs above.
     - `(keyword side)` on an already-derived parameter — benign only for as
       long as every caller passes something normalized, which is precisely the
       assumption `reconnect-game!` breaks."
  {"ai_basic_actions.clj" 19
   "ai_card_actions.clj"   2
   "ai_core.clj"           9
   "ai_runs.clj"           5
   "ai_stall.clj"          2
   ;; ai_state.clj owns my-side-kw; these are OTHER fns in the same file.
   "ai_state.clj"          5
   "full_game_harness.clj" 1})

(def ^:private direct-derivation-re
  #"\(keyword \(:side\b")

(def ^:private symbol-derivation-re
  #"\(keyword [A-Za-z0-9!?*<>=_+-]*side[A-Za-z0-9!?*<>=_+-]*\)")

(def ^:private threaded-derivation-re
  "Second-pass guest catch: `(some-> (:side client-state) keyword)` is a real
   unnormalized derivation that is nil-SAFE, so it passes both sideless
   fixtures in the behavioural sweep and would reintroduce the capitalized
   -reconnect bug with nothing to catch it. Threading is the obvious way
   someone fixes the nil half of this family without fixing the case half.

   A bounded window rather than paren matching: a threading form mentioning a
   side AND `keyword` within 80 characters is the shape, and a regex trying to
   balance parens here would be the more fragile artifact.

   The window may not cross a `(defn`. Once prose stopped padding the distance
   (see strip-prose) an 80-character window in ai_core.clj reached out of the
   tail of one function, past its closing parens, and into the next definition —
   pairing a `some->` in one function with a `keyword` in another and charging
   the file for a derivation neither contains. A bounded window has to be bounded
   by something structural too, and the cheapest true boundary here is the next
   definition."
  #"\((?:some->>|some->|->>|->) (?:(?!\(defn).){0,80}?side(?:(?!\(defn).){0,80}?keyword")

(defn- strip-prose
  "Blank out comments AND string literals, keeping newlines so line structure
   survives.

   Comments alone are not enough. This repo documents the anti-pattern in the
   DOCSTRING of the function that avoids it — my-mulligan-pending? spells out
   `(keyword (:side client-state))` and `(keyword \"Corp\")` precisely to say why
   it does not do that — and a regex over raw source counts the warning as the
   offence. That is not hypothetical: merging #135 pushed ai_state.clj from 6 to
   7 on prose alone, i.e. the ratchet punished the file for explaining itself.
   The matcher's own self-check already declares the rule (\"commented-out code
   and prose must not inflate the budget\"); this makes it true for both.

   A scan rather than a regex, because string literals nest escapes (\\\") and
   docstrings span lines. Backslash outside a string is copied with its next
   character so character literals like \\\" and \\; cannot desync the scan."
  [^String src]
  (let [n (count src)
        sb (StringBuilder.)]
    (loop [i 0, in-str? false, in-cmt? false]
      (if (>= i n)
        (str sb)
        (let [c (.charAt src i)]
          (cond
            in-str? (cond
                      (= c \\) (recur (+ i 2) true false)
                      (= c \") (recur (inc i) false false)
                      :else (do (when (= c \newline) (.append sb c))
                                (recur (inc i) true false)))
            in-cmt? (if (= c \newline)
                      (do (.append sb c) (recur (inc i) false false))
                      (recur (inc i) false true))
            (= c \\) (do (.append sb c)
                         (when (< (inc i) n) (.append sb (.charAt src (inc i))))
                         (recur (+ i 2) false false))
            (= c \") (recur (inc i) true false)
            (= c \;) (recur (inc i) false true)
            :else (do (.append sb c) (recur (inc i) false false))))))))

(defn- hand-rolled-side-count
  "Count derivations in one source string, ignoring comments and string literals
   and collapsing whitespace so a multi-line form cannot hide. Forms wrapped in
   lower-case do not match any pattern — that is the point: those already
   normalize."
  [src]
  (let [text (-> (strip-prose src)
                 (clojure.string/replace #"\s+" " "))]
    (+ (count (re-seq direct-derivation-re text))
       (count (re-seq symbol-derivation-re text))
       (count (re-seq threaded-derivation-re text)))))

(deftest test-hand-rolled-side-derivation-matcher-sees-the-real-shapes
  (testing "#127: the matcher catches the forms this bug actually took"
    ;; Without this the ratchet can rot into a regex that matches nothing.
    (are [src] (= 1 (hand-rolled-side-count src))
      "(let [side (keyword (:side client-state))] side)"
      ;; the pre-patch end-turn! shape the first cut was blind to
      "(let [side (:side client-state)\n      side-kw (keyword side)] side-kw)"
      ;; a line break must not hide it
      "(let [side (keyword\n              (:side client-state))] side)"
      "(get-in s [:game-state (keyword my-side) :click])"
      ;; second-pass guest catch: nil-safe but still unnormalized, so the
      ;; behavioural sweep cannot see it and only this can
      "(let [side (some-> (:side client-state) keyword)] side)"
      "(let [side (-> client-state :side keyword)] side)")
    (are [src] (= 0 (hand-rolled-side-count src))
      ;; the authority's own shape normalizes, so it is not a defect
      "(keyword (clojure.string/lower-case side))"
      "(keyword (clojure.string/lower-case (:side state)))"
      ;; commented-out code and prose must not inflate the budget
      ";; (keyword (:side client-state)) is the old way"
      ;; ...and a DOCSTRING is prose too. This is the case that actually fired:
      ;; the function that correctly uses my-side-kw explains the trap it is
      ;; avoiding, and the ratchet charged it for the explanation.
      "(defn f \"Not (keyword (:side client-state)) — see #129.\" [s] (my-side-kw s))"
      ;; escaped quotes inside that prose must not desync the scan and expose
      ;; the following real code... (the next case proves the scan resumes)
      "(defn f \"(keyword \\\"Corp\\\") is :Corp\" [s] (my-side-kw s))"
      "(keyword :some-other-thing)")
    (testing "the scan resumes after a docstring — real code AFTER prose still counts"
      (is (= 1 (hand-rolled-side-count
                "(defn f \"mentions (keyword (:side x)) in prose\" [cs]
                   (keyword (:side cs)))"))))
    (testing "the threading window does not pair two different functions"
      ;; The ai_core.clj false positive: a `some->` at the tail of one defn and a
      ;; `keyword` in the next were within 80 characters of each other once prose
      ;; stopped padding the gap. Neither function derives a side.
      ;; `side` here is only defn b's PARAMETER NAME and the `keyword` call
      ;; normalizes something else — the shape of the real ai_core.clj pair.
      (is (= 0 (hand-rolled-side-count
                "(defn a [state] (some-> (owner state) nm))
                 (defn b [state side] (= (keyword (name state)) side))")))
      ;; ...while a genuine threaded derivation inside ONE function still counts.
      (is (= 1 (hand-rolled-side-count
                "(defn a [cs] (some-> (:side cs) keyword))"))))))

(deftest test-hand-rolled-side-derivation-does-not-spread
  (testing "#127: no NEW hand-rolled side derivation may be added"
    (let [counts (->> (file-seq (clojure.java.io/file "dev/src/clj"))
                      (filter #(.isFile %))
                      (filter #(clojure.string/ends-with? (.getName %) ".clj"))
                      (keep (fn [f]
                              (let [n (hand-rolled-side-count (slurp f))]
                                (when (pos? n) [(.getName f) n]))))
                      (into {}))]
      (is (seq counts)
          "the sweep found nothing at all — the matcher or the source path is broken")
      (doseq [[f n] (sort counts)]
        (let [budget (get hand-rolled-side-budget f)]
          (is (some? budget)
              (str f " hand-rolls the side derivation " n " time(s) and is not in "
                   "the budget. Use `ai-state/my-side-kw`: it is nil-safe AND "
                   "lowercases, and a bare keyword-of-side is neither."))
          (when budget
            (is (<= n budget)
                (str f " grew from " budget " to " n " hand-rolled side derivations. "
                     "Route new code through `ai-state/my-side-kw`."))
            (when (< n budget)
              (println (format "ℹ️  #127 ratchet: %s is down to %d (budget %d) — lower the budget."
                               f n budget))))))
      (doseq [[f budget] hand-rolled-side-budget]
        (when-not (contains? counts f)
          (println (format "ℹ️  #127 ratchet: %s is fully migrated (budget %d) — drop its entry."
                           f budget)))))))

;; ============================================================================
;; #142: a diff is not a board
;;
;; `apply-diff` returned the raw diff unchanged when there was nothing to patch,
;; so a `:game/diff` landing in the window between `clear-game-state!` (which
;; clears :game-state AND :last-state) and the replacement full state left
;; :game-state holding an `[alterations removals]` VECTOR. Truthy, not a board.
;;
;; Every downstream gate asked "is there a game state?" with `some?`/`nil?`, so
;; the vector read as a live board: the resync wait condition declared success,
;; sync-verdict! returned :synced, and start-turn went out against a state
;; nobody has — #133's falsy-default misdiagnosis reached by a different road.
;;
;; Two layers, tested separately: the diff must never be STORED as a state, and
;; "do I have a board?" must be answered by `map?` rather than by truthiness.
;; ============================================================================

(defn- with-out-str-value
  "Run `f`, discard what it prints, return what it returned."
  [f]
  (let [v (atom nil)]
    (with-out-str (reset! v (f)))
    @v))

(def ^:private sample-diff
  "A real `:game/diff` payload shape: [alterations removals]."
  [{:corp {:credit 6} :log [:+ {:user "__system__" :text "corp gains 1 [Credits]."}]}
   {}])

(deftest test-apply-diff-refuses-to-invent-a-state
  (testing "#142: with nothing to patch, a diff yields no state — not itself"
    (is (nil? (state/apply-diff nil sample-diff))
        "returning the diff put an [alterations removals] vector in :game-state"))

  (testing "patching a real state still works"
    (let [result (state/apply-diff {:corp {:credit 5 :click 3}} sample-diff)]
      (is (map? result))
      (is (= 6 (get-in result [:corp :credit])))
      (is (= 3 (get-in result [:corp :click])) "untouched fields survive"))))

(deftest test-update-game-state-holds-what-it-has-when-a-diff-cannot-apply
  (testing "#142: an unappliable diff must not become the cached board"
    (with-mock-state (assoc (mock-client-state :side "corp")
                            :game-state nil
                            :last-state nil)
      (with-out-str (state/update-game-state! sample-diff))
      (is (nil? (:game-state @state/client-state))
          "THE bug: :game-state held the diff vector and read as a live board")
      (is (nil? (:last-state @state/client-state))
          "a diff we could not apply is not a baseline for the next one either")))

  (testing "#142: it HOLDS an existing board rather than nil-ing it"
    ;; This is the assertion that actually pins the `(board? new-state)`
    ;; conditional, and the reason the case above does not: with both caches nil
    ;; an unconditional `swap!` writes nil and every assertion there stays green,
    ;; so reverting the conditional would go unnoticed (guest review, confirmed).
    ;; The fixture is deliberately the state A1 says cannot occur — a board with
    ;; no diff baseline — because surviving it is the whole job of the guard.
    (let [board {:corp {:credit 5 :click 3}}]
      (with-mock-state (assoc (mock-client-state :side "corp")
                              :game-state board
                              :last-state nil)
        (with-out-str (state/update-game-state! sample-diff))
        (is (= board (:game-state @state/client-state))
            "an unappliable diff is no reason to throw away the board we hold"))))

  (testing "#142: a LIVE baseline that fails to patch means we have DIVERGED"
    ;; 2nd-pass guest review, MAJOR. The first cut treated both no-apply cases
    ;; the same, so a diff that threw (or patched to a non-map) against a real
    ;; board left that board in place, still a map, still accepted by every
    ;; `board?` gate — and the NEXT diff patched a baseline the server no longer
    ;; agrees with. "No baseline" is self-correcting (a resync is already in
    ;; flight); "diverged" is not, and has to raise the staleness flag itself.
    (let [board {:corp {:credit 5 :click 3}}]
      (testing "patch yields a non-board"
        (with-mock-state (assoc (mock-client-state :side "corp")
                                :game-state board :last-state board)
          (with-redefs [state/apply-diff (fn [_ _] "not a board")]
            (is (false? (with-out-str-value #(state/update-game-state! sample-diff)))))
          (is (true? (:diff-mismatch @state/client-state))
              "THE bug: nothing flagged, so sync-verdict! saw no reason to resync")
          (is (= board (:game-state @state/client-state))
              "and the board we hold is not thrown away in the process")))

      (testing "patch throws"
        (with-mock-state (assoc (mock-client-state :side "corp")
                                :game-state board :last-state board)
          (with-redefs [state/apply-diff (fn [_ _] (throw (ex-info "malformed diff" {})))]
            (is (false? (with-out-str-value #(state/update-game-state! sample-diff)))))
          (is (true? (:diff-mismatch @state/client-state))
              "the catch arm needs the same verdict — it is the same divergence")))

      (testing "but NO baseline must not be flagged as divergence"
        (with-mock-state (assoc (mock-client-state :side "corp")
                                :game-state nil :last-state nil)
          (with-out-str (state/update-game-state! sample-diff))
          (is (nil? (:diff-mismatch @state/client-state))
              "a resync is already in flight; flagging it says something untrue")))))

  (testing "#142: it REPORTS whether it applied — the handler branches on this"
    (with-mock-state (assoc (mock-client-state :side "corp")
                            :game-state nil :last-state nil)
      (is (false? (with-out-str-value #(state/update-game-state! sample-diff)))))
    (with-mock-state (assoc (mock-client-state :side "corp")
                            :game-state {:corp {:credit 5}}
                            :last-state {:corp {:credit 5}})
      (is (true? (with-out-str-value #(state/update-game-state! sample-diff))))))

  (testing "a normal diff still updates both caches"
    (with-mock-state (assoc (mock-client-state :side "corp")
                            :game-state {:corp {:credit 5 :click 3}}
                            :last-state {:corp {:credit 5 :click 3}})
      (with-out-str (state/update-game-state! sample-diff))
      (is (= 6 (get-in @state/client-state [:game-state :corp :credit])))
      (is (= 6 (get-in @state/client-state [:last-state :corp :credit]))))))

(deftest test-board-predicate
  (testing "#142: `board?` is the canonical answer to 'do I have a board?'"
    (is (true? (state/board? {:corp {:credit 5}})))
    (is (false? (state/board? nil)))
    (is (false? (state/board? sample-diff))
        "the whole point: a truthy non-map is not a board")))

;; ----------------------------------------------------------------------------
;; #142, second front: the turn-boundary predicates read a diff vector as
;; "your move".
;;
;; Not a new bug so much as the other half of this one. Both predicates fall
;; back to a turn-0/0-clicks/Corp clause, and a vector answers every lookup with
;; its default: turn 0, clicks 0, no :run, no :end-turn. So both said YES.
;;
;; Before the guards below, `can-start-turn?` said :first-turn there too, so the
;; two agreed — wrongly, but consistently. Refusing in can-start-turn? WITHOUT
;; fixing these would trade a bad wire send for the #87/#131 spin: `wait` wakes
;; the seat with :my-turn-start, start-turn refuses, repeat. my-turn-to-act?'s
;; docstring promises it agrees with can-start-turn? BY CONSTRUCTION, and that
;; promise is what makes this part of the same fix rather than a follow-up.
;; ----------------------------------------------------------------------------

(deftest test-turn-predicates-refuse-a-diff-vector
  (testing "#142: my-turn-to-act? must not call a diff vector the Corp's opening turn"
    (let [cs {:side "corp" :game-state sample-diff}]
      (is (not (state/my-turn-to-act? cs "corp"))
          "THE spin: turn 0 + 0 clicks + Corp is a vector's default answer to everything"))
    (testing "and still says yes on the real post-mulligan board it is there for"
      (let [cs {:side "corp" :game-state {:turn 0 :corp {:click 0} :runner {:click 0}}}]
        (is (state/my-turn-to-act? cs "corp")))))

  (testing "#142: turn-boundary? must not call a diff vector a boundary"
    (is (not (state/turn-boundary? {:game-state sample-diff}))
        "same default-value shape, same wrong answer")
    (is (state/turn-boundary? {:game-state {:turn 0 :corp {:click 0}}})
        "a real pre-first-turn board is still a boundary")))
