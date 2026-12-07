(ns ai-basic-actions-test
  "Regression tests for ai_basic_actions.clj.

   Locks down: post-discard pause guard in start-turn! (commit 4ad15ddbc).
   Upstream's two-phase end-turn pauses on :corp-post-discard / :runner-post-discard
   when a card sets :force-post-discard-{self,opponent}. Sending start-turn during
   that pause desyncs the engine."
  (:require [clojure.test :refer :all]
            [clojure.string :as str]
            [test-helpers :refer :all]
            [ai-basic-actions :as basic]
            [ai-state :as state]
            [ai-core :as core]
            [ai-websocket-client-v2 :as ws]))

(def ^:private card-search-game-state
  {:runner {:click 4 :credit 5 :hand [{:title "Sure Gamble"}] :deck-count 35}
   :corp {:click 3 :credit 5 :hand [] :deck-count 35}
   :turn 1
   :active-player "runner"
   :log []})

(deftest test-draw-to-card-returns-its-status-map
  ;; #218: `find-card!` was nested inside this fn's body, so the fn returned that
  ;; inner defn's VAR on every path instead of the map its docstring promises.
  (testing "draw-to-card returns its documented status map, not a var"
    (with-mock-state (mock-client-state :side "runner" :game-state card-search-game-state)
      (let [draw-result (basic/draw-to-card! "Sure Gamble")]
        (is (= {:status :success :card "Sure Gamble" :draws 0}
               (dissoc draw-result :cursor)))))))

(deftest test-start-turn-blocks-on-corp-post-discard
  (testing "start-turn! returns :post-discard-pending error and sends nothing"
    (let [sent (atom [])
          game-state {:corp-post-discard {:active true}
                      :runner {:click 0 :credit 5 :hand []}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 5
                      :active-player "Corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :post-discard-pending (:reason result)))
            (is (empty? @sent) "must not send start-turn while pause is active")))))))

(deftest test-start-turn-blocks-on-runner-post-discard
  (testing "Mirror guard for runner-post-discard"
    (let [sent (atom [])
          game-state {:runner-post-discard {:active true}
                      :runner {:click 0 :credit 5 :hand []}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 5
                      :active-player "Runner"
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :post-discard-pending (:reason result)))
            (is (empty? @sent))))))))

(deftest test-start-turn-no-guard-when-post-discard-flag-absent
  (testing "Guard only fires when :active key is true (not when key is missing)"
    (let [sent (atom [])
          ;; No post-discard flags. Should fall through to other guards (opp-clicks > 0 here),
          ;; NOT to the post-discard branch.
          game-state {:runner {:click 0 :credit 5 :hand []}
                      :corp {:click 2 :credit 5 :hand []}
                      :turn 5
                      :active-player "Corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (not= :post-discard-pending (:reason result))
                "Without :active flag, post-discard branch must not fire")))))))

(deftest test-start-turn-recognizes-an-overlapping-opponent-username
  (testing "Clam does not mistake Clamatius's end-turn line for its own"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 5 :hand []
                               :user {:username "Clam"}}
                      :corp {:click 0 :credit 5 :hand []
                             :user {:username "Clamatius"}}
                      :turn 1
                      ;; The engine-consistent shape for "Clamatius just ended".
                      ;; :active-player still names the FINISHER until the next
                      ;; player starts, and :end-turn marks the boundary. The
                      ;; first version of this fixture said :active-player
                      ;; "runner" with no :end-turn, which is a state the engine
                      ;; never produces — and #220's ownership guard keys on
                      ;; :end-turn, so it never ran here. Both review seats
                      ;; caught it: the test meant to prove the two fixes compose
                      ;; was exercising only one of them.
                      :active-player "corp"
                      :end-turn true
                      :log [{:text "Clamatius is ending their turn 1 with 5 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :success (:status result)))
            (is (= "start-turn" (get-in (first @sent) [:data :command])))))))))

(deftest test-start-turn-refuses-the-finisher-despite-an-overlapping-username
  ;; The success case above proves the two fixes AGREE. It cannot prove #220's
  ;; guard is still there: deleting the guard leaves it green, because the Runner
  ;; is allowed to start in that state either way (round-2 panel MINOR). This is
  ;; the refusal direction of the same composition — same overlapping names, same
  ;; boundary, but the seat asking is the one that just FINISHED.
  ;;
  ;; This case pins #220 specifically. It does NOT also pin #193: the seat here
  ;; is Clamatius, the LONGER name, so reverting exact authorship to substring
  ;; matching leaves it green. The success-direction test above is the one that
  ;; catches that mutation, because there the seat is "Clam" and the opponent's
  ;; "Clamatius is ending" line is what substring matching steals. The pair
  ;; covers both fixes; neither test covers both on its own. (An earlier version
  ;; of this comment claimed otherwise and had the usernames backwards — caught
  ;; by a round-3 review seat.)
  (testing "Clam(atius), having just ended, is refused a second consecutive turn"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 5 :hand []
                               :user {:username "Clam"}}
                      :corp {:click 0 :credit 5 :hand []
                             :user {:username "Clamatius"}}
                      :turn 1
                      ;; Clamatius (corp) just ended, so corp is still
                      ;; :active-player and the RUNNER is owed the start.
                      :active-player "corp"
                      :end-turn true
                      :log [{:text "Clamatius is ending their turn 1 with 5 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :not-your-turn (:reason result)))
            (is (= "runner" (:expected-side result)))
            (is (empty? @sent) "a refused start-turn must put nothing on the wire")))))))

(deftest test-turn-log-ownership-is-exact-in-end-turn-guards
  (let [client-state (mock-client-state
                       :side "runner"
                       :game-state {:runner {:click 0 :user {:username "Clam"}}
                                    :corp {:click 0 :user {:username "Clamatius"}}
                                    :active-player nil
                                    :log [{:text "Clamatius is ending their turn 1."}
                                          {:text "Clamatius started their turn 2."}]})]
    (with-mock-state client-state
      (testing "an opponent's overlapping end line is not our already-ended proof"
        (is (false? (#'basic/already-ended-this-turn? client-state))))
      (testing "an opponent's overlapping start line proves their turn is underway"
        (is (true? (#'basic/opponent-turn-underway? client-state)))))))

(deftest test-turn-log-ownership-handles-space-prefix-and-rendered-pronoun
  (let [client-state (mock-client-state
                       :side "runner"
                       :game-state {:runner {:click 0 :user {:username "Clam"}}
                                    :corp {:click 0 :user {:username "Clam Jones"}}
                                    :active-player nil
                                    :log [{:text "Clam Jones is ending her turn 1."}
                                          {:text "Clam Jones started her turn 2."}]})]
    (with-mock-state client-state
      (testing "the longer opponent name does not become our already-ended proof"
        (is (false? (#'basic/already-ended-this-turn? client-state))))
      (testing "the opponent's rendered pronoun still proves their turn is underway"
        (is (true? (#'basic/opponent-turn-underway? client-state)))))))

;; ============================================================================
;; Opening-mulligan race: Corp must not start turn 1 while the opponent's
;; mulligan is unresolved. The Corp can keep + start-turn before the Runner
;; finishes mulligan; the engine then grants Corp clicks but bounces every
;; action off the pending-mulligan prompt — a wedged half-started turn. Detected
;; from our OWN waiting prompt (the server tells us directly; no fog-of-war).
;; ============================================================================

(deftest test-start-turn-blocks-while-opponent-mulligan-pending
  (testing "Corp start-turn! is refused (sends nothing) while its own prompt is the pending-mulligan wait"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 5 :hand []}
                      :corp {:click 0 :credit 5 :hand []
                             :prompt-state {:msg "Waiting for Runner to keep hand or mulligan"
                                            :prompt-type "waiting" :selectable []}}
                      :turn 0
                      :active-player "corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :opponent-mulligan (:reason result)))
            (is (empty? @sent) "must not send start-turn while opponent mulligan pending")))))))

(deftest test-start-turn-allows-first-turn-when-no-mulligan-prompt
  (testing "Corp first turn is NOT blocked by the mulligan guard once the prompt is gone"
    (let [sent (atom [])
          ;; No pending-mulligan prompt: mulligan resolved, Corp may start.
          game-state {:runner {:click 0 :credit 5 :hand []}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 0
                      :active-player "corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (not= :opponent-mulligan (:reason result))
                "mulligan guard must not fire when no pending-mulligan prompt is present")
            (is (seq @sent) "should attempt to send start-turn")))))))

(deftest test-can-start-turn-reports-opponent-mulligan
  (testing "can-start-turn? surfaces :opponent-mulligan for the pending-mulligan wait"
    (let [game-state {:runner {:click 0 :credit 5 :hand []}
                      :corp {:click 0 :credit 5 :hand []
                             :prompt-state {:msg "Waiting for Runner to keep hand or mulligan"
                                            :prompt-type "waiting" :selectable []}}
                      :turn 0
                      :active-player "corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (let [result (basic/can-start-turn?)]
          (is (false? (:can-start result)))
          (is (= :opponent-mulligan (:reason result))))))))

;; The mirror: the mulligan *this* seat still owes. #87 guarded only the
;; opponent's half. Nothing stopped a seat from starting its own turn over its
;; own live 'Keep hand?' prompt — and the engine does not stop it either, so the
;; turn really begins and the mandatory draw really happens. Observed live on
;; game e753fdee: the Corp kept a SIX-card starting hand at Turn 1 / 3 clicks.
(def ^:private my-mulligan-game-state
  {:runner {:click 0 :credit 5 :hand [] :keep false}
   :corp {:click 0 :credit 5 :hand [] :keep false
          :prompt-state {:msg "Keep hand?" :prompt-type "mulligan"
                         :choices [{:value "Keep"} {:value "Mulligan"}]}}
   :turn 0
   :active-player "runner"
   :end-turn true
   :log []})

(deftest test-can-start-turn-reports-my-own-mulligan
  (testing "can-start-turn? refuses while I still owe my own opening mulligan"
    (with-mock-state (mock-client-state :side "corp" :game-state my-mulligan-game-state)
      (let [result (basic/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :my-mulligan (:reason result)))))))

(deftest test-start-turn-refuses-with-no-game-state
  (testing "start-turn! sends NOTHING when :game-state is nil but :gameid survives"
    ;; Guest-panel CRITICAL. resync-game! clears :game-state and keeps :gameid.
    ;; Every input start-turn! reads then defaults falsy — turn 0, nil clicks,
    ;; empty log — which IS the is-first-turn? signature, so it sent on the
    ;; preserved gameid. The :keep guard cannot catch this: an absent flag is
    ;; not `false`, so my-mulligan-pending? correctly says "not pending".
    ;; Unknown state needs its own refusal.
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp") :game-state nil)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :no-game-state (:reason result)))
            (is (empty? @sent))))))))

;; ----------------------------------------------------------------------------
;; The refusal must not DIAGNOSE what it cannot see (review panel, MAJOR).
;;
;; :game-state nil has a fourth reading the enumeration missed: an ordinary
;; unstarted lobby, which has a :gameid, a side and no board just like a failed
;; resync does. Telling that seat the game "has ended, been purged, or the resync
;; did not complete" and offering ./dev/reset.sh points it at the one command that
;; destroys the healthy lobby it is sitting in — the #125 mistake, again.
;;
;; These tests assert the FRAMING, not that some token appears: the lobby case
;; must not offer the destructive remedy, and the genuinely-boardless case must
;; keep it. Both previous no-state tests omitted :lobby-state entirely, which is
;; why the suite stayed green through this.
;; ----------------------------------------------------------------------------

(deftest test-start-turn-in-an-unstarted-lobby-does-not-claim-the-game-died
  (testing "seated in a waiting room: refuse, but do not diagnose a teardown"
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp")
                              :game-state nil
                              :lobby-state {:started false :title "test lobby"})
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)
                out (with-out-str (reset! result (basic/start-turn!)))]
            (is (= :error (:status @result)))
            (is (= :no-game-state (:reason @result)))
            (is (empty? @sent) "an unstarted lobby has no turn to start")
            (is (not (str/includes? out "reset.sh"))
                (str "THE bug: reset.sh destroys the healthy lobby the seat is in. Got:\n" out))
            (is (not (str/includes? out "has ended"))
                (str "must not assert a teardown it cannot see. Got:\n" out))
            (is (str/includes? out "not started yet")
                (str "must name the state it IS in. Got:\n" out))))))))

(deftest test-start-turn-with-no-lobby-state-keeps-the-teardown-guidance
  (testing "board gone and no lobby: the ended/purged/resync enumeration is right here"
    ;; The complement of the test above — a fix that made every no-board refusal
    ;; say "waiting in a lobby" would trade one false claim for another.
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp") :game-state nil)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)
                out (with-out-str (reset! result (basic/start-turn!)))]
            (is (= :no-game-state (:reason @result)))
            (is (empty? @sent))
            (is (str/includes? out "game-over-status")
                (str "a started game that lost its board should be diagnosed. Got:\n" out))))))))

(deftest test-end-turn-in-an-unstarted-lobby-does-not-claim-the-game-died
  (testing "end-turn's identical refusal text needs the identical discrimination"
    ;; Same defect, second site: end-turn! printed the same four lines verbatim,
    ;; so fixing only start-turn! would leave the neighbouring command lying.
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp")
                              :game-state nil
                              :lobby-state {:started false :title "test lobby"})
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)
                out (with-out-str (reset! result (basic/end-turn!)))]
            (is (= :error (:status @result)))
            (is (= :no-game-state (:reason @result)))
            (is (empty? @sent))
            (is (not (str/includes? out "reset.sh"))
                (str "THE bug, second site. Got:\n" out))
            (is (str/includes? out "not started yet")
                (str "must name the state it IS in. Got:\n" out))))))))

(deftest test-start-turn-refuses-over-my-own-mulligan
  (testing "start-turn! sends NOTHING while my own mulligan is unresolved"
    ;; The assertion that matters is `(empty? @sent)`. A refusal that still puts
    ;; the message on the wire is not a refusal: the engine has no ordering check
    ;; of its own, so the turn would start regardless of what we printed.
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state my-mulligan-game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (basic/start-turn!)]
            (is (= :error (:status result)))
            (is (= :my-mulligan (:reason result)))
            (is (empty? @sent)
                "THE bug: start-turn went out and the engine happily granted clicks + the mandatory draw")))))))

;; ============================================================================
;; smart-end-turn! over-hand-size: must END (to trigger discard prompt), not refuse
;; ============================================================================
;; Regression for the self-play deadlock: a side at 0 clicks but over hand size
;; with no active discard prompt. The old over-hand-size guard returned
;; :over-hand-size and sent nothing, so the autonomous loop spun forever - the
;; discard prompt only appears AFTER end-turn is sent. end-turn! itself handles
;; oversized hands (engine prompts for discard), so smart-end-turn! must defer to
;; it rather than block.

(deftest test-smart-end-turn-over-hand-size-ends-to-trigger-discard
  (testing "over hand size + 0 clicks + no prompt -> sends end-turn (not :over-hand-size)"
    (let [sent (atom [])
          hand6 (vec (repeat 6 {:title "Hedge Fund" :type "Operation"}))
          game-state {:corp {:click 0 :credit 5 :hand hand6 :hand-count 6
                             :hand-size {:total 5} :installed {} :prompt-state nil}
                      :runner {:click 0 :credit 5 :hand []}
                      :turn 8
                      :active-player "Corp"
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      ;; turn legitimately started; nothing in log says we ended
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [result (basic/smart-end-turn!)]
            (is (not= :over-hand-size (:status result))
                "must not refuse with :over-hand-size")
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "must send end-turn to trigger the engine discard prompt")))))))

;; ============================================================================
;; check-auto-end-turn! must forewarn the discard prompt under fog of war.
;; Regression for marquee Opus↔Terra game B: it counted (count :hand), but our
;; own hand CONTENTS are hidden in wire state (only :hand-count is real), so the
;; count read 0, the "game will prompt for discard" line never printed, and the
;; seat — told "Auto-ending turn (0 clicks, no prompts)" — hit the engine's
;; discard prompt unannounced.

(deftest test-check-auto-end-turn-forewarns-discard-under-fog-of-war
  (testing "over hand size known only via :hand-count -> forewarns discard before auto-ending"
    (let [sent (atom [])
          ;; the live wire shape: hand contents hidden, only the count is real
          game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 6
                               :hand-size {:total 5} :installed {} :prompt-state nil}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 8
                      :active-player "runner"
                      :log []}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"exceeds max" out)
                (str "must forewarn the coming discard prompt, got: " out))
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "still auto-ends — the engine's discard prompt is the mechanism")))))))

;; ============================================================================
;; #103: auto-end must not swallow the final paid-ability window
;; ============================================================================
;; Marquee ac71ce63 (Fable Corp): the instant the last click was spent,
;; check-auto-end-turn! fired end-turn — no beat to rez Nico Campaign in the
;; end-of-turn paid window. The seat only recovered by rezzing AFTER the auto-end
;; (legal, but non-obvious enough that it flagged the timing as suspect).
;;
;; Only the AUTOMATIC path yields the beat. smart-end-turn! is the explicit "end
;; my turn" command — the heuristic bots call it after their action loop, so
;; pausing THAT would wedge autonomous self-play. Splitting the two is what makes
;; this deadlock-safe.

(defn- corp-eot-state
  "Corp at 0 clicks with one unrezzed asset installed in a remote.

  `title` defaults to Nico Campaign, #103's own example. Pass a [click]-ability
  asset or an Ambush to vary the card class. Which of them WANTS rezzing here is
  card-dependent and is argued in #269/#270, not restated here — note only that an
  end-of-turn Nico rez does pay, it is merely dominated by the boundary rez."
  [& {:keys [credit cost rezzed title]
      :or {credit 5 cost 2 rezzed false title "Nico Campaign"}}]
  {:corp {:click 0 :credit credit :hand [] :hand-count 3
          :hand-size {:total 5} :installed {} :prompt-state nil
          :servers {:remote1 {:content [{:cid 99 :title title
                                         :type "Asset" :cost cost :rezzed rezzed}]}}}
   :runner {:click 0 :credit 5 :hand []}
   :turn 8
   :active-player "corp"
   :log []})

(deftest test-check-auto-end-turn-offers-paid-window-beat
  (testing "#103: an affordable unrezzed asset pauses the auto-end and names it"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state (corp-eot-state))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"Nico Campaign" out)
                (str "must name the card the paid window is for, got: " out))
            (is (not (some #(= "end-turn" (get-in % [:data :command])) @sent))
                "must NOT auto-end over an available paid-ability window")))))))

(deftest test-check-auto-end-turn-ignores-unaffordable-rez
  (testing "#103 no false pause: a rez we cannot pay for is not a window worth holding"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp"
                                          :game-state (corp-eot-state :credit 1 :cost 4))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [_out (with-out-str (basic/check-auto-end-turn!))]
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "unaffordable rez must still auto-end")))))))

;; Guest-review catch (GPT-5.6): affordability read the credit POOL only, so a
;; Corp at 0 credits holding a rezzed Mumba Temple (2 recurring, explicitly usable
;; for :rez) was told it could not afford a 2-cost asset — the window closed and
;; #103 reproduced for exactly the cards it was written to protect. The error is
;; asymmetric: a missed window IS the bug, while a spurious pause costs one
;; end-turn, so the predicate errs generous.

(deftest test-check-auto-end-turn-counts-recurring-credits
  (testing "#103: recurring credits on rezzed cards count toward rez affordability"
    (let [sent (atom [])
          game-state {:corp {:click 0 :credit 0 :hand [] :hand-count 3
                             :hand-size {:total 5} :installed {} :prompt-state nil
                             :servers {:remote1 {:content [{:cid 1 :title "Mumba Temple"
                                                            :type "Asset" :cost 0 :rezzed true
                                                            :counter {:recurring 2}}
                                                           {:cid 2 :title "Nico Campaign"
                                                            :type "Asset" :cost 2 :rezzed false}]}}}
                      :runner {:click 0 :credit 5 :hand []}
                      :turn 8 :active-player "corp" :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"Nico Campaign" out)
                (str "2 recurring credits make a 2-cost rez affordable, got: " out))
            (is (not (some #(= "end-turn" (get-in % [:data :command])) @sent))
                "must hold the window open, not end the turn")))))))

(deftest test-check-auto-end-turn-ignores-already-rezzed
  (testing "#103 no false pause: an already-rezzed asset offers no rez window"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp"
                                          :game-state (corp-eot-state :rezzed true))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [_out (with-out-str (basic/check-auto-end-turn!))]
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "already-rezzed asset must still auto-end")))))))

;; #269. The paid window's hint used to read "Rez now if you want it up on the
;; Runner's turn, then 'end-turn'", then "Rez those first if you want them". Both
;; steered the seat toward rezzing. Whether rezzing in THIS window is right is
;; card-dependent in a way the surface cannot know, and marquee aa73c305 turn 4
;; followed the old line and lost the card it rezzed. The window itself is right
;; (#103 — auto-ending silently threw it away); only the steer was wrong.
;;
;; This test pins the line's SHAPE rather than banning wordings. Round 2 showed why:
;; an earlier version of it excluded "up on the Runner's turn", "rez (now|those|
;; them|it) " and "first", and "Rez now!" walked through all three on the trailing
;; space while every other assertion stayed green. Enumerating the forbidden
;; spellings pins the history; asserting the contract pins the contract.
;;
;; The per-card timing argument is deliberately NOT restated here — it lives in
;; #269/#270, having been wrong in three different ways across three review rounds
;; while it sat in comments.

(deftest test-paid-window-hint-recommends-neither-action
  (testing "the eot rez hint offers both actions and recommends neither, for every
            card class the window fires for (#269, marquee aa73c305 turn 4)"
    ;; Both classes, because one card-independent line is printed for all of them:
    ;; whatever it says is said about every card. Urtica Cipher is the 0¢ Ambush.
    (doseq [[title cost] [["Regolith Mining License" 2]
                          ["Urtica Cipher" 0]]]
      (let [sent (atom [])]
        (with-mock-state (mock-client-state
                          :side "corp"
                          :game-state (corp-eot-state :title title :cost cost))
          (with-redefs [ws/send-message! (mock-websocket-send! sent)
                        basic/turn-started-since-last-opp-end? (fn [] true)]
            (let [out (with-out-str (basic/check-auto-end-turn!))
                  lines (str/split-lines out)
                  hint (some #(when (re-find #"💡" %) %) lines)
                  ;; Round 4: inspecting the 💡 line alone let an added steer pass
                  ;; on any OTHER line. Every line that mentions a rez has to be
                  ;; accounted for, so collect them all and compare the set.
                  rez-lines (filter #(re-find #"(?i)rez" %) lines)]
              ;; #103's purpose: window held, card named.
              (is (re-find #"Regolith|Urtica" out)
                  (str title ": must still name the card, got: " out))
              (is (not (some #(= "end-turn" (get-in % [:data :command])) @sent))
                  (str title ": must still hold the window open, not auto-end"))
              ;; The contract, asserted positively: the hint offers the rez command
              ;; and the end-turn command, and consists of nothing else. Any added
              ;; clause — a payoff claim, an imperative, a "usually right here" —
              ;; fails this, without the test having to guess its wording.
              (is (some? hint)
                  (str title ": the paid window must print a 💡 hint line, got: " out))
              (is (= (str "💡 " core/paid-window-rez-offer) hint)
                  (str title ": the hint must be exactly the shared offer and nothing "
                       "more — an added clause is the steer coming back. Change "
                       "core/paid-window-rez-offer if this is deliberate, and read "
                       "#269 first. Got: " hint))
              ;; EVERY rez-mentioning line, so a steer cannot hide on a new one.
              (is (= [(format "   💰 %s may still be rezzable for %d¢ — check" title cost)
                      (str "💡 " core/paid-window-rez-offer)]
                     rez-lines)
                  (str title ": these are the only two lines that may mention a rez. "
                       "An extra one is the steer coming back somewhere else — round 4 "
                       "passed every other assertion that way. Got: " (vec rez-lines))))))))))

;; #269. The surface tests above assert each line EQUALS core/paid-window-rez-offer,
;; which pins the two surfaces together but says nothing about what the constant
;; contains — a mutation appending "Rez now!" to the constant itself passed every
;; one of them, because it moved both sides of the equality (my own mutation
;; battery, round 3). So the constants are locked here against written-out
;; literals. That is deliberately a golden-string test: this text IS the
;; deliverable, three rounds of review went into what it may and may not claim,
;; and a change to it must be a conscious one rather than a passing edit.

(deftest test-paid-window-guidance-text-is-locked
  (testing "#269: these two strings are reviewed policy — changing one means
            changing what the harness tells a seat to do"
    (is (= "A rez here is optional: 'rez <name>' rezzes, 'end-turn' closes the window"
           core/paid-window-rez-offer)
        (str "the rez offer must name both actions and recommend NEITHER. Rounds 1-3 "
             "removed, in order: a Runner's-turn payoff claim, 'Rez those first ... "
             "then', and a re-added 'Rez now!'. If you are changing this on purpose, "
             "read #269 and #270 first."))
    (is (= "Scoring an agenda costs no click, so this window can still do it"
           core/paid-window-score-note)
        (str "the score note states the CLICK fact and stops. It must not steer: "
             "'scoring forfeits nothing' is false (Atlas, Vitruvius and Beale give up "
             "an over-advance payoff when scored at the requirement, Azef Protocol "
             "wants another card trashed), so the old 'do that before end-turn' rested "
             "on a false premise. #269 round 3."))))

;; ============================================================================
;; #271: the scorable-agenda arm — clicks guard, arm order, and the hidden window
;; ============================================================================
;; #269's rounds 3 and 4 found the arm wrong and my rewrite of it wrong, and it
;; was reverted; #271 is the carried work. Three defects, all from where the arm
;; sat and what it did not check:
;;
;;   1. No clicks guard. ai_card_actions' `advance` calls check-auto-end-turn!
;;      unconditionally, so advancing to scorable on click 1 of 3 printed
;;      "Cannot auto-end turn" and "manually end turn" to a Corp with two
;;      actions left. A seat that obeys forfeits them.
;;   2. It preceded both prompt arms, so a last click spent on a card that hands
;;      the Runner a decision landed here instead — and #114's deferred re-check
;;      was never armed, which orphans the turn at 0 clicks forever.
;;   3. Naming the agenda suppressed the #103 rezzables list entirely, so a Corp
;;      holding a scorable agenda AND an affordable unrezzed card was never told
;;      the paid window existed. That is the window #103 was filed to protect.
;;
;; The fixture takes `click` rather than pinning it to 0, which is what made
;; defect 1 invisible to the test the reverted attempt shipped with.

(defn- corp-scorable-state
  "Corp with a scorable agenda installed in a remote.

  `click` VARIES — a fixture that pins it to 0 cannot see #271 defect 1 at all.
  `rezzable?` adds #103's Nico Campaign in a second remote (defect 3: both
  obligations pending at once). `prompt` puts a prompt in :prompt-state
  (defect 2). Hostile Takeover at 2/2 is the cheapest scorable shape."
  [& {:keys [click prompt rezzable? credit]
      :or {click 0 prompt nil rezzable? false credit 5}}]
  {:corp {:click click :credit credit :hand [] :hand-count 3
          :hand-size {:total 5} :installed {} :prompt-state prompt
          :servers (cond-> {:remote1 {:content [{:cid 1 :title "Hostile Takeover"
                                                 :type "Agenda" :advance-counter 2
                                                 :advancementcost 2}]}}
                     rezzable?
                     (assoc :remote2 {:content [{:cid 2 :title "Nico Campaign"
                                                 :type "Asset" :cost 2 :rezzed false}]}))}
   :runner {:click 0 :credit 5 :hand []}
   :turn 8
   :active-player "corp"
   :log []})

(deftest test-scorable-agenda-with-clicks-left-says-nothing-at-all
  (testing "#271 defect 1 (r1 panel, MAJOR): with clicks in hand this check has
            nothing to report \u2014 every arm gates on clicks=0, and advance already
            prints the scorable notice itself"
    ;; r1 shipped a clicks>0 scorable note here. Both seats and I found five
    ;; separate things wrong with it; the first was that its rationale was false
    ;; (ai_card_actions.clj:959 already prints "X is now SCORABLE!" plus the
    ;; `score` command, two lines before this call), so the arm was deleted.
    ;;
    ;; Varying :click is the point: 0 is covered by the obligations tests below,
    ;; and a fixture that pins it is what hid this defect from the test #269's
    ;; reverted attempt shipped with. nil is in the list because the deleted arm
    ;; claimed in a comment to handle it and no fixture omitted :click (r1 F7).
    (doseq [click [1 2 3 nil]]
      (let [sent (atom [])
            gs (cond-> (corp-scorable-state :click click)
                 (nil? click) (update :corp dissoc :click))]
        (with-mock-state (mock-client-state :side "corp" :game-state gs)
          (with-redefs [ws/send-message! (mock-websocket-send! sent)
                        basic/turn-started-since-last-opp-end? (fn [] true)]
            (let [out (with-out-str (basic/check-auto-end-turn!))]
              ;; Whole output, not a line. The defect was a TRUE fact ("this
              ;; agenda is scorable") printed with false ones stapled to it, and
              ;; an assertion that only banned the wordings I thought of would
              ;; have let the next one through (#269 rounds 2 and 4).
              (is (= "" out)
                  (str "click " click ": the auto-end check has nothing to say "
                       "with clicks in hand. Any output here is a surface that "
                       "has to be true under a prompt and on every click-"
                       "consuming caller, which is what r1's arm was not. Got:\n"
                       out))
              (is (empty? @sent)
                  (str "click " click ": and nothing may be sent")))))))))

(deftest test-scorable-agenda-at-zero-clicks-still-arms-the-114-recheck
  (testing "#271 defect 2: a scorable agenda must not swallow the :waiting prompt
            arm — without the #114 arm the turn is orphaned at 0 clicks forever"
    (let [sent (atom [])
          prompt {:msg "Waiting for Runner to resolve Public Trail"
                  :prompt-type "waiting"}]
      (with-mock-state (mock-client-state
                         :side "corp"
                         :game-state (corp-scorable-state :click 0 :prompt prompt))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (some? (:auto-end-deferred @state/client-state))
                (str "the #114 arm must be set — the scorable arm used to claim this "
                     "state and nothing re-evaluated the turn. Got:\n" out))
            (is (re-find #"(?i)runner owes a decision" out)
                (str "must name who owes the decision, got:\n" out))
            ;; The turn is NOT in a window the seat can act in: a prompt is up, so
            ;; board.cljs renders no basic actions. Offering a score here is the
            ;; advice the prompt refuses.
            (is (not (re-find #"(?i)score" out))
                (str "must not offer a score the active prompt refuses, got:\n" out))
            (is (empty? @sent)
                "must not end the turn while the opponent owes a decision")))))))

(deftest test-scorable-agenda-at-zero-clicks-under-our-own-prompt-says-resolve-it
  (testing "#271 defect 2: a prompt WE owe outranks the scorable note — the seat
            cannot score or end until it resolves"
    (let [sent (atom [])
          prompt {:msg "Choose a card to discard" :prompt-type "select"
                  :choices [{:value "x"}] :eid {:eid 1}}]
      (with-mock-state (mock-client-state
                         :side "corp"
                         :game-state (corp-scorable-state :click 0 :prompt prompt))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"Active prompt must be resolved first" out)
                (str "the blocking-prompt arm must win, got:\n" out))
            (is (not (re-find #"(?i)score" out))
                (str "must not offer a score the prompt refuses, got:\n" out))
            (is (empty? @sent) "must not end the turn under an unresolved prompt")))))))

(deftest test-both-obligations-are-named-when-both-are-pending
  (testing "#271 defect 3: a scorable agenda must not hide the #103 rez window —
            both are facts about the same state and both get named"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state
                         :side "corp"
                         :game-state (corp-scorable-state :click 0 :rezzable? true))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))
                lines (remove str/blank? (str/split-lines out))]
            (is (re-find #"Hostile Takeover" out)
                (str "the agenda must be named, got:\n" out))
            (is (re-find #"Nico Campaign" out)
                (str "#103's window is hidden by the scorable arm — this is the "
                     "defect. Got:\n" out))
            ;; Both shared constants, so this surface cannot drift from the wake
            ;; guidance the way the two did before #269 made them constants.
            (is (some #(= (str "💡 " core/paid-window-score-note) %) lines)
                (str "must emit core/paid-window-score-note verbatim, got:\n" out))
            (is (some #(= (str "💡 " core/paid-window-rez-offer) %) lines)
                (str "must emit core/paid-window-rez-offer verbatim, got:\n" out))
            (is (not (some #(= "end-turn" (get-in % [:data :command])) @sent))
                "must hold the window open, not auto-end")))))))

(deftest test-scorable-agenda-alone-at-zero-clicks-holds-the-window
  (testing "#271: the no-rezzables case keeps the original behaviour — no auto-end,
            agenda named — with the click fact from the shared constant"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp"
                                          :game-state (corp-scorable-state :click 0))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))
                lines (remove str/blank? (str/split-lines out))]
            (is (re-find #"Hostile Takeover" out)
                (str "the agenda must still be named, got:\n" out))
            (is (some #(= (str "💡 " core/paid-window-score-note) %) lines)
                (str "must emit core/paid-window-score-note verbatim, got:\n" out))
            (is (not (some #(re-find #"(?i)rez" %) lines))
                (str "nothing to rez, so no rez line may appear, got:\n" out))
            (is (not (some #(= "end-turn" (get-in % [:data :command])) @sent))
                "must not auto-end over a scorable agenda")))))))

(deftest test-114-line-claims-only-what-the-recheck-guarantees
  (testing "#271 rounds 1-3: the #114 waiting arm's output is these four lines in
            every state, and it may claim only that the turn is RE-CHECKED"
    ;; Three rounds on one sentence, each finding a smaller overclaim:
    ;;   r1  "Your turn will end automatically as soon as they resolve it" \u2014 false,
    ;;       resume-deferred-auto-end! can HOLD the turn in the obligations arm.
    ;;   r2  my fix branched on the two detectors and said "It will NOT end there".
    ;;       Two MAJORs, both vendors: a prediction about a board the opponent is
    ;;       still changing (a seat reproduced the turn auto-ending straight after
    ;;       the line promised it would not), quoting detectors that allow false
    ;;       positives by design without their own "MAY" hedge.
    ;;   r3  "as soon as they resolve it" binds to the one displayed prompt; with a
    ;;       CHAIN of opponent decisions the first resolution leaves still-waiting?
    ;;       true, so nothing happens yet.
    ;;
    ;; So: WHOLE output, not a regex over it. r2's version of this test filtered
    ;; lines on a four-token regex, and a seat's script showed that an added second
    ;; line promising an outcome in other words ("After they choose, your turn is
    ;; over.") was invisible to it \u2014 the very class r2 removed could come back
    ;; green. The arm's output is fixed, so the vector is assertable, and an extra
    ;; line of any wording fails it. House style since #269 round 2.
    (let [prompt {:msg "Waiting for Runner to resolve Public Trail"
                  :prompt-type "waiting"}
          expected ["\u23f8\ufe0f  Turn not ended yet \u2014 the Runner owes a decision (you are at 0 clicks)."
                    "   Prompt: Waiting for Runner to resolve Public Trail"
                    "   Nothing for you to do: you have no choices in this prompt."
                    "   Your turn is re-checked automatically once they have resolved"
                    "   everything they owe."]]
      ;; All three states, because the whole point of r2's deleted branch was to
      ;; say something DIFFERENT in the first two. The output is identical now.
      (doseq [[what gs]
              [["scorable agenda pending"
                (corp-scorable-state :click 0 :prompt prompt)]
               ["end-of-turn rez pending"
                (assoc-in (corp-eot-state) [:corp :prompt-state] prompt)]
               ["nothing pending"
                (-> (corp-scorable-state :click 0)
                    (assoc-in [:corp :servers] {})
                    (assoc-in [:corp :prompt-state] prompt))]]]
        (with-mock-state (mock-client-state :side "corp" :game-state gs)
          (with-redefs [ws/send-message! (fn [& _] nil)
                        basic/turn-started-since-last-opp-end? (fn [] true)]
            (let [out (with-out-str (basic/check-auto-end-turn!))
                  lines (remove str/blank? (str/split-lines out))]
              (is (= expected lines)
                  (str what ": this arm's whole output is reviewed policy. It may "
                       "claim only that the turn is RE-CHECKED, which is the one "
                       "thing resume-deferred-auto-end! guarantees \u2014 not that it "
                       "will end (r1), not that it will not (r2), and not on the "
                       "resolution of the one displayed prompt (r3). Read #271 "
                       "rounds 1-3 before changing this. Got:\n" (vec lines)))
              (is (some? (:auto-end-deferred @state/client-state))
                  (str what ": and the #114 re-check must be armed \u2014 without it "
                       "the turn is orphaned at 0 clicks forever")))))))))

(deftest test-already-ended-turn-makes-no-claim-about-a-scorable-agenda
  (testing "#271: once our own end-turn is in the log the window is CLOSED, so
            neither obligation line nor a click count may be printed"
    ;; This is the state the clicks guard has to be nil-and-zero correct about:
    ;; clicks is 0, already-ended? is true, so every arm that could speak is
    ;; gated off and the clicks-in-hand arm must NOT pick the state up. A guard
    ;; mutated to fire unconditionally reaches here and says "0 click(s) still
    ;; in hand" over an ended turn.
    (let [sent (atom [])
          ;; A REAL already-ended log line, not a redef: already-ended-this-turn?
          ;; is private, and its authorship scan is the thing that has to agree
          ;; this turn is over (#230/#231 — a name missing from the board makes
          ;; the line invisible, so the username has to be on the board too).
          gs (-> (corp-scorable-state :click 0 :rezzable? true)
                 (assoc-in [:corp :user :username] "ai-corp")
                 (assoc :log [{:text "ai-corp is ending their turn 8 with 5 [Credit]."}]))]
      (with-mock-state (mock-client-state :side "corp" :game-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (= "" out)
                (str "an ended turn has no window to hold open and no clicks to "
                     "report — the only honest output is none. Got:\n" out))
            (is (empty? @sent) "and nothing may be sent")))))))

(deftest test-smart-end-turn-still-ends-over-paid-window
  (testing "#103 deadlock-safety: the EXPLICIT end-turn obeys, so bots never wedge"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state (corp-eot-state))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [_out (with-out-str (basic/smart-end-turn!))]
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "smart-end-turn! is the deliberate command — it must still end")))))))

;; #103 (second half) / Terra round [184] item 4: "Auto-ending turn (0 clicks, no
;; prompts)" printed in the same breath as the engine's discard prompt appearing.
;; The claim was a PRE-condition of the check, but read as a postcondition — so
;; the seat treated the discard prompt that followed as a desync.

(deftest test-check-auto-end-turn-does-not-claim-no-prompts-before-a-discard
  (testing "#103: when a discard is forewarned, the end line must not also claim 'no prompts'"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 6
                               :hand-size {:total 5} :installed {} :prompt-state nil}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 8
                      :active-player "runner"
                      :log []}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"exceeds max" out) "forewarning must stay")
            (is (not (re-find #"no prompts" out))
                (str "must not assert 'no prompts' while announcing a coming discard, got: " out))
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "still auto-ends — the engine's discard prompt is the mechanism")))))))

;; ============================================================================
;; smart-end-turn! self-heal: rolled-back optimistic "is ending" line
;; ============================================================================
;; Regression for the agent-vs-agent deadlock found 2026-06-14 (Runner stuck at
;; 0 clicks after a last-click Wildcat Strike; Corp correctly waiting on an
;; end-turn that never landed). The "X is ending" log line can be an optimistic
;; client entry the server rolls back on a :game/error resync. The old guard
;; treated any such line in the last 3 log entries as a terminal "already ended",
;; permanently refusing the needed end-turn. smart-end-turn! now re-reads after a
;; short settle: a genuine line persists (do nothing); a rolled-back one vanishes
;; (re-send). end-turn!'s own guard stays the corruption backstop for genuine
;; double-ends.

(deftest test-end-turn-self-heal-decision
  (testing "any evidence the turn ended -> :confirmed-ended; nothing -> :resend"
    (is (= :confirmed-ended (basic/end-turn-self-heal-decision {:line-present? true
                                                                :opponent-underway? false})))
    ;; Codex gap: our line scrolled out of the window but the opponent has clearly
    ;; taken over -> must NOT re-send (would be the corrupting double-end).
    (is (= :confirmed-ended (basic/end-turn-self-heal-decision {:line-present? false
                                                                :opponent-underway? true})))
    ;; :turn advanced past entry -> the turn unambiguously ended.
    (is (= :confirmed-ended (basic/end-turn-self-heal-decision {:line-present? false
                                                                :opponent-underway? false
                                                                :turn-advanced? true})))
    (is (= :resend (basic/end-turn-self-heal-decision {:line-present? false
                                                       :opponent-underway? false
                                                       :turn-advanced? false})))))

(deftest test-recheck-end-turn-state-real-seam
  (testing "real recheck (sleep + deref) reports live signals"
    (let [game-state {:runner {:click 0 :credit 7 :hand [] :user {:username "ai-runner"}}
                      :corp {:click 0 :credit 13 :hand []}
                      :turn 4 :active-player "runner"
                      :log [{:text "ai-runner is ending their turn 4 with 7 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (let [r (basic/recheck-end-turn-state 4)]
          (is (true? (:line-present? r)) "our end-turn line is present in the live log")
          (is (false? (:opponent-underway? r)) "opponent has not taken over")
          (is (false? (:turn-advanced? r)) "turn 4 == entry turn 4 -> not advanced"))))))

(deftest test-smart-end-turn-self-heals-rolled-back-end
  (testing "transient 'already ended' that vanishes on re-read -> re-sends end-turn"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 7 :hand [] :hand-count 0
                               :hand-size {:total 5} :installed {} :prompt-state nil
                               :user {:username "ai-runner"}}
                      :corp {:click 0 :credit 13 :hand []}
                      :turn 4 :active-player "runner"
                      ;; optimistic line present at the INITIAL check -> enters branch
                      :log [{:text "ai-runner is ending their turn 4 with 7 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)
                      ;; the resync rolled the line back, opponent has NOT taken over
                      basic/recheck-end-turn-state
                      (fn [_] (swap! state/client-state assoc-in [:game-state :log] [])
                        {:line-present? false :opponent-underway? false :turn-advanced? false})]
          (let [_ (basic/smart-end-turn!)]
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                "rolled-back optimistic line -> smart-end-turn must re-send end-turn")))))))

(deftest test-smart-end-turn-confirmed-ended-no-resend
  (testing "genuine 'already ended' that persists on re-read -> no duplicate end-turn"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 7 :hand [] :hand-count 0
                               :hand-size {:total 5} :installed {} :prompt-state nil
                               :user {:username "ai-runner"}}
                      :corp {:click 0 :credit 13 :hand []}
                      :turn 4 :active-player "runner"
                      :log [{:text "ai-runner is ending their turn 4 with 7 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)
                      basic/recheck-end-turn-state (fn [_] {:line-present? true
                                                            :opponent-underway? false
                                                            :turn-advanced? false})]
          (let [result (basic/smart-end-turn!)]
            (is (= :already-ended (:status result)) "must report already-ended")
            (is (empty? @sent) "genuine end -> must NOT send a duplicate end-turn")))))))

(deftest test-smart-end-turn-no-resend-when-opponent-took-over
  (testing "line scrolled out of window but opponent is underway -> no duplicate end-turn"
    (let [sent (atom [])
          game-state {:runner {:click 0 :credit 7 :hand [] :hand-count 0
                               :hand-size {:total 5} :installed {} :prompt-state nil
                               :user {:username "ai-runner"}}
                      :corp {:click 0 :credit 13 :hand []}
                      :turn 4 :active-player "runner"
                      :log [{:text "ai-runner is ending their turn 4 with 7 [Credit]."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)
                      basic/recheck-end-turn-state (fn [_] {:line-present? false
                                                            :opponent-underway? true
                                                            :turn-advanced? false})]
          (let [result (basic/smart-end-turn!)]
            (is (= :already-ended (:status result)) "must report already-ended")
            (is (empty? @sent)
                "opponent took over -> must NOT re-send (avoid corrupting double-end)")))))))

;; =============================================================================
;; repeat-action! — count arguments for burst commands
;; =============================================================================
;;
;; The command log showed take-credit/advance/draw arriving in BURSTS (125/74/56
;; back-to-back repeats at a 1-2s median), i.e. one intent typed N times because
;; the command took no count. These pin the loop's stopping rules — especially
;; click exhaustion, which is load-bearing rather than defensive: the underlying
;; actions call check-auto-end-turn!, so the click that empties the pool can END
;; THE TURN mid-loop, and continuing would fire actions into the opponent's turn.

(defn- clicking-state
  "Client state whose click count decrements on each successful action."
  [clicks]
  (mock-client-state :side "runner"
                     :game-state {:runner {:click clicks :credit 5 :hand []}
                                  :corp {:click 0 :credit 5 :hand []}
                                  :turn 5 :active-player "Runner" :log []}))

(deftest repeat-action-runs-exactly-n-times
  (testing "A count does what typing it N times did"
    (with-mock-state (clicking-state 4)
      (let [calls (atom 0)
            result (basic/repeat-action! 3 (fn [] (swap! calls inc) {:status :success}) "things")]
        (is (= 3 @calls))
        (is (= :success (:status result)))
        (is (= 3 (get-in result [:data :times])))))))

(deftest repeat-action-stops-when-clicks-run-out
  (testing "CRITICAL: the click that empties the pool can auto-end the turn, so
            the loop must stop rather than act into the opponent's turn."
    (with-mock-state (clicking-state 2)
      (let [calls (atom 0)
            action (fn []
                     (swap! calls inc)
                     ;; mimic the real actions: each one spends a click
                     (swap! state/client-state update-in [:game-state :runner :click] dec)
                     {:status :success})
            result (basic/repeat-action! 5 action "clicks")]
        (is (= 2 @calls) "Must spend only the clicks actually available")
        (is (= :partial (:status result)) "and report the shortfall, not claim success")
        (is (= 2 (get-in result [:data :times])))
        (is (= 5 (get-in result [:data :requested])))))))

(deftest repeat-action-stops-on-first-failure
  (testing "A failed step aborts the rest — never plough on through an error"
    (with-mock-state (clicking-state 4)
      (let [calls (atom 0)
            action (fn []
                     (swap! calls inc)
                     (if (= 2 @calls)
                       {:status :error :reason "blocked"}
                       {:status :success}))
            result (basic/repeat-action! 4 action "things")]
        (is (= 2 @calls) "Stops at the failure, does not attempt 3 or 4")
        (is (= :error (:status result)) "and surfaces the failure, not a success")
        (is (= 1 (get-in result [:data :times])) "reporting how many DID land")))))

(deftest repeat-action-first-call-is-not-blocked-by-zero-clicks
  (testing "The turn may legitimately not be started yet (the actions auto-start
            it), so the clicks guard must not fire before the first action."
    (with-mock-state (clicking-state 0)
      (let [calls (atom 0)
            result (basic/repeat-action! 1 (fn [] (swap! calls inc) {:status :success}) "things")]
        (is (= 1 @calls) "Must still attempt the first action at 0 clicks")
        (is (= :success (:status result)))))))

;; =============================================================================
;; No-op detection — the misleading-output class
;; =============================================================================
;;
;; Found by smoke-testing the count argument: `take-credit 2` during a run
;; printed "💰 Credits: 2 → 2", "⏱️  Clicks: 3 → 3" and then "✅ Completed 2
;; credit clicks". The engine had refused both actions. The count argument did
;; not cause this — it AMPLIFIED a pre-existing lie (same no-op seen in marquee
;; g1) into a confident summary, which is what made it visible.

(defn- no-op-state []
  (mock-client-state :side "runner"
                     :game-state {:runner {:click 3 :credit 2 :hand [{:cid 1 :title "Sure Gamble"}]}
                                  :corp {:click 0 :credit 5 :hand []}
                                  :turn 5 :active-player "Runner"
                                  :run {:phase "encounter-ice"} :log []}))

(deftest take-credit-reports-error-when-nothing-changed
  (testing "Refused action (neither credits NOR clicks moved) must not claim success"
    (with-mock-state (no-op-state)
      (with-redefs [ws/send-message! (fn [_ _] true)
                    basic/ensure-turn-started! (fn [] true)]
        (let [result (basic/take-credit!)]
          (is (= :error (:status result))
              "A no-op that reports :success is how a seat ends up repeating it")
          (is (re-find #"no effect" (str (:reason result)))))))))

(deftest draw-reports-error-when-nothing-changed
  (testing "A refused draw must not name the pre-existing last card as 'Drew:'"
    (with-mock-state (no-op-state)
      (with-redefs [ws/send-message! (fn [_ _] true)
                    basic/ensure-turn-started! (fn [] true)]
        (let [out (java.io.StringWriter.)
              result (binding [*out* out] (basic/draw-card!))]
          (is (= :error (:status result)))
          (is (not (re-find #"Drew:" (str out)))
              "Must not claim to have drawn a card it did not draw"))))))

(deftest draw-names-every-new-card
  (with-mock-state (mock-client-state
                     :side "runner"
                     :game-state {:runner {:click 4 :credit 5 :deck-count 20
                                           :hand [{:cid 1 :title "Old A"} {:cid 2 :title "Old B"}]}
                                  :corp {} :active-player "runner"})
    (with-redefs [basic/ensure-can-act! (constantly true)
                  basic/check-auto-end-turn! (constantly nil)
                  core/show-card-on-first-sight! (constantly nil)
                  ws/send-message! (fn [_ _]
                                     (swap! state/client-state
                                            (fn [s] (-> s
                                                        (update-in [:game-state :runner :hand]
                                                                   into [{:cid 3 :title "Leech"}
                                                                         {:cid 4 :title "Diesel"}])
                                                        (update-in [:game-state :runner :click] dec))))
                                     true)]
      (let [lines (str/split-lines (with-out-str (basic/draw-card!)))]
        (is (some #(= "🃏 Hand: 2 → 4 cards" %) lines))
        (is (some #(= "   Drew: Leech, Diesel" %) lines))
        (is (not-any? #(= "   Drew: Diesel" %) lines))))))

(deftest repeat-action-does-not-amplify-a-no-op
  (testing "The count must stop on the refusal rather than repeat it N times
            and summarise with a confident '✅ Completed N'."
    (with-mock-state (no-op-state)
      (with-redefs [ws/send-message! (fn [_ _] true)
                    basic/ensure-turn-started! (fn [] true)]
        (let [out (java.io.StringWriter.)
              result (binding [*out* out] (basic/take-credit! 3))]
          (is (= :error (:status result)))
          (is (= 0 (get-in result [:data :times])) "Zero actions actually landed")
          (is (not (re-find #"Completed 3" (str out)))))))))

(deftest repeat-action-warns-when-count-exceeds-clicks
  (testing "Say up front that the count exceeds the clicks in hand, rather than
            discovering it N-1 actions in. (Michael's review of the count arg.)"
    (with-mock-state (clicking-state 2)
      (let [out (java.io.StringWriter.)]
        (binding [*out* out]
          (basic/repeat-action! 5 (fn [] {:status :success}) "clicks"))
        (is (re-find #"only 2 click" (str out))
            "Must warn before starting, naming the real ceiling")))))

(deftest repeat-action-does-not-warn-at-zero-clicks
  (testing "0 clicks cannot distinguish 'spent' from 'turn not started yet', and
            the actions auto-start the turn — warning there would be noise on
            the first action of every turn."
    (with-mock-state (clicking-state 0)
      (let [out (java.io.StringWriter.)]
        (binding [*out* out]
          (basic/repeat-action! 3 (fn [] {:status :success}) "clicks"))
        (is (not (re-find #"only 0 click" (str out))))))))

;; ---------------------------------------------------------------------------
;; Off-turn end-turn guard (game 02995207, turn 8)
;;
;; An end-turn sent while we are NOT the active player ends the OPPONENT's turn
;; and is logged under OUR name, leaving no "<opponent> is ending" line. Turn
;; state derived from the log then permanently disagrees with :end-turn and the
;; match wedges. These tests assert NOTHING IS SENT — asserting only on the
;; returned :status would stay green on a client that still transmits, which is
;; the whole failure mode.
;; ---------------------------------------------------------------------------

(defn- off-turn-state
  "Runner at 0 clicks during the CORP's turn, with the runner's own 'is ending'
   line already scrolled out of the 3-entry window that already-ended-this-turn?
   inspects — i.e. exactly the state at the wedge."
  []
  (mock-client-state
   :side "runner"
   :game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 0}
                :corp {:click 0 :credit 12 :hand []}
                :turn 8
                :active-player "corp"
                :log [{:text "ai-runner is ending their turn 7 with 0 [Credit] and 5 cards in their Grip."}
                      {:text "ai-corp started their turn 8 with 12 [Credit] and 3 cards in HQ."}
                      {:text "ai-corp spends [Click] to install a card in the root of Server 1."}
                      {:text "ai-corp spends [Click] and pays 1 [Credits] to advance a card in Server 1."}]}))

(deftest end-turn-refuses-off-turn-and-sends-nothing
  (testing "end-turn! must not transmit while the opponent is the active player"
    (let [sent (atom [])]
      (with-mock-state (off-turn-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (binding [*out* (java.io.StringWriter.)] (basic/end-turn!))]
            (is (= :error (:status result)))
            (is (= :not-my-turn (:reason result)))
            (is (empty? @sent)
                "MUST NOT SEND — an off-turn end-turn ends the opponent's turn")))))))

(deftest smart-end-turn-refuses-off-turn-and-sends-nothing
  (testing "smart-end-turn! mirrors the guard, so its self-heal can never
            re-send into the opponent's turn"
    (let [sent (atom [])]
      (with-mock-state (off-turn-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (binding [*out* (java.io.StringWriter.)] (basic/smart-end-turn!))]
            (is (= :error (:status result)))
            (is (= :not-my-turn (:reason result)))
            (is (empty? @sent))))))))

(deftest off-turn-guard-survives-the-log-window-scrolling
  (testing "The pre-existing duplicate guard scans only the last 3 log entries, so
            our own 'is ending' line scrolls out once the opponent acts and the
            guard goes blind. The off-turn guard keys on :active-player, which does
            not scroll — this is the case that actually wedged game 02995207."
    (let [sent (atom [])]
      (with-mock-state (off-turn-state)
        ;; Precondition: the old guard IS blind here. If this ever goes false the
        ;; test has stopped covering the real bug.
        (is (not (#'basic/already-ended-this-turn? @state/client-state))
            "precondition: the 3-entry duplicate guard cannot see our end-turn")
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (binding [*out* (java.io.StringWriter.)] (basic/end-turn!))
          (is (empty? @sent) "off-turn guard must cover what the log-scan guard misses"))))))

(deftest end-turn-still-works-on-our-own-turn
  (testing "The guard must not block a legitimate end-turn (active-player = us)"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state
                        :side "runner"
                        :game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 0}
                                     :corp {:click 0 :credit 12 :hand []}
                                     :turn 8
                                     :active-player "runner"
                                     :log [{:text "ai-runner spends [Click] to make a run on R&D."}]})
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (binding [*out* (java.io.StringWriter.)] (basic/end-turn!))]
            (is (= :success (:status result)))
            (is (= 1 (count @sent)) "legitimate end-turn must still be sent")))))))

;; ============================================================================
;; end-turn! on a GONE game: honest refusal, never a Java stack trace
;; ============================================================================
;; Live capture, 2026-08-07 polish round. The server had purged the lobby; the
;; auto-resync correctly diagnosed it and printed the GAME-GONE guidance — and
;; then end-turn! ran anyway against the cleared state and died:
;;
;;   ❌ Game appears to be gone — not found in the lobby, ...
;;   Execution error (NullPointerException) at ai-basic-actions/end-turn!
;;     (ai_basic_actions.clj:733).
;;   Cannot invoke "Object.getClass()" because "x" is null
;;
;; Line 733 is `(and (> clicks 0) (not force))`. Every other binding in the
;; let is nil-hardened — `hand-size` via count, `max-hand-size` via a default,
;; `active-player` via an explicit nil arm — but `clicks` was left bare, so
;; `(> nil 0)` throws. A raw stack trace is the worst output a seat can get:
;; it carries no verdict, no recovery, and nothing to pattern-match on.
;;
;; The refusal must also be a REFUSAL — with no game there is nothing to end,
;; and sending end-turn into the void is how off-turn end-turns get minted.

(deftest test-end-turn-no-game-state-refuses-without-crashing
  (testing "GAME-GONE: end-turn! returns an honest error instead of throwing"
    (let [sent (atom [])]
      (with-mock-state {:side "corp" :gameid nil :game-state nil}
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)]
            (with-out-str (reset! result (basic/end-turn!)))
            (is (= :error (:status @result))
                (str "must report an error, got: " @result))
            (is (= :no-game-state (:reason @result))
                (str "must name the real cause, not clicks/hand-size, got: " @result))
            (is (empty? @sent)
                "must not send end-turn into a game that no longer exists")))))))

(deftest test-end-turn-nil-clicks-mid-resync-does-not-throw
  (testing "state present but click field nil (partial resync) still must not throw"
    ;; The narrower shape of the same hazard: a resync that delivered the game
    ;; map but not yet the side maps. `clicks` is nil here too.
    (let [sent (atom [])]
      (with-mock-state (mock-client-state
                        :side "corp"
                        :game-state {:corp {} :runner {} :active-player "corp"})
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)]
            (with-out-str (reset! result (basic/end-turn!)))
            (is (map? @result)
                "must return a status map rather than throwing NPE")))))))

;; Guest-panel catch (GPT-5.6 Terra) on the first cut of the #109 fix: my
;; (nil? clicks) guard is UNREACHABLE when :side is nil. `let` bindings all
;; evaluate before the `cond`, and the `my-turn?` binding calls
;; `(str/lower-case (name side-kw))` — with :side nil that is `(name nil)`,
;; which throws before any guard runs. It only short-circuits when
;; :active-player is also nil, so a state carrying an active-player but no side
;; still dies with the same unpattern-matchable stack trace the guard was
;; added to eliminate.

(deftest test-end-turn-nil-side-does-not-throw
  (testing "no :side but a populated game-state must still refuse cleanly"
    (let [sent (atom [])]
      (with-mock-state {:side nil
                        :gameid nil
                        :game-state {:active-player "corp" :corp {:click 0}}}
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)]
            (with-out-str (reset! result (basic/end-turn!)))
            (is (map? @result)
                "must return a status map, not throw on (name nil)")
            (is (= :error (:status @result))
                (str "no side = no seat = nothing to end, got: " @result))
            (is (empty? @sent)
                "must not send end-turn without knowing which seat we are")))))))

;; ============================================================================
;; #114: a turn whose last click hands the OPPONENT a decision must still end
;; ============================================================================
;; Luna-vs-Luna d840fc14 turn 10: the Corp spent its last click on Public Trail,
;; which gives the RUNNER the choice (take a tag or pay 8). The engine hands the
;; Corp a :waiting pseudo-prompt; check-auto-end-turn! read "prompt is non-nil"
;; as "blocking" and declined to end. When the Runner took the tag, nothing
;; re-ran the check — the turn was orphaned at 0 clicks and both seats deadlocked
;; until an umpire with eval access intervened.
;;
;; Two defects, two fixes:
;;   1. the guidance ("use 'choose' to respond") is unactionable — the Corp has
;;      no choices. Engine-pinned in game.ai-waiting-prompt-test: the prompt
;;      carries :prompt-type :waiting and an empty :choices.
;;   2. nothing re-checked when the block cleared. The turn is ARMED here and
;;      resumed by resume-deferred-auto-end! off the next diff.
;;
;; We do NOT simply end the turn over the waiting prompt (the issue's first
;; suggested bullet). board.cljs' button-pane renders the prompt div instead of
;; basic-actions whenever a prompt is up, so a HUMAN Corp holding this prompt has
;; no End Turn button at all — ending anyway would send what the reference client
;; cannot. Deferring and re-checking gets the same outcome inside the wire spec.

(defn- corp-waiting-on-runner-state
  "Corp at 0 clicks holding the 'Waiting for Runner to make a decision' prompt.
   PROMPT-TYPE defaults to the live wire form (the JSON string), not the keyword."
  [& {:keys [prompt-type turn] :or {prompt-type "waiting" turn 10}}]
  {:corp {:click 0 :credit 3 :hand [] :hand-count 3
          :hand-size {:total 5} :installed {} :servers {}
          :prompt-state {:msg "Waiting for Runner to make a decision"
                         :prompt-type prompt-type
                         :eid {:eid 4242}}}
   :runner {:click 0 :credit 5 :hand []}
   :turn turn
   :active-player "corp"
   :log []})

(deftest test-auto-end-waiting-prompt-does-not-coach-choose
  (testing "#114: an opponent-owed prompt must not be described as ours to resolve"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp"
                                          :game-state (corp-waiting-on-runner-state))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (not (re-find #"'choose'" out))
                (str "must not tell a seat with no choices to 'choose', got: " out))
            (is (not (re-find #"Active prompt must be resolved first" out))
                (str "we cannot resolve the opponent's decision, got: " out))
            (is (re-find #"(?i)runner" out)
                (str "must name who actually owes the decision, got: " out))
            (is (re-find #"(?i)automatic" out)
                (str "must promise the re-check so the seat doesn't hunt, got: " out))
            (is (empty? @sent)
                "must not end the turn while the reference client shows no End Turn button")))))))

(deftest test-auto-end-waiting-prompt-arms-the-recheck
  (testing "#114: deferring records enough to validate the resume later"
    (with-mock-state (mock-client-state :side "corp"
                                        :game-state (corp-waiting-on-runner-state))
      (with-redefs [ws/send-message! (fn [& _] nil)
                    basic/turn-started-since-last-opp-end? (fn [] true)]
        (with-out-str (basic/check-auto-end-turn!))
        (let [armed (:auto-end-deferred @state/client-state)]
          (is (some? armed) "the waiting branch must arm the deferred re-check")
          (is (= 10 (:turn armed)) "pinned to the turn it was armed on")
          (is (= :corp (:side armed)) "and to the seat that owes the end-turn"))))))

(deftest test-auto-end-waiting-prompt-arms-on-keyword-prompt-type
  (testing "#114: fixture/keyword :waiting is recognised too, not just the wire string"
    (with-mock-state (mock-client-state
                       :side "corp"
                       :game-state (corp-waiting-on-runner-state :prompt-type :waiting))
      (with-redefs [ws/send-message! (fn [& _] nil)
                    basic/turn-started-since-last-opp-end? (fn [] true)]
        (with-out-str (basic/check-auto-end-turn!))
        (is (some? (:auto-end-deferred @state/client-state)))))))

(deftest test-real-prompt-still-blocks-and-does-not-arm
  (testing "#114 no over-reach: a prompt WE owe keeps the original blocking behaviour"
    (let [sent (atom [])
          gs (assoc-in (corp-waiting-on-runner-state)
                       [:corp :prompt-state]
                       {:msg "Choose a card to discard" :prompt-type "select"
                        :choices [{:value "x"}] :eid {:eid 1}})]
      (with-mock-state (mock-client-state :side "corp" :game-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [out (with-out-str (basic/check-auto-end-turn!))]
            (is (re-find #"Active prompt must be resolved first" out)
                (str "an actionable prompt must still block loudly, got: " out))
            (is (nil? (:auto-end-deferred @state/client-state))
                "and must NOT arm a deferred end — we owe this one")
            (is (empty? @sent))))))))

;; --- the resume half -------------------------------------------------------

(defn- armed-state
  "Client state armed for a deferred auto-end, with GAME-STATE as the world now.
   The arm's :gameid is taken from the state being built, exactly as
   check-auto-end-turn! writes it — a hand-written gameid here would drift from
   the code and turn every one of these into a vacuous 'stale arm' pass."
  [game-state & {:keys [turn side] :or {turn 10 side :corp}}]
  (let [cs (mock-client-state :side (name side) :game-state game-state)]
    (assoc cs :auto-end-deferred {:turn turn :side side :gameid (:gameid cs)})))

(deftest test-resume-deferred-ends-turn-once-opponent-resolves
  (testing "#114: the waiting prompt clearing is what ends the orphaned turn"
    (let [sent (atom [])
          ;; exactly the post-resolution state pinned by game.ai-waiting-prompt-test:
          ;; prompt gone, 0 clicks, turn still open
          gs (assoc-in (corp-waiting-on-runner-state) [:corp :prompt-state] nil)]
      (with-mock-state (armed-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (with-out-str (basic/resume-deferred-auto-end!))
          (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
              (str "the deadlocked turn must end itself, sent: " @sent))
          (is (nil? (:auto-end-deferred @state/client-state))
              "and disarm, so a later diff can't re-send end-turn"))))))

(deftest test-resume-deferred-noop-while-opponent-still-deciding
  (testing "#114: every other diff in the window must be a no-op"
    (let [sent (atom [])]
      (with-mock-state (armed-state (corp-waiting-on-runner-state))
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (with-out-str (basic/resume-deferred-auto-end!))
          (is (empty? @sent) "waiting prompt still up — nothing to do")
          (is (some? (:auto-end-deferred @state/client-state))
              "and stay armed for the diff that does clear it"))))))

(deftest test-resume-deferred-noop-when-not-armed
  (testing "#114: an unarmed client must not auto-end off arbitrary diffs"
    (let [sent (atom [])
          gs (assoc-in (corp-waiting-on-runner-state) [:corp :prompt-state] nil)]
      (with-mock-state (mock-client-state :side "corp" :game-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (with-out-str (basic/resume-deferred-auto-end!))
          (is (empty? @sent)
              "no arm = no end-turn: diffs arrive constantly, including on the opponent's turn"))))))

(deftest test-resume-deferred-expires-on-a-later-turn
  (testing "#114: a stale arm must never fire into a turn it wasn't armed for"
    (let [sent (atom [])
          ;; turn moved on and it's the Runner's turn now — the arm is garbage
          gs (-> (corp-waiting-on-runner-state :turn 11)
                 (assoc-in [:corp :prompt-state] nil)
                 (assoc :active-player "runner"))]
      (with-mock-state (armed-state gs :turn 10)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (with-out-str (basic/resume-deferred-auto-end!))
          (is (empty? @sent) "must not end-turn off a stale arm")
          (is (nil? (:auto-end-deferred @state/client-state))
              "and must clear the stale arm rather than carry it forward"))))))

(deftest test-smart-end-turn-waiting-prompt-guidance
  (testing "#114: the explicit command must also not blame us for the opponent's prompt"
    (with-mock-state (mock-client-state :side "corp"
                                        :game-state (corp-waiting-on-runner-state))
      (with-redefs [ws/send-message! (fn [& _] nil)
                    basic/turn-started-since-last-opp-end? (fn [] true)]
        (let [out (with-out-str (basic/smart-end-turn!))]
          (is (not (re-find #"Resolve the prompt first" out))
              (str "there is no prompt we can resolve, got: " out))
          (is (re-find #"(?i)runner" out)
              (str "must name who owes the decision, got: " out)))))))

;; --- guest-panel CRITICALs on the first cut of the #114 fix ----------------
;; All three were real. Recorded as tests because none of them is visible from
;; the happy path: the fix worked perfectly in every single-threaded run.

;; The interlock is claim-deferred-arm!: end-turn is gated on WINNING it, not on
;; having seen an arm. Tested as an invariant rather than by racing threads — a
;; race test here does NOT discriminate (verified by mutation: with the interlock
;; removed, 8 concurrent resumes still produced one end-turn, because the window
;; between reading the arm and clearing it is shorter than future-spawn overhead).
;; A test that cannot fail against the broken code is not a regression pin.
(def ^:private claim-arm! #'basic/claim-deferred-arm!)

(deftest test-arm-claim-is-exclusive
  (testing "#114 CRITICAL: exactly one caller may take the arm"
    (let [arm {:turn 10 :side :corp :gameid "g1"}]
      (with-mock-state (assoc (mock-client-state :side "corp") :auto-end-deferred arm)
        (is (true? (claim-arm! arm)) "first caller takes it")
        (is (false? (claim-arm! arm))
            "second caller must LOSE — if it proceeded we would send a duplicate end-turn")
        (is (nil? (:auto-end-deferred @state/client-state)))))))

(deftest test-two-arms-for-the-same-turn-are-distinguishable
  (testing "#114 CRITICAL: the claim must not be ABA-vulnerable"
    ;; A card can hand the opponent two decisions in a row, so the SAME
    ;; (gameid, turn, side) gets armed twice. If those two arms compare equal, a
    ;; caller whose claim was already consumed can match the re-armed value and
    ;; win a second claim — two end-turns, which is unrecoverable here.
    (let [gs (corp-waiting-on-runner-state)
          arm-twice (fn []
                      (with-mock-state (mock-client-state :side "corp" :game-state gs)
                        (with-redefs [ws/send-message! (fn [& _] nil)
                                      basic/turn-started-since-last-opp-end? (fn [] true)]
                          (with-out-str (basic/check-auto-end-turn!))
                          (let [first-arm (:auto-end-deferred @state/client-state)]
                            (with-out-str (basic/check-auto-end-turn!))
                            [first-arm (:auto-end-deferred @state/client-state)]))))
          [a b] (arm-twice)]
      (is (some? a))
      (is (some? b))
      (is (not= a b)
          "re-arming the same turn must produce a DISTINCT arm, or the claim can be won twice")
      (is (= (dissoc a :token) (dissoc b :token))
          "…distinct only by token: the (gameid, turn, side) pin must still match"))))

(deftest test-arm-claim-refuses-a-different-arm
  (testing "#114 CRITICAL: claiming is compare-and-clear, so it cannot eat a newer arm"
    (let [live {:turn 12 :side :corp :gameid "g1"}
          stale {:turn 10 :side :corp :gameid "g1"}]
      (with-mock-state (assoc (mock-client-state :side "corp") :auto-end-deferred live)
        (is (false? (claim-arm! stale)) "a late thread's stale arm must not win")
        (is (= live (:auto-end-deferred @state/client-state))
            "and turn 12's arm must survive — it is the only thing that will end turn 12")))))

(deftest test-concurrent-resumes-send-at-most-one-end-turn
  (testing "#114: stress check (not a regression pin — see comment above)"
    (let [sent (atom [])
          gs (assoc-in (corp-waiting-on-runner-state) [:corp :prompt-state] nil)]
      (with-mock-state (armed-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (let [threads (mapv (fn [_] (future (with-out-str (basic/resume-deferred-auto-end!))))
                              (range 8))]
            (doseq [t threads] (deref t 10000 :timeout))
            (is (= 1 (count (filter #(= "end-turn" (get-in % [:data :command])) @sent)))
                (str "exactly one end-turn must reach the wire, sent: " @sent))))))))

(deftest test-arm-from-a-different-game-never-fires
  (testing "#114 CRITICAL: the arm now survives clear-game-state!, so it must be game-pinned"
    (let [sent (atom [])
          gs (assoc-in (corp-waiting-on-runner-state) [:corp :prompt-state] nil)]
      (with-mock-state (assoc (mock-client-state :side "corp" :game-state gs)
                              :auto-end-deferred
                              {:turn 10 :side :corp
                               :gameid (java.util.UUID/fromString
                                         "ffffffff-ffff-ffff-ffff-ffffffffffff")})
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      basic/turn-started-since-last-opp-end? (fn [] true)]
          (with-out-str (basic/resume-deferred-auto-end!))
          (is (empty? @sent)
              "turn numbers repeat across games — an arm from a dead game must not end a live turn")
          (is (nil? (:auto-end-deferred @state/client-state))))))))

(deftest test-arm-survives-clear-game-state
  (testing "#114 CRITICAL: a resync must not forget that our turn is orphaned"
    (with-mock-state (assoc (mock-client-state :side "corp")
                            :auto-end-deferred {:turn 10 :side :corp :gameid "g1"})
      (with-out-str (state/clear-game-state!))
      (is (= {:turn 10 :side :corp :gameid "g1"} (:auto-end-deferred @state/client-state))
          "cleared with the rest of game state, the resync hook has nothing to act on"))))

;; ============================================================================
;; #127: check-auto-end-turn! on a sideless state
;; ============================================================================
;; This is the action-path residual of #125. The display family (#126) is now
;; guarded, but check-auto-end-turn! still derived the side by hand as
;; `(keyword (:side client-state))` and then did `(name side)`, which throws
;;   NullPointerException: Cannot invoke "clojure.lang.Named.getName()"
;; on a nil side.
;;
;; It matters more than a display surface because it is NOT a command the seat
;; chose to run: it is called automatically after every clicks-consuming action
;; (ai_card_actions 108/177/416/844, ai_basic_actions 537/588/1046/1250/…), so
;; the throw lands INSIDE the seat's install/play/advance rather than in a
;; status readout. PR #124's CLI gate does not mediate it — it is an internal
;; call, and `eval` and the heuristic bots reach it directly.
;;
;; `ai-state/my-side-kw` is the guarded authority for this derivation (#126).

(def ^:private never-joined-state
  "A REPL that never joined: no side, no gameid, no board."
  {:connected true :uid "test-user" :gameid nil :side nil :game-state nil})

(def ^:private left-game-state
  "What `leave-lobby!` actually leaves behind — and what a finished game's
   teardown (concede, save-replay.sh) goes through. It nils :gameid/:side but
   does NOT clear :game-state, so the board is still cached. This is the fixture
   that matters: a guard that only checked for a missing BOARD would pass the
   state above and still throw here."
  {:connected true :uid "test-user" :gameid nil :side nil
   :game-state {:active-player "corp" :turn 10
                :corp {:click 0 :credit 35 :hand [] :hand-count 5
                       :hand-size {:total 5} :installed {} :prompt-state nil}
                :runner {:click 0 :credit 5 :hand [] :hand-count 5 :rig {}}
                :log []}})

(deftest test-check-auto-end-turn-survives-a-sideless-state
  (testing "#127: no side => no turn of ours to end, and no raw NPE"
    (doseq [[label st] [["never joined" never-joined-state]
                        ["after leaving (board still cached)" left-game-state]]]
      (let [sent (atom [])]
        (with-mock-state st
          (with-redefs [ws/send-message! (mock-websocket-send! sent)
                        basic/turn-started-since-last-opp-end? (fn [] true)]
            (let [thrown (atom nil)]
              (with-out-str
                (try (basic/check-auto-end-turn!)
                     (catch Throwable e (reset! thrown e))))
              (is (nil? @thrown)
                  (str "on a " label " state check-auto-end-turn! threw "
                       (when @thrown
                         (str (.getSimpleName (class @thrown)) ": " (.getMessage @thrown)))))
              (is (empty? @sent)
                  (str "on a " label " state it must not act for a seat that has "
                       "no side, sent: " @sent)))))))))

;; The same derivation had a second defect the authority also fixes: it did not
;; lowercase. `reconnect-game!` (ai_connection.clj:329 — the `make resume` path)
;; writes a CAPITALIZED side straight into client-state (`:side "Corp"`,
;; `"Runner"`, from detect-side-from-username, which returns capitalized because
;; the server case-matches on it). Until the resync full-state lands,
;; `set-full-state!` has not yet normalized it, and `(keyword "Runner")` is
;; :Runner — which misses every [:game-state side …] lookup AND compares
;; "Runner" against an active-player of "runner". The failure is silent: the
;; turn simply never auto-ends.

(deftest test-check-auto-end-turn-is-case-insensitive-about-its-own-side
  (testing "#127: a capitalized :side (reconnect-game!) must behave like a lowercase one"
    (let [game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 3
                               :hand-size {:total 5} :installed {} :prompt-state nil}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 8
                      :active-player "runner"
                      :log []}]
      (doseq [side-str ["runner" "Runner"]]
        (let [sent (atom [])]
          (with-mock-state (mock-client-state :side side-str :game-state game-state)
            (with-redefs [ws/send-message! (mock-websocket-send! sent)
                          basic/turn-started-since-last-opp-end? (fn [] true)]
              (with-out-str (basic/check-auto-end-turn!))
              (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                  (str ":side \"" side-str "\" must auto-end the turn; a case "
                       "mismatch makes the seat silently sit at 0 clicks forever")))))))))

;; The case bug is not confined to the automatic hook. `end-turn!` — the command
;; a seat types — held a FIFTH hand-rolled copy of the derivation
;; (`side-kw (keyword side)`, ai_basic_actions.clj:694). It was nil-guarded, so
;; it never threw; it just read `clicks` as nil off a :Runner key and fell into
;; the no-game-state branch, which tells the seat
;;   "The game has ended, been purged, or the resync did not complete"
;;   "Fresh game: ./dev/reset.sh"
;; about a perfectly live game. That is the #109/#125 failure mode inverted: not
;; a stack trace, a confident false claim about state whose remedy destroys the
;; game. Its own `my-turn?` binding two lines below already lower-cased
;; defensively — the lookup above it did not.

(deftest test-end-turn-does-not-deny-a-live-game-over-side-casing
  (testing "#127: :side \"Runner\" (reconnect-game!) must end the turn, not declare the game gone"
    (let [game-state {:runner {:click 0 :credit 5 :hand [] :hand-count 3
                               :hand-size {:total 5} :installed {} :prompt-state nil}
                      :corp {:click 0 :credit 5 :hand []}
                      :turn 8
                      :active-player "runner"
                      :log []}]
      (doseq [side-str ["runner" "Runner"]]
        (let [sent (atom [])]
          (with-mock-state (mock-client-state :side side-str :game-state game-state)
            (with-redefs [ws/send-message! (mock-websocket-send! sent)]
              (let [out (with-out-str (basic/end-turn!))]
                (is (not (re-find #"(?i)no game state|has ended, been purged" out))
                    (str ":side \"" side-str "\" — end-turn must not deny a live game, got:\n" out))
                (is (not (re-find #"reset\.sh" out))
                    (str ":side \"" side-str "\" — must not offer the game-destroying remedy, got:\n" out))
                (is (some #(= "end-turn" (get-in % [:data :command])) @sent)
                    (str ":side \"" side-str "\" — must actually send end-turn, got:\n" out))))))))))
(deftest test-can-start-turn-reports-no-game-state
  (testing "the preflight must refuse nil state too, not just the wire"
    ;; Guest-panel pass 2, HIGH — the half-applied half of the fix above. The
    ;; autonomous loops gate on THIS, not on start-turn!'s return:
    ;;   (let [c (can-start-turn?)] (when (:can-start c) ... (start-turn!)))
    ;; so a preflight that says :first-turn on nil state leaves the bot
    ;; announcing an auto-start, getting refused, and looping — wire safe, seat
    ;; stuck. With no board every input defaults INTO the first-turn signature,
    ;; which is exactly why it has to be refused before any of them are read.
    (with-mock-state (assoc (mock-client-state :side "corp") :game-state nil)
      (let [result (basic/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :no-game-state (:reason result))
            "was :first-turn — nil defaults ARE the Corp-first-turn shape")))))

;; ============================================================================
;; #142: the start-turn guards must refuse a diff vector, not just nil
;; ============================================================================
;; Both guards asked `(nil? (:game-state client-state))`. An [alterations
;; removals] vector — what a `:game/diff` arriving mid-resync used to leave in
;; :game-state — is not nil, so both guards passed it through, and every field
;; read below them defaults falsy: turn 0, nil clicks, empty log. That IS the
;; Corp-first-turn signature, so the preflight answered {:can-start true
;; :reason :first-turn} and the wire action sent start-turn on the preserved
;; gameid. Same destination as #133, different road.
;;
;; ai-state no longer stores an unappliable diff, so this state should not arise
;; any more; these pin the guards regardless, because they are what stands
;; between ANY truthy non-board and a wire send. Every other no-state fixture in
;; this file passes `nil`, which is precisely why the suite stayed green.

(def ^:private diff-vector-state
  "A `:game/diff` payload: [alterations removals]. Truthy, not a board."
  [{:corp {:credit 6}} {}])

(deftest test-can-start-turn-refuses-a-diff-vector
  (testing "#142: the preflight the autonomous loops gate on must not read a diff as a board"
    (with-mock-state (assoc (mock-client-state :side "corp") :game-state diff-vector-state)
      (let [result (basic/can-start-turn?)]
        (is (false? (:can-start result))
            "THE bug: nil defaults under a truthy non-board ARE the first-turn shape")
        (is (= :no-game-state (:reason result)))))))

(deftest test-start-turn-refuses-a-diff-vector
  (testing "#142: start-turn! sends NOTHING when :game-state holds a diff vector"
    ;; `(empty? @sent)` is the assertion that matters: the engine has no ordering
    ;; check of its own, so a refusal that still puts the message on the wire
    ;; starts the turn anyway.
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp") :game-state diff-vector-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)
                out (with-out-str (reset! result (basic/start-turn!)))]
            (is (= :error (:status @result)))
            (is (= :no-game-state (:reason @result)))
            (is (empty? @sent)
                (str "THE bug: start-turn went out against a state nobody has. Got:\n" out))))))))

(deftest test-end-turn-refuses-a-diff-vector
  (testing "#142: end-turn!, the neighbouring wire command, also sends nothing"
    ;; end-turn! already refuses this, by a different route: it gates on
    ;; `(nil? clicks)`, and a keyword lookup into a vector yields nil. Pinned
    ;; anyway — that guard asks "have I clicks to reason about", not "have I a
    ;; board", and it is one refactor away from answering the wrong question.
    (let [sent (atom [])]
      (with-mock-state (assoc (mock-client-state :side "corp") :game-state diff-vector-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [result (atom nil)
                out (with-out-str (reset! result (basic/end-turn!)))]
            (is (= :error (:status @result)))
            (is (= :no-game-state (:reason @result)))
            (is (empty? @sent)
                (str "an off-turn end-turn is the unrecoverable kind. Got:\n" out))))))))

;; ============================================================================
;; #133: end-turn! with no turn in progress (`:end-turn` true)
;; ============================================================================
;; The reference client renders End Turn only while `:end-turn` is false
;; (board.cljs basic-actions). new-state ships it TRUE, and the Runner seat
;; passed every other guard at turn 0 (new-state's :active-player is "runner"),
;; so `end-turn` at the mulligan went out and the ENGINE processed a "runner is
;; ending their turn 0" — which then fed the log-scanning duplicate guard and
;; produced the 'rolled back' misdiagnosis the issue was filed about.

(def ^:private runner-mulligan-game-state
  "new-state as the RUNNER sees it before anyone has kept: the seat the #133
   probe was sent from."
  {:runner {:click 0 :credit 5 :hand [] :keep false
            :prompt-state {:msg "Keep hand?" :prompt-type "mulligan"
                           :choices [{:value "Keep"} {:value "Mulligan"}]}}
   :corp {:click 0 :credit 5 :hand [] :keep false}
   :turn 0
   :active-player "runner"
   :end-turn true
   :log []})

(defn- end-turn-capture
  "Run end-turn! against GAME-STATE as SIDE; return [result out sent]."
  [side game-state]
  (let [sent (atom [])
        result (atom nil)]
    (with-mock-state (mock-client-state :side side :game-state game-state)
      (with-redefs [ws/send-message! (mock-websocket-send! sent)]
        (let [out (with-out-str (reset! result (basic/end-turn!)))]
          [@result out @sent])))))

(deftest test-end-turn-at-the-mulligan-is-not-sent
  (testing "#133 THE bug: Runner end-turn before anyone kept reached the engine"
    (let [[result out sent] (end-turn-capture "runner" runner-mulligan-game-state)]
      (is (= :error (:status result)))
      (is (empty? sent)
          (str "end-turn went out at turn 0 — the engine logs 'is ending their turn 0'. Got:\n" out))
      (is (re-find #"(?i)mulligan|keep-hand" out)
          (str "must name the decision actually owed. Got:\n" out))
      (is (not (re-find #"(?i)already ended|rolled back|duplicate" out))
          (str "no turn has ever ended — must not claim one did. Got:\n" out)))))

(deftest test-end-turn-over-opponents-mulligan-names-the-wait
  (testing "#133 exact repro: Corp kept, Runner still holds Keep hand?"
    (let [gs (-> runner-mulligan-game-state
                 (assoc-in [:corp :keep] true)
                 (assoc :log [{:text "ai-corp keeps their hand."}]))
          [result out sent] (end-turn-capture "runner" gs)]
      (is (= :error (:status result)))
      (is (empty? sent))
      (is (re-find #"(?i)mulligan|keep-hand" out) (str "Got:\n" out))
      (is (not (re-find #"(?i)already ended|rolled back|smart-end-turn" out))
          (str "the issue's three false claims. Got:\n" out))))
  (testing "#133 the other seat: Runner kept, Corp still holds Keep hand?"
    (let [[result out sent] (end-turn-capture "corp" (assoc-in my-mulligan-game-state [:runner :keep] true))]
      (is (= :error (:status result)))
      (is (empty? sent))
      (is (re-find #"(?i)mulligan|keep-hand" out) (str "Got:\n" out))
      (is (not (re-find #"(?i)corrupts engine state|umpire" out))
          (str "new-state's :active-player is 'runner'; that is not an off-turn send. Got:\n" out)))))

(deftest test-end-turn-at-turn-zero-after-both-kept-points-at-start-turn
  (testing "Corp, both kept, nobody started: the next move is start-turn, not the umpire"
    (let [gs (-> my-mulligan-game-state
                 (assoc-in [:corp :keep] true) (assoc-in [:runner :keep] true)
                 (update :corp dissoc :prompt-state))
          [result out sent] (end-turn-capture "corp" gs)]
      (is (= :error (:status result)))
      (is (empty? sent))
      (is (str/includes? out "start-turn") (str "Got:\n" out))
      (is (not (re-find #"(?i)corrupts engine state|umpire|already ended" out)) (str "Got:\n" out)))))

(deftest test-end-turn-at-a-mid-game-boundary-points-at-start-turn
  (testing "opponent ended, I have not started: no turn of mine to end yet"
    (let [gs {:runner {:click 0 :credit 5 :hand [] :keep true}
              :corp {:click 0 :credit 8 :hand [] :keep true}
              :turn 4 :active-player "corp" :end-turn true
              :log [{:text "ai-corp is ending their turn 4 with 8 [Credit] and 3 cards in HQ."}]}
          [result out sent] (end-turn-capture "runner" gs)]
      (is (= :error (:status result)))
      (is (empty? sent))
      (is (str/includes? out "start-turn") (str "Got:\n" out)))))

(deftest test-end-turn-in-a-live-turn-still-sends
  (testing "regression: :end-turn false, my turn, 0 clicks => the send happens"
    (let [gs {:runner {:click 0 :credit 5 :hand [] :keep true}
              :corp {:click 0 :credit 8 :hand [] :keep true}
              :turn 4 :active-player "runner" :end-turn false
              :log [{:text "ai-runner spends [Click] to gain 1 [Credits]."}]}
          [result _ sent] (end-turn-capture "runner" gs)]
      (is (= :success (:status result)))
      (is (some #(= "end-turn" (get-in % [:data :command])) sent)
          "the guard must not eat a legitimate end-turn"))))

(deftest test-end-turn-over-the-opponents-mulligan-says-wait
  ;; Guest-review catch on the first cut: the two "opponent's mulligan" cases
  ;; above both invoke from the seat that STILL OWES ITS OWN keep, so they only
  ;; ever exercised the own-mulligan branch. This is the other one: I kept, the
  ;; opponent has not, and I am holding the engine's "to keep hand or mulligan"
  ;; wait prompt.
  (let [corp-kept-runner-not
        {:runner {:click 0 :credit 5 :hand [] :keep false}
         :corp {:click 0 :credit 5 :hand [] :keep true
                :prompt-state {:msg "Waiting for Runner to keep hand or mulligan"
                               :prompt-type "waiting"}}
         :turn 0 :active-player "runner" :end-turn true
         :log [{:text "ai-corp keeps their hand."}]}]
    (testing "Corp kept, Runner still owes: the advice is wait, not start-turn"
      (let [[result out sent] (end-turn-capture "corp" corp-kept-runner-not)]
        (is (= :error (:status result)))
        (is (empty? sent))
        (is (re-find #"(?i)waiting for the opponent|opponent to keep" out) (str "Got:\n" out))
        (is (not (str/includes? out "start-turn"))
            (str "start-turn over the opponent's open mulligan is the #87/#131 wedge. Got:\n" out))))
    (testing "same state through the reconnect window's capitalized :side (#129)"
      ;; reconnect-game! writes :side \"Corp\" until the full state normalizes it;
      ;; the hand-rolled derivation in opponent-mulligan-pending? read :Corp and
      ;; fell through to the turn-0 branch's start-turn advice.
      (let [[result out sent] (end-turn-capture "Corp" corp-kept-runner-not)]
        (is (= :error (:status result)))
        (is (empty? sent))
        (is (re-find #"(?i)waiting for the opponent|opponent to keep" out) (str "Got:\n" out))
        (is (not (str/includes? out "start-turn")) (str "Got:\n" out))))))

;; ---------------------------------------------------------------------------
;; #151 item 1: `trash-resource` printed "🗑️  Trashed resource" BEFORE the
;; engine's "Choose a resource to trash" select prompt was answered — a false
;; success (#109 family). The prompt check read [:game-state :corp :prompt], a
;; key that is not on the wire (the engine serializes :prompt-state), so it was
;; always nil. Marquee f0e820fc, Sol Corp, T9/T10 — twice.
;; ---------------------------------------------------------------------------

(deftest test-trash-resource-surfaces-the-select-prompt-not-a-false-success
  (testing "trash-resource! must report the select prompt it opened and return :waiting-input"
    (let [sent (atom [])
          game-state {:active-player "corp" :turn 9
                      :corp {:click 3 :credit 5 :prompt-state nil}
                      :runner {:click 0 :credit 2 :tag {:base 2}
                               :rig {:resource [{:cid 5 :title "Smartware Distributor"}
                                                {:cid 6 :title "Verbal Plasticity"}]}}
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message!
                      (fn [_evt data]
                        (swap! sent conj data)
                        ;; the engine answers the trash-resource action with a
                        ;; select prompt for the Corp
                        (swap! state/client-state assoc-in [:game-state :corp :prompt-state]
                               {:msg "Choose a resource to trash" :prompt-type "select"
                                :eid 901 :choices [] :selectable [5 6]})
                        true)]
          (let [r (atom nil)
                out (with-out-str (reset! r (basic/trash-resource!)))]
            (is (some #(= "trash-resource" (:command %)) @sent) "the action is sent")
            (is (= :waiting-input (:status @r))
                (str "a select prompt is open — not :success, got: " @r))
            (is (not (str/includes? out "Trashed resource"))
                (str "false success printed, got:\n" out))
            (is (re-find #"(?i)choose a resource" out)
                (str "must surface the prompt the seat now has to answer, got:\n" out))))))))

(deftest test-trash-resource-never-claims-success-when-no-prompt-appears
  (testing "guest catch: the engine ALWAYS opens the select prompt (even with one eligible resource), so 'no prompt yet' means latency or a rejected action — never a completed trash. Must not print 'Trashed resource' or return :success"
    (let [sent (atom [])
          game-state {:active-player "corp" :turn 9
                      :corp {:click 3 :credit 5 :prompt-state nil}
                      :runner {:click 0 :credit 2 :tag {:base 2}
                               :rig {:resource [{:cid 5 :title "Smartware Distributor"}]}}
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (fn [_evt data] (swap! sent conj data) true)]
          (let [r (atom nil)
                out (with-out-str (reset! r (basic/trash-resource!)))]
            (is (not= :success (:status @r))
                (str "nothing was trashed — must not report success, got: " @r))
            (is (not (str/includes? out "Trashed resource"))
                (str "false success printed, got:\n" out))
            (is (re-find #"(?i)prompt" out)
                (str "must tell the seat what did not happen and where to look, got:\n" out))))))))

;; ---------------------------------------------------------------------------
;; #152 enable-conditions inventory — gaps found by diffing board.cljs's button
;; conditions against our senders (dev/ENABLE_CONDITIONS.md).
;; ---------------------------------------------------------------------------

(deftest test-draw-refuses-on-an-empty-deck
  ;; board.cljs: Draw is enabled only while (pos? (:deck-count @me)). (The basic
  ;; action card's draw has :req (not-empty deck), so the engine refuses the
  ;; click-draw itself; only mandatory/effect draws deck the Corp — guest panel
  ;; corrected the first, wrong rationale.) The guard is a UI mirror that turns
  ;; a silent engine no-op into a named refusal.
  (doseq [[side label] [["corp" "Corp (would be decked)"] ["runner" "Runner (nothing to draw)"]]]
    (testing (str label ": draw with deck-count 0 sends nothing and says why")
      (let [sent (atom [])
            game-state {:active-player side :turn 5
                        :corp {:click 3 :credit 5 :hand [] :deck-count (if (= side "corp") 0 10)}
                        :runner {:click 4 :credit 5 :hand [] :deck-count (if (= side "runner") 0 10)}
                        :log []}]
        (with-mock-state (mock-client-state :side side :game-state game-state)
          (with-redefs [ws/send-message! (mock-websocket-send! sent)]
            (let [out (with-out-str (basic/draw-card!))]
              (is (not-any? #(= "draw" (get-in % [:data :command])) @sent)
                  (str label ": a draw from an empty deck must never reach the engine, sent: " @sent))
              (is (re-find #"(?i)empty" out)
                  (str label ": must name the empty deck, got:\n" out))
              (when (= side "corp")
                (is (re-find #"(?i)R&D" out)
                    (str "the Corp's deck is R&D — name it, got:\n" out))))))))))

(deftest test-draw-still-sends-with-cards-in-deck
  (testing "control: deck-count 10 → the draw goes out"
    (let [sent (atom [])
          game-state {:active-player "corp" :turn 5
                      :corp {:click 3 :credit 5 :hand [] :deck-count 10}
                      :runner {:click 0 :credit 5 :hand []}
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (with-out-str (basic/draw-card!))
          (is (some #(= "draw" (get-in % [:data :command])) @sent)))))))

(deftest test-end-turn-refuses-while-phase-12-window-is-open
  ;; board.cljs: End Turn is hidden while `phase-locked` (a phase-1.2 or
  ;; post-discard window is open). The engine has no such check: an end-turn
  ;; inside the start-of-turn window discards and ends the turn with the action
  ;; phase never opened (the clicks are already granted; the window just hasn't
  ;; closed) — and clicks=0 is a state the click guard waves through.
  (testing "Corp's own phase-1.2 window open, 0 clicks → end-turn is refused, nothing sent"
    (let [sent (atom [])
          game-state {:active-player "corp" :turn 4 :end-turn false
                      :corp-phase-12 {:active true}
                      :corp {:click 0 :credit 5 :hand []}
                      :runner {:click 0 :credit 5 :hand []}
                      :log []}]
      (with-mock-state (mock-client-state :side "corp" :game-state game-state)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [out (with-out-str (basic/end-turn!))]
            (is (not-any? #(= "end-turn" (get-in % [:data :command])) @sent)
                (str "end-turn inside phase 1.2 must not reach the engine, sent: " @sent))
            (is (re-find #"(?i)phase.?1\.2|start-of-turn" out)
                (str "must name the open window, got:\n" out))
            (is (re-find #"end-phase-12" out)
                (str "must name the command that closes it, got:\n" out))))))))

(deftest test-basic-actions-refuse-while-phase-locked
  ;; Guest panel: `start-turn` grants the clicks BEFORE opening the phase-1.2
  ;; window (game.core.turns), so "clicks>0 ⇒ action phase begun" is false and
  ;; the old `ensure-turn-started!` let a credit click through an Anson Rose
  ;; window. board.cljs hides every basic action while `phase-locked`.
  (doseq [[label f cmd] [["take-credit!" basic/take-credit! "credit"]
                         ["draw-card!" basic/draw-card! "draw"]]]
    (testing (str label ": phase-1.2 window open with clicks in hand → refused, nothing sent")
      (let [sent (atom [])
            game-state {:active-player "corp" :turn 4 :end-turn false
                        :corp-phase-12 {:active true}
                        :corp {:click 3 :credit 5 :hand [] :deck-count 10}
                        :runner {:click 0 :credit 5 :hand []}
                        :log []}]
        (with-mock-state (mock-client-state :side "corp" :game-state game-state)
          (with-redefs [ws/send-message! (mock-websocket-send! sent)]
            (let [out (with-out-str (f))]
              (is (not-any? #(= cmd (get-in % [:data :command])) @sent)
                  (str label " inside phase 1.2 must not reach the engine, sent: " @sent))
              (is (re-find #"(?i)window is open|locked" out)
                  (str label " must name the lock, got:\n" out))
              (is (re-find #"end-phase-12" out)
                  (str label " must name the command that closes it, got:\n" out)))))))))

(deftest test-end-turn-refuses-while-post-discard-window-is-open
  ;; Guest panel: only phase 1.2 was checked; inside the post-discard window
  ;; :end-turn is still false and a second end-turn re-runs the discard.
  (let [sent (atom [])
        game-state {:active-player "corp" :turn 4 :end-turn false
                    :corp-post-discard {:active true}
                    :corp {:click 0 :credit 5 :hand []}
                    :runner {:click 0 :credit 5 :hand []}
                    :log []}]
    (with-mock-state (mock-client-state :side "corp" :game-state game-state)
      (with-redefs [ws/send-message! (mock-websocket-send! sent)]
        (let [out (with-out-str (basic/end-turn!))]
          (is (not-any? #(= "end-turn" (get-in % [:data :command])) @sent)
              (str "end-turn inside the post-discard window must not be sent, sent: " @sent))
          (is (re-find #"end-post-discard" out)
              (str "must name the command that finishes the turn, got:\n" out)))))))

;; ============================================================================
;; #151 N1 / N2 / N3: a fixed sleep and then a read reports the PRE-action
;; board in the past tense.
;; ============================================================================
;; Marquee d5a000ab / a6eb39ae (Astra + Fable seats, both sides): end-turn
;; printed "⏳ Your turn is out of clicks but has NOT ended yet — end it" after
;; the turn HAD ended (and every seat brief carries a hard rule against
;; re-sending end-turn); start-turn said "0 clicks remaining" after granting 4;
;; remove-tag said "1 → 1 tags ($10 → $10)" after removing one for 2¢. One
;; cause: the send is ACCEPTED, the diff has not landed, and the command reads
;; the old state as though it were the result. A command that changes state
;; must wait for the state to move before describing it — and when it does not
;; move, say "sent, not confirmed, do not re-send" rather than read stale state
;; as a verdict.

(def ^:private in-flight-diff
  "The future a delayed-send spawned, so a test can `settle!` before its
   with-mock-state restores the real client state — otherwise a diff landing
   after the test body has returned mutates the NEXT test's state."
  (atom nil))

(defn- delayed-send
  "A mock send that records the message and applies `mutate` to the client
   state after `delay-ms` — the wire shape: acceptance now, the diff later."
  [sent delay-ms mutate]
  (fn [event-type data]
    (swap! sent conj {:type event-type :data data})
    (reset! in-flight-diff (future (Thread/sleep delay-ms) (swap! state/client-state mutate)))
    true))

(defn- settle! [] (some-> @in-flight-diff deref) (reset! in-flight-diff nil))

;; #314: the wall-clock numbers a late-diff test races, named together so the
;; margins between them are visible in ONE place instead of being an accident of
;; magic literals in five separate tests.
;;
;; `wait-for-state!` polls every 50ms against an ABSOLUTE deadline. A late-diff
;; test needs TWO margins, and they pull in opposite directions:
;;
;;   budget - delay   tolerance. How much scheduling slack the box may eat
;;                    before a CORRECT run is called a timeout. Too small and
;;                    the suite reds against working code — that is #314.
;;   delay  - 0       the pin. The diff must land after the production code
;;                    would have read state, or the test passes against the
;;                    very #151 bug it exists to catch.
;;
;; Three of the five sites used 1300ms against the INHERITED production default
;; of 3000ms — 1.7s of tolerance for the whole wait. A review panel running a
;; suite on the same box ate it and they went red against correct code. #314 was
;; filed against one of the three; the other two are the same defect and are
;; fixed here with it.
;;
;; THE FIX IS THE BUDGET, NOT THE DELAY. #314 suggested widening the gap by
;; lowering the delay to 300ms, and a review seat caught that this silently
;; destroys the pin: 300ms is BELOW core/standard-delay (1000) and
;; core/medium-delay (750), so the pre-#151 shape — sleep a fixed delay, then
;; read cached state once — finds the diff already landed and every late-diff
;; test passes against it. Reproduced here, with a differential control:
;;
;;   wait-for-state! replaced by (Thread/sleep core/standard-delay) + one read
;;     with delay 300ms   -> 105 tests, 310 assertions, 0 failures  (pin GONE)
;;     with delay 1300ms  -> 2 failures in 2 tests                  (pin HOLDS)
;;
;; So the delay stays above every fixed-delay constant a regression could reach
;; for, and ALL the tolerance comes from raising the budget instead. Injected
;; rather than inherited, so a test never races a production constant it did not
;; choose — and tuning core/action-timeout in production cannot re-break these
;; tests. Tolerance, measured by adding latency inside delayed-send:
;;
;;   injected   1300 / inherited 3000         1300 / injected 20000
;;   +1800ms    5 assertions FAIL in 3 tests  0 failures
;;   +12000ms   (already red at +1800)        0 failures
;;
;; i.e. 1.7s of tolerance -> at least 12s, measured, at every one of the five
;; sites. Four are bounded only by the budget (18.7s); the fifth (start-turn,
;; which also times itself) is bounded by returned-before-the-timeout-ms at 13.7s.
;;
;; That fifth number was 2.7s for one round, because the bound was anchored to
;; core/extended-timeout. A round-2 seat checked whether anything reads that
;; constant: nothing does, in the whole tree. See returned-before-the-timeout-ms.
(def ^:private late-diff-ms
  "How long a mocked diff takes to land.

   Lower bound is the PIN, and it is not 'one 50ms poll' — it is every
   fixed-delay constant a regression could sleep instead of polling. Must stay
   above core/standard-delay (1000) and core/medium-delay (750), or the
   pre-#151 'sleep then read cached state' shape passes every late-diff test.
   test-late-diff-constants-hold-their-invariants enforces this."
  (+ core/standard-delay 300))

(def ^:private late-diff-budget-ms
  "action-timeout for a late-diff test. This is where ALL the tolerance comes
   from: every millisecond between late-diff-ms and this is slack a loaded box
   may eat before a correct run is misreported as a timeout. Only ever PAID on
   a regression — a passing late-diff test returns at late-diff-ms — so raising
   it makes the suite no slower."
  20000)

(def ^:private returned-before-the-timeout-ms
  "Upper bound for the one late-diff test that also times itself.

   NAMED FOR WHAT IT ACTUALLY PROVES, which is weaker than what it used to
   claim: the wait returned BEFORE its timeout. It does not prove the wait
   returned promptly when the diff arrived. A regression that slept a fixed 3s
   and then read state would find the 1.3s diff already landed, print the right
   numbers, and pass 3000 < 15000; the old 2500ms bound would have failed it.
   That check cannot be had at this tolerance — a bound tight enough to prove
   promptness is a bound tight enough to red against correct code on a loaded
   box, which is #314. Proving promptness needs #314's option 1 (a deterministic
   test, no wall-clock), and until then this assertion must not be read as
   making that claim.

   Anchored to the BUDGET, which is the only fixed delay this wait can actually
   reach: `wait-for-state!` is called with core/action-timeout, redefined here to
   late-diff-budget-ms, so a regression that sleeps its timeout sleeps 20000ms
   and any bound well below that catches it. The other fixed delays a regression
   could sleep are core/standard-delay (1000) and core/medium-delay (750), and
   both are BELOW late-diff-ms, so they read pre-diff state and die on the
   printed numbers instead — which is what late-diff-ms is for.

   This was anchored to core/extended-timeout (5000) for one round, on the
   reasoning that it was 'the smallest fixed-delay constant a regression could
   use'. A round-2 seat checked and it is not a constant a regression could use
   at all: `extended-timeout` has exactly ONE occurrence in the tree, its own
   def in ai_core.clj:38. Nothing reads it. That anchor cost start-turn 13.7s ->
   2.7s of tolerance — barely above the 1.7s #314 already proved insufficient —
   to defend a shape no code can take. Tolerance that buys no sensitivity is
   just #314 again, so the anchor moved.

   Residual blind spot, accepted and documented: a regression that sleeps a
   hard-coded value strictly between late-diff-ms and this bound prints the
   right numbers and passes. No constant in the tree lies in that range. Closing
   it properly needs #314's option 1 (no wall-clock dependence at all)."
  (- late-diff-budget-ms 5000))

(deftest test-late-diff-constants-hold-their-invariants
  (testing "#314: the constants above carry their rationale in prose, and prose does not
            fail a build. A seat found that lowering late-diff-ms below core/standard-delay
            silently voids the #151 pin in all five late-diff tests while leaving them green,
            so the constraint is asserted rather than described.

            IF YOU ARE HERE BECAUSE THIS TEST WENT RED: do not loosen an assertion to make it
            pass. Each one encodes a defect that was actually shipped into this file and caught
            in review, and a constants test that has been relaxed once is noise forever. Either
            move the constant back inside the invariant, or delete this test outright and say
            in the commit that the invariant is no longer claimed. The usual cause of a
            legitimate red here is a production delay constant changing: re-derive the
            constants from it rather than lowering the margins.

            What this does NOT catch: someone deleting these constants and going back to
            literals. It catches the trap that was actually fallen into."
    ;; A bare (> late-diff-ms core/standard-delay) accepts 1001, which brings the
    ;; #151 defect back NONDETERMINISTICALLY: the mutant reads at 1000ms plus
    ;; jitter and the diff lands at 1001ms, so on a loaded box it survives.
    ;; Require the margin the docstring actually relies on (round-2 MINOR).
    (is (>= late-diff-ms (+ core/standard-delay 300))
        "the mocked diff must land AFTER a fixed-sleep regression reads state, with margin")
    (is (> late-diff-ms core/medium-delay)
        "core/medium-delay is the other fixed delay a regression could sleep")
    (is (< returned-before-the-timeout-ms late-diff-budget-ms)
        "the elapsed bound must still FAIL a regression that sleeps its whole timeout")
    ;; NOT (+ late-diff-ms 1700): 1.7s is the slack that ALREADY failed in #314,
    ;; so pinning that as the floor pins a known-insufficient value (round-2
    ;; MAJOR). Demand an order of magnitude more.
    (is (> returned-before-the-timeout-ms (+ late-diff-ms 10000))
        "and must clear late-diff-ms by far more than the 1.7s of slack #314 lost")
    (is (> late-diff-budget-ms (* 4 late-diff-ms))
        "the budget is where tolerance comes from; it must dwarf the delay")))

(def ^:private corp-last-click
  "Corp, own turn, last click just spent, nothing pending, turn not ended."
  {:corp {:click 0 :credit 5 :hand [] :hand-count 3 :hand-size {:total 5}
          :prompt-state nil :user {:username "ai-corp"}}
   :runner {:click 0 :credit 5 :hand [] :user {:username "ai-runner"}}
   :turn 8 :active-player "corp" :end-turn false :log []})

(deftest test-end-turn-waits-for-the-engine-before-describing-the-board
  (testing "N1: the diff lands late — describe the ENDED turn, not the pre-send one"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state corp-last-click)
        (with-redefs [ws/send-message! (delayed-send sent late-diff-ms #(assoc-in % [:game-state :end-turn] true))
                      core/action-timeout late-diff-budget-ms]
          (let [out (with-out-str (basic/end-turn!))]
            (is (some #(= "end-turn" (get-in % [:data :command])) @sent))
            (is (not (re-find #"has NOT ended yet" out))
                (str "must not tell the seat to end a turn it just ended:\n" out))
            (is (re-find #"Waiting for runner to start" out)
                (str "must describe the boundary the end-turn produced:\n" out))
            (settle!)))))))

(deftest test-end-turn-unconfirmed-says-so-and-forbids-a-resend
  (testing "N1: no diff at all — say the send is unconfirmed, never read stale state as a verdict"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state corp-last-click)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 200]
          (let [out (with-out-str (basic/end-turn!))]
            (is (not (re-find #"has NOT ended yet" out)) out)
            (is (re-find #"(?i)not (yet )?confirmed" out) out)
            (is (re-find #"(?i)do NOT re-send" out) out)))))))

(deftest test-end-turn-held-in-post-discard-is-acknowledged-not-unconfirmed
  (testing "N1: a force-post-discard card opens the window WITHOUT flipping :end-turn or logging —
            that is the engine's answer, and the move is end-post-discard, not 'wait'"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state corp-last-click)
        (with-redefs [ws/send-message! (delayed-send sent late-diff-ms
                                         #(assoc-in % [:game-state :corp-post-discard]
                                                    {:active true :requires-consent true}))
                      core/action-timeout late-diff-budget-ms]
          (let [out (with-out-str (basic/end-turn!))]
            (is (not (re-find #"(?i)not (yet )?confirmed" out)) out)
            (is (not (re-find #"has NOT ended yet" out)) out)
            (is (re-find #"end-post-discard" out) out)
            (settle!)))))))

(deftest test-start-turn-refuses-when-no-turn-boundary
  (testing "guest panel: the #117 orphaned shape passed every start-turn guard and the send
            went out; the engine no-ops it and the pre-send state then satisfied the
            acknowledgement — a false :confirmed. board.cljs shows Start Turn only while
            :end-turn is true; mirror it."
    (let [sent (atom [])
          orphaned {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}}
                    :runner {:click 0 :credit 5 :hand [] :user {:username "ai-runner"}}
                    :turn 8 :active-player "corp" :end-turn false
                    :log [{:user "__system__" :text "ai-runner is ending their turn 7 with 5 [Credit] and 5 cards in their Grip."}]}]
      (with-mock-state (mock-client-state :side "corp" :game-state orphaned)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [out (with-out-str (basic/start-turn!))]
            (is (empty? @sent) (str "must not send over a turn in progress:\n" out))
            (is (re-find #"(?i)refusing start-turn" out) out)
            (is (re-find #"end-turn" out) "must name the move that actually resolves the state")))))))

(deftest test-start-turn-refuses-a-second-consecutive-turn
  (testing "#220: after Runner ends, an older Corp end in the log must not let Runner start again"
    (let [sent (atom [])
          result (atom nil)
          runner-just-ended
          {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}}
           :runner {:click 0 :credit 8 :hand [] :user {:username "ai-runner"}}
           :turn 1 :active-player "runner" :end-turn true
           :log [{:user "__system__" :text "ai-corp is ending their turn 1 with 5 [Credit] and 5 cards in HQ."}
                 {:user "__system__" :text "ai-runner started their turn 1 with 5 [Credit] and 5 cards in their Grip."}
                 {:user "__system__" :text "ai-runner is ending their turn 1 with 8 [Credit] and 5 cards in their Grip."}]}]
      (with-mock-state (mock-client-state :side "runner" :game-state runner-just-ended)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 1]
          (let [out (with-out-str (reset! result (basic/start-turn!)))]
            (is (= :error (:status @result)) out)
            (is (= :not-your-turn (:reason @result)) out)
            (is (empty? @sent) (str "must refuse before sending start-turn:\n" out))
            (is (re-find #"(?i)wait for corp" out) out)))))))

(deftest test-start-turn-refusal-names-my-own-prompt-before-telling-me-to-wait
  (testing "fresh-seat delta MAJOR: Corp holds Lightning Laboratory's derez choice inside the
            Runner's turn-end (both 0 clicks, :end-turn false) — the resolution waits on ME"
    (let [sent (atom [])
          gs {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}
                     :prompt-state {:eid 5 :prompt-type "select" :msg "Choose a piece of ice to derez"
                                    :selectable [{:cid 3 :title "Palisade"}]}}
              :runner {:click 0 :credit 5 :hand [] :user {:username "ai-runner"}}
              :turn 8 :active-player "runner" :end-turn false
              :log [{:user "__system__" :text "ai-runner is ending their turn 8 with 5 [Credit] and 5 cards in their Grip."}]}]
      (with-mock-state (mock-client-state :side "corp" :game-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [out (with-out-str (basic/start-turn!))]
            (is (empty? @sent))
            (is (re-find #"(?i)resolve it first" out) out)
            (is (not (re-find #"use 'wait'" out)) out)))))))

(deftest test-start-turn-refusal-does-not-tell-an-ending-turn-to-end
  (testing "fresh-seat delta MAJOR: active Corp, 0 clicks, a WAITING prompt (its own end-turn is
            resolving on the Runner) — 'use end-turn' would be the duplicate"
    (let [sent (atom [])
          gs {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}
                     :prompt-state {:eid 6 :prompt-type "waiting" :msg "Waiting for Runner to make a decision"}}
              :runner {:click 0 :credit 5 :hand [] :user {:username "ai-runner"}}
              :turn 8 :active-player "corp" :end-turn false
              :log [{:user "__system__" :text "ai-runner is ending their turn 7 with 5 [Credit] and 5 cards in their Grip."}]}]
      (with-mock-state (mock-client-state :side "corp" :game-state gs)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)]
          (let [out (with-out-str (basic/start-turn!))]
            (is (empty? @sent))
            (is (re-find #"use 'wait'" out) out)
            (is (not (re-find #"use 'end-turn'" out)) out)))))))

(def ^:private runner-owed-start
  "Corp ended turn 3; the Runner is owed the start-turn."
  {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}}
   :runner {:click 0 :credit 5 :hand [] :user {:username "ai-runner"}}
   :turn 3 :active-player "corp" :end-turn true
   :log [{:user "__system__" :text "ai-corp is ending their turn 3 with 5 [Credit] and 5 cards in HQ."}]})

(deftest test-start-turn-recency-arm-does-not-override-the-ownership-arm
  (testing "#226: the opponent's end line has scrolled out of the 50-entry window, but :end-turn
            and my-turn-to-act? both say the boundary is MINE — the recency arm must not refuse,
            and must not print a statement (\"opponent hasn't ended\") that the flag contradicts"
    (let [sent (atom [])
          result (atom nil)
          ;; Corp's end line, then 55 CHAT lines.
          ;;
          ;; Chat is the reachable filler, and the first draft of this fixture
          ;; got it wrong (fresh-seat catch): the engine emits "is ending" at
          ;; end-turn-continue, AFTER the discard step, so the opponent's own
          ;; run lines all PRECEDE it and `take-last` never counts them. Almost
          ;; nothing engine-authored lands between that line and our start-turn.
          ;; Chat does — it shares the :log, an opponent or spectator can emit
          ;; it while we are owed the start, and it pushes the window along all
          ;; the same.
          long-log (into [{:user "__system__"
                           :text "ai-corp is ending their turn 3 with 5 [Credit] and 5 cards in HQ."}]
                         (for [i (range 55)]
                           {:user {:username "watcher"}
                            :text (format "nice line, that one (%d)" i)}))
          scrolled-out (assoc runner-owed-start :log long-log)]
      (with-mock-state (mock-client-state :side "runner" :game-state scrolled-out)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 1
                      basic/get-my-username (constantly "ai-runner")]
          (let [out (with-out-str (reset! result (basic/start-turn!)))]
            ;; my-turn-to-act? is the authority wait/status answer with; start-turn
            ;; must not contradict it.
            (is (true? (state/my-turn-to-act? @state/client-state "runner"))
                "fixture precondition: wait/status say it is the Runner's move")
            (is (not= :opponent-not-ended (:reason @result))
                (str "the flag says the boundary exists; recency must not overrule it:\n" out))
            (is (not (re-find #"(?i)hasn't ended their turn" out))
                (str "that statement is false — the opponent ended 55 lines ago:\n" out))
            (is (seq @sent)
                (str "the Runner is owed this start-turn; it must go out:\n" out))))))))

(deftest test-start-turn-recency-arm-still-guards-an-absent-end-turn-key
  (testing "#226 mutation guard: with the :end-turn key ABSENT (partial/older state) the recency
            arm is the only thing left — `false?` here would skip it AND the no-turn-boundary arm
            below, and start-turn would go out over a board where nobody has ended"
    (let [sent (atom [])
          result (atom nil)
          ;; runner-owed-start without the :end-turn key, and with no opponent
          ;; end line anywhere in the log.
          no-flag (-> runner-owed-start
                      (dissoc :end-turn)
                      (assoc :log [{:user "__system__"
                                    :text "ai-runner spends [Click] to make a run on R&D."}]))]
      (with-mock-state (mock-client-state :side "runner" :game-state no-flag)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 1
                      basic/get-my-username (constantly "ai-runner")]
          (let [out (with-out-str (reset! result (basic/start-turn!)))]
            (is (= :opponent-not-ended (:reason @result))
                (str "no flag and no end line: the recency arm must still refuse:\n" out))
            (is (empty? @sent)
                (str "must not send start-turn over an unknown boundary:\n" out))))))))

(deftest test-end-turn-log-line-alone-is-in-progress-not-ended
  (testing "guest panel MAJOR: the engine logs 'is ending' BEFORE end-of-turn triggers resolve and
            before :end-turn flips; reading the indicator off that state re-derives 'NOT ended — end it'"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "corp" :game-state corp-last-click)
        (with-redefs [ws/send-message! (delayed-send sent late-diff-ms
                                         #(update-in % [:game-state :log] conj
                                                     {:user "__system__" :text "ai-corp is ending their turn 8 with 5 [Credit] and 3 cards in HQ."}))
                      core/action-timeout late-diff-budget-ms
                      basic/get-my-username (constantly "ai-corp")]
          (let [out (with-out-str (basic/end-turn!))]
            (is (not (re-find #"has NOT ended yet" out)) out)
            (is (re-find #"(?i)in progress" out) out)
            (is (re-find #"(?i)do NOT re-send" out) out)
            (settle!)))))))

(deftest test-ensure-turn-started-does-not-proceed-on-an-unconfirmed-start
  (testing "guest panel MAJOR: an unconfirmed auto-start must not print 'started successfully'
            and let the click action go out"
    (with-mock-state (mock-client-state :side "runner" :game-state runner-owed-start)
      (with-redefs [basic/can-start-turn? (fn [& _] {:can-start true})
                    basic/start-turn! (fn [& _] {:status :success :confirmed false})]
        (let [out (java.io.StringWriter.)
              ok? (binding [*out* out] (basic/ensure-turn-started!))]
          (is (false? ok?) "must not proceed")
          (is (not (re-find #"started successfully" (str out))) (str out))
          (is (re-find #"(?i)pending" (str out)) (str out)))))))

(deftest test-start-turn-waits-for-the-clicks-before-reporting-them
  (testing "N2: the clicks land late — report 4, not the pre-send 0"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "runner" :game-state runner-owed-start)
        (with-redefs [ws/send-message! (delayed-send sent late-diff-ms
                                         #(-> %
                                              (assoc-in [:game-state :end-turn] false)
                                              (assoc-in [:game-state :active-player] "runner")
                                              (assoc-in [:game-state :runner :click] 4)))
                      core/action-timeout late-diff-budget-ms]
          (let [t0 (System/currentTimeMillis)
                out (with-out-str (basic/start-turn!))
                elapsed (- (System/currentTimeMillis) t0)]
            (is (some #(= "start-turn" (get-in % [:data :command])) @sent))
            (is (not (re-find #"0 clicks remaining" out)) out)
            (is (re-find #"4 clicks remaining" out) out)
            ;; Catches a wait that ran to its timeout — nothing stronger. The
            ;; comment here used to say it "pins the POLL", and at the old
            ;; 1300/2500/3000 numbers it nearly did; at this tolerance it does
            ;; not. A regression sleeping a fixed 3s would find the 1.3s diff
            ;; landed, print the right numbers and pass. That gap is deliberate
            ;; and the alternative is worse: a bound tight enough to prove
            ;; promptness is the bound that reds against correct code on a
            ;; loaded box (#314). See returned-before-the-timeout-ms; proving
            ;; promptness is #314's option 1, which is not this change.
            (is (< elapsed returned-before-the-timeout-ms)
                (str "must return before the timeout, not at it; took " elapsed "ms"))
            (settle!)))))))

(deftest test-start-turn-unconfirmed-does-not-claim-readiness
  (testing "N2: no diff — say unconfirmed rather than 'Ready to start your turn' over a sent start"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "runner" :game-state runner-owed-start)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 200]
          (let [out (with-out-str (basic/start-turn!))]
            (is (some #(= "start-turn" (get-in % [:data :command])) @sent))
            (is (not (re-find #"Ready to start your turn" out)) out)
            (is (re-find #"(?i)not (yet )?confirmed" out) out)))))))

(def ^:private tagged-runner
  {:corp {:click 0 :credit 5 :hand [] :user {:username "ai-corp"}}
   :runner {:click 2 :credit 10 :hand [] :tag {:base 1} :user {:username "ai-runner"}}
   :turn 6 :active-player "runner" :end-turn false :log []})

(deftest test-remove-tag-reports-the-post-action-numbers
  (testing "N3: the summary must carry the numbers the action PRODUCED"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "runner" :game-state tagged-runner)
        (with-redefs [ws/send-message! (delayed-send sent late-diff-ms
                                         #(-> %
                                              (assoc-in [:game-state :runner :tag :base] 0)
                                              (assoc-in [:game-state :runner :credit] 8)
                                              (assoc-in [:game-state :runner :click] 1)))
                      core/action-timeout late-diff-budget-ms
                      basic/check-auto-end-turn! (fn [& _] nil)]
          (let [out (with-out-str (basic/remove-tag!))]
            (is (re-find #"1 → 0 tags" out) out)
            (is (re-find #"\$10 → \$8" out) out)
            (settle!)))))))

(deftest test-remove-tag-unconfirmed-does-not-claim-removal
  (testing "N3: no diff — no past-tense 'Removed tag' over unchanged numbers"
    (let [sent (atom [])]
      (with-mock-state (mock-client-state :side "runner" :game-state tagged-runner)
        (with-redefs [ws/send-message! (mock-websocket-send! sent)
                      core/action-timeout 200
                      basic/check-auto-end-turn! (fn [& _] nil)]
          (let [out (with-out-str (basic/remove-tag!))]
            (is (not (re-find #"Removed tag" out)) out)
            (is (re-find #"(?i)not (yet )?confirmed" out) out)))))))

;; ============================================================================
;; #346: concede must not claim a concede it did not make
;; ============================================================================
;; The `concede` arm of send_command used to send
;;   {:gameid (:gameid @client-state) :command "concede"}
;; and then print "🏳️ Conceded game" unconditionally, exit 0. With no active
;; game the gameid is nil, the engine has nothing to act on, and the seat was
;; told it had forfeited. ensure_connection's verdict gate cannot close that
;; hole: sync-verdict! deliberately answers :synced when there is no :gameid
;; (ai_connection.clj, its `:else :synced` arm — a fresh client before its first
;; join must still be able to run create-game/join).
;;
;; Michael's #322 rule: exit non-zero when the action demonstrably did not
;; happen. So there are SIX outcomes, not one, and only the last may claim this
;; seat forfeited:
;;   :no-game           - no gameid, or nothing that is a board. Nothing sent.
;;   :stale-board       - the cached board is a DIFFERENT game's. Nothing sent.
;;   :already-decided   - the game is over: a winner, or a tie. Nothing sent.
;;   :not-sent          - send-message! answered `false`: the socket refused it.
;;   :unconfirmed       - sent, and no outcome for THIS game inside the budget.
;;   :decided-otherwise - the game ended, but not by this seat's concede.
;;   success            - the engine recorded THIS seat's forfeit.
;;
;; Five of those six are panel findings against earlier drafts. Round 1's draft
;; had only :no-game (on `(nil? gameid)` alone) and a LEVEL-triggered :winner
;; check — a seat reproduced the level trigger by pre-setting :winner. Round 2
;; then drove four more: a TIE has no :winner, so a concede overwrote a recorded
;; tie (CRITICAL); a decided DIFFERENT game confirmed the pending concede; an
;; opponent win by Agenda was reported as success; and re-reading @client-state
;; after the poll raised an NPE when the close handler nil'd it in between.
;;
;; Every test in the function delegates: state/board?, the board's own :gameid
;; compared BY STRING (the client's is a UUID, the board's arrives as a JSON
;; string), state/game-over?, and send-message!'s own return. Three rounds of
;; findings were all states a bespoke predicate had not pictured.
;;
;; The success SENTENCE claims no causation; the VERDICT is stricter than the
;; sentence, because reason "Concede" does not say WHOSE: the opponent conceding
;; inside the window records reason Concede with this seat as winner.

(def ^:private wire-gameid
  "The board's :gameid as the WIRE carries it: a STRING, where the client's own
   :gameid is a UUID. mock-client-state's gameid is this value as a UUID, so a
   fixture built with `in-game` exercises the string/UUID comparison concede!
   actually performs — a same-type fixture would pass over a `=` that never
   holds in production (#245's lesson)."
  "00000000-0000-0000-0000-000000000001")

(defn- ^:private in-game
  "A client state whose BOARD identifies itself, which is what every real board
   does (:gameid is on the serializer's state-keys whitelist). concede!'s
   confirmation requires it: a board that does not say which game it belongs to
   is no evidence that the engine decided THIS one (round-4 seat finding)."
  [& kvs]
  (assoc-in (apply mock-client-state kvs) [:game-state :gameid] wire-gameid))

(defn- ^:private concede-with
  "Run concede! over a client state, capturing output and verdict.
   `send-fn` stands in for ws/send-message!."
  [client-state send-fn]
  (with-mock-state client-state
    (with-redefs [ws/send-message! send-fn
                  core/action-timeout 400]
      (let [out (atom nil)
            printed (with-out-str (reset! out (basic/concede!)))]
        {:verdict @out :out printed}))))

(deftest test-concede-refuses-when-there-is-no-started-game
  (testing "#346: a nil gameid sends NOTHING and reports no-game"
    (let [sent (atom [])
          {:keys [verdict out]} (concede-with
                                 (assoc (mock-client-state :side "corp") :gameid nil)
                                 (mock-websocket-send! sent))]
      (is (empty? @sent)
          (str "nothing may be sent with no game to concede, sent: " @sent))
      (is (= :no-game (:reason verdict)) (str "verdict must be :no-game, got: " verdict))
      (is (not= :success (:status verdict)) (str "must not report success, got: " verdict))
      (is (str/includes? out "Nothing was sent")
          (str "the seat must be told nothing was sent, got: " out))
      (is (not (str/includes? out "Game over"))
          (str "must not claim the game ended, got: " out))))
  (testing "#346 r1/F3+F6: a gameid with NO BOARD is an unstarted lobby, not a game"
    ;; A created-but-unstarted lobby on a FRESH client has a :gameid and no
    ;; board. The first draft tested (nil? gameid) only, sent the action to a
    ;; lobby the engine holds no state for, and then told the seat it 'may still
    ;; land'. (The same lobby on a client that has played before keeps the old
    ;; board — that is the :stale-board test below, which round 2 drove.)
    (let [sent (atom [])
          {:keys [verdict out]} (concede-with
                                 (assoc (mock-client-state :side "corp")
                                        :game-state nil :last-state nil)
                                 (mock-websocket-send! sent))]
      (is (empty? @sent)
          (str "an unstarted lobby must not be conceded into, sent: " @sent))
      (is (= :no-game (:reason verdict)) (str "verdict must be :no-game, got: " verdict))
      (is (not (str/includes? out "may still land"))
          (str "must not say the send may still land when nothing was sent, got: " out))))
  (testing "#346 r1/F3: and a diff VECTOR in :game-state is not a board either (#142)"
    ;; state/board? exists because truthiness is not enough: apply-diff could
    ;; leave an [alterations removals] vector there, which is truthy and
    ;; indexable and is not a game.
    (let [sent (atom [])
          {:keys [verdict]} (concede-with
                             (assoc (mock-client-state :side "corp")
                                    :game-state [[] []])
                             (mock-websocket-send! sent))]
      (is (empty? @sent) (str "nothing may be sent over a diff vector, sent: " @sent))
      (is (= :no-game (:reason verdict)) (str "verdict must be :no-game, got: " verdict)))))

(deftest test-concede-refuses-a-board-from-a-different-game
  (testing "#346 r2/F13+F4: leave-game! keeps the board, so a later lobby holds the OLD game's"
    ;; Driven by two seats through the real leave-game! and :lobby/state handler:
    ;; leave-game! nils :gameid/:side and KEEPS :game-state, the lobby handler
    ;; installs the new :gameid underneath it, and state/board? is perfectly
    ;; happy. The harms are both real — a concede sent into a lobby the engine
    ;; holds no state for, and an "already over" refusal quoting a game this seat
    ;; is not in. The discriminator is the board's own :gameid.
    ;;
    ;; The round-2 fix for this was a :lobby-state :started check; a seat showed
    ;; that is DEAD on the wire (no server arm writes :started false — an
    ;; unstarted lobby simply has no :started key), so the identity test does
    ;; the job instead.
    (let [sent (atom [])
          ;; The board's id arrives through JSON as a STRING; the client's is a
          ;; UUID. A fixture using the same type on both sides would pass over a
          ;; `=` comparison that never holds in production (#245's lesson, and
          ;; the house comparison at ai_websocket_client_v2.clj:193).
          state (-> (mock-client-state :side "corp")
                    (assoc :gameid (java.util.UUID/fromString
                                    "00000000-0000-0000-0000-000000000002"))
                    (assoc-in [:game-state :gameid]
                              "00000000-0000-0000-0000-000000000001")
                    (assoc-in [:game-state :winner] :runner)
                    (assoc-in [:game-state :reason] "Agenda"))
          {:keys [verdict out]} (concede-with state (mock-websocket-send! sent))]
      (is (empty? @sent)
          (str "nothing may be sent while the board is another game's, sent: " @sent))
      (is (= :stale-board (:reason verdict))
          (str "verdict must be :stale-board, not :already-decided about the old game, got: " verdict))
      (is (not (str/includes? out "already over"))
          (str "must not report the OTHER game's result as this game's, got: " out))
      ;; r4/F1+F2, both seats, reproduced: the refusal used to say "'status'
      ;; resyncs". sync-verdict! has NO gameid-mismatch arm, so a stale board
      ;; answers :synced (or :game-over, which --allow-decided lets through) and
      ;; `status` prints the old game's board back, banner and all. Guidance text
      ;; is code: a hint naming a recovery that does not happen sends the seat
      ;; round the same loop. Pinned by the claim, not by the whole sentence,
      ;; because the sentence may be reworded and the claim may not return.
      (is (not (re-find #"(?i)resync" out))
          (str "the refusal may not promise a resync: nothing in the status path"
               " resyncs a gameid mismatch. Got: " out))
      (is (str/includes? out "stays until this lobby's game starts")
          (str "and it must say what actually clears the stale board, got: " out))
      ;; Advisor pass: it may not point at `status` either. With a FINISHED game
      ;; cached under an unstarted lobby's id, `status` prints the old GAME OVER
      ;; banner and never names the lobby.
      (is (not (str/includes? out "'status'"))
          (str "this arm may not send the seat to a surface that cannot answer it, got: " out))))
  (testing "#346 r2: and the identity test holds when the types differ but the ids match"
    ;; The other half of the same trap: a STRING board id against a UUID client
    ;; id for the SAME game must NOT be refused. Under `=` every real concede
    ;; would time out as :unconfirmed.
    (let [sent (atom [])
          id wire-gameid
          state (-> (mock-client-state :side "corp")
                    (assoc :gameid (java.util.UUID/fromString id))
                    (assoc-in [:game-state :gameid] id))
          {:keys [verdict]} (concede-with state (mock-websocket-send! sent))]
      (is (= 1 (count @sent))
          (str "the same game spelled two ways must still be conceded, sent: " @sent))
      (is (not= :stale-board (:reason verdict))
          (str "a string/UUID mismatch is not a different game, got: " verdict)))))

(deftest test-concede-refuses-a-game-that-is-already-over
  (testing "#346 r2/F8+F10+F12 CRITICAL: a recorded TIE is a decided game and has no winner"
    ;; The engine's `tie` sets :reason with NO :winner (winning.clj:49). The
    ;; round-1 draft keyed on :winner alone, so the concede went through and a
    ;; seat drove the recorded result changing from a tie to a Runner win by
    ;; Concede. The fixture carries NO :end-time on purpose: :end-time is not in
    ;; the serializer's state-keys, so a client never sees it, and the eight
    ;; hand-written tie fixtures elsewhere in this suite all carry it — which is
    ;; why state/game-over? read a tied game as in progress for as long as it
    ;; did. A tie also has no winner to `name`, which is its own crash.
    (let [sent (atom [])
          state (-> (mock-client-state :side "corp")
                    (assoc-in [:game-state :reason] "Tie"))
          {:keys [verdict out]} (concede-with state (mock-websocket-send! sent))]
      (is (empty? @sent)
          (str "a tie must not be overwritten by a concede, sent: " @sent))
      (is (= :already-decided (:reason verdict))
          (str "a tie is a decided game, got: " verdict))
      (is (str/includes? out "reason: Tie")
          (str "the refusal must name the tie rather than crash on a nil winner, got: " out))))
  (testing "#346 r1/F5: a winner already in the state means nothing to concede"
    ;; Reproduced by a review seat against the first draft, whose :winner check
    ;; was LEVEL-triggered: a decided game satisfied it on the loop's first pass
    ;; and the seat was told its concede had landed, exit 0. ensure_connection
    ;; does not catch this — sync-verdict! answers :synced for a decided game
    ;; whose lobby is still hosted. Both sides' wins must refuse: a corp seat
    ;; conceding a game the CORP already won is the same no-op.
    (doseq [winner [:runner :corp]]
      (let [sent (atom [])
            state (-> (mock-client-state :side "corp")
                      (assoc-in [:game-state :winner] winner)
                      (assoc-in [:game-state :reason] "Agenda"))
            {:keys [verdict out]} (concede-with state (mock-websocket-send! sent))]
        (is (empty? @sent)
            (str "a decided game must not be conceded into (winner " winner "), sent: " @sent))
        (is (= :already-decided (:reason verdict))
            (str "verdict must be :already-decided for winner " winner ", got: " verdict))
        (is (not= :success (:status verdict))
            (str "must not report success, got: " verdict))
        (is (not (str/includes? out "concede was sent"))
            (str "must not claim a send, got: " out))))))

(deftest test-concede-with-an-unresolved-side-claims-nothing-it-cannot-know
  ;; Advisor pass, after round 4. reconnect-game! can leave :side as "Any Side",
  ;; and a FULL RESYNC PRESERVES IT — so the draft's "'status' after a resync
  ;; can [tell whose forfeit]" was a promise nothing this seat runs can keep.
  ;; The same branch also described an Agenda win as a forfeit it could not
  ;; attribute, when an Agenda win is nobody's forfeit.
  (testing "a Concede it cannot attribute says exactly that, and promises no resync"
    (let [{:keys [verdict out]}
          (concede-with (assoc (in-game :side "corp") :side "Any Side")
                        (fn [_ _]
                          (swap! state/client-state assoc-in [:game-state :winner] :runner)
                          (swap! state/client-state assoc-in [:game-state :reason] "Concede")
                          :confirmed))]
      (is (= :decided-otherwise (:reason verdict))
          (str "an unattributable outcome is not a confirmed forfeit, got: " verdict))
      (is (str/includes? out "cannot tell whose")
          (str "it must say the attribution is what is missing, got: " out))
      (is (not (re-find #"(?i)resync" out))
          (str "and must not promise a resync: a full resync preserves the unresolved side. Got: " out))))
  (testing "and an outcome that is NO ONE's concede is not described as a forfeit"
    (let [{:keys [out]}
          (concede-with (assoc (in-game :side "corp") :side "Any Side")
                        (fn [_ _]
                          (swap! state/client-state assoc-in [:game-state :winner] :runner)
                          (swap! state/client-state assoc-in [:game-state :reason] "Agenda")
                          :confirmed))]
      (is (str/includes? out "not a concede by either side")
          (str "an Agenda win is nobody's forfeit and must be named as such, got: " out))
      (is (not (str/includes? out "cannot tell whose"))
          (str "there is nothing to attribute, so that is not the sentence, got: " out)))))

(deftest test-concede-renders-an-outcome-with-no-winner
  (testing "#346 r4/F6: an IN-FLIGHT tie must not crash on (name nil)"
    ;; The already-decided refusal has a tie case and a test; the SUCCESS branch
    ;; renders a winner too, and a tie arriving while the concede is in flight
    ;; reaches that branch with :winner nil. A seat showed that restoring
    ;; (name winner) there left every existing test green — the refusal's tie
    ;; fixture never reaches this code path.
    (let [{:keys [verdict out]}
          (concede-with (in-game :side "corp")
                        (fn [_ _]
                          ;; a tie landing after the send: :reason, no :winner
                          (swap! state/client-state assoc-in [:game-state :reason] "Tie")
                          :confirmed))]
      (is (str/includes? out "a tie")
          (str "a winnerless outcome must render as a tie, not crash, got: " out))
      (is (str/includes? out "reason: Tie")
          (str "and carry the engine's reason, got: " out))
      (is (= :decided-otherwise (:reason verdict))
          (str "a tie is not this seat's forfeit, got: " verdict)))))

(deftest test-concede-confirmation-needs-the-board-to-identify-itself
  (testing "#346 r4/F5: a board with NO :gameid cannot confirm a concede"
    ;; A seat drove a partial board, with no :gameid and a Runner win by
    ;; Concede, confirming a concede sent for a DIFFERENT game — and showed that
    ;; deleting the poll's identity test altogether left the suite green. The
    ;; first draft was lenient here on a symmetry argument with the pre-send
    ;; refusal; refusing and confirming are not the same claim, and each needs
    ;; evidence for what it asserts.
    (let [{:keys [verdict out]}
          (concede-with (in-game :side "corp")
                        (fn [_ _]
                          (reset! state/client-state
                                  {:connected true :side "corp"
                                   :gameid (java.util.UUID/fromString wire-gameid)
                                   ;; a partial board: no :gameid at all
                                   :game-state {:winner :runner :reason "Concede"}})
                          :confirmed))]
      (is (not= :success (:status verdict))
          (str "an unidentified board must not confirm a forfeit, got: " verdict))
      (is (= :unconfirmed (:reason verdict))
          (str "with no identifying evidence the honest verdict is :unconfirmed, got: " verdict))
      (is (not (str/includes? out "Game over"))
          (str "and nothing may claim the game ended, got: " out)))))

(deftest test-concede-reports-a-refused-socket-as-not-sent
  (testing "#346 r1/F1: send-message! answering `false` means NOTHING went out"
    ;; ws/send-message! documents three answers for a :game/action: :confirmed,
    ;; :unconfirmed, and false when the socket would not take it. The first draft
    ;; discarded the value, waited, and reported 'sent, but not confirmed' — a
    ;; false claim about this seat's own action, and it points at the wrong
    ;; recovery (re-check the game, rather than reconnect).
    (let [{:keys [verdict out]} (concede-with (in-game :side "corp")
                                              (fn [_ _] false))]
      (is (= :not-sent (:reason verdict)) (str "verdict must be :not-sent, got: " verdict))
      (is (not= :success (:status verdict)) (str "must not report success, got: " verdict))
      (is (str/includes? out "NOT sent")
          (str "the seat must be told it was not sent, got: " out))
      (is (not (re-find #"(?i)sent, but" out))
          (str "must not describe a refused send as a send, got: " out))
      (is (not (str/includes? out "Game over"))
          (str "must not claim the game ended, got: " out)))))

(deftest test-concede-confirms-against-the-engine
  (testing "#346: a concede the engine confirms reports the engine's own outcome"
    ;; The board carries its :gameid as the wire does — a STRING, against the
    ;; client's UUID — so the confirmation's identity test is actually exercised
    ;; here rather than skipped by an absent key.
    (let [sent (atom [])
          {:keys [verdict out]}
          (concede-with (in-game :side "corp")
                        (fn [event-type data]
                          (swap! sent conj {:type event-type :data data})
                          ;; the engine's `win` sets :winner (game/core/winning.clj)
                          (swap! state/client-state assoc-in [:game-state :winner] :runner)
                          (swap! state/client-state assoc-in [:game-state :reason] "Concede")
                          :confirmed))]
      (is (= 1 (count @sent)) (str "exactly one concede must be sent, sent: " @sent))
      (is (= "concede" (get-in (first @sent) [:data :command]))
          (str "the wire command must be \"concede\", sent: " @sent))
      (is (= :success (:status verdict))
          (str "a Concede recorded with the OTHER side winning is this seat's forfeit, got: " verdict))
      (is (str/includes? out "runner wins")
          (str "the seat must be told the engine's own outcome, got: " out))
      (is (str/includes? out "Concede")
          (str "and the engine's reason, got: " out))))
  (testing "#346 r1/F8 + r2/F5: an outcome with ANOTHER reason is NOT this seat's forfeit"
    ;; The opponent can win on agenda points inside the same window; the engine's
    ;; `win` then no-ops ours. Round 1's draft printed 'Conceded game — the
    ;; engine awarded the win to runner', asserting a causation it could not
    ;; know. Round 2 showed the sentence was then honest but the VERDICT was not:
    ;; :status :success is what the shell consumes, and #322's rule is that a
    ;; non-zero exit means the action demonstrably did not happen — which is
    ;; exactly what reason "Agenda" says about this concede.
    (let [{:keys [verdict out]}
          (concede-with (in-game :side "corp")
                        (fn [_ _]
                          (swap! state/client-state assoc-in [:game-state :winner] :runner)
                          (swap! state/client-state assoc-in [:game-state :reason] "Agenda")
                          :confirmed))]
      (is (str/includes? out "reason: Agenda")
          (str "the engine's reason must be reported verbatim, got: " out))
      (is (not (re-find #"(?i)conceded game|awarded the win" out))
          (str "must not claim the concede decided a game it did not, got: " out))
      (is (= :decided-otherwise (:reason verdict))
          (str "an outcome that is not this seat's forfeit is not a success, got: " verdict))
      (is (not= :success (:status verdict)) (str "got: " verdict))))
  (testing "#346 r3/F3: reason Concede does not say WHOSE — the opponent's own concede is not mine"
    ;; If the OPPONENT concedes inside the window, the engine records reason
    ;; "Concede" with THIS seat as winner. A reason-only verdict would report
    ;; success and imply this seat forfeited a game it won.
    (let [{:keys [verdict out]}
          (concede-with (in-game :side "corp")
                        (fn [_ _]
                          (swap! state/client-state assoc-in [:game-state :winner] :corp)
                          (swap! state/client-state assoc-in [:game-state :reason] "Concede")
                          :confirmed))]
      (is (= :decided-otherwise (:reason verdict))
          (str "a Concede that made THIS seat the winner is the opponent's, got: " verdict))
      (is (not= :success (:status verdict)) (str "got: " verdict))
      (is (str/includes? out "corp wins")
          (str "the engine's own winner is still reported, got: " out))))
  (testing "#346: a concede the engine never confirms must NOT claim success"
    (let [sent (atom [])
          {:keys [verdict out]} (concede-with (in-game :side "corp")
                                              (mock-websocket-send! sent))]
      (is (= 1 (count @sent)) (str "the concede was still sent, sent: " @sent))
      (is (= :unconfirmed (:reason verdict)) (str "verdict must be :unconfirmed, got: " verdict))
      (is (not= :success (:status verdict))
          (str "an unconfirmed concede is not a success, got: " verdict))
      (is (not (str/includes? out "Game over"))
          (str "must not claim the game ended, got: " out))
      (is (re-find #"(?i)has not seen an outcome" out)
          (str "the seat must be told the engine did not confirm, got: " out)))))
