(ns continue-run-rez-test
  "Tests for continue-run rez decision detection.

   These tests focus on the CRITICAL bug: continue-run must pause when corp
   has a rez decision, even when called from runner's side (where runner has
   no prompt and is just waiting)."
  (:require [clojure.test :refer :all]
            [test-helpers :refer :all]
            [ai-actions :as ai]
            [ai-runs :as runs]
            [ai-core :as core]
            [ai-state :as state]
            [ai-basic-actions :as basic]
            [ai-run-runner-handlers :as runner-handlers]
            [ai-run-corp-handlers :as corp-handlers]
            [ai-run-corp-decisions :as corp-decisions]
            [ai-websocket-client-v2 :as ws]
            [ai-display :as display]))

;; `handle-events` keeps a per-game memory of already-reported log entries
;; (#31), so it is no longer a pure function. Without this fixture the
;; event-labeling tests below pass on a fresh JVM and FAIL on a second run in
;; the same REPL, because their entries are already marked as reported.
;; The Corp's sent-pass latch (passed-encounter-key, #150) is likewise a
;; per-run defonce; reset it too so one test's pass cannot silence the next.
(use-fixtures :each (fn [t] (runs/reset-reported-events!) (corp-handlers/reset-state!) (t)))

;; =============================================================================
;; Test: Waiting for Opponent's Rez Decision
;; =============================================================================

(deftest test-runner-waits-for-corp-rez-decision
  (testing "Runner passes first, then pauses while Corp has a rez decision"
    (with-mock-state
      (mock-client-state
       :side "runner"
       :prompt nil  ; Runner has NO prompt - just waiting
       :game-state
       {:run {:phase "approach-ice"
              :no-action :runner
              :position 1  ; approaching outermost ICE (1 = first ICE, 0 = at server)
              :server [:hq]}
        :runner {:prompt-state nil}  ; No runner prompt
        :corp {:prompt-state {:msg "Rez Tithe?"
                             :prompt-type "run"
                             :choices []  ; Empty choices = paid ability window
                             :selectable [{:cid 123 :title "Tithe" :rezzed false}]}
               :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed false}]}}}})

      ;; This is the BUG: current code will auto-continue through this
      ;; Expected: detect corp has rez opportunity and PAUSE
      (let [result (ai/continue-run!)]
        (is (= :waiting-for-corp-rez (:status result))
            "Should pause when waiting for corp rez decision")
        (is (= "Waiting for corp to decide: rez Tithe or continue" (:message result))
            "Should show what we're waiting for")))))

(deftest test-corp-has-rez-opportunity-at-approach
  (testing "Detect when corp has rez opportunity at approach-ice phase"
    (let [state (mock-client-state
                 :side "corp"
                 :game-state
                 {:run {:phase "approach-ice"
                        :position 1  ; approaching outermost ICE
                        :server [:hq]}
                  :corp {:prompt-state {:msg "Rez Tithe?"
                                       :prompt-type "run"
                                       :choices []
                                       :selectable [{:cid 123 :title "Tithe" :rezzed false}]}
                         :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed false}]}}}})]

      (is (ai/corp-has-rez-opportunity? state)
          "Should detect corp has rez opportunity at approach-ice"))))

(deftest test-no-rez-opportunity-when-ice-rezzed
  (testing "No rez opportunity when ICE already rezzed"
    (let [state (mock-client-state
                 :side "corp"
                 :game-state
                 {:run {:phase "approach-ice"
                        :position 0
                        :server [:hq]}
                  :corp {:prompt-state {:msg "Paid ability window"
                                       :prompt-type "run"
                                       :choices []}
                         :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed true}]}}}})]

      (is (not (ai/corp-has-rez-opportunity? state))
          "Should NOT detect rez opportunity when ICE already rezzed"))))

(deftest test-no-rez-opportunity-wrong-phase
  (testing "No rez opportunity when not in approach-ice phase"
    (let [state (mock-client-state
                 :side "corp"
                 :game-state
                 {:run {:phase "encounter-ice"  ; Wrong phase
                        :position 0
                        :server [:hq]}
                  :corp {:prompt-state {:msg "Rez Tithe?"
                                       :prompt-type "run"
                                       :choices []
                                       :selectable [{:cid 123 :title "Tithe" :rezzed false}]}
                         :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed false}]}}}})]

      (is (not (ai/corp-has-rez-opportunity? state))
          "Should NOT detect rez opportunity in encounter-ice phase"))))

;; =============================================================================
;; Test: Information Leakage Prevention
;; =============================================================================

(deftest test-must-pause-even-if-cant-afford
  (testing "Must pause at rez decision even if corp can't afford to rez - prevent info leakage"
    (let [state (mock-client-state
                 :side "corp"
                 :credits 0  ; Can't afford to rez
                 :game-state
                 {:run {:phase "approach-ice"
                        :position 1  ; approaching outermost ICE
                        :server [:rd]}
                  :corp {:credit 0  ; Broke
                         :prompt-state {:msg "Rez Archer?"
                                       :prompt-type "run"
                                       :choices []
                                       :selectable [{:cid 456 :title "Archer" :cost 4 :rezzed false}]}
                         :servers {:rd {:ices [{:cid 456 :title "Archer" :cost 4 :rezzed false}]}}}})]

      ;; CRITICAL: Must still pause even though corp can't afford
      ;; Otherwise runner learns "corp is broke" for free
      (is (ai/corp-has-rez-opportunity? state)
          "Must detect rez opportunity even when can't afford (info leakage prevention)"))))

;; =============================================================================
;; Test: Rez Event Detection
;; =============================================================================

(deftest test-detect-rez-in-log
  (testing "Detect when ICE was rezzed from game log"
    (let [log-entries [{:text "Runner runs HQ"}
                       {:text "Corp rezzes Tithe"}  ; <-- This is the rez event
                       {:text "Approaching Tithe"}]
          rez-event (ai/get-rez-event log-entries)]

      (is (some? rez-event)
          "Should find rez event in log")
      (is (= "Corp rezzes Tithe" (:text rez-event))
          "Should return the rez event entry"))))

(deftest test-no-rez-event-in-empty-log
  (testing "No rez event when log has no rez entries"
    (let [log-entries [{:text "Runner runs HQ"}
                       {:text "Approaching ICE"}]
          rez-event (ai/get-rez-event log-entries)]

      (is (nil? rez-event)
          "Should return nil when no rez event"))))

;; =============================================================================
;; Test: extract-run-events reads the NEWEST log entries (issue #52)
;; =============================================================================
;;
;; `log` is chronological. The old code did `(take 3 log)` — the three OLDEST
;; (game-start) entries — so any rez/ability/subs/tag event in the *recent* log
;; was never seen from continue-run!'s handler context. These lock down that the
;; window is the newest entries and is nil-:text safe.

(deftest test-extract-run-events-reads-newest-not-oldest
  (testing "A rez landing in the NEWEST log entries surfaces, despite older noise (#52)"
    (let [log [{:text "Corp starts their turn"}       ; oldest — the old (take 3) window
               {:text "Runner draws a card"}
               {:text "Runner spends [Click] to run HQ"}
               {:text "Approaching Tithe"}
               {:text "Corp rezzes Tithe"}]            ; newest — the actual event
          events (runs/extract-run-events log)]
      (is (some? (:rez-event events))
          "Rez in the newest entries must be detected (was missed when window took oldest 3)")
      (is (= "Corp rezzes Tithe" (:text (:rez-event events)))))))

(deftest test-extract-run-events-detects-ability-fired-tag
  (testing "Ability / subs-fired / tag-damage events are all read from the newest window"
    (let [ability (runs/extract-run-events
                   [{:text "old"} {:text "old"} {:text "old"}
                    {:text "Corp uses Rototurret to trash a program"}])
          ;; Real engine wording from resolve-unbroken-subs! (game/core/ice.clj):
          ;; "resolves N unbroken subroutine on <ice> (...)" — the old matcher
          ;; keyed on "fire", which the engine NEVER logs, so it caught this
          ;; never (#54 false-negative).
          fired   (runs/extract-run-events
                   [{:text "old"} {:text "old"} {:text "old"}
                    {:text "Corp resolves 2 unbroken subroutines on Enigma (\"[subroutine] End the run\" and \"[subroutine] End the run\")"}])
          tag     (runs/extract-run-events
                   [{:text "old"} {:text "old"} {:text "old"}
                    {:text "Runner takes 1 tag"}])]
      (is (some? (:ability-event ability)))
      (is (some? (:fired-event fired)))
      (is (some? (:tag-damage-event tag))))))

;; =============================================================================
;; Test: classifiers reject false positives (issue #54)
;; =============================================================================
;;
;; #52 made the window live, which turned naive substring matching
;; (includes? "rez"/"fire"/"tag"/"damage") into a false-positive hazard: card
;; names and flavor text share those substrings. These pin the word-boundaried,
;; engine-wording-anchored matchers against the concrete traps found in the
;; engine card/log source.

(deftest test-extract-run-events-rejects-false-positives
  (testing "'derez' is not a rez event (word-boundaried, excludes de-rez)"
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Corp uses Chief Slee to derez Ice Wall"}])]
      (is (nil? (:rez-event events))
          "'derez' must not count as a rez — old includes? \"rez\" matched it")))

  (testing "A Runner BREAKING subs is not a subs-fired event"
    ;; break-subroutines-msg logs "use Corroder to break 1 subroutine on X",
    ;; which also contains 'subroutine' — but breaking PREVENTS firing, so it
    ;; must not surface as :fired-event. Anchoring on 'unbroken subroutine'
    ;; distinguishes the two.
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Runner uses Corroder to break 1 subroutine on Ice Wall (\"[subroutine] End the run\")"}])]
      (is (nil? (:fired-event events))
          "Breaking subroutines is the opposite of firing them")))

  (testing "Card name 'Foxfire' does not trip the subs-fired classifier"
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Runner uses Foxfire to trash a card"}])]
      (is (nil? (:fired-event events))
          "'Foxfire' contains 'fire' but is a card name, not a fired sub")))

  (testing "Card name 'Donut Taganes' does not trip the tag classifier"
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Runner installs Donut Taganes"}])]
      (is (nil? (:tag-damage-event events))
          "'Taganes' contains 'tag' as a substring but is not a tag event")))

  (testing "A negated/prevented damage line is not a damage event"
    ;; Real engine lines that mention 'damage' but deal none.
    (doseq [line ["Corp does not do core damage with Zed 1.0"
                  "Runner uses Feedback Filter to prevent 1 net damage"]]
      (let [events (runs/extract-run-events [{:text "old"} {:text "old"} {:text line}])]
        (is (nil? (:tag-damage-event events))
            (str "No damage was dealt: " line)))))

  (testing "The negation guard does NOT swallow a real ability whose effect is prevention"
    ;; "uses <card> to prevent/avoid ..." is a genuine ability activation — the
    ;; ability fired, so it must surface as :ability-event even though its text
    ;; contains 'prevent'. The guard is scoped to state-change events only
    ;; (Codex review of #54; EMP Device is a real run-gated ability).
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Runner uses EMP Device to prevent the Corp from rezzing more than 1 piece of ice for the remainder of the run"}])]
      (is (some? (:ability-event events))
          "Ability activation must survive even when its effect text negates something")
      (is (nil? (:rez-event events))
          "...and 'rezzing' in an ability effect line is not itself a rez event")))

  (testing "A fired sub whose EMBEDDED label contains a negation word still fires"
    ;; The umbrella fired log embeds the subroutine labels (ice.clj), and real
    ;; ICE labels contain 'cannot' (e.g. Whirlpool: 'The Runner cannot jack
    ;; out...'). The sub really fired, so :fired-event must survive — the
    ;; negation guard is NOT applied to fired subs (Codex review of #54).
    (let [events (runs/extract-run-events
                  [{:text "old"} {:text "old"}
                   {:text "Corp resolves 1 unbroken subroutine on Whirlpool (\"[subroutine] The Runner cannot jack out for the remainder of this run\")"}])]
      (is (some? (:fired-event events))
          "A fired sub with 'cannot' in its embedded label must still surface"))))

;; =============================================================================
;; Test: handle-events labels a fired subroutine as :subs-fired, not
;;        :ability-used, when both co-occur in the window (issue #54)
;; =============================================================================
;;
;; A firing subroutine and its own "uses <ice> to ..." effect line can both
;; land in the recent window. :subs-fired is the more specific headline, so
;; handle-events checks it before :ability-used. (All four event statuses pause
;; identically downstream, so this only affects the label — never behaviour.)

(deftest test-handle-events-fired-beats-ability
  (testing "Fired subroutine wins the label over a co-occurring ability line"
    (let [context {:rez-event nil
                   :ability-event {:text "Corp uses Ice Wall to end the run"}
                   :fired-event {:text "Corp resolves 1 unbroken subroutine on Ice Wall"}
                   :tag-damage-event nil}
          result (runs/handle-events context)]
      (is (= :subs-fired (:status result))
          "Subs-fired is more specific than the ability effect line it emits"))))

(deftest test-extract-run-events-tolerates-nil-text
  (testing "A log entry with nil :text does not NPE (defensive, matches sibling fns)"
    (let [log [{:text nil} {:foo :bar} {:text "Corp rezzes Ice Wall"}]]
      (is (= "Corp rezzes Ice Wall"
             (:text (:rez-event (runs/extract-run-events log))))
          "nil / missing :text entries are skipped, not fatal"))))

;; =============================================================================
;; Test: Integration - Full Run with Rez Decision
;; =============================================================================

(deftest test-bug-12-reproduction
  (testing "Bug #12: continue-run must pause at rez decision, not bypass ICE"
    (with-mock-state
      (mock-client-state
       :side "runner"
       :game-state
       {:run {:phase "approach-ice"
              :position 0
              :server [:hq]}
        :runner {:prompt-state nil}  ; Runner waiting
        :corp {:prompt-state {:msg "Rez Tithe?"
                             :prompt-type "run"
                             :choices []
                             :selectable [{:cid 123 :title "Tithe" :rezzed false}]}
               :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed false}]
                             :hand [{:cid 789 :title "Nico Campaign"}]}}}}
       :log [])

      ;; The bug: this currently auto-continues through corp's rez decision
      ;; and accesses HQ without encountering Tithe
      (let [result (ai/continue-run!)]

        ;; Expected behavior: PAUSE at rez decision
        (is (not= :run-complete (:status result))
            "Should NOT complete run - must pause for corp rez decision")

        (is (or (= :waiting-for-opponent (:status result))
                (= :rez-decision-required (:status result)))
            "Should pause with waiting-for-opponent or rez-decision-required status")

        ;; Should NOT have accessed cards
        (is (nil? (:accessed result))
            "Should not have accessed any cards without corp making rez decision")))))

(deftest test-continue-after-corp-chooses-not-to-rez
  (testing "After corp chooses not to rez, continue-run proceeds past unrezzed ICE"
    (with-mock-state
      (mock-client-state
       :side "runner"
       :game-state
       {:run {:phase "movement"  ; Corp continued, now in movement phase
              :position 0
              :server [:hq]}
        :runner {:prompt-state {:msg "Paid ability window" :prompt-type "run" :choices []}}
        :corp {:prompt-state nil
               :servers {:hq {:ices [{:cid 123 :title "Tithe" :rezzed false}]  ; Still unrezzed
                             :hand [{:cid 789 :title "Hedge Fund"}]}}}}
       :log [{:text "Corp does not rez Tithe"}])

      ;; Now continue-run should proceed
      ;; We're in movement phase (past the unrezzed ice)
      ;; Should auto-continue through paid ability window
      (let [result (ai/continue-run!)]
        (is (= :action-taken (:status result))
            "Should auto-continue through paid ability window after corp declined to rez")))))

;; =============================================================================
;; Test: --rez that can't be afforded must not loop forever (polish 2026-06-22)
;;
;; A Corp with `--rez <ice>` whose effective rez cost it can't pay (e.g. a
;; Tread Lightly run adds +3 to every ICE) used to re-send the rez every monitor
;; iteration — the ICE never rezzes, state never changes, and the run wedged
;; until the stuck-detector tripped after 5 spins. handle-corp-rez-strategy now
;; marks the attempt (:rez-attempted-at) and, on the next pass with the ICE
;; still unrezzed, reports "can't afford" once and declines so the run proceeds.
;; =============================================================================

(defn- rez-strategy-ctx
  "Build a handler context for handle-corp-rez-strategy at approach-ice."
  [strategy]
  {:side "corp"
   :run-phase "approach-ice"
   :my-prompt {:msg "Rez Funhouse?" :prompt-type "run" :choices []}
   :strategy strategy
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
   :state {:game-state
           {:run {:phase "approach-ice" :position 1 :server [:hq]}
            :corp {:credit 7
                   :servers {:hq {:ices [{:cid 99 :title "Funhouse" :cost 5 :rezzed false}]}}}}}})

(deftest rez-strategy-first-attempt-sends-rez-and-marks-position
  (testing "first --rez pass sends the rez and reports the attempt position for tracking"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [result (corp-handlers/handle-corp-rez-strategy
                      (rez-strategy-ctx {:rez #{"Funhouse"}}))]
          (is (= :action-taken (:status result)))
          (is (= :auto-rezzed (:action result)))
          (is (= 1 (:rez-attempted-at result))
              "must report the position so the wrapper can persist the attempt")
          (is (some #(= "rez" (:command %)) @sent)
              "should send a rez command on the first attempt"))))))

(deftest rez-strategy-unaffordable-declines-instead-of-looping
  (testing "second pass with ICE still unrezzed declines (can't afford) rather than re-rezzing"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [out (with-out-str
                    (let [result (corp-handlers/handle-corp-rez-strategy
                                  ;; rez-attempted-at already == current position (1)
                                  (rez-strategy-ctx {:rez #{"Funhouse"} :rez-attempted-at 1}))]
                      (is (= :rez-failed-declined (:action result))
                          (str "expected a graceful decline, got: " result))))]
          (is (not-any? #(= "rez" (:command %)) @sent)
              "must NOT re-send a rez command when the prior attempt failed")
          (is (some #(= "continue" (:command %)) @sent)
              "should continue past the unrezzed ICE so the run proceeds")
          (is (re-find #"(?i)can't afford|did not take" out)
              (str "should explain why it declined, got: " out)))))))

;; =============================================================================
;; Test: --rez "X" must PAUSE on an unrezzed ICE that is NOT in the whitelist,
;; not silently auto-decline it (marquee g3 finding, forum [112]).
;;
;; On a multi-ICE server the Corp commits `--rez "Palisade"` (outer). When the
;; Runner reaches the inner unrezzed Tithe, the old :else branch sent `continue`
;; and returned :auto-declined-rez WITHOUT handing control back — so the Corp
;; never got to rez/fire its inner ICE. That violates the --persistent contract
;; ("returns to you for a real rez/fire decision"): a 2nd unrezzed ICE the Corp
;; hasn't spoken to IS a real decision. It now pauses (:decision-required) like
;; the no-strategy approach-ice path, so the inner ICE gets its own decision.
;; =============================================================================

(defn- rez-strategy-ctx-ice
  "Like rez-strategy-ctx but with a named, unrezzed ICE being approached."
  [strategy ice-title]
  {:side "corp"
   :run-phase "approach-ice"
   :my-prompt {:msg (str "Rez " ice-title "?") :prompt-type "run" :choices []}
   :strategy strategy
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000002")
   :state {:game-state
           {:run {:phase "approach-ice" :position 1 :server [:hq]}
            :corp {:credit 7
                   :servers {:hq {:ices [{:cid 77 :title ice-title :cost 1 :rezzed false}]}}}}}})

(deftest rez-strategy-unlisted-unrezzed-ice-pauses-for-decision
  (testing "an unrezzed ICE not in the --rez whitelist pauses (returns a rez decision) instead of silently auto-declining"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [r (corp-handlers/handle-corp-rez-strategy
                   ;; whitelist names Palisade; the run is approaching an unrezzed Tithe
                   (rez-strategy-ctx-ice {:rez #{"Palisade"}} "Tithe"))]
            (is (= :decision-required (:status r))
                (str "an unrezzed ICE outside the --rez list is a real rez decision; must pause, got: " r))
            (is (= "Tithe" (:ice r))
                "should name the ICE the Corp must decide on")))
        (is (not-any? #(= "continue" (:command %)) @sent)
            "must NOT silently pass priority — pausing returns control to the Corp to decide on this ICE")))))

(deftest rez-strategy-already-rezzed-unlisted-ice-still-continues
  (testing "an ALREADY-rezzed ICE outside the --rez list just continues (no decision needed)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [ctx (-> (rez-strategy-ctx-ice {:rez #{"Palisade"}} "Tithe")
                      (assoc-in [:state :game-state :corp :servers :hq :ices 0 :rezzed] true))]
          (with-out-str
            (let [r (corp-handlers/handle-corp-rez-strategy ctx)]
              (is (= :action-taken (:status r))
                  (str "a rezzed unlisted ICE needs no decision; should continue, got: " r))))
          (is (some #(= "continue" (:command %)) @sent)
              "a rezzed ICE the Corp isn't rezzing should pass priority and proceed"))))))

;; =============================================================================
;; Test: `continue` is refused at an unbroken-sub encounter — the invariant the
;; #92 display fix relies on. The prompt/diagnose surfaces now steer a Runner
;; with unbroken subs to break/tank/jack-out instead of `continue`; those hints
;; are only truthful if the seat's `continue` genuinely cannot pass here.
;;
;; This section once claimed to FALSIFY a review finding (GPT-5.6 Sol, #92 panel)
;; that the decline hint is wrong after the Corp has passed the encounter. That
;; claim has itself been falsified (#160, second Sol panel) and the reasoning is
;; worth keeping because it was subtly wrong in an instructive way.
;;
;; What it got right: handle-runner-encounter-ice DID read run-level :no-action,
;; set-phase does reset that to false on entering encounter-ice, and
;; `continue :encounter-ice` only ever writes the ENCOUNTER-level passer. So the
;; seat's corp-passed? was indeed false for the whole encounter.
;;
;; What it got wrong: it concluded the HINT was therefore correct — reasoning
;; from what our client happened to do, not from what the engine does. The engine
;; ends the encounter on our continue when the other side is the recorded passer,
;; without looking at the subroutines at all; the Runner walks past unbroken subs
;; for free. Proven, rather than argued, in
;; game.ai-forced-encounter-wire-test/a-continue-after-the-opponent-passed-ends-
;; the-encounter-with-subs-unfired. The old behaviour was a stall in the one
;; encounter state that has a free exit, and the seat was told the exit did not
;; exist. The reads are now encounter-level on both sides of that question.
;; =============================================================================

(defn- runner-encounter-ctx-state
  "Runner mid-encounter on rezzed R&D ICE with `subs`. `encounter-passer` sets
   the ENCOUNTER-level passer ([:encounters :no-action]) — the field the engine
   actually tracks during an encounter (runs.clj:426). Run-level :no-action is
   held false, as the engine keeps it (set-phase resets it on phase entry)."
  ([subs encounter-passer] (runner-encounter-ctx-state subs encounter-passer 55))
  ([subs encounter-passer cid]
  (let [whitespace {:cid cid :title "Whitespace" :rezzed true :subroutines subs}]
  {:connected true
   :uid "test-user"
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
   :side "runner"
   :game-state {:active-player "runner"
                ;; :encounter-count is always stamped by encounters-summary; a
                ;; nil :no-action is DROPPED by select-non-nil-keys, so a
                ;; nobody-has-passed encounter really is just {:encounter-count 1
                ;; :ice <card>} on the wire (guest panel, 3rd pass — the old
                ;; fixture wrote {:no-action nil}, which the engine cannot
                ;; produce). :ice is ALWAYS present for an installed, rezzed
                ;; card — encounter-ice-summary drops it only when get-card
                ;; cannot resolve the card. This fixture used to omit it and
                ;; reached Whitespace through core/encountered-ice's positional
                ;; fallback, which #198 removed for exactly that payload.
                :encounters (cond-> {:encounter-count 1 :ice whitespace}
                              encounter-passer (assoc :no-action encounter-passer))
                :run {:phase "encounter-ice" :position 1
                      :server [:rd] :no-action false}
                :runner {:credit 5 :click 2
                         :prompt-state {:msg "You are encountering Whitespace"
                                        :prompt-type "run"}}
                :corp {:credit 5
                       :servers {:rd {:ices [whitespace]}}}}})))

(def ^:private two-unbroken-subs
  [{:label "Make the Runner lose 3 [Credits]" :broken false :fired false}
   {:label "End the run if the Runner has 6 [Credits] or less" :broken false :fired false}])

(deftest encounter-with-unbroken-subs-refuses-continue
  (testing "at an encounter with unbroken subs, continue-run! surfaces a fire
            decision and sends NO continue — the #92 decline hint is truthful"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (runner-encounter-ctx-state two-unbroken-subs nil)
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (= :fire-decision-required (:status r))
                  (str "continue must be refused (a break/tank decision), got: " r))))
          (is (not-any? #(= "continue" (:command %)) @sent)
              "no continue may reach the engine while unbroken subs remain"))))))

(defn- signal-log
  "A log carrying the current-encounter marker for Whitespace, optionally followed
   by the Runner's tank signal — which is what runner-signaled-let-fire? demands:
   a signal MORE RECENT than this ice's encounter marker."
  [signalled?]
  (cond-> [{:text "ai-runner encounters Whitespace protecting R&D at position 1."}]
    signalled? (conj {:text "ai-runner indicates to fire all unbroken subroutines on Whitespace."})))

(deftest tank-signal-latch-defers-to-the-shared-log
  ;; The AUTOMATIC re-send was DELETED, and these assertions changed with it —
  ;; not to fit the code, but because a third review round found the mechanism
  ;; unimplementable on the primitive available. The budget was keyed on
  ;; core/encounter-key, which is a card :cid that its own docstring says is NOT
  ;; an encounter identity: two encounters of the same physical card share it, so
  ;; a first encounter that spent the budget starved the second — the very wedge
  ;; the budget existed to prevent. Wrong four ways across three rounds (before
  ;; the send, on socket acceptance, then this) is the project's signal to delete
  ;; the mechanism and file the missing primitive.
  ;;
  ;; What survives needs no identity: the shared LOG — the artefact the Corp
  ;; actually reads — decides whether we have signalled, so an undelivered signal
  ;; is DETECTED and REPORTED instead of latching as success. The seat is a model
  ;; and can re-issue `tank`; an honest report beats an automatic recovery that
  ;; has been wrong every time it has been written.
  (testing "a REFUSED send is reported as refused, and does not pass silently"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) false)]
        (with-mock-state (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil)
                                   [:game-state :log] (signal-log false))
          (runner-handlers/reset-state!)
          (runs/set-strategy! {:tank #{"Whitespace"}})
          (let [out (with-out-str (ai/continue-run!))]
            (is (clojure.string/includes? out "REFUSED")
                (str "a signal the socket would not take must be reported, got: " out)))
          (is (= 1 (count (filter #(= "system-msg" (:command %)) @sent))))
          (runs/reset-strategy!)))))
  (testing "an ACCEPTED send that never reaches the log is CAUGHT on the next tick —
            socket acceptance is not delivery, and this is game B's state. The seat
            is told, and told what to do, rather than being left to wait forever."
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil)
                                   [:game-state :log] (signal-log false))
          (runner-handlers/reset-state!)
          (runs/set-strategy! {:tank #{"Whitespace"}})
          (with-out-str (ai/continue-run!))
          (let [out (with-out-str (ai/continue-run!))]
            (is (clojure.string/includes? out "NOT appeared in the shared log")
                (str "the undelivered signal must be named, got: " out))
            (is (clojure.string/includes? out "umpire-ping")
                (str "and the seat given the sanctioned escalation, got: " out))
            (is (clojure.string/includes? out "not a slow opponent")
                (str "and told this is harness trouble — the distinction it could not"
                     " make for itself in game B, got: " out)))
          (is (= 1 (count (filter #(= "system-msg" (:command %)) @sent)))
              (str "no automatic re-send: the mechanism was deleted, got: " @sent))
          (runs/reset-strategy!)))))
  (testing "once the signal IS in the shared log, nothing is sent and nothing is
            warned about — the Corp can see it, which is the whole question"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil)
                                   [:game-state :log] (signal-log true))
          (runner-handlers/reset-state!)
          (runs/set-strategy! {:tank #{"Whitespace"}})
          (let [outs (doall (for [_ (range 3)] (with-out-str (ai/continue-run!))))]
            (is (empty? (filter #(= "system-msg" (:command %)) @sent))
                (str "a landed signal must not be re-sent, got: " @sent))
            (is (not-any? #(clojure.string/includes? % "NOT appeared") outs)
                "and must not be warned about"))
          (runs/reset-strategy!))))))

(deftest tank-signal-is-keyed-by-the-log-index-of-our-own-send
  ;; The latch's job is "do not re-send a signal that is already on its way". It
  ;; kept being asked a question no primitive here can answer — WHICH ENCOUNTER
  ;; did I last signal? — and every key tried for it was wrong in a different
  ;; state: :position collapsed two forced encounters (#160), the card :cid
  ;; collapsed two encounters of one card (#195 round 3), the ice TITLE collapsed
  ;; two different cards with the same name (round 4). The identity that exists is
  ;; temporal: the log index our own line would occupy. These pin all four states.
  (let [enc-marker {:text "ai-runner encounters Whitespace protecting R&D at position 1."}
        break-line {:text "ai-runner pays 2 [Credits] to break 1 subroutine on Whitespace."}
        ctx (fn ctx-fn
              ([log] (ctx-fn log 55))
              ([log cid] (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil cid)
                                   [:game-state :log] log)))
        sys-msgs #(count (filter (fn [m] (= "system-msg" (:command m))) %))]
    (testing "a SECOND encounter of the SAME card gets its own signal — the enc-1
              line landed at or after our mark, so the channel is proven working"
      (let [sent (atom [])]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx [enc-marker])
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (with-out-str (ai/continue-run!)))
          (with-mock-state (ctx (conj (signal-log true) enc-marker))
            (let [out (with-out-str (ai/continue-run!))]
              (is (= 2 (sys-msgs @sent))
                  (str "the second encounter needs its own signal, got: " @sent))
              (is (not (clojure.string/includes? out "NOT appeared in the shared log"))
                  (str "and must not be reported as harness trouble, got: " out))))
          (runs/reset-strategy!))))
    (testing "a signal SUPERSEDED by a later break is sent again — the Corp reads
              recency, so an out-of-date signal is no signal at all"
      (let [sent (atom [])]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx [enc-marker])
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (with-out-str (ai/continue-run!)))
          (with-mock-state (ctx (conj (signal-log true) break-line))
            (with-out-str (ai/continue-run!))
            (is (= 2 (sys-msgs @sent))
                (str "a superseded signal must be re-sent, got: " @sent)))
          (runs/reset-strategy!))))
    (testing "a DIFFERENT card with the SAME title gets its own signal — a title
              is not a card, and the second Whitespace was never signalled"
      (let [sent (atom [])]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx [enc-marker] 55)
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (with-out-str (ai/continue-run!)))
          ;; The outer copy's signal never landed; the inner copy is a different
          ;; card and owes nothing to that.
          (with-mock-state (ctx [enc-marker] 56)
            (let [out (with-out-str (ai/continue-run!))]
              (is (= 2 (sys-msgs @sent))
                  (str "the second CARD needs its own signal, got: " @sent))
              (is (not (clojure.string/includes? out "NOT appeared in the shared log"))
                  (str "and is not evidence of harness trouble, got: " out))))
          (runs/reset-strategy!))))
    (testing "a landed signal pushed out of the recency window is still OUR send —
              twenty unrelated log lines must not become a harness-trouble report"
      (let [sent (atom [])
            filler (vec (for [i (range 25)] {:text (str "ai-corp says something " i)}))]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx [enc-marker])
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (with-out-str (ai/continue-run!)))
          (with-mock-state (ctx (into (conj (signal-log true) enc-marker) filler))
            (let [out (with-out-str (ai/continue-run!))]
              (is (not (clojure.string/includes? out "NOT appeared in the shared log"))
                  (str "a delivered signal is delivered however old it is, got: " out))))
          (runs/reset-strategy!))))
    (testing "a delivered signal that is still CURRENT is not re-sent, however many
              unrelated log lines have piled up behind it — the recency rule is the
              break/encounter markers, never a line count"
      (let [sent (atom [])
            filler (vec (for [i (range 25)] {:text (str "ai-corp says something " i)}))]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx (into (signal-log true) filler))
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (let [out (with-out-str (ai/continue-run!))]
              (is (zero? (sys-msgs @sent))
                  (str "the Corp can still see the signal; nothing to send, got: " @sent))
              (is (not (clojure.string/includes? out "re-signalling"))
                  (str "and it is not stale, got: " out))))
          (runs/reset-strategy!))))
    (testing "a DIVERGED mirror is not evidence of a lost signal — a diff that did
              not apply leaves our log behind the server's, and the entry we are
              looking for may be in the diff we dropped"
      (let [sent (atom [])]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx [enc-marker])
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (with-out-str (ai/continue-run!)))
          (with-mock-state (assoc (ctx [enc-marker]) :diff-mismatch true)
            (let [out (with-out-str (ai/continue-run!))]
              (is (not (clojure.string/includes? out "NOT appeared in the shared log"))
                  (str "a stale mirror cannot testify to what the Corp sees, got: " out))
              (is (clojure.string/includes? out "resync is pending")
                  (str "and the seat is told why we are holding, got: " out))
              (is (= 1 (sys-msgs @sent))
                  (str "and nothing is re-sent into it, got: " @sent))))
          (runs/reset-strategy!))))
    (testing "an accepted send that is never delivered stops after ONE re-send
              attempt — a stale line from an earlier encounter must not license
              an unbounded retry loop"
      (let [sent (atom [])
            ;; enc 1 signalled and landed, enc 2 opened: the re-send is licensed
            ;; once. It never lands, so nothing licenses another.
            log (conj (signal-log true) enc-marker)]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-mock-state (ctx log)
            (runner-handlers/reset-state!)
            (runs/set-strategy! {:tank #{"Whitespace"}})
            (let [outs (doall (for [_ (range 5)] (with-out-str (ai/continue-run!))))]
              (is (= 1 (sys-msgs @sent))
                  (str "exactly one re-send, not one per tick, got: " @sent))
              (is (= 1 (count (filter #(clojure.string/includes? % "NOT appeared in the shared log") outs)))
                  (str "reported ONCE per send, not once per loop tick, got: "
                       (count (filter #(clojure.string/includes? % "NOT appeared") outs))))))
          (runs/reset-strategy!))))))

(deftest encounter-with-corp-as-passer-takes-the-free-exit
  (testing "#160: with the Corp recorded as the encounter passer, our continue
            ENDS the encounter and the unbroken subs never fire (engine:
            game.core.runs `continue :encounter-ice`, pinned in
            game.ai-forced-encounter-wire-test). This test asserted the exact
            opposite until the engine was asked — it reasoned from what our
            client happened to do. The seat takes the pass; the forgone break
            (Hippo) is #165, and it is a value question, not a deadlock."
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (runner-encounter-ctx-state two-unbroken-subs "corp")
          (runner-handlers/reset-state!)
          (with-out-str (ai/continue-run!))
          (is (some #(= "continue" (:command %)) @sent)
              (str "the closing pass is free here and must be sent, got: " @sent))
          (runner-handlers/reset-state!)))))
  (testing "and while the Corp has NOT passed, continue is still refused (#92 unchanged)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (runner-encounter-ctx-state two-unbroken-subs nil)
          (runner-handlers/reset-state!)
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (= :fire-decision-required (:status r))
                  (str "the window is still open on both sides, got: " r))))
          (is (not-any? #(= "continue" (:command %)) @sent))
          (runner-handlers/reset-state!))))))

;; =============================================================================
;; Test: monitor-run --persistent must NOT drop the defender loop after a rez
;; commit (#36, cross-model marquee g1).
;;
;; The --rez auto-rez returns :action-taken, but the NEXT iteration sees
;; "Corp rezzes X" in the log and handle-events returns :ice-rezzed. That
;; status is terminal-status? — correct for hand-driven monitor-run (pausing to
;; show the user IS the point), but in --persistent mode it dropped the loop
;; after the Corp's OWN rez, leaving the Runner holding priority at a window the
;; Corp was no longer watching (soft deadlock; the Runner could only recover by
;; jacking out, abandoning HQ pressure). The --persistent contract is "wakes
;; only for a real rez/fire/access decision or run end", so a notable event must
;; NOT terminate the persistent loop while the run is still active.
;; =============================================================================

(defn- scripted-continue-run
  "A continue-run! stand-in that pops one scripted result per call (clamping to
   the last once exhausted) and records the call count."
  [results call-count]
  (fn [& _]
    (let [i @call-count]
      (swap! call-count inc)
      (nth results i (last results)))))

(defn- run-active-corp-state []
  (mock-client-state
   :side "corp"
   :game-state {:run {:phase "approach-ice" :position 1 :server [:hq]}
                :corp {:prompt-state nil}
                :runner {:prompt-state nil}
                :log []}))

(deftest persistent-monitor-survives-own-rez-event
  (testing "--persistent rides through its own :ice-rezzed event and terminates only on run end (#36)"
    (let [calls (atom 0)
          ;; iteration 1: the rez event the loop's own auto-rez produced;
          ;; iteration 2: the run finishes. Persistent mode must ride through #1.
          script [{:status :ice-rezzed :wake-reason :ice-rezzed}
                  {:status :run-complete :wake-reason :run-complete}]]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true)]
              (is (= :run-complete (:status result))
                  (str "persistent loop must ride through its own rez event to run end, got: " result))
              (is (>= @calls 2)
                  "loop must have continued past the :ice-rezzed iteration to reach run-complete"))))))))

(deftest hand-driven-monitor-still-pauses-on-rez-event
  (testing "without --persistent, an :ice-rezzed event is still terminal (hand-driven pause is the point)"
    (let [calls (atom 0)
          script [{:status :ice-rezzed :wake-reason :ice-rezzed}
                  {:status :run-complete :wake-reason :run-complete}]]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)]
          (with-out-str
            (let [result (runs/auto-continue-loop!)]   ; non-persistent
              (is (= :ice-rezzed (:status result))
                  (str "hand-driven monitor-run must still pause on a rez event, got: " result))
              (is (= 1 @calls)
                  "should stop after the first (rez-event) iteration"))))))))

(deftest persistent-monitor-still-pauses-on-real-decision
  (testing "--persistent still terminates on a genuine rez DECISION (not a should-pause-for-event? status)"
    (let [calls (atom 0)
          script [{:status :decision-required :wake-reason :rez-ice :ice "Tithe"}]]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true)]
              (is (= :decision-required (:status result))
                  (str "a real rez decision must still wake the persistent seat, got: " result))
              (is (= 1 @calls)
                  "should return immediately on the decision"))))))))

;; Spin-safety (Codex review of #36): a degenerate event that NEVER advances —
;; continue-run! keeps returning :ice-rezzed with the run still active and the
;; log unchanged — must NOT livelock the persistent loop. Because the event
;; branch advances `iteration`, the max-iterations backstop bounds it. (In real
;; play this never happens — the run moves and the rez line scrolls out of the
;; 3-entry recent-log window, or the next status is :waiting-for-opponent — but
;; the bound must hold regardless.)
(deftest persistent-monitor-event-spin-is-bounded-by-max-iterations
  (testing "a never-advancing :ice-rezzed in --persistent terminates via the max-iterations backstop, not a livelock"
    (let [calls (atom 0)
          ;; Always :ice-rezzed, run never ends — the pathological case.
          always-rezzed (fn [& _] (swap! calls inc) {:status :ice-rezzed :wake-reason :ice-rezzed})]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! always-rezzed
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      ;; keep the test fast: tiny delay, low ceiling
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true :max-iterations 5)]
              (is (= :max-iterations (:status result))
                  (str "an unending event must hit the max-iterations backstop, got: " result))
              (is (<= @calls 6)
                  (str "must be bounded near max-iterations, not spinning unbounded; calls=" @calls)))))))))

;; =============================================================================
;; Test: monitor-run --persistent must RETURN on this seat's own on-steal/on-score
;; agenda-trigger prompt, not sleep on it until the 300s timeout (#43, cross-model
;; marquee g1 terminal wedge).
;;
;; When the Runner steals an agenda with an on-steal Corp ability (e.g. Send a
;; Message: "you may rez a piece of ice, ignoring all costs"), the engine opens a
;; CORP `select` prompt. If all Corp ICE are already rezzed the prompt has no
;; selectable targets and only an implicit Done — so has-real-decision? is false
;; and handle-real-decision doesn't fire. handle-waiting-for-opponent then labels
;; it an opponent-wait via the :no-action heuristic (which ignores that the CORP
;; itself is holding the prompt). In --persistent mode the loop slept & rechecked
;; that "wait" forever, hitting the 300000ms timeout, while the Runner was hard-
;; blocked on "Waiting for Corp to resolve pending triggers" and eventually gave
;; up (game stranded at Corp 6 – Runner 5). The persistent loop must instead
;; surface such a seat-owned trigger prompt as a decision.
;; =============================================================================

(defn- corp-state-with-prompt
  "Run-active Corp mock state carrying a given Corp prompt-state."
  [corp-prompt]
  (mock-client-state
   :side "corp"
   :game-state {:run {:phase "access" :position 0 :server [:remote1]}
                :corp {:prompt-state corp-prompt}
                :runner {:prompt-state {:msg "Waiting for Corp to resolve pending triggers"
                                        :prompt-type "waiting"}}
                :log []}))

(deftest persistent-monitor-returns-on-corp-on-steal-trigger-prompt
  (testing "--persistent surfaces the Corp's own on-steal trigger select prompt as a decision instead of looping to timeout (#43)"
    (let [calls (atom 0)
          ;; continue-run! mislabels the trigger as an opponent wait
          ;; (handle-waiting-for-opponent via the :no-action heuristic).
          script [{:status :waiting-for-opponent :wake-reason :waiting-for-opponent}]]
      (with-mock-state (corp-state-with-prompt
                        {:msg "Choose a target for Send a Message"
                         :prompt-type "select"
                         :choices []
                         :selectable []})   ; no valid rez targets — all ICE already rezzed
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :timeout-ms 2000
                                                   :persistent-wait-delay-ms 0)]
              (is (= :decision-required (:status result))
                  (str "persistent loop must return the Corp's own trigger as a decision, not timeout, got: " result))
              (is (= 1 @calls)
                  "should return on the first waiting status that reveals our pending trigger"))))))))

(deftest persistent-monitor-empty-wait-without-trigger-still-rides-through
  (testing "--persistent with NO seat-owned prompt still sleeps through an empty opponent wait to run end (no #43 false positive)"
    (let [calls (atom 0)
          script [{:status :waiting-for-opponent :wake-reason :waiting-for-opponent}
                  {:status :run-complete :wake-reason :run-complete}]]
      (with-mock-state (corp-state-with-prompt nil)   ; Corp holds no prompt
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :persistent-wait-delay-ms 0)]
              (is (= :run-complete (:status result))
                  (str "an empty opponent wait with no seat prompt must ride through to run end, got: " result))
              (is (>= @calls 2)
                  "must recheck past the empty wait to reach run-complete"))))))))

(deftest persistent-monitor-normal-defender-wait-rides-through
  (testing "the normal Corp defender wait (passed priority mid-encounter, holding a 'run' window) is NOT a trigger decision — persistent rides through (no #36/#42 regression)"
    (let [calls (atom 0)
          script [{:status :waiting-for-opponent :wake-reason :waiting-for-opponent}
                  {:status :run-complete :wake-reason :run-complete}]]
      ;; Representative shape of "Corp passed, waiting for Runner to break ICE":
      ;; mid-encounter run, Corp already passed (:no-action corp), holding the
      ;; run paid-ability window (prompt-type "run"). This is exactly the window
      ;; the persistent loop must sleep through, not surface as a decision.
      (with-mock-state
        (mock-client-state
         :side "corp"
         :game-state {:run {:phase "encounter-ice" :position 1 :server [:hq] :no-action "corp"}
                      :corp {:prompt-state {:msg "Paid ability window" :prompt-type "run"
                                            :choices [] :selectable []}}
                      :runner {:prompt-state nil}
                      :log []})
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :persistent-wait-delay-ms 0)]
              (is (= :run-complete (:status result))
                  (str "a normal defender wait must ride through to run end, not return a decision, got: " result))
              (is (>= @calls 2)
                  "must recheck past the empty defender wait to reach run-complete"))))))))

(deftest persistent-monitor-run-type-window-is-not-a-trigger-decision
  (testing "a Corp 'run'-type paid-ability window during an opponent wait is NOT a seat-owned trigger — rides through (no #43 false positive)"
    (let [calls (atom 0)
          script [{:status :waiting-for-opponent :wake-reason :waiting-for-opponent}
                  {:status :run-complete :wake-reason :run-complete}]]
      (with-mock-state (corp-state-with-prompt
                        {:msg "Paid ability window" :prompt-type "run" :choices [] :selectable []})
        (with-redefs [runs/continue-run! (scripted-continue-run script calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :persistent-wait-delay-ms 0)]
              (is (= :run-complete (:status result))
                  (str "a 'run'-type window must not be mistaken for a trigger decision, got: " result))
              (is (>= @calls 2)
                  "must recheck past the empty run-window wait to reach run-complete"))))))))

;; =============================================================================
;; Test: --no-rez must DECLINE the pre-access server-upgrade window instead of
;; re-waking every iteration (#57, cross-model marquee g1, Opus Corp).
;;
;; At the pre-access "Server upgrade decision" window (an unrezzed Upgrade in the
;; attacked server, e.g. Manegarm Skunkworks), handle-corp-server-upgrade-decision
;; used to return :decision-required UNCONDITIONALLY — it never consulted the run
;; strategy. So an autonomous Corp seat running `monitor-run --persistent --no-rez`
;; (a standing "decline everything" commitment) got the identical window
;; re-presented every iteration; only a raw pass advanced the run — a wedge risk
;; in an un-babysat game. --no-rez must now fall through (nil) so the normal
;; empty-run-window auto-pass advances past the upgrade, exactly like an
;; approach-ice rez window under --no-rez. The default (no strategy) wake is
;; preserved so a meaningful pre-access rez is never silently skipped.
;; =============================================================================

(defn- server-upgrade-ctx
  "Handler context at a pre-access server-upgrade window (an unrezzed upgrade in
   the attacked remote), carrying the given run strategy."
  [strategy]
  {:side "corp"
   :strategy strategy
   :state {:game-state
           {:run {:phase "movement" :position 0 :server [:remote1]}
            :corp {:prompt-state {:msg "You may use paid abilities"
                                  :prompt-type "run" :choices [] :selectable []}
                   :servers {:remote1 {:content [{:cid 10 :title "Manegarm Skunkworks"
                                                  :type "Upgrade" :rezzed false}]}}}
            :runner {:prompt-state nil}
            :log []}}})

(deftest server-upgrade-window-wakes-by-default
  (testing "with no rez strategy, the pre-access upgrade window still wakes the seat (unchanged)"
    (with-out-str
      (let [r (corp-handlers/handle-corp-server-upgrade-decision (server-upgrade-ctx {}))]
        (is (= :decision-required (:status r))
            (str "an unrezzed pre-access upgrade must still wake by default, got: " r))
        (is (= "Manegarm Skunkworks" (:card r))
            "should name the upgrade the Corp must decide on")))))

(deftest server-upgrade-window-no-rez-declines-instead-of-looping
  (testing "--no-rez falls through (nil) so the normal auto-pass advances the run, not re-waking forever (#57)"
    (with-out-str
      (let [r (corp-handlers/handle-corp-server-upgrade-decision
               (server-upgrade-ctx {:no-rez true}))]
        (is (nil? r)
            (str "--no-rez is a standing decline; the upgrade handler must fall through "
                 "to the empty-window auto-pass, got: " r))))))

;; Chain-level lock (Codex review of #57): the handler-in-isolation tests above
;; prove it falls through, but the point of falling through is that the REST of
;; the continue-run! chain then does the right thing in both priority states.
;; These drive the full chain via ai/continue-run! "--no-rez" at the pre-access
;; upgrade window:
;;   (a) Runner has NOT yet passed (:no-action nil) → Corp must WAIT, not
;;       auto-pass into access ahead of the Runner's own pre-access window.
;;   (b) Runner HAS passed (:no-action "runner") → Corp auto-passes the empty
;;       window, advancing the run — the actual decline that was looping (#57).

(defn- upgrade-window-state
  "Runner running a remote holding an unrezzed upgrade, parked at the pre-access
   empty run window. :no-action controls who has already passed priority."
  [no-action]
  (mock-client-state
   :side "corp"
   :game-state
   {:run (cond-> {:phase "movement" :position 0 :server [:remote1]}
           no-action (assoc :no-action no-action))
    :corp {:prompt-state {:msg "You may use paid abilities"
                          :prompt-type "run" :choices [] :selectable []}
           :servers {:remote1 {:content [{:cid 10 :title "Manegarm Skunkworks"
                                          :type "Upgrade" :rezzed false}]}}}
    :runner {:prompt-state nil}
    :log []}))

(deftest no-rez-upgrade-chain-waits-before-runner-passes
  (testing "--no-rez at the upgrade window waits for the Runner (does not race ahead into access) when Runner hasn't passed (#57)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (upgrade-window-state nil)   ; fresh window, nobody passed
          (with-out-str
            (let [r (ai/continue-run! "--no-rez")]
              (is (not= :decision-required (:status r))
                  (str "must not re-present the upgrade decision under --no-rez, got: " r))
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "must NOT pass Corp priority before the Runner has passed its own pre-access window"))))))))

(deftest no-rez-upgrade-chain-auto-passes-after-runner-passes
  (testing "--no-rez at the upgrade window auto-passes once the Runner has passed, advancing the run (#57)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (upgrade-window-state "runner")   ; Runner already passed
          (with-out-str
            (let [r (ai/continue-run! "--no-rez")]
              (is (= :action-taken (:status r))
                  (str "Corp must auto-pass the empty upgrade window once it holds priority, got: " r))
              (is (some #(= "continue" (:command %)) @sent)
                  "the decline is a real priority pass — a continue must reach the engine"))))))))

;; =============================================================================
;; Test: monitor-run --persistent wakes on an explicit opponent `ping` chat
;; nudge (#50 recovery net). `wait` (wait-for-relevant-diff) already wakes on a
;; ping; the persistent defender loop must too, so a seat parked mid-run at an
;; empty priority window the opponent believes is ours can be un-stalled by the
;; opponent pinging. The ping returns control (:ping) — it does NOT auto-advance
;; the run.
;; =============================================================================

(defn- continue-then-log
  "continue-run! stand-in: on its FIRST call appends `chat-line` to the game log
   (simulating an opponent chat message arriving during the wait) and reports an
   empty opponent-priority wait; subsequent calls report run-complete so a loop
   that does NOT wake on the message still terminates."
  [chat-line call-count]
  (fn [& _]
    (let [i @call-count]
      (swap! call-count inc)
      (if (zero? i)
        (do
          (swap! state/client-state update-in [:game-state :log]
                 ;; #334: chat as game.core.say/say writes it — an author MAP and a
                 ;; bare body. The old {:text "AI_Runner: ping"} was a shape the
                 ;; engine never produces.
                 (fnil conj []) {:user {:username "ai-runner"} :text chat-line})
          {:status :waiting-for-opponent :wake-reason :waiting-for-opponent})
        {:status :run-complete :wake-reason :run-complete}))))

(deftest persistent-monitor-wakes-on-opponent-ping
  (testing "--persistent returns :ping when an opponent ping arrives during an empty priority-window wait (#50)"
    (let [calls (atom 0)]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! (continue-then-log "ping" calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :persistent-wait-delay-ms 0)]
              (is (= :ping (:status result))
                  (str "an opponent ping during a persistent wait must wake the loop, got: " result))
              (is (= 1 @calls)
                  "must return on the ping without rechecking into another continue-run! call"))))))))

(deftest persistent-monitor-ignores-non-ping-chat
  (testing "--persistent does NOT wake on ordinary opponent chit-chat with no 'ping' token (no #50 false positive)"
    (let [calls (atom 0)]
      (with-mock-state (run-active-corp-state)
        (with-redefs [runs/continue-run! (continue-then-log "AI_Runner: good luck" calls)
                      basic/check-auto-end-turn! (fn [] nil)
                      runner-handlers/reset-state! (fn [] nil)
                      core/quick-delay 0]
          (with-out-str
            (let [result (runs/auto-continue-loop! :persistent true
                                                   :persistent-wait-delay-ms 0)]
              (is (= :run-complete (:status result))
                  (str "ordinary chat must be slept through to run end, not woken on, got: " result))
              (is (>= @calls 2)
                  "must recheck past the chat message to reach run-complete"))))))))

;; =============================================================================
;; Test: run-initiation both-pass window auto-advances (#31, step 1)
;; =============================================================================
;; The initiation window is a both-must-pass window with no run-start paid
;; ability either side uses in System Gateway. `run!` sends the Runner's first
;; continue by default, so the Runner passes (:no-action "runner"). The Corp
;; then becomes the ACTIVE player at an empty initiation window with NO prompt —
;; so `can-auto-continue?` (which requires a "run" prompt) never fires, no
;; handler matches, and continue-run! falls through to handle-unexpected-state,
;; returning a FALSE :waiting-for-opponent. Both seats then wait on each other:
;; the #31 initiation wedge. The fix auto-passes the initiation window whenever
;; the send_command seat is the active player (should-i-act?) with no real
;; decision — it only ever passes its OWN window, never acts for the opponent.
;; =============================================================================

(defn- initiation-state
  "A run parked at the initiation window. `no-action` controls who has already
   passed priority. Neither side has a run prompt (initiation surfaces none)."
  [side no-action]
  (mock-client-state
   :side side
   :game-state
   {:run (cond-> {:phase "initiation" :position 1 :server [:hq]}
           no-action (assoc :no-action no-action))
    :corp {:prompt-state nil}
    :runner {:prompt-state nil}
    :log []}))

(deftest initiation-corp-active-auto-passes
  (testing "Corp auto-passes the empty initiation window once it holds priority — the #31 wedge (Runner passed, Corp is active, no prompt)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (initiation-state "corp" "runner")   ; Runner already passed
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (= :action-taken (:status r))
                  (str "Corp holds priority at an empty initiation window and must pass to advance, got: " r))
              (is (some #(= "continue" (:command %)) @sent)
                  "a real continue must reach the engine — this is the second pass that advances initiation"))))))))

(deftest initiation-runner-active-auto-passes
  (testing "Runner auto-passes a fresh initiation window (active player acts first, no prompt) — symmetric with the Corp path"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (initiation-state "runner" nil)   ; fresh window, nobody passed
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (= :action-taken (:status r))
                  (str "Runner is the active player at a fresh initiation window and passes its own window, got: " r))
              (is (some #(= "continue" (:command %)) @sent)
                  "the Runner's first pass must reach the engine"))))))))

(deftest initiation-already-passed-does-not-double-pass
  (testing "The seat that has ALREADY passed initiation does not pass again — guards against double-continue"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (initiation-state "corp" "corp")   ; Corp already passed, waiting on Runner
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (not= :action-taken (:status r))
                  (str "Corp already passed (no-action=corp); it must wait, not pass again, got: " r))
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "no second continue from the side that already passed"))))))))

;; =============================================================================
;; Test: --rez "<upgrade>" auto-rezzes an approach-triggered upgrade at the
;; pre-approach-server window (issue #67).
;;
;; Manegarm Skunkworks fires "whenever the Runner approaches this server", which
;; the engine resolves at the movement/position-0 window (proven in
;; game.ai-upgrade-rez-timing-test). handle-corp-rez-strategy only auto-rezzes
;; ICE at approach-ice, so before this an autonomous Corp that committed
;; `--rez "Manegarm Skunkworks"` never actually rezzed it — the window just
;; surfaced and paused. The upgrade handler now honours the --rez list at the
;; pre-access window (with a cid-keyed wedge guard, since position is always 0
;; here so the ICE's position key cannot disambiguate a failed retry).
;; =============================================================================

(defn- upgrade-decision-ctx
  "Context for handle-corp-server-upgrade-decision at movement/pos-0 with an
   unrezzed upgrade in the attacked remote. Defaults to the realistic window where
   the Runner has already passed (:no-action \"runner\"), i.e. the Corp holds
   priority — the only state in which the Corp actually gets the empty-run-window
   prompt at movement/pos-0 (verified live). Pass :no-action to override."
  [strategy & {:keys [no-action] :or {no-action "runner"}}]
  {:side "corp"
   :run-phase "movement"
   :strategy strategy
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000003")
   :state {:game-state
           {:run {:phase "movement" :position 0 :server [:remote1] :no-action no-action}
            :corp {:prompt-state {:msg "You may use paid abilities"
                                  :prompt-type "run" :choices [] :selectable []}
                   :servers {:remote1 {:content [{:cid 77 :title "Manegarm Skunkworks"
                                                  :type "Upgrade" :rezzed false
                                                  :zone ["servers" "remote1" "content"]
                                                  :side "Corp"}]}}}
            :runner {:prompt-state nil}
            :log []}}})

(deftest upgrade-rez-strategy-auto-rezzes-listed-upgrade
  (testing "--rez <upgrade> sends a rez at the pre-access window and marks the cid"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [result (corp-handlers/handle-corp-server-upgrade-decision
                        (upgrade-decision-ctx {:rez #{"Manegarm Skunkworks"}}))]
            (is (= :action-taken (:status result)))
            (is (= :auto-rezzed-upgrade (:action result)))
            (is (= 77 (:upgrade-rez-attempted result))
                "must report the upgrade cid so the wrapper can persist the attempt")
            (is (some #(= "rez" (:command %)) @sent)
                "should send a rez command for the listed upgrade")))))))

(deftest upgrade-rez-strategy-unaffordable-declines-instead-of-looping
  (testing "second pass with the upgrade still unrezzed declines (can't afford) rather than re-rezzing"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [out (with-out-str
                    (let [result (corp-handlers/handle-corp-server-upgrade-decision
                                  ;; prior attempt already recorded for this cid
                                  (upgrade-decision-ctx {:rez #{"Manegarm Skunkworks"}
                                                         :upgrade-rez-attempted 77}))]
                      (is (= :upgrade-rez-failed-declined (:action result))
                          (str "must gracefully decline (continue), not re-rez, got: " result))))]
          (is (not-any? #(= "rez" (:command %)) @sent)
              "must NOT re-send a rez command when the prior attempt failed")
          (is (some #(= "continue" (:command %)) @sent)
              "should continue past the unrezzed upgrade so the run proceeds")
          (is (re-find #"(?i)can't afford|did not take" out)
              (str "should explain why it declined, got: " out)))))))

(deftest upgrade-rez-failed-does-not-pass-when-not-corp-priority
  ;; Guard for the one priority-ADVANCING action this handler can take (guest
  ;; review, #67). A failed/unaffordable upgrade rez must NOT send `continue`
  ;; unless the Corp actually holds priority (Runner has passed, :no-action
  ;; "runner"). Otherwise a stale/transient empty-run prompt seen at a fresh
  ;; window could make the Corp pass on the Runner's behalf and skip the Runner's
  ;; pre-access window. It must also never fall through to a re-rez.
  (testing "already-attempted upgrade at a window the Corp doesn't own sends neither continue nor rez"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [result (corp-handlers/handle-corp-server-upgrade-decision
                        (upgrade-decision-ctx {:rez #{"Manegarm Skunkworks"}
                                               :upgrade-rez-attempted 77}
                                              :no-action false))]  ; fresh window, Runner active
            (is (nil? result)
                (str "not our priority → hold, don't act, got: " result))
            (is (not-any? #(= "continue" (:command %)) @sent)
                "must NOT pass on the Runner's behalf at a window the Corp doesn't own")
            (is (not-any? #(= "rez" (:command %)) @sent)
                "must NOT re-rez a failed attempt")))))))

(deftest upgrade-not-in-rez-list-still-surfaces-decision
  (testing "an upgrade the Corp hasn't --rez-listed still pauses for a decision (not auto-rezzed, not silently passed)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [result (corp-handlers/handle-corp-server-upgrade-decision
                        (upgrade-decision-ctx {:rez #{"Palisade"}}))]
            (is (= :decision-required (:status result)))
            (is (not-any? #(= "rez" (:command %)) @sent)
                "must not rez an upgrade that isn't in the --rez list")))))))

(deftest upgrade-no-strategy-surfaces-decision
  (testing "with no --rez/--no-rez strategy the pre-access upgrade window still surfaces for a decision"
    (with-redefs [ws/send-message! (fn [_evt _data] true)]
      (with-out-str
        (let [result (corp-handlers/handle-corp-server-upgrade-decision
                      (upgrade-decision-ctx {}))]
          (is (= :decision-required (:status result))))))))

;; =============================================================================
;; Test: Corp continue-spam at a blocked checkpoint must not happen (#75).
;;
;; Marquee g2 (GPT-5.6-Terra Corp vs Opus Runner) wedged unrecoverably: at
;; movement/pos-0 the Runner passed, the Corp's continue triggered the
;; :approach-server checkpoint and the engine BLOCKED on the Runner's Manegarm
;; Skunkworks "Choose one" prompt — run phase stays "movement", :no-action stays
;; "runner", and the Corp's own prompt becomes prompt-type "waiting". The engine
;; has no in-flight guard: each additional Corp `continue` re-fired approach-server
;; and minted a FRESH duplicate Manegarm prompt (replay frames 255-259: five
;; stacked prompts, five "approaches Server 1" log lines). The Runner paid the
;; top one, stole, and was left draining no-op duplicates — game lost to tooling.
;;
;; Client-side rule: a seat holding a "waiting" prompt must NEVER send continue —
;; the engine is mid-checkpoint on the opponent. Guarded in three layers:
;;   (a) --fire-if-asked's empty-window auto-continue requires a "run"-type
;;       prompt (a waiting prompt has empty :choices/:selectable and matched);
;;   (b) handle-corp-all-subs-resolved must not RE-pass after the Corp already
;;       passed (the earlier burst, frames 248-252);
;;   (c) belt-and-braces: send-continue! itself suppresses when the live state
;;       shows our own prompt is a waiting prompt.
;; =============================================================================

(defn- fire-if-asked-blocked-checkpoint-ctx
  "Corp --fire-if-asked at movement/pos-0 where the engine is blocked on the
   Runner's Manegarm prompt: Corp holds the mirrored 'waiting' prompt, run
   :no-action still says 'runner'. Exactly the #75 wedge window."
  []
  {:side "corp"
   :run-phase "movement"
   :strategy {:fire-if-asked true}
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000075")
   :my-prompt {:msg "Waiting for Runner to make a decision"
               :prompt-type "waiting" :choices [] :selectable []}
   :state {:game-state
           {:run {:phase "movement" :position 0 :server [:remote1] :no-action "runner"}
            :corp {:prompt-state {:msg "Waiting for Runner to make a decision"
                                  :prompt-type "waiting" :choices [] :selectable []}
                   :servers {:remote1 {:content [{:cid 11 :title "Manegarm Skunkworks"
                                                  :type "Upgrade" :rezzed true}]}}}
            :runner {:prompt-state {:msg "Choose one" :prompt-type "other"
                                    :choices [{:uuid "u0" :value "Spend [Click][Click]"}
                                              {:uuid "u1" :value "End the run"}]}}
            :log []}}})

(deftest fire-if-asked-does-not-continue-on-waiting-prompt
  (testing "--fire-if-asked must NOT auto-continue while holding a 'waiting' prompt — each continue re-fires the blocked approach-server checkpoint and mints a duplicate upgrade prompt (#75)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [r (corp-handlers/handle-corp-fire-if-asked
                   (fire-if-asked-blocked-checkpoint-ctx))]
            (is (not-any? #(= "continue" (:command %)) @sent)
                "a continue here re-fires approach-server and mints a duplicate Manegarm prompt")
            (is (not= :action-taken (:status r))
                (str "must not claim an action was taken at a blocked checkpoint, got: " r))))))))

(deftest fire-if-asked-still-continues-empty-run-window
  (testing "--fire-if-asked still auto-continues a genuine empty 'run'-type paid-ability window (no over-blocking)"
    (let [sent (atom [])
          ctx (-> (fire-if-asked-blocked-checkpoint-ctx)
                  (assoc :my-prompt {:msg "You may use paid abilities"
                                     :prompt-type "run" :choices [] :selectable []})
                  (assoc-in [:state :game-state :corp :prompt-state]
                            {:msg "You may use paid abilities"
                             :prompt-type "run" :choices [] :selectable []}))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [r (corp-handlers/handle-corp-fire-if-asked ctx)]
            (is (some #(= "continue" (:command %)) @sent)
                "an empty run-type window is exactly what --fire-if-asked should sleep through")
            (is (= :action-taken (:status r)))))))))

(defn- all-subs-resolved-ctx
  "Corp at encounter-ice with every Palisade sub broken. :no-action controls
   whether the Corp has already passed this window."
  [no-action]
  {:side "corp"
   :run-phase "encounter-ice"
   :strategy {}
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000075")
   :my-prompt {:msg "You may use paid abilities" :prompt-type "run" :choices [] :selectable []}
   :state {:game-state
           {:run (cond-> {:phase "encounter-ice" :position 1 :server [:remote1]}
                   no-action (assoc :no-action no-action))
            :corp {:prompt-state {:msg "You may use paid abilities"
                                  :prompt-type "run" :choices [] :selectable []}
                   :servers {:remote1 {:ices [{:cid 21 :title "Palisade" :rezzed true
                                               :subroutines [{:label "End the run" :broken true}]}]}}}
            :runner {:prompt-state nil}
            :log []}}})

(defn- with-named-encounter
  "Put `enc` on the ctx's wire as the encounter summary, with :ice = the ICE
   installed at the run position — what game.core.diffs/encounters-summary
   emits for an installed, rezzed card. These boards model NAMED encounters;
   the summary used to be written without :ice and reached the card through
   core/encountered-ice's positional fallback, which #198 removed for that
   payload (an unnameable encounter is now a distinct state, not a lookup miss)."
  [ctx enc]
  (let [gs (get-in ctx [:state :game-state])
        server (keyword (name (last (get-in gs [:run :server]))))
        ice (nth (get-in gs [:corp :servers server :ices]) (dec (get-in gs [:run :position])) nil)]
    (assoc-in ctx [:state :game-state :encounters] (assoc enc :ice ice))))

(deftest all-subs-resolved-does-not-repass-after-corp-passed
  (testing "handle-corp-all-subs-resolved must not RE-send continue after the Corp already passed (:no-action corp) — the frames-248-252 spam burst of #75"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [r (corp-handlers/handle-corp-all-subs-resolved (all-subs-resolved-ctx "corp"))]
            (is (not-any? #(= "continue" (:command %)) @sent)
                "the Corp already passed this window; a second continue is spam the engine may amplify")
            (is (not= :action-taken (:status r))
                (str "must not claim an action, got: " r))))))))

(deftest all-subs-resolved-still-passes-fresh-window
  (testing "handle-corp-all-subs-resolved still passes a window the Corp hasn't passed yet (no over-blocking)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-out-str
          (let [r (corp-handlers/handle-corp-all-subs-resolved (all-subs-resolved-ctx nil))]
            (is (some #(= "continue" (:command %)) @sent)
                "all subs broken and Corp hasn't spoken — passing is correct")
            (is (= :action-taken (:status r)))))))))

(deftest all-subs-resolved-does-not-spam-after-corp-passed-the-encounter
  (testing "#150: the encounter's pass is recorded at [:encounters :no-action], not [:run :no-action]. Once it names the Corp the handler must fall through SILENTLY — no 'Corp continuing' line, no continue — not print-then-get-suppressed on every persistent tick until the 300s timeout (Game D f0e820fc, hundreds of lines)"
    (let [sent (atom [])
          ctx (-> (all-subs-resolved-ctx nil)
                  ;; Tithe, both subs FIRED; the Corp then passed the encounter.
                  (assoc-in [:state :game-state :corp :servers :remote1 :ices]
                            [{:cid 22 :title "Tithe" :rezzed true
                              :subroutines [{:label "Do 1 net damage" :fired true}
                                            {:label "Gain 1 [Credits]" :fired true}]}])
                  (with-named-encounter {:no-action "corp" :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (let [out (with-out-str
                      (let [r (corp-handlers/handle-corp-all-subs-resolved ctx)]
                        (is (not= :action-taken (:status r))
                            (str "must not claim an action, got: " r))))]
            (is (not-any? #(= "continue" (:command %)) @sent)
                "the Corp already passed the encounter; the Runner owes the closing continue")
            (is (not (re-find #"Corp continuing" out))
                (str "the #150 spam line — printed before send-continue! suppressed the send; got: "
                     (pr-str out)))))))))

(deftest all-subs-resolved-passes-once-while-the-ack-is-in-flight
  (testing "#150 guest finding (the short 12-line burst): the engine acks the Corp's continue through a diff; until it lands the encounter still reads un-passed. Repeated ticks on that pre-ack snapshot must send ONE continue and print ONE line — the Runner's passed-ice-encounter latch, mirrored"
    (let [sent (atom [])
          ctx (-> (all-subs-resolved-ctx nil)
                  (assoc-in [:state :game-state :corp :servers :remote1 :ices]
                            [{:cid 22 :title "Tithe" :rezzed true
                              :subroutines [{:label "Do 1 net damage" :fired true}
                                            {:label "Gain 1 [Credits]" :fired true}]}])
                  ;; ack NOT yet in the mirror
                  (with-named-encounter {:no-action false :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      (corp-handlers/reset-state!)
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (let [out (with-out-str
                      (dotimes [_ 6]   ; > the loop's stuck-threshold (5)
                        (corp-handlers/handle-corp-all-subs-resolved ctx)))]
            (is (= 1 (count (filter #(= "continue" (:command %)) @sent)))
                (str "exactly one pass may go out per encounter, sent: " @sent))
            (is (= 1 (count (re-seq #"Corp continuing" out)))
                (str "exactly one line, got: " (pr-str out))))))
      (corp-handlers/reset-state!)))
  (testing "the latch is per-run: after reset-state! a fresh encounter passes again"
    (let [sent (atom [])
          ctx (-> (all-subs-resolved-ctx nil)
                  (with-named-encounter {:no-action false :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (with-out-str
            (corp-handlers/handle-corp-all-subs-resolved ctx)
            (corp-handlers/reset-state!)
            (corp-handlers/handle-corp-all-subs-resolved ctx))
          (is (= 2 (count (filter #(= "continue" (:command %)) @sent)))
              "two runs, two passes")))
      (corp-handlers/reset-state!))))

(deftest all-subs-resolved-does-not-latch-a-failed-send
  (testing "second guest pass: ws/send-message! returning false (reconnect exhausted) must NOT latch the pass — the engine never saw it, and the Corp still owes it"
    (let [attempts (atom 0)
          ctx (-> (all-subs-resolved-ctx nil)
                  (with-named-encounter {:no-action false :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      (with-redefs [ws/send-message! (fn [_evt _data] (swap! attempts inc) false)]
        (with-mock-state live
          (with-out-str
            (corp-handlers/handle-corp-all-subs-resolved ctx)
            (corp-handlers/handle-corp-all-subs-resolved ctx))
          (is (= 2 @attempts)
              "a failed send leaves the pass owed; the next tick must try again"))))))

(deftest all-subs-resolved-latch-expires
  (testing "second guest pass: the latch only covers the ack window — a stale one (missed run-boundary reset, same ICE at the same position in a later run) must not suppress a fresh owed pass"
    (let [sent (atom [])
          ctx (-> (all-subs-resolved-ctx nil)
                  (with-named-encounter {:no-action false :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      ;; same [position cid] as the ctx's Palisade, latched long ago
      (reset! corp-handlers/passed-encounter-key
              {:key [1 21] :at (- (System/currentTimeMillis) (* 2 corp-handlers/encounter-pass-latch-ms))})
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (with-out-str (corp-handlers/handle-corp-all-subs-resolved ctx))
          (is (= 1 (count (filter #(= "continue" (:command %)) @sent)))
              "stale latch ignored — the pass goes out"))))))

(deftest all-subs-resolved-still-passes-fresh-encounter-after-fire
  (testing "#150 non-interference: subs fired, NOBODY has passed the encounter yet — the Corp's pass is still owed and must still go out"
    (let [sent (atom [])
          ctx (-> (all-subs-resolved-ctx nil)
                  (assoc-in [:state :game-state :corp :servers :remote1 :ices]
                            [{:cid 22 :title "Tithe" :rezzed true
                              :subroutines [{:label "Do 1 net damage" :fired true}
                                            {:label "Gain 1 [Credits]" :fired true}]}])
                  (with-named-encounter {:no-action false :encounter-count 1}))
          live (mock-client-state :side "corp" :game-state (get-in ctx [:state :game-state]))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (with-out-str
            (let [r (corp-handlers/handle-corp-all-subs-resolved ctx)]
              (is (some #(= "continue" (:command %)) @sent)
                  "subs resolved and the Corp hasn't spoken — passing is correct")
              (is (= :action-taken (:status r))))))))))

(def ^:private corp-passed-fired-encounter
  "The #150 board, Corp seat: Tithe's two subs fired, the Corp passed the
   encounter ([:encounters :no-action] corp), the Runner has not. The log carries
   the engine's fire line so the chain's waiting-after-subs-fired handler can
   name the ICE. The Runner owes the closing continue."
  (let [tithe {:cid 22 :title "Tithe" :rezzed true
               :subroutines [{:label "Do 1 net damage" :fired true}
                             {:label "Gain 1 [Credits]" :fired true}]}]
  {:active-player "runner" :turn 9
   :run {:phase "encounter-ice" :position 1 :server [:hq] :no-action false}
   ;; :ice on the wire — see with-named-encounter (#198).
   :encounters {:no-action "corp" :encounter-count 1 :ice tithe}
   :corp {:click 0
          :prompt-state {:msg "You may use paid abilities" :prompt-type "run" :choices [] :selectable []}
          :servers {:hq {:ices [tithe]}}}
   :runner {:click 0
            :prompt-state {:msg "Encounter Tithe" :prompt-type "run" :choices [] :selectable []}}
   :log [{:text "ai-corp rezzes Tithe"}
         {:text "ai-runner indicates to fire all unbroken subroutines on Tithe"}
         {:text "ai-corp resolves 2 unbroken subroutines on Tithe"}
         {:text "ai-corp uses Tithe to do 1 net damage"}
         {:text "ai-corp uses Tithe to gain 1 [Credits]"}]}))

(deftest continue-run-chain-idles-silently-after-corp-passed-the-encounter
  (testing "#150 through the REAL handler chain: one persistent tick on the stalled board must send nothing, print no 'Corp continuing', and report an opponent wait (the idle status the persistent loop sleeps on)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (mock-client-state :side "corp" :game-state corp-passed-fired-encounter)
          (let [r (atom nil)
                out (with-out-str (reset! r (runs/continue-run!)))]
            (is (not-any? #(= "continue" (:command %)) @sent)
                (str "the Corp already passed; nothing may be sent, sent: " @sent))
            (is (not (re-find #"Corp continuing" out))
                (str "the #150 spam line must not print on the stalled board, got: " (pr-str out)))
            (is (contains? #{:waiting-for-opponent :waiting-for-opponent-paid-abilities} (:status @r))
                (str "expected an opponent-wait status for the persistent loop to idle on, got: " @r))))))))

(deftest continue-run-chain-sends-one-pass-in-runner-first-ordering-pre-ack
  (testing "second guest pass: Runner passed FIRST (log 'has no further action', encounter :no-action runner), Corp fired; the Corp's closing pass is in flight and the mirror is pre-ack. Six chain ticks must send ONE continue — the re-send used to move from the all-subs handler to handle-corp-waiting-after-subs-fired's log branch"
    (let [sent (atom [])
          gs (-> corp-passed-fired-encounter
                 (update :encounters assoc :no-action "runner")
                 (update :log conj {:text "ai-runner has no further action"}))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (mock-client-state :side "corp" :game-state gs)
          (let [out (with-out-str (dotimes [_ 6] (runs/continue-run!)))]
            (is (= 1 (count (filter #(= "continue" (:command %)) @sent)))
                (str "one closing pass per encounter, sent: " @sent))
            (is (>= 1 (count (re-seq #"Corp continuing" out)))
                (str "at most one 'continuing' line, got: " (pr-str out)))))))))

(deftest send-continue-chokepoint-suppresses-on-live-waiting-prompt
  (testing "belt-and-braces: even when a handler's own ctx qualifies, send-continue! consults the LIVE state and refuses to send while our prompt is a waiting prompt (#75)"
    (let [sent (atom [])
          ;; ctx satisfies all-subs-resolved (fresh window, subs broken), but the
          ;; LIVE mirror — refreshed after the ctx snapshot was taken — shows the
          ;; engine has since blocked on the Runner (Corp prompt went 'waiting').
          ctx (all-subs-resolved-ctx nil)
          live (mock-client-state
                :side "corp"
                :game-state (assoc-in (get-in ctx [:state :game-state])
                                      [:corp :prompt-state]
                                      {:msg "Waiting for Runner to make a decision"
                                       :prompt-type "waiting" :choices [] :selectable []}))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (with-out-str
            (let [r (corp-handlers/handle-corp-all-subs-resolved ctx)]
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "the live waiting prompt is the engine saying 'opponent is deciding' — no continue may be sent")
              (is (= :waiting-for-opponent (:status r))
                  (str "suppressed continue should report an opponent wait so loops idle instead of spinning, got: " r)))))))))

(deftest ai-runs-send-continue-chokepoint-suppresses-on-live-waiting-prompt
  (testing "the ai-runs copy of send-continue! has the same waiting-prompt chokepoint — via handle-initiation-auto-pass with a live waiting prompt (#75)"
    (let [sent (atom [])
          live (mock-client-state
                :side "corp"
                :game-state
                {:run {:phase "initiation" :position 1 :server [:hq] :no-action "runner"}
                 :corp {:prompt-state {:msg "Waiting for Runner to make a decision"
                                       :prompt-type "waiting" :choices [] :selectable []}}
                 :runner {:prompt-state nil}
                 :log []})]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state live
          (with-out-str
            (let [r (ai/continue-run!)]
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "no continue may be sent while our own live prompt is a waiting prompt")
              (is (not= :action-taken (:status r))
                  (str "must not claim an action was taken, got: " r)))))))))

;; =============================================================================
;; Review findings on the #75 fix (panel: Claude + GPT-5.5/Devin):
;; the SAME duplicate-continue spam class existed mirrored on the Runner seat.
;; handle-runner-pass-fired-ice had no pass-once guard (unlike its sibling
;; handle-runner-pass-broken-ice), so while the Corp's window stayed open the
;; subs-resolved log heuristic stayed true and the Runner re-sent continue every
;; loop iteration; and the runner-handlers copy of send-continue! had no
;; waiting-prompt chokepoint.
;; =============================================================================

(defn- pass-fired-ice-ctx
  "Runner at encounter-ice with the ICE's subs all fired and the log recording
   the resolution — the state handle-runner-pass-fired-ice keys on."
  []
  {:side "runner"
   :run-phase "encounter-ice"
   :strategy {}
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000076")
   :my-prompt {:msg "You may use paid abilities" :prompt-type "run" :choices [] :selectable []}
   :state {:game-state
           {:run {:phase "encounter-ice" :position 1 :server [:hq]}
            :corp {:servers {:hq {:ices [{:cid 31 :title "Tithe" :rezzed true
                                          :subroutines [{:label "Do 1 net damage" :fired true}
                                                        {:label "Gain 1 credit" :fired true}]}]}}}
            :runner {:prompt-state {:msg "You may use paid abilities"
                                    :prompt-type "run" :choices [] :selectable []}}
            :log [{:text "Corp resolves 2 unbroken subroutines on Tithe"}]}}})

(deftest pass-fired-ice-passes-at-most-once
  (testing "handle-runner-pass-fired-ice sends ONE continue then waits — no re-send while the Corp's window is open (#75 review finding)"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (runner-handlers/reset-state!)
        (with-out-str
          (let [r1 (runner-handlers/handle-runner-pass-fired-ice (pass-fired-ice-ctx))
                r2 (runner-handlers/handle-runner-pass-fired-ice (pass-fired-ice-ctx))]
            (is (= :action-taken (:status r1))
                (str "first pass is legitimate, got: " r1))
            (is (= :waiting-for-opponent (:status r2))
                (str "second pass at the same [position ice] is spam; must wait, got: " r2))))
        (is (= 1 (count (filter #(= "continue" (:command %)) @sent)))
            "exactly one continue may reach the engine for this window")
        (runner-handlers/reset-state!)))))

(deftest runner-send-continue-chokepoint-suppresses-on-live-waiting-prompt
  (testing "the runner-handlers copy of send-continue! suppresses while the LIVE state shows a waiting prompt (#75 review finding)"
    (let [sent (atom [])
          live (mock-client-state
                :side "runner"
                :game-state (assoc-in (get-in (pass-fired-ice-ctx) [:state :game-state])
                                      [:runner :prompt-state]
                                      {:msg "Waiting for Corp to make a decision"
                                       :prompt-type "waiting" :choices [] :selectable []}))]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (runner-handlers/reset-state!)
        (with-mock-state live
          (with-out-str
            (let [r (runner-handlers/handle-runner-pass-fired-ice (pass-fired-ice-ctx))]
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "no continue may be sent while our own live prompt is a waiting prompt")
              (is (= :waiting-for-opponent (:status r))
                  (str "suppressed continue reports an opponent wait, got: " r)))))
        (runner-handlers/reset-state!)))))

;; =============================================================================
;; #94: sleep mode (--fire-if-asked) must not swallow the Manegarm window
;; =============================================================================
;; Marquee 6d8f4cf8 (both seats observed independently): Corp held 8c/12c
;; against Manegarm Skunkworks' 2c rez and it was never rezzed on two R&D
;; runs. Root cause: handle-corp-fire-if-asked's "empty run window ->
;; auto-continue" branch runs EARLIER in the handler chain than
;; handle-corp-server-upgrade-decision and has no notion of the
;; movement/pos-0 upgrade-rez window (#67), so sleep mode passes priority
;; through the Corp's only chance to rez an approach-triggered upgrade —
;; even when --rez explicitly whitelists it. Its docstring's own contract
;; is "ALWAYS wakes for rez decisions".

(defn- manegarm-window-state
  "Corp seat at movement/pos-0 of a run on HQ, unrezzed Manegarm in the root,
   rez trivially affordable, empty run prompt (both-pass window)."
  [& {:keys [content] :or {content [{:cid 10 :title "Manegarm Skunkworks"
                                     :type "Upgrade" :rezzed false}]}}]
  (mock-client-state
   :side "corp"
   :game-state
   {:run {:phase "movement" :position 0 :server [:hq]}
    :runner {:prompt-state nil}
    :corp {:credit 8
           :prompt-state {:msg "You may use paid abilities"
                          :prompt-type "run"
                          :choices []
                          :selectable []}
           :servers {:hq {:ices [] :content content}}}}))

(defn- manegarm-window-ctx [strategy]
  (let [state @state/client-state]
    {:side "corp"
     :run-phase "movement"
     :my-prompt (get-in state [:game-state :corp :prompt-state])
     :strategy strategy
     :state state
     :gameid "test-game"}))

(deftest fire-if-asked-falls-through-at-upgrade-window
  (testing "sleep mode does NOT auto-continue past movement/pos-0 with an unrezzed root upgrade"
    (let [sent (atom [])]
      (with-mock-state (manegarm-window-state)
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [r (corp-handlers/handle-corp-fire-if-asked
                     (manegarm-window-ctx {:fire-if-asked true}))]
              (is (nil? r)
                  (str "must fall through to handle-corp-server-upgrade-decision, got: " r))
              (is (not-any? #(= "continue" (:command %)) @sent)
                  "no continue may be sent at the Manegarm window"))))))))

(deftest fire-if-asked-chain-reaches-upgrade-decision
  (testing "in chain order, sleep mode yields and the upgrade handler surfaces the decision"
    (let [sent (atom [])]
      (with-mock-state (manegarm-window-state)
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [ctx (manegarm-window-ctx {:fire-if-asked true})
                  r (or (corp-handlers/handle-corp-fire-if-asked ctx)
                        (corp-handlers/handle-corp-server-upgrade-decision ctx))]
              (is (= :decision-required (:status r))
                  (str "the Manegarm rez window must surface as a decision, got: " r))
              (is (= "Manegarm Skunkworks" (:card r))))))))))

(deftest fire-if-asked-with-rez-whitelist-rezzes-upgrade
  (testing "sleep mode + --rez \"Manegarm Skunkworks\": the committed rez actually fires at the window"
    (let [sent (atom [])]
      (with-mock-state (manegarm-window-state)
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [ctx (manegarm-window-ctx {:fire-if-asked true
                                            :rez #{"Manegarm Skunkworks"}})
                  r (or (corp-handlers/handle-corp-fire-if-asked ctx)
                        (corp-handlers/handle-corp-server-upgrade-decision ctx))]
              (is (= :auto-rezzed-upgrade (:action r))
                  (str "whitelisted upgrade must be rezzed at its only live window, got: " r))
              (is (some #(= "rez" (:command %)) @sent)
                  "a rez command must actually be sent"))))))))

(deftest fire-if-asked-still-sleeps-through-genuinely-empty-window
  (testing "guard must not wake sleep mode when the root has no unrezzed card (rezzed upgrade only)"
    (let [sent (atom [])]
      (with-mock-state (manegarm-window-state
                        :content [{:cid 10 :title "Manegarm Skunkworks"
                                   :type "Upgrade" :rezzed true}])
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [r (corp-handlers/handle-corp-fire-if-asked
                     (manegarm-window-ctx {:fire-if-asked true}))]
              (is (some #(= "continue" (:command %)) @sent)
                  (str "an empty window with nothing to rez still auto-continues, got: " r)))))))))

(deftest fire-if-asked-no-rez-still-auto-passes-upgrade-window
  (testing "sleep mode + --no-rez: standing decline means auto-continue, not a wedge of mutual fall-throughs"
    (let [sent (atom [])]
      (with-mock-state (manegarm-window-state)
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [ctx (manegarm-window-ctx {:fire-if-asked true :no-rez true})
                  r (or (corp-handlers/handle-corp-fire-if-asked ctx)
                        (corp-handlers/handle-corp-server-upgrade-decision ctx))]
              (is (some #(= "continue" (:command %)) @sent)
                  (str "--no-rez must decline by passing (no handler stall), got: " r)))))))))

;; =============================================================================
;; Test: the --rez "rezzed ICE" continue branch reports honestly and only once
;; (misleading-output class, marquee Opus↔Terra game B).
;;
;; After the monitor's OWN --rez succeeds, the next pass sees the ICE rezzed and
;; used to print "ICE X already rezzed, continuing" — reading as if the fresh
;; rez had been redundant or hadn't happened — and, having no once-per-window
;; guard (unlike every sibling branch), printed it twice. When we attempted the
;; rez at this position it must read as a confirmation; a genuinely pre-rezzed
;; ICE keeps the "already" wording; both print once per (position, ice).
;; =============================================================================

(defn- rezzed-ice-ctx
  "Handler context approaching a REZZED Funhouse with a --rez strategy."
  [strategy]
  {:side "corp"
   :run-phase "approach-ice"
   :my-prompt {:msg "Paid ability window" :prompt-type "run" :choices []}
   :strategy strategy
   :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000003")
   :state {:game-state
           {:run {:phase "approach-ice" :position 1 :server [:hq]}
            :corp {:credit 7
                   :servers {:hq {:ices [{:cid 99 :title "Funhouse" :cost 5 :rezzed true}]}}}}}})

(deftest rez-strategy-own-fresh-rez-reads-as-confirmation
  (testing "the pass after our own successful --rez confirms the rez instead of calling it 'already rezzed'"
    (reset! corp-handlers/last-waiting-status nil)
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [out (with-out-str
                    (corp-handlers/handle-corp-rez-strategy
                     (rezzed-ice-ctx {:rez #{"Funhouse"} :rez-attempted-at 1})))]
          (is (re-find #"Rez confirmed" out)
              (str "a rez we just performed must read as confirmation, got: " out))
          (is (not (re-find #"already rezzed" out))
              (str "'already rezzed' misreports our own fresh rez, got: " out))
          (is (some #(= "continue" (:command %)) @sent)
              "must still pass priority past the rezzed ICE"))))))

(deftest rez-strategy-pre-rezzed-ice-keeps-already-wording
  (testing "an ICE rezzed before we ever attempted anything is honestly reported as already rezzed"
    (reset! corp-handlers/last-waiting-status nil)
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [out (with-out-str
                    (corp-handlers/handle-corp-rez-strategy
                     (rezzed-ice-ctx {:rez #{"Funhouse"}})))]
          (is (re-find #"already rezzed" out)
              (str "a genuinely pre-rezzed ICE keeps the 'already' wording, got: " out))
          (is (some #(= "continue" (:command %)) @sent)))))))

(deftest rez-strategy-rezzed-continue-prints-once-per-window
  (testing "re-entering the branch at the same (position, ice) does not repeat the line (was printing x2)"
    (reset! corp-handlers/last-waiting-status nil)
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (let [ctx (rezzed-ice-ctx {:rez #{"Funhouse"} :rez-attempted-at 1})
              out1 (with-out-str (corp-handlers/handle-corp-rez-strategy ctx))
              out2 (with-out-str (corp-handlers/handle-corp-rez-strategy ctx))]
          (is (re-find #"Rez confirmed" out1))
          (is (= "" out2)
              (str "second pass in the same window must be silent, got: " out2))
          (is (= 2 (count (filter #(= "continue" (:command %)) @sent)))
              "the continue itself still goes out each pass — only the print is deduped"))))))

;; =============================================================================
;; #202 — `--rez "Brân"` was accepted, echoed as strategy, and never matched
;; "Brân 1.0" at the window it existed for.
;;
;; The review panel took two rounds to show that LOOSE matching at the window
;; (leading words, "unless it is itself a card", "unless two titles fit", "unless
;; the db is not loaded") keeps producing wrong rezzes in new ways. So there is no
;; loose matching at the window at all. The near-miss is caught where the issue
;; asked — when the flag is PARSED — and the seat is told the title to type:
;;   - parse: an exact title (case/diacritic-blind) is stored as the card db spells
;;     it; a near miss is REJECTED with "did you mean"; a name matching nothing is
;;     rejected; with no card db the name is kept and flagged as unverified;
;;   - window: exact title (case/diacritic-blind), nothing else;
;;   - entry: a name matching no installed card, or only cards --rez cannot act on
;;     (assets, rezzed ICE), is said out loud.
;; =============================================================================

(defn- with-card-db [db f]
  (let [saved @jinteki.cards/all-cards]
    (try (reset! jinteki.cards/all-cards db)
         (with-redefs [core/load-cards-from-api! (fn [] nil)] (f))
         (finally (reset! jinteki.cards/all-cards saved)))))

(deftest parse-run-flags-rejects-a-near-miss-rez-name-and-names-the-card
  (with-card-db {"Brân 1.0" {:title "Brân 1.0"} "Palisade" {:title "Palisade"}}
    (fn []
      (let [out (with-out-str
                  (let [{:keys [flags]} (runs/parse-run-flags
                                         ["--rez" "Brân" "--rez" "palisade" "--rez" "Palisad"])]
                    (is (= #{"Palisade"} (:rez flags))
                        (str "only the exact title enters the set, as the db spells it: " (:rez flags)))))]
        (is (re-find #"Brân\".*Brân 1\.0" out) (str "a near miss must name the card to type: " out))
        (is (re-find #"Palisad\"" out) (str "a name matching nothing must be said: " out))))))

(deftest parse-run-flags-without-a-card-db-rejects-the-name-and-says-why
  ;; Panel round 3: keeping an unchecked name re-opened #202's silent no-op. The
  ;; cards API is served by the game server itself, so no db means no game.
  (with-card-db {}
    (fn []
      (let [out (with-out-str
                  (is (empty? (:rez (:flags (runs/parse-run-flags ["--rez" "Brân"]))))
                      "an unchecked name must not enter the set"))]
        (is (re-find #"(?i)could not be loaded" out)
            (str "the seat must be told why: " out))))))

(deftest rez-strategy-matches-the-committed-title-ignoring-case-and-diacritics
  (let [sent (atom [])]
    (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
      (with-out-str
        (let [r (corp-handlers/handle-corp-rez-strategy
                 (rez-strategy-ctx-ice {:rez #{"bran 1.0"}} "Brân 1.0"))]
          (is (= :auto-rezzed (:action r)) (str "got: " r))))
      (is (some #(= "rez" (:command %)) @sent)))))

(deftest rez-strategy-never-treats-a-name-as-a-prefix
  ;; Panel round 2: with the card db unloaded, "Fairchild" rezzed Fairchild 1.0.
  (with-card-db {}
    (fn []
      (let [sent (atom [])]
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (with-out-str
            (let [r (corp-handlers/handle-corp-rez-strategy
                     (rez-strategy-ctx-ice {:rez #{"Fairchild"}} "Fairchild 1.0"))]
              (is (= :decision-required (:status r))
                  (str "\"Fairchild\" is not Fairchild 1.0; must pause, got: " r)))))
        (is (not-any? (fn [m] (= "rez" (:command m))) @sent))))))

(deftest rez-list-report-says-what-rez-cannot-act-on
  (let [state {:game-state
               {:corp {:servers {:hq {:ices [{:cid 1 :title "Brân 1.0" :type "ICE" :rezzed false}
                                             {:cid 2 :title "Palisade" :type "ICE" :rezzed true}]}
                                 :remote1 {:content [{:cid 3 :title "PAD Campaign"
                                                      :type "Asset" :rezzed false}]}}}}}
        out (with-out-str
              (corp-handlers/report-rez-list! #{"Brân 1.0" "Palisade" "PAD Campaign" "Tithe"} state))]
    (is (not (re-find #"\"Brân 1\.0\"" out)) (str "an unrezzed installed ICE needs no comment: " out))
    (is (re-find #"Palisade\".*(?i)already rezzed" out) out)
    (is (re-find #"PAD Campaign\".*(?i)asset" out) out)
    (is (re-find #"Tithe\".*matches no installed" out) out)))

(deftest rez-list-report-stays-silent-without-a-board
  (is (= "" (with-out-str (corp-handlers/report-rez-list! #{"Brân 1.0"} {:game-state nil})))
      "no board is not evidence that a name matches nothing"))

;; Panel round 4: with no card db, parse retried the HTTP load once per --rez name
;; (5s connect / 10s read each). The heuristic Corp passes one --rez per ICE, so a
;; single tick could block ~45s. One failed load now covers the whole command.
(deftest parse-run-flags-without-a-card-db-tries-the-load-once
  (let [calls (atom 0)
        saved @jinteki.cards/all-cards
        reset-backoff! #(when-let [v (resolve 'ai-core/cards-load-failed-at)] (reset! @v nil))]
    (try
      (reset! jinteki.cards/all-cards {})
      (reset-backoff!)
      (with-redefs [clj-http.client/get (fn [& _]
                                          (swap! calls inc)
                                          (throw (java.net.ConnectException. "Connection refused")))]
        (let [out (with-out-str
                    (runs/parse-run-flags ["--rez" "Palisade" "--rez" "Brân 1.0" "--rez" "Tithe"]))]
          (is (= 1 @calls) (str "one failed load is enough for one command, got " @calls))
          (doseq [n ["Palisade" "Brân 1.0" "Tithe"]]
            (is (clojure.string/includes? out (str "\"" n "\"")) (str "each rejected name is still said: " out)))))
      (finally
        (reset! jinteki.cards/all-cards saved)
        (reset-backoff!)))))

;; =============================================================================
;; #151 item 14 — duplicate installs of the same --rez name
;;
;; `--rez` is a set of TITLES. With two copies of that title installed, a bare
;; name used to rez whichever copy the Runner approached, and a persistent monitor
;; re-applies the same flags on every run of the turn — so `monitor-run --persistent
;; --rez "Diviner"` committed for HQ also rezzed R&D's Diviner on a later R&D run.
;;
;; Rules (Michael, 2026-09-13: "require selection"; pause-and-ask chosen):
;;   - scope: a persistent commitment spans runs, so it counts copies on EVERY
;;     server; one made during a run counts only the attacked server;
;;   - copies are INSTALLED copies of the title, rezzed or not (a Send a Message
;;     rez must not quietly turn an ambiguous name into an unambiguous one);
;;   - exactly one copy in scope → auto-rez, as before;
;;   - more than one → no guess: pause at the window with the rez decision;
;;   - an answer given AT a window names that copy (its cid), so it rezzes.
;; =============================================================================

(defn- ice-ctx-with
  "rez-strategy-ctx-ice, then assoc extra ICE lists by server and the run position."
  [strategy ice-title & {:keys [servers position]}]
  (cond-> (rez-strategy-ctx-ice strategy ice-title)
    servers (update-in [:state :game-state :corp :servers] merge servers)
    position (assoc-in [:state :game-state :run :position] position)))

(defn- run-rez-strategy
  "Run handle-corp-rez-strategy; {:result r :sent [msgs] :out s}."
  [ctx]
  (let [sent (atom []) result (atom nil)]
    (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
      (let [out (with-out-str (reset! result (corp-handlers/handle-corp-rez-strategy ctx)))]
        {:result @result :sent @sent :out out}))))

(deftest rez-strategy-persistent-name-with-copies-on-two-servers-pauses
  (let [{:keys [result sent out]}
        (run-rez-strategy (ice-ctx-with {:rez #{"Diviner"} :rez-scope :all-servers} "Diviner"
                                        :servers {:rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}))]
    (is (= :decision-required (:status result)) (str "HQ's or R&D's Diviner is the seat's call, got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))
    (is (re-find #"2 installed copies" out) out)))

(deftest rez-strategy-during-a-run-ignores-copies-on-other-servers
  (let [{:keys [result sent]}
        (run-rez-strategy (ice-ctx-with {:rez #{"Diviner"} :rez-scope :this-run} "Diviner"
                                        :servers {:rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}))]
    (is (= :auto-rezzed (:action result)) (str "only HQ's copy can be approached on an HQ run, got: " result))
    (is (some (fn [m] (= "rez" (:command m))) sent))))

(deftest rez-strategy-two-copies-on-the-attacked-server-pauses
  ;; ices are innermost-first; position 2 is the outer copy (cid 77)
  (let [{:keys [result sent]}
        (run-rez-strategy (ice-ctx-with {:rez #{"Palisade"}} "Palisade"
                                        :servers {:hq {:ices [{:cid 76 :title "Palisade" :cost 3 :rezzed false}
                                                              {:cid 77 :title "Palisade" :cost 3 :rezzed false}]}}
                                        :position 2))]
    (is (= :decision-required (:status result)) (str "inner or outer Palisade is the seat's call, got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))))

(deftest rez-strategy-rezzes-a-copy-committed-by-cid
  (let [{:keys [result]}
        (run-rez-strategy (ice-ctx-with {:rez #{"Diviner"} :rez-scope :all-servers :rez-cids #{77}} "Diviner"
                                        :servers {:rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}))]
    (is (= :auto-rezzed (:action result)) (str "the seat named THIS copy, got: " result))))

(deftest rez-strategy-a-rezzed-copy-still-makes-the-name-ambiguous
  (let [{:keys [result sent]}
        (run-rez-strategy (ice-ctx-with {:rez #{"Diviner"} :rez-scope :all-servers} "Diviner"
                                        :servers {:rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed true}]}}))]
    (is (= :decision-required (:status result))
        (str "installed copies count, rezzed or not; got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))))

(deftest window-rez-commitment-names-the-approached-copy-or-the-presented-upgrade
  (let [ice-state (:state (ice-ctx-with {} "Diviner"
                                        :servers {:rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}))]
    (is (= #{77} (corp-handlers/window-rez-commitment #{"Diviner"} ice-state)))
    (is (= #{} (corp-handlers/window-rez-commitment #{"Palisade"} ice-state))))
  (is (= #{77} (corp-handlers/window-rez-commitment #{"Manegarm Skunkworks"} (:state (upgrade-decision-ctx {}))))))

(defn- upgrade-card [cid title server]
  {:cid cid :title title :type "Upgrade" :rezzed false
   :zone ["servers" server "content"] :side "Corp"})

(defn- run-upgrade-handler [ctx]
  (let [sent (atom []) result (atom nil)]
    (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
      (let [out (with-out-str (reset! result (corp-handlers/handle-corp-server-upgrade-decision ctx)))]
        {:result @result :sent @sent :out out}))))

(deftest upgrade-rez-strategy-rezzes-a-listed-upgrade-that-is-not-first
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Manegarm Skunkworks"}})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [{:cid 76 :title "Ash 2X3ZB9CY" :type "Upgrade" :rezzed false
                            :zone ["servers" "remote1" "content"] :side "Corp"}
                           {:cid 77 :title "Manegarm Skunkworks" :type "Upgrade" :rezzed false
                            :zone ["servers" "remote1" "content"] :side "Corp"}]))
        {:keys [result sent]} (run-upgrade-handler ctx)]
    (is (= :auto-rezzed-upgrade (:action result)) (str "Manegarm is listed even though Ash is first, got: " result))
    (is (= 77 (:upgrade-rez-attempted result)))
    (is (some (fn [m] (and (= "rez" (:command m)) (= 77 (get-in m [:args :card :cid])))) sent)
        (str "the rez must target Manegarm (77), not the first upgrade: " sent))))

(deftest upgrade-rez-strategy-persistent-name-with-copies-on-two-servers-pauses
  ;; Panel round 1 (F4): Manegarm Skunkworks is unique, so two in play was an impossible
  ;; board. Cyberdex Virus Suite is not unique.
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Cyberdex Virus Suite"} :rez-scope :all-servers})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 77 "Cyberdex Virus Suite" "remote1")])
                (assoc-in [:state :game-state :corp :servers :remote2 :content]
                          [(upgrade-card 79 "Cyberdex Virus Suite" "remote2")]))
        {:keys [result sent]} (run-upgrade-handler ctx)]
    (is (= :decision-required (:status result)) (str "which Manegarm is the seat's call, got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))))

(deftest rez-list-report-says-a-name-is-ambiguous-and-will-pause
  (let [state {:game-state
               {:corp {:servers {:hq {:ices [{:cid 1 :title "Diviner" :type "ICE" :rezzed false}]}
                                 :rd {:ices [{:cid 2 :title "Diviner" :type "ICE" :rezzed false}]}}}}}
        out (with-out-str (corp-handlers/report-rez-list! #{"Diviner"} state :all-servers))]
    (is (re-find #"Diviner\".*2 installed copies" out) out)
    (is (re-find #"(?i)ask" out) (str "the seat must know it will be asked: " out))))

(def ^:private monitor-active-run! #'ai-runs/monitor-active-run!)

(deftest monitor-run-records-its-scope-and-commits-the-approached-copy
  (let [board {:run {:phase "approach-ice" :position 1 :server [:hq]}
               :corp {:servers {:hq {:ices [{:cid 77 :title "Diviner" :cost 1 :rezzed false}]}
                                :rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}
                      :prompt-state {:msg "Rez Diviner?" :prompt-type "run" :choices []}}
               :runner {:prompt-state nil}}
        seen (atom nil)]
    ;; Strategy is a global atom and mock state never applies a diff, so nothing
    ;; expires it between tests: clean up, as the other strategy tests here do. (Left
    ;; standing, this test's :rez-cids #{77} kept the continue --single test green
    ;; with its wiring removed — mutation M-a.)
    (try
      (with-mock-state (mock-client-state :side "corp" :game-state board)
        (with-redefs [runs/auto-continue-loop! (fn [& _] (reset! seen (runs/get-strategy)) {:status :run-complete})]
          (with-out-str (monitor-active-run! {:rez #{"Diviner"} :persistent true}))
          (is (= :all-servers (:rez-scope @seen)) (str "persistent spans runs: " @seen))
          ;; Panel round 1 (F1): monitor-active-run! no longer derives cids from the
          ;; board. A park re-entry that lands at approach-ice (e.g. after a resync)
          ;; must not commit a copy nobody chose; monitor-run! hands in the typed one.
          (is (= #{} (:rez-cids @seen)) (str "a re-entry commits nothing, even at approach-ice: " @seen))
          (with-out-str (monitor-active-run! {:rez #{"Diviner"}}))
          (is (= :this-run (:rez-scope @seen)) (str "a mid-run commitment is this run only: " @seen))))
      (finally (runs/reset-strategy!)))))

(deftest continue-single-rez-at-a-same-server-duplicate-rezzes-the-approached-copy
  (with-card-db {"Palisade" {:title "Palisade"}}
    (fn []
      (let [sent (atom [])
            board {:run {:phase "approach-ice" :position 2 :server [:hq]}
                   :corp {:credit 9
                          :servers {:hq {:ices [{:cid 76 :title "Palisade" :cost 3 :rezzed false}
                                                {:cid 77 :title "Palisade" :cost 3 :rezzed false}]}}
                          :prompt-state {:msg "Rez Palisade?" :prompt-type "run" :choices []}}
                   :runner {:prompt-state nil}}]
        ;; Start from an empty strategy, so only THIS command's window commitment can
        ;; make the rez happen (a leaked :rez-cids made it pass with the wiring removed).
        (runs/reset-strategy!)
        (try
          (with-mock-state (mock-client-state :side "corp" :game-state board)
            (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
              (with-out-str (ai/continue-run! "--rez" "Palisade"))
              (is (some (fn [m] (and (= "rez" (:command m)) (= 77 (get-in m [:args :card :cid])))) @sent)
                  (str "answering at the outer Palisade's window rezzes the outer one: " @sent))))
          (finally (runs/reset-strategy!)))))))


;; =============================================================================
;; #151 item 14, panel round 1
;; F1: the window commitment comes from the command the seat TYPED (monitor-run!),
;;     never from the board a re-entry happens to see.
;; F2: one listed upgrade failing to rez does not skip the other listed upgrades.
;; F3: two same-title upgrades in ONE server are not picked between by name.
;; =============================================================================

(deftest monitor-run-typed-at-an-approach-commits-that-copy
  (with-card-db {"Diviner" {:title "Diviner"}}
    (fn []
      (let [board {:run {:phase "approach-ice" :position 1 :server [:hq]}
                   :corp {:servers {:hq {:ices [{:cid 77 :title "Diviner" :cost 1 :rezzed false}]}
                                    :rd {:ices [{:cid 78 :title "Diviner" :cost 1 :rezzed false}]}}
                          :prompt-state {:msg "Rez Diviner?" :prompt-type "run" :choices []}}
                   :runner {:prompt-state nil}}
            seen (atom nil)]
        (try
          (with-mock-state (mock-client-state :side "corp" :game-state board)
            (with-redefs [runs/auto-continue-loop! (fn [& _]
                                                     (reset! seen (runs/get-strategy))
                                                     {:status :decision-required})]
              (let [out (with-out-str (runs/monitor-run! "--persistent" "--rez" "Diviner"))]
                (is (= #{77} (:rez-cids @seen))
                    (str "the command typed at this window names this copy: " @seen))
                (is (not (clojure.string/includes? out "rez-cids"))
                    (str "the strategy echo shows what was typed, not the internal commitment: " out)))))
          (finally (runs/reset-strategy!)))))))

(deftest upgrade-rez-strategy-tries-the-next-listed-upgrade-after-one-fails
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Bio Vault" "Cyberdex Virus Suite"}
                                       :upgrade-rez-attempted #{76}})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 76 "Bio Vault" "remote1")
                           (upgrade-card 77 "Cyberdex Virus Suite" "remote1")]))
        {:keys [result sent]} (run-upgrade-handler ctx)]
    (is (= :auto-rezzed-upgrade (:action result))
        (str "Bio Vault did not take; Cyberdex is still committed and untried, got: " result))
    (is (some (fn [m] (and (= "rez" (:command m)) (= 77 (get-in m [:args :card :cid])))) sent) (str sent))
    (is (not-any? (fn [m] (= "continue" (:command m))) sent)
        "must not pass the window over a committed upgrade not yet tried")))

(deftest upgrade-rez-strategy-two-failed-upgrades-decline-instead-of-ping-ponging
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Bio Vault" "Cyberdex Virus Suite"}
                                       :upgrade-rez-attempted #{76 77}})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 76 "Bio Vault" "remote1")
                           (upgrade-card 77 "Cyberdex Virus Suite" "remote1")]))
        {:keys [result sent]} (run-upgrade-handler ctx)]
    (is (= :upgrade-rez-failed-declined (:action result)) (str "both tried and still unrezzed, got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent) "never re-send a failed rez")))

(deftest window-rez-commitment-does-not-pick-between-same-title-upgrades-in-one-server
  (let [one (-> (upgrade-decision-ctx {})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 77 "Cyberdex Virus Suite" "remote1")])
                :state)
        two (-> (upgrade-decision-ctx {})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 76 "Cyberdex Virus Suite" "remote1")
                           (upgrade-card 77 "Cyberdex Virus Suite" "remote1")])
                :state)]
    (is (= #{77} (corp-handlers/window-rez-commitment #{"Cyberdex Virus Suite"} one)))
    (is (= #{} (corp-handlers/window-rez-commitment #{"Cyberdex Virus Suite"} two))
        "two in this server: the name cannot say which, so nothing is committed")))

(deftest upgrade-same-title-twice-in-one-server-sends-the-seat-to-rez-by-hand
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Cyberdex Virus Suite"}})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 76 "Cyberdex Virus Suite" "remote1")
                           (upgrade-card 77 "Cyberdex Virus Suite" "remote1")]))
        {:keys [result sent out]} (run-upgrade-handler ctx)]
    (is (= :decision-required (:status result)) (str "got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))
    (is (re-find #"(?i)by hand" out) (str "a name cannot pick between two in one server: " out))
    (is (not (re-find #"the one in this server" out)) (str "there is no single one in this server: " out))))


;; =============================================================================
;; #151 item 14, panel round 1b (second seat)
;; S3: a copy hosted on another card is an installed copy (engine all-installed-corp
;;     walks :hosted; Awakening Center hosts ICE).
;; S4: a name installed only on other servers is said, not silently ignored.
;; S5: a rezzed copy makes a name ambiguous but has no rez window to ask at.
;; S6: Send a Message picks by index (choose-card takes no name), so duplicate
;;     ICE in a select prompt must show their servers.
;; =============================================================================

(deftest rez-strategy-a-hosted-copy-makes-the-name-ambiguous
  (let [{:keys [result sent out]}
        (run-rez-strategy
         (ice-ctx-with {:rez #{"Diviner"} :rez-scope :all-servers} "Diviner"
                       :servers {:remote1 {:content [{:cid 90 :title "Awakening Center" :type "Upgrade"
                                                      :rezzed true :side "Corp"
                                                      :hosted [{:cid 78 :title "Diviner" :type "ICE"
                                                                :rezzed false :side "Corp"}]}]}}))]
    (is (= :decision-required (:status result))
        (str "a Diviner hosted on Awakening Center is an installed copy, got: " result))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent))
    (is (re-find #"2 installed copies" out) out)))

(deftest rez-list-report-says-when-a-name-is-only-on-other-servers-this-run
  (let [state {:game-state {:run {:phase "approach-ice" :position 1 :server [:hq]}
                            :corp {:servers {:hq {:ices [{:cid 1 :title "Palisade" :type "ICE" :rezzed false}]}
                                             :rd {:ices [{:cid 2 :title "Diviner" :type "ICE" :rezzed false}]}}}}}
        out (with-out-str (corp-handlers/report-rez-list! #{"Diviner"} state :this-run))]
    (is (re-find #"Diviner\".*R&D" out) (str "the seat must learn its name is installed elsewhere: " out))
    (is (re-find #"(?i)nothing to rez here" out) out)))

(deftest rez-list-report-does-not-promise-a-question-at-a-rezzed-copy
  (let [state {:game-state {:corp {:servers {:hq {:ices [{:cid 1 :title "Palisade" :type "ICE" :rezzed true}]}
                                             :rd {:ices [{:cid 2 :title "Palisade" :type "ICE" :rezzed false}]}}}}}
        out (with-out-str (corp-handlers/report-rez-list! #{"Palisade"} state :all-servers))]
    (is (re-find #"2 installed copies" out) out)
    (is (not (re-find #"at each copy's window" out)) (str "a rezzed copy has no rez window to ask at: " out))
    (is (re-find #"(?i)unrezzed" out) out)))

(deftest selectable-duplicate-ice-render-with-their-servers
  ;; Not red-first: this pins the existing rendering the seat-corp.md fix relies on.
  (let [hq (core/format-selectable-card {:cid 1 :title "Diviner" :type "ICE" :zone [:servers :hq :ices] :rezzed false})
        rd (core/format-selectable-card {:cid 2 :title "Diviner" :type "ICE" :zone [:servers :rd :ices] :rezzed false})]
    (is (not= hq rd) (str hq " vs " rd))
    (is (re-find #"hq" hq) hq)
    (is (re-find #"rd" rd) rd)))


;; =============================================================================
;; #151 item 14, panel round 2
;; A1: a failed committed upgrade must not decline the window while another upgrade
;;     is still ambiguous — the ambiguous one is the seat's question.
;; A4: a hosted card's own zone is just onhost, so a selectable listing must name
;;     its host and the server the host is in (Send a Message targets).
;; =============================================================================

(deftest upgrade-rez-strategy-failed-upgrade-does-not-pass-an-ambiguous-one
  (let [ctx (-> (upgrade-decision-ctx {:rez #{"Bio Vault" "Cyberdex Virus Suite"}
                                       :upgrade-rez-attempted #{76}})
                (assoc-in [:state :game-state :corp :servers :remote1 :content]
                          [(upgrade-card 76 "Bio Vault" "remote1")
                           (upgrade-card 77 "Cyberdex Virus Suite" "remote1")
                           (upgrade-card 78 "Cyberdex Virus Suite" "remote1")]))
        {:keys [result sent]} (run-upgrade-handler ctx)]
    (is (= :decision-required (:status result))
        (str "Bio Vault failed, but which Cyberdex to rez is still open, got: " result))
    (is (not-any? (fn [m] (= "continue" (:command m))) sent)
        (str "must not pass the window over an unresolved choice, sent: " sent))
    (is (not-any? (fn [m] (= "rez" (:command m))) sent)
        (str "must not re-send the failed rez or guess a Cyberdex, sent: " sent))))

(deftest selectable-hosted-ice-render-with-their-host-and-server
  (let [a (core/format-selectable-card {:cid 1 :title "Eli 1.0" :type "ICE" :zone [:onhost] :rezzed false
                                        :host {:cid 9 :title "Awakening Center" :zone [:servers :hq :content]}})
        b (core/format-selectable-card {:cid 2 :title "Eli 1.0" :type "ICE" :zone [:onhost] :rezzed false
                                        :host {:cid 8 :title "Awakening Center" :zone [:servers :rd :content]}})]
    (is (not= a b) (str "two hosted Eli 1.0 must be told apart: " a " vs " b))
    (is (re-find #"Awakening Center" a) a)
    (is (re-find #"hq" a) a)
    (is (re-find #"rd" b) b)))

(deftest rez-by-hand-with-duplicates-lists-the-copies-without-claiming-none-exist
  ;; A3: the pause for two same-title upgrades in one server sends the seat to
  ;; `rez "X"`. With duplicates that lookup lists the copies, and must not then say
  ;; the card is not installed.
  (let [board {:corp {:servers {:remote1 {:content [(upgrade-card 76 "Cyberdex Virus Suite" "remote1")
                                                    (upgrade-card 77 "Cyberdex Virus Suite" "remote1")]}}}
               :runner {}}]
    (with-mock-state (mock-client-state :side "corp" :game-state board)
      (let [out (with-out-str (ai/rez-card! "Cyberdex Virus Suite"))]
        (is (re-find #"Cyberdex Virus Suite \[0\]" out) (str "the copies must be listed with [N]: " out))
        (is (not (re-find #"Card not found installed" out))
            (str "listing two copies and then denying either exists is a contradiction: " out))))))

;; =============================================================================
;; Game F (2026-10-08, ai-netrunner [277]): `tank` typed at the APPROACH step
;; =============================================================================
;;
;; The Runner's `continue` stopped at "Run paused - ICE rezzed!" with the run
;; still at approach-ice. It then typed `tank "Whitespace"`. `tank` in
;; dev/send_command is set-strategy! plus ONE continue-run!; at approach that
;; one step is the plain pass into the encounter (handle-auto-continue), and the
;; only caller of signal-tank-once! is handle-runner-encounter-ice, which needs
;; a step that STARTS at the encounter. Nothing called continue-run! again
;; (`wait` is not a run loop), so no signal was ever sent — while the Runner's
;; prompt, which reads the tank SET (state/tank-authorized?) and not the LOG,
;; said "Tank stands … the Corp now owes you … re-sending `continue` or `tank`
;; will not move it". The Corp's --fire-unbroken was right not to fire, and the
;; game sat twenty minutes until the umpire pointed the Corp at `fire-subs`.
;; Read from the replay and both seat transcripts; this is the reproduction.
;;
;; Two properties, from [277]. The first testing block records what happens
;; today and is green; the second asserts the property and is red until fixed.

(defn- runner-approach-rezzed-state
  "The Runner at the APPROACH step of a Whitespace the Corp has just rezzed:
   no encounter on the wire yet, an empty paid-ability window, and the Runner
   holding priority (nobody has passed this window). The rez line itself was
   already reported on the previous tick, which is why that tick stopped."
  [subs]
  (let [whitespace {:cid 55 :title "Whitespace" :rezzed true :subroutines subs}]
    {:connected true
     :uid "test-user"
     :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
     :side "runner"
     :game-state {:active-player "runner"
                  :run {:phase "approach-ice" :position 1
                        :server [:rd] :no-action false}
                  :runner {:credit 5 :click 2
                           :prompt-state {:msg "You may use paid abilities"
                                          :prompt-type "run"
                                          :choices [] :selectable []}}
                  :corp {:credit 5
                         :servers {:rd {:ices [whitespace]}}}
                  :log []}}))

(deftest tank-at-the-approach-step-sends-no-signal-game-f
  (testing "what happened: `tank` at approach takes the plain approach pass and
            sends NO tank signal, and nothing in its output says so"
    (let [sent (atom [])]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (runner-approach-rezzed-state two-unbroken-subs)
          (runner-handlers/reset-state!)
          ;; exactly what dev/send_command `tank "Whitespace"` does
          (runs/set-strategy! {:tank #{"Whitespace"}})
          (let [out (with-out-str (runs/continue-run!))]
            (is (= 1 (count (filter #(= "continue" (:command %)) @sent)))
                (str "the one step is the approach pass, got: " @sent))
            (is (empty? (filter #(= "system-msg" (:command %)) @sent))
                (str "no signal reaches the Corp from the approach step, got: " @sent))
            (is (not (clojure.string/includes? out "Signaling"))
                (str "and `tank` does not claim to have signalled, got: " out))
            ;; [277] property 1: after `tank`, either the signal has been sent
            ;; or the output says it has not been sent yet. The wording is the
            ;; fix's choice; an honest line must at least mention the signal.
            (is (or (seq (filter #(= "system-msg" (:command %)) @sent))
                    (re-find #"(?i)signal" out))
                (str "RED (Game F): no signal was sent and the output does not"
                     " say so — the seat is left believing it has tanked, got: " out)))
          (runs/reset-strategy!)))))
  (testing "the wedge: at the encounter that followed, with NO signal in the shared
            log, the run-window guidance must not tell the Runner the Corp owes
            the subs — that text is what kept the Runner at `wait`"
    (with-mock-state (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil)
                               [:game-state :log] (signal-log false))
      (runner-handlers/reset-state!)
      (runs/set-strategy! {:tank #{"Whitespace"}})
      (let [cs @state/client-state
            out (with-out-str
                  (display/print-run-window-priority!
                   cs (get-in cs [:game-state :run]) "encounter-ice" "runner"))]
        ;; [277] property 2: "Tank stands … the Corp owes you" only when the
        ;; log holds a current signal for this encounter
        ;; (corp-decisions/runner-signaled-let-fire?), which it does not here.
        (is (not (clojure.string/includes? out "the Corp now owes you"))
            (str "RED (Game F): the Corp has seen no signal, yet the Runner is"
                 " told it is owed the subs, got: " out))
        (is (not (clojure.string/includes? out "will not move it"))
            (str "RED (Game F): the Runner is told nothing will move the window,"
                 " when a `continue` at the encounter would send the signal, got: " out)))
      (runs/reset-strategy!))
    (testing "control: once the signal IS in the log, the same text is right"
      (with-mock-state (assoc-in (runner-encounter-ctx-state two-unbroken-subs nil)
                                 [:game-state :log] (signal-log true))
        (runs/set-strategy! {:tank #{"Whitespace"}})
        (let [cs @state/client-state
              out (with-out-str
                    (display/print-run-window-priority!
                     cs (get-in cs [:game-state :run]) "encounter-ice" "runner"))]
          (is (clojure.string/includes? out "the Corp now owes you")
              (str "with the signal landed, the tank does stand, got: " out)))
        (runs/reset-strategy!)))))

;; =============================================================================
;; Round 1 review of the Game F fix: the two cases its own tests could not see
;; =============================================================================

(deftest approach-notice-survives-a-stale-signal-for-the-same-title
  ;; The first fix gated the approach notice on tank-window-state, which asks
  ;; runner-signaled-let-fire?. That predicate is scoped to "this encounter" by
  ;; `(> signal-idx encounter-idx)` — and at an APPROACH the marker for the
  ;; coming encounter does not exist yet, so a signal left over from an EARLIER
  ;; encounter of a same-titled ICE read as CURRENT and silenced the notice.
  ;; Two Whitespaces in one run, or one Whitespace approached twice, is routine.
  ;; Guest panel MAJOR; the gate now reads the tank flag, which is the only
  ;; question with an honest answer at a phase that has no encounter.
  (testing "a tank signal from a PREVIOUS encounter must not silence the notice"
    (let [sent (atom [])
          stale-log [{:text "ai-runner encounters Whitespace protecting R&D at position 1."}
                     {:text "ai-runner indicates to fire all unbroken subroutines on Whitespace."}
                     {:text "ai-runner passes Whitespace."}]]
      (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
        (with-mock-state (assoc-in (runner-approach-rezzed-state two-unbroken-subs)
                                   [:game-state :log] stale-log)
          (runner-handlers/reset-state!)
          (runs/set-strategy! {:tank #{"Whitespace"}})
          ;; The stale lines are OLD news by the time we are at this approach,
          ;; so let handle-events report them once (which is what happened on
          ;; the earlier tick in a real game) and assert on the tick after.
          ;; Without this, handle-events sits ahead of handle-auto-continue in
          ;; the handler list and answers first, and the notice is never reached.
          (with-out-str (runs/continue-run!))
          (let [out (with-out-str (runs/continue-run!))]
            ;; sanity: this log really does read as "signalled" to the
            ;; encounter-scoped predicate, which is why the old gate went quiet
            (is (corp-decisions/runner-signaled-let-fire?
                 @state/client-state "Whitespace")
                "fixture must reproduce the stale-signal reading, or this proves nothing")
            (is (re-find #"(?i)NOT signalled" out)
                (str "the notice must still fire: no signal for an encounter that has"
                     " not started can be current, got: " out))
            ;; THE WORDING, not just the presence of a notice. A seat reverted
            ;; the whole ai_runs delta and all 302 tests stayed green, because
            ;; the only assertions were "matches (?i)NOT signalled" and
            ;; "matches (?i)signal" — both true of the round-2 text that three
            ;; review rounds killed as FALSE (design round F2). So pin the two
            ;; dead claims by their absence:
            ;;   "this step is the approach pass"  — describes a send that has
            ;;     not happened yet and may be refused (D6);
            ;;   "Both sides must pass this approach window" — false, because
            ;;     handle-stalled-window-self-advance sends the second pass
            ;;     itself (D2/J3).
            (is (not (re-find #"(?i)this step is the approach pass" out))
                (str "the notice runs BEFORE send-continue!, so it describes the"
                     " window, not the step, got: " out))
            (is (not (re-find #"(?i)both sides must pass" out))
                (str "self-advance sends the second pass alone, got: " out))
            (is (re-find #"(?i)APPROACH window" out)
                (str "it must name the window it is describing, got: " out))
            ;; AND THE CLAIM MUST BE TRUE OF *THIS* FIXTURE. The log built above
            ;; CONTAINS "ai-runner indicates to fire all unbroken subroutines on
            ;; Whitespace" - that is the whole point of the stale-signal case -
            ;; so the notice's original sentence, "the log carries no tank signal
            ;; for Whitespace", was false in the one state this test sets up, and
            ;; this test was green over it because `(?i)NOT signalled` matched
            ;; anyway. The signal REACHED; it is merely no longer CURRENT for the
            ;; encounter about to start, which is exactly the distinction round 6
            ;; settled for the sibling surface (M3) and this one did not get.
            ;; EQUALITY on the two lines that make the claim, not substring
            ;; presence. A delta seat (astra) broke the first cut of these in one
            ;; line: "the log contains no signal whatsoever for this encounter or
            ;; any earlier encounter; no CURRENT signal exists" still denies the
            ;; fixture's historical signal while containing BOTH required
            ;; substrings and avoiding the forbidden one. There are exactly two
            ;; lines here and a third wording is a review decision, so pin them.
            ;; ALL FIVE LINES. Pinning the first two left the rest free: a
            ;; delta seat (fable) reverted the LAST line alone, back to
            ;; "while the log still carries no signal for it" - the same
            ;; unqualified claim, in the same false-for-this-fixture sense -
            ;; and the suite stayed green. The notice is five lines and every
            ;; one of them is a claim.
            (is (= ["   📡 NOT signalled: Whitespace."
                    "      The log as this client has it carries no CURRENT signal for this encounter."
                    "      This is an APPROACH window; the signal belongs to the encounter."
                    "      Mid-run this notice is ordinary. It is a fault only if you stop acting"
                    "      while no CURRENT signal for this encounter has appeared."]
                   (->> (clojure.string/split-lines out)
                        (drop-while #(not (clojure.string/includes? % "NOT signalled")))
                        (take 5)))
                (str "the notice may deny only a CURRENT signal for THIS encounter -"
                     " this fixture's log does carry an earlier one for Whitespace."
                     " got: " out))
            ;; and the token the other two surfaces emit must be greppable on ONE
            ;; line here too, or a transcript scan for it misses this notice.
            (is (some #(clojure.string/includes?
                        % "no CURRENT signal for this encounter")
                      (clojure.string/split-lines out))
                (str "the token must not be split across a line break, got: " out))
            (is (empty? (filter #(= "system-msg" (:command %)) @sent))
                (str "and still nothing is sent from the approach step, got: " @sent)))
          (runs/reset-strategy!))))))

(deftest diagnose-blocker-names-the-unsent-tank
  ;; A revert table called this out: the diagnose-blocker "Owner:" line was
  ;; changed with no red-to-green witness. diagnose-blocker is where a seat
  ;; goes once it already suspects it is wedged, and in Game F it was the
  ;; surface that told the Runner the Corp owed the subs while the Corp's own
  ;; copy said the Runner still owed the break step.
  (let [whitespace {:cid 55 :title "Whitespace" :rezzed true
                    :subroutines two-unbroken-subs}
        base (fn [log]
               {:connected true :uid "test-user"
                :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
                :side "runner"
                :game-state {:active-player "runner" :turn 5
                             :run {:server ["servers" "rd"] :position 1
                                   :phase "encounter-ice"}
                             :encounters {:ice whitespace}
                             :corp {:credit 5 :servers {:rd {:ices [whitespace]}}}
                             :runner {:click 2 :credit 5 :rig {}
                                      :prompt-state {:msg "You may use paid abilities"
                                                     :prompt-type "run"
                                                     :choices [] :selectable []}}
                             :log log}})]
    (testing "tanked, never signalled: the window is OURS and the line says so"
      (with-mock-state (base [])
        (runs/set-strategy! {:tank #{"Whitespace"}})
        (let [out (with-out-str (display/show-blocker-diagnosis))]
          (is (not (re-find #"Owner: the CORP" out))
              (str "the Corp has seen no signal; it owns nothing here, got: " out))
          (is (re-find #"(?i)carries no CURRENT signal for your tank" out)
              (str "must name the unsent signal, got: " out))
          ;; D5: not predicting and not helping are different requirements;
          ;; this is the surface whose documented job is the next command.
          ;; THE ESCALATION, pinned. Round 4 moved it here from the pure arm
          ;; (which cannot read latch state and so cannot tell a successful
          ;; break from a lost send), and round 5's harness showed the move was
          ;; unwitnessed: reverting this line to its round-4 text left the
          ;; suite GREEN. diagnose-blocker is the documented home of "the ONE
          ;; next command", and in the lost-send state signal-tank-once!'s own
          ;; escalation is report-once! keyed on the mark, so a seat that
          ;; arrives later gets it from nowhere else.
          (is (re-find #"umpire-ping" out)
              (str "must leave a route out of the lost-send state, got: " out))
          ;; M2: this surface must not ASSIGN the window to us when a diverged
          ;; mirror means we cannot establish who holds it.
          (is (not (re-find #"Owner: YOU" out))
              (str "ownership cannot be established from an absent signal, got: " out))
          (is (re-find #"(?i)Breaking needs no signal" out)
              (str "must name the action that depends on no latch, got: " out))
          ;; M1: and must not prescribe the one that can send and print nothing.
          (is (not (re-find #"(?i)`tank` it again" out))
              (str "re-tanking can silently no-op in the lost-send state, got: " out))
          ;; It must NOT tell the seat to hold: round 4's deleted :unknown line
          ;; said "Hold." with no next command, and holding is the one action
          ;; that triggers no resync (round 5, L1).
          (is (not (re-find #"(?i)\bHold\b" out))
              (str "holding triggers no recovery from here, got: " out)))
        (runs/reset-strategy!)))
    (testing "control: once the signal is in the log, the Corp owns it again"
      (with-mock-state (base (signal-log true))
        (runs/set-strategy! {:tank #{"Whitespace"}})
        (let [out (with-out-str (display/show-blocker-diagnosis))]
          (is (re-find #"Owner: the CORP" out)
              (str "a signalled tank is the Corp's to answer, got: " out)))
        (runs/reset-strategy!)))))
