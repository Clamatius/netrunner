(ns ai-turn-validation-test
  "Characterization tests for turn validation logic in ai_basic_actions.clj

   These tests lock down the behavior of can-start-turn? and related functions
   before any refactoring. The log analysis is complex and appears 3x in the file."
  (:require [clojure.test :refer :all]
            [test-helpers :refer :all]
            [ai-basic-actions :as actions]
            [ai-core :as core]
            [ai-state :as state]
            [ai-websocket-client-v2 :as ws]
            [game.core.process-actions :as process-actions]
            [game.core.say :as say]
            [jinteki.settings :as settings]))

;; ============================================================================
;; Test Helpers - Log Entry Builders
;; ============================================================================

(defn make-log-entry
  "Create a log entry for testing"
  [text]
  {:text text})

(defn make-end-turn-entry
  "Create 'is ending their turn' log entry"
  [username turn]
  (make-log-entry (format "%s is ending their turn %d" username turn)))

(defn make-start-turn-entry
  "Create 'started their turn' log entry"
  [username turn]
  (make-log-entry (format "%s started their turn %d" username turn)))

(defn make-game-state-with-log
  "Create game state with specified log entries and click counts.

   :active-player defaults to (name my-side) — i.e. it's my turn."
  [& {:keys [my-side my-clicks opp-clicks log turn my-username active-player my-prompt]
      :or {my-side :runner my-clicks 0 opp-clicks 0 log [] turn 1 my-username "AI-runner"}}]
  (let [opp-side (if (= my-side :runner) :corp :runner)
        active-player (or active-player (name my-side))]
    {:connected true
     :uid my-username
     :gameid (java.util.UUID/fromString "00000000-0000-0000-0000-000000000001")
     :side (name my-side)
     :game-state {my-side {:click my-clicks
                           :user {:username my-username}
                           :prompt-state my-prompt}
                  opp-side {:click opp-clicks
                            :user {:username (if (= opp-side :corp) "AI-corp" "AI-runner")}}
                  :turn turn
                  :active-player active-player
                  :log log}}))

;; ============================================================================
;; ai_core log analysis helpers tests
;; ============================================================================

(deftest test-core-extract-turn-number-basic
  (testing "extracts turn number from standard format"
    (is (= 5 (core/extract-turn-number "started their turn 5")))
    (is (= 14 (core/extract-turn-number "is ending their turn 14")))))

(deftest test-core-extract-turn-number-nil
  (testing "nil input returns nil"
    (is (nil? (core/extract-turn-number nil)))))

(deftest test-core-extract-turn-number-no-match
  (testing "text without turn number returns nil"
    (is (nil? (core/extract-turn-number "clicked for credit")))
    (is (nil? (core/extract-turn-number "played Sure Gamble")))))

(deftest test-turn-log-author-uses-the-longest-game-username
  (let [usernames ["Clam" "Clam Jones"]]
    (testing "matches the exact system-msg author, including a legal space-prefix name"
      (is (= "Clam" (core/turn-log-author "Clam is ending their turn 1" usernames :end)))
      (is (= "Clam Jones" (core/turn-log-author "Clam Jones is ending their turn 1"
                                                usernames :end)))
      (is (nil? (core/turn-log-author "Runner mentions Clam during a trace" usernames :end)))
      (is (nil? (core/turn-log-author "Runner mentions Clam during a trace" usernames :start))))
    (testing "a boundary is not the other KIND of boundary"
      (is (nil? (core/turn-log-author "Clam is ending their turn 1" usernames :start)))
      (is (nil? (core/turn-log-author "Clam started their turn 1" usernames :end))))
    (testing "an unknown author is no author — the whitelist is what anchors the scan"
      (is (nil? (core/turn-log-author "Stranger is ending their turn 1" usernames :end))))))

(deftest test-start-turn-log-line-allows-rendered-pronouns
  (let [usernames ["Clam" "Clam Jones"]]
    (is (core/start-turn-log-line? "Clam started their turn 1" usernames))
    (is (core/start-turn-log-line? "Clam started his turn 2" usernames))
    (is (core/start-turn-log-line? "Clam Jones started zir turn 3" usernames))
    (is (not (core/start-turn-log-line? "Clam started a run on turn 3" usernames)))))

;; ============================================================================
;; #235: the possessive slot is the engine's pronoun set, not \S+
;; ============================================================================

(deftest test-rendered-possessives-matches-the-engine-authority
  (testing "#235: ai-core's possessive set is a COPY of what select-pronoun renders.
            This is the guard that stops the copy going stale in silence: it re-derives
            the set from the engine over every configured pronoun value plus the unset
            fallback, and fails if the two diverge. select-pronoun is private, which is
            why production code holds a copy rather than calling it.

            Deriving over valid-pronouns is not merely a sample of the input space:
            select-pronoun's `case` ends in a default arm, so a stored value outside
            valid-pronouns — legacy or hand-edited profile data — also renders \"their\",
            which is already in the set. The derived set is complete over ALL inputs."
    (let [select-pronoun @#'say/select-pronoun
          configured (conj (vec settings/valid-pronouns) nil)
          derived (set (map #(select-pronoun {:options {:pronouns %}}) configured))]
      (is (= derived core/rendered-possessives)
          (str "ai-core/rendered-possessives has diverged from game.core.say/select-pronoun. "
               "engine renders " (pr-str (sort derived)) ", client accepts "
               (pr-str (sort core/rendered-possessives))))
      (testing "the slot is one token wide, which is what makes a set of them a regex alternation"
        (is (empty? (filter #(re-find #"\s" %) derived))))
      (testing "the fallback is reachable: an unset pronoun renders too"
        (is (contains? derived (select-pronoun {})))))))

(deftest test-turn-log-author-accepts-every-possessive-the-engine-can-render
  (testing "#227 must not regress: narrowing the slot still attributes a boundary for
            every pronoun a human can configure, on both kinds."
    (let [usernames ["Clam"]]
      (doseq [possessive (sort core/rendered-possessives)]
        (is (= "Clam" (core/turn-log-author
                       (str "Clam is ending " possessive " turn 4 with 5 [Credit] and 3 cards in HQ.")
                       usernames :end))
            (str "end boundary not attributed for possessive " (pr-str possessive)))
        (is (= "Clam" (core/turn-log-author
                       (str "Clam started " possessive " turn 4 with 5 [Credit] and 3 cards in HQ.")
                       usernames :start))
            (str "start boundary not attributed for possessive " (pr-str possessive)))))))

(deftest test-turn-log-author-rejects-a-crafted-username-in-the-possessive-slot
  (testing "#235, executed by the GPT-6-Astra seat on the 2026-09-21 polish panel: a Corp
            registered as 'A is ending x turn 1' (20 chars, the username cap) against a
            Runner named 'A'. During the RUNNER's turn the Corp types /roll 6, and the
            engine emits one line that is a die roll and nothing else.

            With \\S+ in the possessive slot the longer name was rejected (its own suffix
            is not a boundary) and 'A' then matched with \\S+ = 'x', so a die roll the Corp
            authored became the RUNNER's own end-turn boundary — already-ended-this-turn?
            went true and end-turn! refused :already-ended, wedging the Runner's turn.

            The boundary is now merely LOST rather than misattributed, which is the
            outcome the issue chose: no author is named, because none of this is one."
    (let [usernames ["A is ending x turn 1" "A"]
          die-roll "A is ending x turn 1 rolls a 6 sided die and rolls a 4."]
      (is (nil? (core/turn-log-author die-roll usernames :end)))
      (is (nil? (core/turn-log-author die-roll usernames :start)))
      ;; The Runner's own guard (already-ended-this-turn?) is (= "A" author), which the
      ;; two nil assertions above already pin. This scan is the OTHER seat's view:
      ;; excluding its own name, the Corp would count the die roll as the Runner
      ;; ending its turn. (Excluding "A" here, as an earlier draft did, filters the
      ;; stolen boundary out under the old regex too, so it pinned nothing - queue
      ;; review 2026-12-06, F7.)
      (testing "and the Corp's opponent-boundary scan does not see the Runner end its turn"
        (is (empty? (core/find-end-turn-indices [{:text die-roll}] "A is ending x turn 1" usernames)))))))

(deftest test-turn-log-author-rejects-a-non-pronoun-token-in-the-possessive-slot
  (testing "the general property behind #235: the slot is a closed set, so an arbitrary
            token there is not a boundary. 'a' and 'the' are the shapes an ordinary English
            log line would put there; 'hertz' pins that an alternation cannot match a
            PREFIX of a longer word, since ' turn ' has to follow the whole token."
    (let [usernames ["Clam"]]
      (doseq [token ["a" "the" "x" "hertz" "theirs" "HIS"]]
        (is (nil? (core/turn-log-author (str "Clam is ending " token " turn 4") usernames :end))
            (str "non-pronoun token accepted in the possessive slot: " (pr-str token))))
      (testing "the possessive has to sit IMMEDIATELY after the verb, not merely somewhere
                after it. The docstring calls anchoring load-bearing (#231) but nothing
                pinned it: dropping the pattern's ^ left the whole suite green, so a line
                that only CONTAINS the boundary grammar later would have been read as one."
        (is (nil? (core/turn-log-author
                   "Clam is ending the encounter and their turn 3 is nearly over"
                   usernames :end)))
        (is (nil? (core/turn-log-author
                   "Clam started the run before their turn 3 clicks were spent"
                   usernames :start))))
      (testing "the turn NUMBER has to end where the slot does — dropping the trailing
                boundary class also left the suite green."
        (is (nil? (core/turn-log-author "Clam is ending their turn 4x" usernames :end)))
        (is (= "Clam" (core/turn-log-author "Clam is ending their turn 12 with 3 [Credit]"
                                            usernames :end)))))))

(deftest test-find-end-turn-indices-basic
  (testing "finds end turn indices"
    (let [log [(make-log-entry "AI-corp is ending their turn 1")
               (make-log-entry "AI-runner took credit")
               (make-log-entry "AI-runner is ending their turn 1")]]
      (is (= [0 2] (vec (core/find-end-turn-indices log nil ["AI-corp" "AI-runner"])))))))

(deftest test-find-end-turn-indices-exclude-username
  (testing "excludes entries with specified username"
    (let [log [(make-log-entry "AI-corp is ending their turn 1")
               (make-log-entry "AI-runner is ending their turn 1")]]
      (is (= [0] (vec (core/find-end-turn-indices log "AI-runner" ["AI-corp" "AI-runner"]))))
      (is (= [1] (vec (core/find-end-turn-indices log "AI-corp" ["AI-corp" "AI-runner"])))))))

(deftest test-find-end-turn-indices-does-not-confuse-overlapping-usernames
  (testing "opponent end detection is author-exact for prefix and suffix collisions"
    (let [log [(make-end-turn-entry "ai-runner" 1)
               (make-end-turn-entry "runner" 1)
               (make-end-turn-entry "runner-2" 1)]]
      (is (= [0 2] (vec (core/find-end-turn-indices log "runner"
                                                    ["runner" "ai-runner" "runner-2"])))))))

(deftest test-turn-scans-ignore-player-chat
  (testing "fresh-seat MINOR: chat shares the game :log, and the pronoun-tolerant shape matches
            any 'started <word> turn N' — so a human typing about their turn was counted as the
            OPPONENT's boundary line (chat carries no author prefix, so the exclude-username
            test cannot see it). Engine lines are :user \"__system__\"; chat is a user MAP."
    (let [chat-start {:user {:username "Clamatius"} :text "I started my turn 3, finally"}
          chat-end   {:user {:username "Clamatius"} :text "my patience is ending their turn 3"}
          engine-start {:user "__system__" :text "AI-corp started their turn 3"}
          engine-end   {:user "__system__" :text "AI-corp is ending their turn 3"}]
      (testing "a chat line is never a start-turn boundary"
        (is (= [1] (vec (core/find-start-turn-indices [chat-start engine-start]
                                                      :exclude-username "AI-runner"
                                                      :usernames ["AI-runner" "AI-corp"])))))
      (testing "a chat line is never an end-turn boundary"
        (is (= [1] (vec (core/find-end-turn-indices [chat-end engine-end]
                                                    "AI-runner"
                                                    ["AI-runner" "AI-corp"])))))
      (testing "fixtures that omit :user are still engine lines (the ai_runs rule)"
        (is (= [0] (vec (core/find-start-turn-indices [(make-start-turn-entry "AI-corp" 3)]
                                                      :exclude-username "AI-runner"
                                                      :usernames ["AI-corp" "AI-runner"]))))))))

(deftest test-turn-scans-ignore-real-command-echoes
  (let [engine (atom {:corp {:user {:username "AI-corp"}}
                      :runner {:user {:username "AI-runner"}}
                      :log []})
        usernames ["AI-corp" "AI-runner"]]
    (process-actions/command-parser engine :corp
                                    {:user {:username "AI-corp"}
                                     :text "/roll 6 I started my turn 3"})
    (let [echo (get-in @engine [:log 1 :public])]
      (is (= "__system__" (:user echo)))
      (is (= "[!]AI-corp uses a command: /roll 6 I started my turn 3" (:text echo)))
      (is (empty? (core/find-start-turn-indices [echo]
                                                :exclude-username "AI-runner"
                                                :usernames usernames)))
      (with-mock-state
        (assoc-in
          (make-game-state-with-log :my-side :runner
                                    :turn 3 :active-player "corp"
                                    :log [(make-end-turn-entry "AI-corp" 3) echo])
          [:game-state :end-turn] true)
        (is (true? (:can-start (actions/can-start-turn?))))))
    (process-actions/command-parser engine :corp
                                    {:user {:username "AI-corp"}
                                     :text "/roll 6 is ending their turn 3"})
    (let [echo (get-in @engine [:log 3 :public])]
      (is (= "__system__" (:user echo)))
      (is (= "[!]AI-corp uses a command: /roll 6 is ending their turn 3" (:text echo)))
      (is (empty? (core/find-end-turn-indices [echo] "AI-runner" usernames))))
    (process-actions/command-parser engine :runner
                                    {:user {:username "AI-runner"}
                                     :text "/roll 6 is ending their turn 3"})
    (let [opp-start-echo (get-in @engine [:log 1 :public])
          my-end-echo (get-in @engine [:log 5 :public])]
      (with-mock-state
        (make-game-state-with-log :my-side :runner
                                  :turn 3 :active-player "runner"
                                  :log [opp-start-echo my-end-echo])
        (is (false? (#'actions/already-ended-this-turn? @state/client-state)))
        (is (false? (#'actions/opponent-turn-underway? @state/client-state)))
        (with-redefs [core/standard-delay 0]
          (is (= :resend
                 (actions/end-turn-self-heal-decision
                   (actions/recheck-end-turn-state 3)))))))))

(deftest test-turn-scans-reject-an-echo-quoting-a-PERFECT-boundary
  ;; The committed echo payloads (`/roll 6 I started my turn 3`) are rejected by
  ;; the AUTHOR check alone, so they stay green even with the anchor removed —
  ;; they do not pin the repair they were written for (2026-09-21 panel, both
  ;; seats, mutation-executed). An echo quoting a fully rendered boundary does:
  ;; unanchor turn-log-author and it resolves to AI-corp.
  (let [engine (atom {:corp {:user {:username "AI-corp"}}
                      :runner {:user {:username "AI-runner"}}
                      :log []})
        usernames ["AI-corp" "AI-runner"]]
    (process-actions/command-parser
      engine :corp
      {:user {:username "AI-corp"}
       :text "/roll 6 AI-corp started their turn 3 with 5 [Credit] and 5 cards in HQ."})
    (process-actions/command-parser
      engine :corp
      {:user {:username "AI-corp"}
       :text "/roll 6 AI-corp is ending their turn 3 with 5 [Credit] and 5 cards in HQ."})
    (let [start-echo (get-in @engine [:log 1 :public])
          end-echo (get-in @engine [:log 3 :public])]
      (testing "the engine really does put a perfect boundary inside a system line"
        (is (= "__system__" (:user start-echo)))
        (is (clojure.string/includes? (:text start-echo) "AI-corp started their turn 3 with"))
        (is (= "__system__" (:user end-echo)))
        (is (clojure.string/includes? (:text end-echo) "AI-corp is ending their turn 3 with")))
      (testing "no author is resolved from a quoted boundary, either kind"
        (is (nil? (core/turn-log-author (:text start-echo) usernames :start)))
        (is (nil? (core/turn-log-author (:text end-echo) usernames :end))))
      (testing "and no scan counts it"
        (is (empty? (core/find-start-turn-indices [start-echo]
                                                 :exclude-username "AI-runner"
                                                 :usernames usernames)))
        (is (empty? (core/find-end-turn-indices [end-echo] "AI-runner" usernames))))
      (testing "the Runner owed the start is not refused by the Corp's die roll"
        (with-mock-state
          (assoc-in
            (make-game-state-with-log :my-side :runner
                                      :turn 3 :active-player "corp"
                                      :log [(make-end-turn-entry "AI-corp" 3)
                                            start-echo end-echo])
            [:game-state :end-turn] true)
          (let [check (actions/can-start-turn?)]
            (is (true? (:can-start check)))
            (is (= :ready (:reason check)))))))))

(deftest test-a-board-that-cannot-name-the-opponent-says-so
  ;; Both panel seats, executed: every turn scan now needs the opponent's name,
  ;; so a board without it loses their boundaries and answered from the half it
  ;; could still see — our own start line — reporting :turn-already-played for a
  ;; turn we had not played, while my-turn-to-act? said the opposite. The one
  ;; wire window is an opponent who has LEFT (web/lobby.clj dissocs their :user).
  (let [opponent-left (-> (make-game-state-with-log
                            :my-side :runner
                            ;; :end-turn true + the Corp as active player is the
                            ;; Runner being owed the start: the authority agrees.
                            :turn 3 :active-player "corp"
                            :log [(make-start-turn-entry "AI-runner" 2)
                                  (make-end-turn-entry "AI-corp" 3)])
                          (assoc-in [:game-state :end-turn] true)
                          (update-in [:game-state :corp] dissoc :user))]
    (testing "the AUTHORITY still decides when it can: :end-turn + my-turn-to-act?
              affirm the boundary is ours, and a missing name does not unmake it.
              Round 2's CRITICAL: the four loops gate on :can-start alone, and
              start-turn! accepts this exact state, so refusing it wedges them."
      (with-mock-state opponent-left
        (let [check (actions/can-start-turn?)]
          (is (true? (:can-start check)))
          (is (= :ready (:reason check)))
          (is (not= :turn-already-played (:reason check)))
          (is (not= :opponent-identity-unknown (:reason check))))))
    (testing "round 3's CRITICAL: skipping the stale arm must not skip the VETOES
              below it. An opponent who ended with clicks still in hand and then
              left is refused :opponent-has-clicks — what start-turn! answers —
              and not waved through as ready."
      (with-mock-state (assoc-in opponent-left [:game-state :corp :click] 3)
        (let [check (actions/can-start-turn?)]
          (is (false? (:can-start check)))
          (is (= :opponent-has-clicks (:reason check)))
          (is (not= :ready (:reason check))))))
    (testing "round 3's MAJOR: a board missing :active-player TOO is not
              affirmation — the authority's own clause is satisfied by nil, so the
              flag alone must not stand in for ownership"
      (with-mock-state (update-in opponent-left [:game-state] dissoc :active-player)
        (let [check (actions/can-start-turn?)]
          (is (false? (:can-start check)))
          (is (= :opponent-identity-unknown (:reason check))))))
    (testing "with no boundary flag the authority cannot affirm it, so the refusal
              names what is missing instead of claiming we played"
      (let [no-flag (update-in opponent-left [:game-state] dissoc :end-turn)]
        (with-mock-state no-flag
          (let [check (actions/can-start-turn?)]
            (is (false? (:can-start check)))
            (is (= :opponent-identity-unknown (:reason check)))
            (is (not= :turn-already-played (:reason check)))))
        (with-mock-state no-flag
          (let [out (java.io.StringWriter.)
                ok? (binding [*out* out] (actions/ensure-turn-started!))]
            (is (false? ok?))
            (is (re-find #"(?i)does not name your opponent" (str out)) (str out))
            (is (not (re-find #"(?i)already" (str out))) (str out))
            (is (not (re-find #"(?i)Turn not ready" (str out))) (str out))))))
    (testing "and when the authority says the boundary is the OPPONENT's, an
              unnameable opponent is still not permission to start"
      (with-mock-state (assoc-in opponent-left [:game-state :active-player] "runner")
        (let [check (actions/can-start-turn?)]
          (is (false? (:can-start check)))
          (is (not= :ready-authority-confirmed (:reason check))))))
    (testing "the SAME board with the opponent still seated is unaffected"
      (with-mock-state (assoc-in (update-in opponent-left [:game-state :corp]
                                            assoc :user {:username "AI-corp"})
                                 [:game-state :end-turn] true)
        (let [check (actions/can-start-turn?)]
          (is (true? (:can-start check)))
          (is (= :ready (:reason check))))))
    (testing "turn 0 is left to the first-turn arm — no opponent evidence exists yet"
      (with-mock-state (-> (make-game-state-with-log
                             :my-side :corp :my-username "AI-corp"
                             :turn 0 :active-player "corp" :log [])
                           (update-in [:game-state :runner] dissoc :user))
        (let [check (actions/can-start-turn?)]
          (is (true? (:can-start check))
              "refusing the Corp's first turn here would wedge the one turn nobody has acted in")
          (is (= :first-turn (:reason check))))))))

(deftest test-already-played-still-refuses-on-a-board-that-names-both-players
  ;; Round 4 found this by MUTATION: deleting the :turn-already-played arm
  ;; outright left the whole suite green, so the arm round 3 subordinated was
  ;; pinned by nothing and the claim "changes nothing on a board that names both
  ;; players" was true only by reading. Pre-existing gap; this is the fixture.
  ;;
  ;; The #117 orphaned shape on a fully named board: their end, then our start,
  ;; 0 clicks left, :end-turn false. already-played? is the ONLY preflight
  ;; refusal here — the wire's counterpart is its own :no-turn-boundary arm.
  (let [orphaned (-> (make-game-state-with-log
                       :my-side :runner
                       :turn 3 :active-player "runner"
                       :log [(make-end-turn-entry "AI-corp" 2)
                             (make-start-turn-entry "AI-runner" 3)])
                     (assoc-in [:game-state :end-turn] false))]
    (with-mock-state orphaned
      (let [check (actions/can-start-turn?)]
        (is (false? (:can-start check)))
        (is (= :turn-already-played (:reason check))
            "the arm subordinated for the unnameable-opponent window must still
             decide this one, where both players are named")))
    (testing "and it is the log comparison deciding, not the flag: the same board
              with the opponent unnameable is answered by the identity arm"
      (with-mock-state (update-in orphaned [:game-state :corp] dissoc :user)
        (is (= :opponent-identity-unknown (:reason (actions/can-start-turn?))))))))

(deftest test-turn-scans-disambiguate-a-username-containing-the-verb
  (let [usernames ["Clam" "Clam is"]
        log [(make-end-turn-entry "Clam" 1)
             (make-end-turn-entry "Clam is" 1)
             (make-start-turn-entry "Clam" 2)]]
    (is (= "Clam" (core/turn-log-author (:text (first log)) usernames :end)))
    (is (= "Clam is" (core/turn-log-author (:text (second log)) usernames :end)))
    (is (= [0] (vec (core/find-end-turn-indices log "Clam is" usernames))))
    (is (= [2] (vec (core/find-start-turn-indices log
                                                :include-username "Clam"
                                                :usernames usernames))))))

(deftest test-find-start-turn-indices-basic
  (testing "finds start turn indices"
    (let [log [(make-log-entry "AI-corp started their turn 1")
               (make-log-entry "AI-corp took credit")
               (make-log-entry "AI-runner started their turn 1")]]
      (is (= [0 2] (vec (core/find-start-turn-indices log
                                                     :usernames ["AI-corp" "AI-runner"])))))))

(deftest test-find-start-turn-indices-include-username
  (testing "includes only entries with specified username"
    (let [log [(make-log-entry "AI-corp started their turn 1")
               (make-log-entry "AI-runner started their turn 1")]]
      (is (= [0] (vec (core/find-start-turn-indices log :include-username "AI-corp"
                                                        :usernames ["AI-corp" "AI-runner"]))))
      (is (= [1] (vec (core/find-start-turn-indices log :include-username "AI-runner"
                                                        :usernames ["AI-corp" "AI-runner"])))))))

(deftest test-find-start-turn-indices-exclude-username
  (testing "excludes entries with specified username"
    (let [log [(make-log-entry "AI-corp started their turn 1")
               (make-log-entry "AI-runner started their turn 1")]]
      (is (= [1] (vec (core/find-start-turn-indices log :exclude-username "AI-corp"
                                                        :usernames ["AI-corp" "AI-runner"]))))
      (is (= [0] (vec (core/find-start-turn-indices log :exclude-username "AI-runner"
                                                        :usernames ["AI-corp" "AI-runner"])))))))

(deftest test-find-start-turn-indices-does-not-confuse-overlapping-usernames
  (testing "start detection includes and excludes the exact author only"
    (let [log [(make-start-turn-entry "Clamatius" 1)
               (make-start-turn-entry "Clam" 1)
               (make-start-turn-entry "ai-Clam" 1)]]
      (is (= [1] (vec (core/find-start-turn-indices log :include-username "Clam"
                                                        :usernames ["Clam" "Clamatius" "ai-Clam"]))))
      (is (= [0 2] (vec (core/find-start-turn-indices log :exclude-username "Clam"
                                                          :usernames ["Clam" "Clamatius" "ai-Clam"])))))))

(deftest test-find-turn-indices-disambiguates-space-prefix-and-pronouns
  (let [usernames ["Clam" "Clam Jones"]
        log [(make-log-entry "Clam Jones started his turn 1")
             (make-log-entry "Clam is ending their turn 1")
             (make-log-entry "Clam started zir turn 2")
             (make-log-entry "Clam Jones is ending her turn 2")]]
    (is (= [1] (vec (core/find-end-turn-indices log "Clam Jones" usernames))))
    (is (= [0] (vec (core/find-start-turn-indices log :include-username "Clam Jones"
                                                      :usernames usernames))))
    (is (= [2] (vec (core/find-start-turn-indices log :include-username "Clam"
                                                      :usernames usernames))))))

;; ============================================================================
;; extract-turn-from-log tests (private function - legacy, kept for coverage)
;; ============================================================================

(deftest test-extract-turn-basic
  (testing "extracts turn number from standard format"
    (is (= 5 (#'actions/extract-turn-from-log "started their turn 5")))
    (is (= 14 (#'actions/extract-turn-from-log "is ending their turn 14")))))

(deftest test-extract-turn-nil-input
  (testing "nil input returns nil"
    (is (nil? (#'actions/extract-turn-from-log nil)))))

(deftest test-extract-turn-no-match
  (testing "text without turn number returns nil"
    (is (nil? (#'actions/extract-turn-from-log "clicked for credit")))
    (is (nil? (#'actions/extract-turn-from-log "played Sure Gamble")))))

(deftest test-extract-turn-first-match
  (testing "extracts first turn number if multiple exist"
    ;; This shouldn't happen in practice, but tests the regex behavior
    (is (= 1 (#'actions/extract-turn-from-log "turn 1 and turn 2")))))

;; ============================================================================
;; can-start-turn? tests
;; ============================================================================

(deftest test-can-start-already-have-clicks
  (testing "cannot start turn when already have clicks"
    (with-mock-state
      (make-game-state-with-log :my-side :runner :my-clicks 4 :opp-clicks 0)
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :turn-already-started (:reason result)))))))

(deftest test-can-start-opponent-has-clicks
  (testing "cannot start turn when opponent has clicks"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 3
       :log [(make-end-turn-entry "AI-corp" 1)])
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :opponent-has-clicks (:reason result)))))))

(deftest test-can-start-opponent-not-ended
  (testing "cannot start turn when opponent hasn't ended"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 0
       :log [])  ; No end turn in log
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :opponent-not-ended (:reason result)))))))

(deftest test-can-start-first-turn-corp
  (testing "Corp can start first turn (turn 0, no prior activity)"
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 0
       :opp-clicks 0
       :turn 0
       :log []
       :my-username "AI-corp")
      (let [result (actions/can-start-turn?)]
        (is (true? (:can-start result)))
        (is (= :first-turn (:reason result)))))))

(deftest test-can-start-first-turn-runner-blocked
  (testing "Runner cannot start first turn (Corp goes first)"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 0
       :turn 0
       :log []
       :my-username "AI-runner")
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :not-first-player (:reason result)))))))

(deftest test-can-start-ready
  (testing "can start turn when all conditions met"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 0
       :turn 1
       :log [(make-end-turn-entry "AI-corp" 1)]
       :my-username "AI-runner")
      (let [result (actions/can-start-turn?)]
        (is (true? (:can-start result)))
        (is (= :ready (:reason result)))))))

(defn- with-end-turn-flag
  "The engine's :end-turn, which make-game-state-with-log does not model."
  [state flag]
  (assoc-in state [:game-state :end-turn] flag))

(deftest test-can-start-agrees-with-the-authority-when-the-end-line-scrolled-out
  (testing "#226 follow-up (fresh-seat MAJOR): can-start-turn? is the preflight all four
            autonomous loops gate on, and it had NO :end-turn arm — only the 100-entry
            recency test. With the opponent's end line scrolled out, the loop is told
            :opponent-not-ended while wait/status say it is our move, and nothing in the
            loop can change that state: it spins forever."
    (let [;; Corp ended, then 100 chat lines push its end line out of the window.
          ;; Chat is the reachable filler: it lands in the same :log via `say`,
          ;; and a spectator or opponent can emit it while we are owed the start.
          scrolled (into [(make-end-turn-entry "AI-corp" 3)]
                         (for [i (range 100)]
                           {:user "watcher" :text (format "nice run (%d)" i)}))]
      (with-mock-state
        (with-end-turn-flag
          (make-game-state-with-log
           :my-side :runner
           :my-clicks 0
           :opp-clicks 0
           :turn 3
           :active-player "corp"
           :log scrolled
           :my-username "AI-runner")
          true)
        (is (true? (state/my-turn-to-act? @state/client-state "runner"))
            "fixture precondition: the authority says it is the Runner's move")
        (let [result (actions/can-start-turn?)]
          (is (true? (:can-start result))
              (str "the preflight must not contradict the authority: " result))
          (is (not= :opponent-not-ended (:reason result)) (str result)))))))

(deftest test-can-start-refuses-the-finishers-second-consecutive-turn
  (testing "the other direction of the same invariant: my-turn-to-act?'s docstring promises it
            and can-start-turn? agree BY CONSTRUCTION, and start-turn! refuses this state
            :not-your-turn (#220). The preflight already refuses it — by a DIFFERENT arm
            (:turn-already-played, from the log index comparison), which is why the
            subordination below is the only change needed here. Pins the agreement, not the
            arm: the reason keyword is not what the loops read."
    (with-mock-state
      (with-end-turn-flag
        (make-game-state-with-log
         :my-side :runner
         :my-clicks 0
         :opp-clicks 0
         :turn 1
         :active-player "runner"           ; I am the one who just ended
         :log [(make-end-turn-entry "AI-corp" 1)
               (make-start-turn-entry "AI-runner" 1)
               (make-end-turn-entry "AI-runner" 1)]
         :my-username "AI-runner")
        true)
      (is (false? (state/my-turn-to-act? @state/client-state "runner"))
          "fixture precondition: the authority says the boundary is the Corp's")
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result))
            (str "the preflight must not send a loop at a wall start-turn! will refuse: " result))))))

(deftest test-can-start-refuses-the-finisher-when-its-own-history-scrolled-out
  (testing "round-2 fresh seat, MAJOR and MY regression: subordinating the recency arm to
            :end-turn removed the only thing refusing the FINISHER once its own start line has
            also scrolled out. already-played? stops answering, the recency arm is exempted,
            and the preflight says :ready for a seat that start-turn! will refuse
            :not-your-turn — the loop auto-starts, is rejected, and goes round again.

            The round-1 test for this state kept the start line in the window, so
            :turn-already-played masked it. That test is why the arm was not added; this one
            is why it is."
    (let [;; Runner ended turn 3. Then 100 chat lines: both the Corp's end line
          ;; and the Runner's own start line are outside the window.
          scrolled (into [(make-end-turn-entry "AI-corp" 3)
                          (make-start-turn-entry "AI-runner" 3)
                          (make-end-turn-entry "AI-runner" 3)]
                         (for [i (range 100)]
                           {:user {:username "watcher"} :text (format "good game (%d)" i)}))]
      (with-mock-state
        (with-end-turn-flag
          (make-game-state-with-log
           :my-side :runner
           :my-clicks 0
           :opp-clicks 0
           :turn 3
           :active-player "runner"          ; I am the one who just ended
           :log scrolled
           :my-username "AI-runner")
          true)
        (is (false? (state/my-turn-to-act? @state/client-state "runner"))
            "fixture precondition: the authority says the boundary is the Corp's")
        (let [result (actions/can-start-turn?)]
          (is (false? (:can-start result))
              (str "the preflight must not claim :ready for a turn the wire will refuse: " result))
          (is (= :not-your-turn (:reason result)) (str result)))))))

(deftest test-can-start-refuses-a-seatless-client
  (testing "round-3 fresh seat, MAJOR (pre-existing): a nil :side can coexist with a valid
            board — a spectator is exactly that — and every arm of this cond then falls
            through to :ready. start-turn! refuses the same state :no-side, so the preflight
            was sending the loops at a wall: they gate on :can-start alone, auto-start, are
            refused at the wire, and go round again.

            The ownership arm cannot cover this: with no side there is nobody to ask the
            authority ABOUT, which is why it must be refused before it, not disabled."
    (with-mock-state
      (-> (with-end-turn-flag
            (make-game-state-with-log
             :my-side :runner
             :my-clicks 0
             :opp-clicks 0
             :turn 3
             :active-player "runner"
             :log []
             :my-username "AI-runner")
            true)
          (assoc :side nil))
      (is (nil? (state/my-side-kw @state/client-state))
          "fixture precondition: a board, but no seat")
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result))
            (str "a seatless client cannot start anyone's turn: " result))
        (is (= :no-side (:reason result)) (str result))))))

(deftest test-can-start-opponent-restarted
  (testing "cannot start when opponent started new turn after ending"
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 0
       :opp-clicks 0
       :turn 2
       :log [(make-end-turn-entry "AI-runner" 1)      ; idx 0 - Runner ended
             (make-log-entry "AI-corp took credit")   ; idx 1
             (make-end-turn-entry "AI-corp" 1)        ; idx 2 - Corp ended
             (make-start-turn-entry "AI-runner" 2)]   ; idx 3 - Runner started again!
       :my-username "AI-corp")
      (let [result (actions/can-start-turn?)]
        (is (false? (:can-start result)))
        (is (= :opponent-restarted (:reason result)))))))

;; ============================================================================
;; turn-started-since-last-opp-end? tests
;; ============================================================================

(deftest test-turn-started-no-opp-end
  (testing "when no opponent end found, returns true if my start exists"
    ;; This covers turn 1 for Corp (no prior Runner end)
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 3
       :log [(make-start-turn-entry "AI-corp" 1)]
       :my-username "AI-corp")
      (is (true? (actions/turn-started-since-last-opp-end?))))))

(deftest test-turn-started-no-my-start
  (testing "when no my start found, returns false"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :log [(make-end-turn-entry "AI-corp" 1)]
       :my-username "AI-runner")
      (is (false? (actions/turn-started-since-last-opp-end?))))))

(deftest test-turn-started-normal-case
  (testing "normal case: my start is after opponent end"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 4
       :log [(make-end-turn-entry "AI-corp" 1)        ; idx 0
             (make-start-turn-entry "AI-runner" 1)]   ; idx 1 (after)
       :my-username "AI-runner")
      (is (true? (actions/turn-started-since-last-opp-end?))))))

(deftest test-turn-started-start-before-end-same-turn-runner
  (testing "edge case: start logged before end, same turn, runner side"
    ;; This happens with async log ordering
    ;; Runner starting T1 is "since" Corp ending T1
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 4
       :log [(make-start-turn-entry "AI-runner" 1)    ; idx 0 (logged first!)
             (make-end-turn-entry "AI-corp" 1)]       ; idx 1 (logged second)
       :my-username "AI-runner")
      (is (true? (actions/turn-started-since-last-opp-end?))))))

(deftest test-turn-started-start-before-end-same-turn-corp
  (testing "edge case: start logged before end, same turn, corp side"
    ;; Corp starting T1 is NOT "since" Runner ending T1
    ;; (Corp starts T1 before Runner ends T1)
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 3
       :log [(make-start-turn-entry "AI-corp" 1)      ; idx 0 (logged first)
             (make-end-turn-entry "AI-runner" 1)]     ; idx 1 (logged second)
       :my-username "AI-corp")
      (is (false? (actions/turn-started-since-last-opp-end?))))))

(deftest test-turn-started-async-race-later-turn
  (testing "async race: my start is for later turn"
    ;; Start T2 logged before Opp End T1 - I already started
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 4
       :turn 2
       :log [(make-start-turn-entry "AI-runner" 2)    ; idx 0 - later turn
             (make-end-turn-entry "AI-corp" 1)]       ; idx 1 - earlier turn
       :my-username "AI-runner")
      (is (true? (actions/turn-started-since-last-opp-end?))))))

;; ============================================================================
;; Integration: Log patterns that appear 3x in the codebase
;; ============================================================================
;; These tests document the log analysis patterns that will be extracted
;; to helper functions in Phase 2.1

(deftest test-opp-end-detection-excludes-my-username
  (testing "opponent end detection excludes entries with my username"
    ;; The pattern: (not (str/includes? text my-username))
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 0
       :log [(make-end-turn-entry "AI-runner" 1)      ; This is MY end, not opponent
             (make-end-turn-entry "AI-corp" 1)]       ; This is opponent end
       :my-username "AI-runner")
      (let [result (actions/can-start-turn?)]
        ;; Should be able to start because Corp (opponent) ended
        (is (true? (:can-start result)))))))

(deftest test-my-start-detection-includes-my-username
  (testing "my start detection includes entries with my username"
    ;; The pattern: (str/includes? text my-username)
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 4
       :log [(make-end-turn-entry "AI-corp" 1)
             (make-start-turn-entry "AI-runner" 1)    ; This is MY start
             (make-start-turn-entry "AI-corp" 2)]     ; This is NOT my start
       :my-username "AI-runner")
      (is (true? (actions/turn-started-since-last-opp-end?))))))

;; ============================================================================
;; check-auto-end-turn! — guards against ending a turn that's not ours
;; ============================================================================
;; Bug #16: a forced runner prompt during the corp's turn (e.g. Public Trail
;; "Take 1 tag") would land the runner client in (clicks=0, no prompt, not
;; already ended) once resolved, and check-auto-end-turn! would dispatch
;; end-turn — corrupting server-side turn tracking.

(defn- captured-ws-sends
  "Run body with ws/send-message! mocked, return [result sent-vec].
   sent-vec is a vector of {:type ..., :data ...} maps."
  [body-fn]
  (let [sent (atom [])]
    (with-redefs [ws/send-message!
                  (fn [event-type data]
                    (swap! sent conj {:type event-type :data data})
                    nil)
                  core/show-turn-indicator (fn [& _] nil)]
      (let [result (with-out-str (body-fn))]
        [result @sent]))))

(deftest test-auto-end-turn-skipped-when-not-my-turn
  (testing "check-auto-end-turn! does NOT fire end-turn when active-player is opponent
            (regression for issue #16: runner answering forced prompt during corp turn)"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0                      ; ← runner hasn't started turn yet
       :opp-clicks 0
       :turn 12
       :active-player "corp"             ; ← it's the CORP's turn
       ;; Repro: runner's recent log has NO "AI-runner is ending" entry —
       ;; the corp just played Public Trail forcing a runner prompt that was
       ;; resolved, leaving runner client at (clicks=0, no prompt, not ended).
       :log [(make-start-turn-entry "AI-corp" 12)
             (make-log-entry "Clamatius spends [Click] to play Public Trail.")
             (make-log-entry "Clamatius uses Public Trail to give the runner 1 tag.")]
       :my-username "AI-runner")
      (let [[_ sent] (captured-ws-sends #(actions/check-auto-end-turn!))]
        (is (empty? (filter #(= "end-turn" (get-in % [:data :command])) sent))
            "must not dispatch end-turn during opponent's turn")))))

(deftest test-auto-end-turn-fires-when-my-turn
  (testing "check-auto-end-turn! DOES fire end-turn when active-player is me,
            0 clicks, no prompt, and not already ended"
    (with-mock-state
      (make-game-state-with-log
       :my-side :runner
       :my-clicks 0
       :opp-clicks 0
       :turn 12
       :active-player "runner"          ; ← it's MY turn
       :log [(make-end-turn-entry "AI-corp" 12)
             (make-start-turn-entry "AI-runner" 12)
             (make-log-entry "AI-runner spends [Click] to draw a card.")]
       :my-username "AI-runner")
      (let [[_ sent] (captured-ws-sends #(actions/check-auto-end-turn!))]
        (is (seq (filter #(= "end-turn" (get-in % [:data :command])) sent))
            "must dispatch end-turn when conditions are met and it's our turn")))))

;; ============================================================================
;; Bug #2: end-turn! must refuse if turn is already ended
;; ============================================================================
;; Surfaced in Run #4. After auto-end-turn! fired ("ai-corp is ending their
;; turn 6"), I called explicit `end-turn` to "unstick" what looked like a
;; deadlock. The second `is ending their turn 6` log line corrupted engine
;; state. check-auto-end-turn! has an already-ended? guard; end-turn! must too.

(deftest test-end-turn-refuses-if-already-ended
  (testing "end-turn! refuses to send a duplicate end-turn message when log
            shows we already ended this turn (Bug #2)"
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 0
       :opp-clicks 0
       :turn 6
       :active-player "corp"
       :log [(make-log-entry "AI-corp pays 6 [Credits] to rez Brân 1.0.")
             (make-log-entry "AI-corp spends [Click] to gain 1 [Credits].")
             (make-end-turn-entry "AI-corp" 6)]   ; ← already ended
       :my-username "AI-corp")
      (let [[_ sent] (captured-ws-sends #(actions/end-turn!))]
        (is (empty? (filter #(= "end-turn" (get-in % [:data :command])) sent))
            "must not dispatch a second end-turn when turn already ended")))))

(deftest test-end-turn-fires-when-not-already-ended
  (testing "end-turn! DOES send end-turn when log shows no prior end this turn"
    (with-mock-state
      (make-game-state-with-log
       :my-side :corp
       :my-clicks 0
       :opp-clicks 0
       :turn 6
       :active-player "corp"
       :log [(make-start-turn-entry "AI-corp" 6)
             (make-log-entry "AI-corp pays 6 [Credits] to rez Brân 1.0.")
             (make-log-entry "AI-corp spends [Click] to gain 1 [Credits].")]
       :my-username "AI-corp")
      (let [[_ sent] (captured-ws-sends #(actions/end-turn!))]
        (is (seq (filter #(= "end-turn" (get-in % [:data :command])) sent))
            "must dispatch end-turn when not already ended")))))

;; ============================================================================
;; #321 — every refusal names its state and its recovery
;; ============================================================================

;; `ensure-turn-started!` used to name only some of the reasons `can-start-turn?`
;; can refuse with. The rest printed a bare "Cannot perform action: Turn not
;; ready" — no reason, no recovery — and one of them, :my-mulligan, is the state
;; EVERY reset.sh leaves the seat in. No count here on purpose: four drafts
;; across this file and ai_basic_actions.clj carried four different ones, each
;; stale the moment an arm moved, and the last was still wrong after a round
;; spent fixing counts. `reachable-refusals` below is the enumeration; prose
;; does not get to restate it. Measured on a live game:
;; `can-start-turn?` answered {:can-start false :reason :my-mulligan} and both
;; `take-credit` and `draw` printed only the generic line (#321).
;;
;; The reason the gap survived is the default arm: it was handed a reason keyword
;; and discarded it, so an unnamed state was indistinguishable from an unknown
;; one. `the-default-arm-names-the-reason-it-was-given` is the guard against the
;; next reason repeating this, and it is deliberately NOT a list of today's
;; reasons — a pinned list would go stale the way the `case` did.

(def ^:private reachable-refusals
  "Every reason `ensure-turn-started!` can reach its refusal branch with.

   It reaches that branch only when `my-clicks` is 0 and :can-start is false, so
   this is every :can-start false reason — all twelve. An earlier draft excluded
   :turn-already-started on the grounds that it requires clicks > 0 while the
   first `cond` arm returns true for clicks > 0. That is true of ONE snapshot,
   and there are two: `ensure-turn-started!` derefs the state atom for its own
   click count, then `can-start-turn?` derefs it again, so a start landing
   between the reads gives 0 and then :turn-already-started. The exclusion was
   wrong (review finding).

   HAND-MAINTAINED, and it cannot see a reason added to `can-start-turn?` later.
   Said plainly because an earlier draft claimed the list was re-derived from
   source; it is not. What covers an unlisted reason is
   `turn-refusal-message`'s default, which names the keyword it was handed — see
   `the-default-arm-names-the-reason-it-was-given`. A structural guard (assert
   every `:reason` literal inside `can-start-turn?` appears here) would close the
   gap properly and is deliberately not built in this round."
  [:no-game-state :no-side :turn-already-played :opponent-mulligan :my-mulligan
   :opponent-restarted :not-first-player :opponent-has-clicks :not-your-turn
   :opponent-not-ended :opponent-identity-unknown :turn-already-started])

(def ^:private expected-refusal-messages
  "Each arm's message, WHOLE, so a change to one is a visible edit here.

   This replaces three generations of heuristic guard, all of which a review seat
   defeated or showed to be false-positive machines:

   - a shape check (a header plus an indented line): satisfied by every arm
     returning the same text, and by two arms' texts swapped
   - a per-reason signature regex: matched headline phrases only, so restoring
     round 1's wrong ADVICE under a corrected header passed, and the mutation
     result that appeared to guard it was an accident of the header being
     reworded in the same edit
   - banned wordings plus a detector reading `dev/send_command`'s Usage lines:
     false-red on correct English in both directions. The Usage-derived command
     set contains ordinary words — run, play, score, change, trash, advance,
     choose, chat — so 'then play your turn' failed; a correct prohibition
     ('do not use start-turn') tripped the ban on advising it; `resync` used as a
     NOUN tripped it too; and an incomplete quoted form passed. Nine mutants
     survived.

   Whole-string equality kills all nine with no heuristic at all, which is what
   the seat that broke the heuristics recommended. The cost is that improving any
   wording requires editing this map. That is the intended cost: these strings
   are seat-facing claims about engine state, and two of the three MAJORs in this
   change were a string asserting something nobody had checked. Making the claim
   expensive to change is the point."
  {:opponent-has-clicks
   "❌ Cannot perform action: Opponent still has clicks remaining\n   Wait for their turn to end first"

   :opponent-not-ended
   "❌ Cannot perform action: Opponent hasn't ended their turn yet\n   Wait for opponent to complete their turn"

   :not-first-player
   "❌ Cannot perform action: Corp goes first\n   Wait for Corp to start and complete their turn"

   :opponent-mulligan
   "❌ Cannot perform action: Opponent hasn't finished their opening mulligan\n   Wait until they keep/mulligan, then start your turn"

   :opponent-identity-unknown
   "❌ Cannot perform action: The board does not name your opponent\n   Their turn boundaries are invisible until it does — they may have left the game\n   Use 'peer-status' to check, then 'status'"

   :my-mulligan
   "❌ Cannot perform action: You have not answered your own opening mulligan\n   Use 'keep-hand' (or 'mulligan') first, then start your turn\n   The engine will NOT refuse a start here — it grants the clicks and takes the mandatory draw with the decision still live"

   :turn-already-played
   "❌ Cannot perform action: This turn has already been played\n   Use 'status' to see what it still owes — a prompt on you, your own end-turn, or the opponent's move"

   :opponent-restarted
   "❌ Cannot perform action: The opponent started another turn after ending the previous one\n   Your start window has passed — use 'wait' until they end again"

   :not-your-turn
   "❌ Cannot perform action: It is not your turn\n   Use 'wait' until the opponent ends their turn"

   :no-game-state
   "❌ Cannot perform action: This client has no game state\n   Start with 'status'"

   :no-side
   "❌ Cannot perform action: This client holds no seat in the game\n   Without a side there is nothing to act as — use 'status' to check, then rejoin as a player"

   :turn-already-started
   "❌ Cannot perform action: Your turn had not started when this was checked, and had by the time it was re-checked\n   Retry the action in a moment — do NOT re-send start-turn, the turn is starting"})

(deftest every-reachable-refusal-names-its-state
  (testing "no reachable reason falls through to the bare generic line"
    (doseq [reason reachable-refusals]
      (let [msg (actions/turn-refusal-message reason)]
        (is (not (re-find #"(?i)Turn not ready" msg))
            (str reason " still prints the bare generic: " (pr-str msg)))
        (is (re-find #"(?i)cannot perform action" msg)
            (str reason " dropped the refusal header: " (pr-str msg)))
        ;; A reason that names a state but no step is the half-fix: the seat
        ;; still has to guess. Every arm carries an indented second line.
        (is (re-find #"\n\s{2,}\S" msg)
            (str reason " names a state but no recovery step: " (pr-str msg)))))))

(deftest each-refusal-says-exactly-what-it-is-pinned-to-say
  (testing "every reachable reason is pinned"
    (is (= (set reachable-refusals) (set (keys expected-refusal-messages)))
        "the pinned messages and the reachable list have drifted apart"))
  (testing "and says exactly that"
    (doseq [reason reachable-refusals]
      (is (= (get expected-refusal-messages reason)
             (actions/turn-refusal-message reason))
          (str reason "'s message changed; if that is intended, edit "
               "expected-refusal-messages and re-check the claim it makes"))))
  (testing "no two reasons share a message"
    (let [msgs (map actions/turn-refusal-message reachable-refusals)]
      (is (= (count reachable-refusals) (count (set msgs)))
          "two reasons share a message, so one of them is unidentifiable"))))

(deftest the-mulligan-refusal-names-keep-hand
  (testing ":my-mulligan says which decision is owed and the word that clears it"
    (let [msg (actions/turn-refusal-message :my-mulligan)]
      (is (re-find #"(?i)mulligan" msg) msg)
      (is (re-find #"keep-hand" msg)
            (str "the recovery is one word and the message must carry it: " msg))
      ;; It must not read as the OPPONENT's mulligan — that arm already existed,
      ;; and #320/forum [384] misattributed this state to it.
      (is (not (re-find #"(?i)opponent" msg)) msg))))

(deftest the-default-arm-names-the-reason-it-was-given
  (testing "an unrecognised reason degrades to diagnosable, not invisible"
    (let [msg (actions/turn-refusal-message :a-reason-added-after-this-test)]
      (is (re-find #"a-reason-added-after-this-test" msg)
          (str "the default arm discarded the only information it had: " msg)))
    ;; nil is the shape a caller gets from a map with no :reason at all.
    (is (string? (actions/turn-refusal-message nil))
        "a missing reason must still produce a message, not an NPE")))

(deftest ensure-turn-started-prints-the-mulligan-refusal-on-a-real-board
  (testing "the whole path, not just the message function (#321)"
    (let [board (-> (make-game-state-with-log :my-side :corp :my-clicks 0 :turn 0)
                    (assoc-in [:game-state :corp :keep] false)
                    (assoc-in [:game-state :runner :keep] true))]
      (with-mock-state board
        (is (= :my-mulligan (:reason (actions/can-start-turn?)))
            "fixture no longer produces the state under test")
        (let [out (java.io.StringWriter.)
              ok? (binding [*out* out] (actions/ensure-turn-started!))]
          (is (false? ok?))
          (is (re-find #"keep-hand" (str out)) (str out))
          (is (not (re-find #"(?i)Turn not ready" (str out))) (str out)))))))

;; ============================================================================
;; Test Suite Main
;; ============================================================================

(defn -main []
  (let [results (run-tests 'ai-turn-validation-test)]
    (println "\n========================================")
    (println "Turn Validation Test Summary")
    (println "========================================")
    (println "Tests run:" (:test results))
    (println "Assertions:" (:pass results))
    (println "Failures:" (:fail results))
    (println "Errors:" (:error results))
    (println "========================================\n")
    (when (or (pos? (:fail results)) (pos? (:error results)))
      (System/exit 1))))

(comment
  ;; Run all tests
  (run-tests 'ai-turn-validation-test)

  ;; Run specific test
  (test-can-start-ready)
  )
