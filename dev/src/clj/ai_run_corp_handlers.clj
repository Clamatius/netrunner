(ns ai-run-corp-handlers
  "Corp-side run handlers - rez decisions, firing subroutines, priority passing.

   Extracted from ai-runs to reduce file size. These handlers are called from
   the handler chain in continue-run!.

   Handler contract:
   - Receives context map with :state, :side, :gameid, :run-phase, :my-prompt, :strategy, etc.
   - Returns nil to fall through to next handler
   - Returns result map {:status ... :action ...} to stop handler chain"
  (:require [ai-websocket-client-v2 :as ws]
            [ai-core :as core]
            [ai-state :as state]
            [ai-run-corp-decisions :as decisions]
            ;; The one gate every automated `continue` goes through (pass-priority!).
            [ai-run-pass :as pass]))

;; ============================================================================
;; Shared Helpers
;; ============================================================================

;; Use core/current-run-ice for ICE lookup (single source of truth)

(defn normalize-side
  "Normalize a side value to string. Handles keywords, strings, booleans, and nil."
  [side-value]
  (cond
    (nil? side-value) nil
    (false? side-value) nil
    (keyword? side-value) (name side-value)
    (string? side-value) side-value
    :else (str side-value)))

(defn- decline-result
  "A rez-decline's result: pass-priority!'s, tagged with what was declined —
   EXCEPT a terminal own-prompt surface, which goes back unchanged so its
   :action :awaiting-own-prompt is not overwritten by a decline that never
   happened. The suppressions (#75 / #98) keep the tag, as they did before the
   gate."
  [r tag]
  (if (= :decision-required (:status r)) r (merge r tag)))

;; Track last waiting status to suppress repeated output (Corp-side)
(defonce last-waiting-status (atom nil))

;; {:key [encounter-key ice-cid] :at ms} of the encounter whose closing pass THIS
;; seat has already SENT (#150 guest finding): the engine acks a `continue`
;; through a WebSocket diff, and until it lands [:encounters :no-action] still
;; reads as un-passed, so an ack-based guard alone re-sends (and re-prints)
;; every loop tick in that window — the short burst variant, which can trip the
;; stuck detector. Corp twin of runner-handlers/passed-ice-encounter.
;;
;; TIME-BOUNDED (second guest pass): the latch exists only to cover the ack
;; window, so it is honoured for encounter-pass-latch-ms and then ignored. That
;; turns every stale-latch failure mode — a send the socket dropped, a missed
;; run-boundary reset, a later run meeting the same ICE at the same position —
;; into a bounded idle instead of a stall; after it lapses the worst case is
;; the pre-existing one (a duplicate continue the engine treats as a no-op).
;; Still reset per run (start + end) as belt to the braces.
(defonce passed-encounter-key (atom nil))

(def encounter-pass-latch-ms
  "How long a sent-but-unacked encounter pass suppresses a re-send. Longer than
   the loop's stuck window (5 ticks of quick-delay + 100ms), far shorter than
   the 300s wait it protects."
  15000)

(defn- passed-encounter-recently?
  [pass-key]
  (let [{:keys [key at]} @passed-encounter-key]
    (boolean (and (= key pass-key) at
                  (< (- (System/currentTimeMillis) at) encounter-pass-latch-ms)))))

(defn- latch-encounter-pass!
  "Record that the closing pass for `pass-key` went out — only on a send that
   actually left the socket."
  [pass-key sent?]
  (when sent?
    (reset! passed-encounter-key {:key pass-key :at (System/currentTimeMillis)})))

(defn reset-state!
  "Reset the Corp handler per-run atoms (run start / run end)."
  []
  (reset! last-waiting-status nil)
  (reset! passed-encounter-key nil))

;; ============================================================================
;; Corp Rez Handlers
;; ============================================================================

(defn- with-hosted
  "`cards` plus every Corp card hosted on them, recursively. The engine's
   all-installed-corp walks :hosted the same way (game.core.board), and Awakening
   Center hosts ICE, so a hosted copy is an installed copy (#151 item 14 panel).
   Runner cards hosted on Corp cards (Botulus, Trypano) are not Corp installs."
  [cards]
  (mapcat (fn [c]
            (when-not (= "Runner" (:side c))
              (cons c (with-hosted (:hosted c)))))
          cards))

(defn- installed-corp-cards
  "Every installed Corp card this seat can see: all servers' ICE and content, and
   the Corp cards hosted on them."
  [state]
  (let [servers (vals (get-in state [:game-state :corp :servers]))]
    (with-hosted (concat (mapcat :ices servers) (mapcat :content servers)))))

(defn- run-server-key
  "The attacked server's key in :servers (:hq, :rd, :remote1), or nil with no run.
   Same derivation as core/current-run-ice."
  [state]
  (when-let [server (get-in state [:game-state :run :server])]
    (keyword (last server))))

(defn- server-label [k]
  (case k
    :hq "HQ"
    :rd "R&D"
    :archives "Archives"
    (let [n (name k)]
      (if (clojure.string/starts-with? n "remote") (str "Server " (subs n 6)) n))))

(defn- installed-copies
  "Installed Corp cards titled `title` (case/diacritic-blind) within `scope`, as
   [{:server k :card c}]. Rezzed or not: a copy rezzed by Send a Message must not
   quietly turn an ambiguous name into an unambiguous one (#151 item 14).

   :all-servers — a persistent monitor re-applies its flags on every run of the
   turn, so every server's copies can be approached under the same commitment.
   :this-run    — a commitment made during a run: only the attacked server."
  [state title scope]
  (let [servers (get-in state [:game-state :corp :servers])
        keys-in-scope (if (= :all-servers scope) (keys servers) (keep identity [(run-server-key state)]))]
    (for [k keys-in-scope
          c (with-hosted (concat (get-in servers [k :ices]) (get-in servers [k :content])))
          :when (core/rez-set-names? [title] (:title c))]
      {:server k :card c})))

(defn- rez-commitment-for
  "How a --rez strategy applies to `card`: :commit (named, and either its cid was
   committed at a window or it is the only installed copy in scope), :ambiguous
   (named, but more than one installed copy in scope), or nil (not named).
   A commitment with no :rez-scope was made during a run."
  [strategy card state]
  (when (and card (core/rez-set-names? (:rez strategy) (:title card)))
    (cond
      (contains? (:rez-cids strategy) (:cid card)) :commit
      (<= (count (installed-copies state (:title card) (or (:rez-scope strategy) :this-run))) 1) :commit
      :else :ambiguous)))

(defn upgrade-attempted-cids
  "The upgrade cids already sent a rez this run, as a set. Older strategies stored a
   single cid."
  [strategy]
  (let [v (:upgrade-rez-attempted strategy)]
    (cond (set? v) v (some? v) #{v} :else #{})))

(defn window-rez-commitment
  "The cids a `--rez` given AT a rez window names (#151 item 14). At a window the
   name is not ambiguous: it is the card the window is about — the approached ICE
   at approach-ice, or this server's unrezzed upgrade(s) of that title at the
   pre-approach-server window."
  [rez-names state]
  (let [phase (get-in state [:game-state :run :phase])
        ice (when (= "approach-ice" phase) (core/current-run-ice state))
        content (decisions/attacked-server-content state)
        ;; Two same-title upgrades in one server: the name cannot say which, so neither
        ;; is committed (#151 item 14 panel) — the seat rezzes one by hand.
        one-in-server? (fn [c] (= 1 (count (filter #(core/rez-set-names? [(:title c)] (:title %)) content))))
        upgrades (when (= :server-upgrade (:kind (decisions/corp-run-decision state)))
                   (filter #(and (= "Upgrade" (:type %)) (not (:rezzed %)) (one-in-server? %))
                           content))]
    (into #{}
          (comp (filter #(and (:cid %) (core/rez-set-names? rez-names (:title %))))
                (map :cid))
          (cons ice upgrades))))

(defn report-rez-list!
  "Say, when a --rez set is committed, anything that will stop a name from acting.

   Names reaching here already passed the parse-time check (core/rez-name-verdict),
   and the window matches exact titles only (core/rez-set-names?). What is left to
   say is about THIS board: a name matching no installed Corp card, or matching
   only cards --rez cannot rez during a run — assets, already-rezzed ICE (#202).
   Silent with no board: that is no evidence that a name matches nothing."
  ([rez-names state] (report-rez-list! rez-names state :all-servers))
  ([rez-names state scope]
   (let [cards (installed-corp-cards state)
         ;; An unrezzed ICE (approach-ice) or upgrade (pre-approach-server). A card
         ;; with no :type is not evidence of "cannot": no data, no verdict.
         actionable? (fn [c] (and (not (:rezzed c)) (contains? #{"ICE" "Upgrade" nil} (:type c))))
         describe (fn [c] (str (:title c) " ("
                               (if (:rezzed c) "already rezzed" (clojure.string/lower-case (str (:type c))))
                               ")"))]
     (when (seq cards)
       (doseq [listed (sort rez-names)]
         (let [all-copies (installed-copies state listed :all-servers)
               copies (installed-copies state listed scope)
               in-scope (map :card copies)
               here (run-server-key state)]
           (cond
             (empty? all-copies)
             (println (format "   ⚠️  --rez \"%s\" matches no installed Corp card — it has nothing to rez. Installed: %s"
                              listed (clojure.string/join ", " (distinct (keep :title cards)))))

             ;; #151 item 14 panel: installed, but not on the server this run can reach.
             (and (= :this-run scope) here (empty? copies))
             (println (format "   ⚠️  --rez \"%s\" is installed only on %s, and this run is on %s, so it has nothing to rez here."
                              listed
                              (clojure.string/join ", " (distinct (map #(server-label (:server %)) all-copies)))
                              (server-label here)))

             (and (seq in-scope) (not-any? actionable? in-scope))
             (println (format "   ⚠️  --rez \"%s\" matches only %s — --rez rezzes unrezzed ICE and upgrades during a run, so it will not act."
                              listed (clojure.string/join ", " (map describe in-scope))))

             ;; #151 item 14. Rezzed copies still make the name ambiguous, but a rezzed
             ;; copy has no rez window to ask at (panel round 1b).
             (> (count copies) 1)
             (println (format "   ⚠️  --rez \"%s\" fits %d installed copies (%s) — it will not guess: at each unrezzed copy's window you will be asked whether to rez that one."
                              listed (count copies) (clojure.string/join ", " (map #(server-label (:server %)) copies)))))))))))

(defn handle-corp-rez-strategy
  "Priority 1.5: Corp rez strategy - auto-handle rez decisions based on --no-rez/--rez flags."
  [{:keys [side run-phase my-prompt strategy state gameid]}]
  (when (and (= side "corp")
             (= run-phase "approach-ice")
             my-prompt
             (or (:no-rez strategy) (:rez strategy)))
    (let [current-ice (core/current-run-ice state)
          ice-title (:title current-ice "ICE")
          ice-rezzed? (:rezzed current-ice)
          position (get-in state [:game-state :run :position])
          ;; We mark a rez attempt per-position. If we already attempted to rez
          ;; this ICE and it's STILL unrezzed on a later pass, the rez did not
          ;; take — almost always because the Corp can't afford the effective
          ;; cost (e.g. a Tread Lightly run adds +3 to every ICE's rez cost).
          ;; Without this guard the handler re-sends the rez every iteration and
          ;; the run wedges until the stuck-detector trips.
          rez-already-attempted? (= (:rez-attempted-at strategy) position)
          should-rez? (and (not (:no-rez strategy))
                          (:rez strategy)
                          (= :commit (rez-commitment-for strategy current-ice state))
                          (not ice-rezzed?))]
      (cond
        ;; --no-rez: always decline
        (:no-rez strategy)
        (let [status-key [:corp-no-rez position ice-title]
              already-printed? (= @last-waiting-status status-key)
              r (pass/pass-priority! gameid)]
          ;; Printed only once pass-priority! reports a send: it can refuse.
          (when (and (pass/sent? r) (not already-printed?))
            (reset! last-waiting-status status-key)
            (println (format "   Strategy: declining rez on %s" ice-title)))
          (decline-result r {:action :auto-declined-rez :ice ice-title}))

        ;; Wanted to rez, already tried, ICE still unrezzed → the rez failed.
        ;; Report once and decline so the run proceeds instead of looping.
        (and should-rez? rez-already-attempted?)
        (let [base-cost (get current-ice :cost 0)
              credits (get-in state [:game-state :corp :credit] 0)
              status-key [:corp-rez-failed position ice-title]
              already-printed? (= @last-waiting-status status-key)]
          ;; Printed only once pass-priority! reports a send: it can refuse.
          (let [r (pass/pass-priority! gameid)]
            (when (and (pass/sent? r) (not already-printed?))
              (reset! last-waiting-status status-key)
              (println (format "   ⚠️  Rez of %s did not take — likely can't afford it (base cost %d, Corp has %d, plus any run surcharge such as Tread Lightly's +3). Declining."
                               ice-title base-cost credits)))
            (decline-result r {:action :rez-failed-declined :ice ice-title})))

        ;; --rez <ice-name>: rez if in set
        should-rez?
        (do
          (println (format "   Strategy: --rez, rezzing %s" ice-title))
          (if current-ice
            (let [card-ref (core/create-card-ref current-ice)]
              (ws/send-message! :game/action
                               {:gameid gameid
                                :command "rez"
                                :args {:card card-ref}})
              {:status :action-taken
               :action :auto-rezzed
               :ice ice-title
               ;; Persisted by the wrapper in ai_runs so a failed (unaffordable)
               ;; rez is detected next pass instead of retried forever.
               :rez-attempted-at position})
            (do
              (println (format "   Could not find ICE to rez: %s" ice-title))
              {:status :decision-required
               :prompt my-prompt})))

        ;; --rez set exists and this ICE is rezzed: just continue. Two honest
        ;; wordings — if WE attempted the rez at this position, this pass is the
        ;; confirmation of a FRESH rez, and "already rezzed" reads like the rez
        ;; was redundant or didn't happen (misleading-output class, marquee
        ;; Opus↔Terra game B). Print once per (position, ice): the continue
        ;; doesn't advance state instantly, so an unguarded print fired ×2.
        (and (:rez strategy) ice-rezzed?)
        (let [status-key [:corp-rez-done position ice-title]
              already-printed? (= @last-waiting-status status-key)
              r (pass/pass-priority! gameid)]
          ;; "continuing" only once pass-priority! reports a send.
          (when (and (pass/sent? r) (not already-printed?))
            (reset! last-waiting-status status-key)
            (if (= (:rez-attempted-at strategy) position)
              (println (format "   ✅ Rez confirmed: %s is rezzed — continuing" ice-title))
              (println (format "   ICE %s was already rezzed, continuing" ice-title))))
          r)

        ;; Named, but more than one installed copy in scope (#151 item 14): no
        ;; guess. At this window the answer is unambiguous — `continue --rez` here
        ;; commits THIS copy (ai-runs records it via window-rez-commitment).
        (and (not ice-rezzed?) (= :ambiguous (rez-commitment-for strategy current-ice state)))
        (let [copies (installed-copies state ice-title (or (:rez-scope strategy) :this-run))
              status-key [:corp-rez-ambiguous position ice-title]
              already-printed? (= @last-waiting-status status-key)]
          (when-not already-printed?
            (reset! last-waiting-status status-key)
            (println (format "   Rez decision: %s — your --rez \"%s\" fits %d installed copies (%s), so it will not guess."
                             ice-title ice-title (count copies)
                             (clojure.string/join ", " (map #(server-label (:server %)) copies))))
            (println (format "      continue --rez \"%s\"   - rez THIS one (the ICE being approached)" ice-title))
            (println           "      continue --no-rez       - decline this and the rest of the run"))
          {:status :decision-required
           :wake-reason :rez-ice
           :ice ice-title
           :position position
           :prompt my-prompt
           :message (format "Corp must decide: rez this %s or continue (--rez name fits %d installed copies)"
                            ice-title (count copies))})

        ;; --rez set exists but THIS unrezzed ICE is not in it: pause for a
        ;; decision rather than silently auto-declining. The old behaviour sent
        ;; `continue` and never handed control back, so on a multi-ICE server a
        ;; Corp that committed `--rez "<outer>"` never got to rez/fire its inner
        ;; ICE (marquee g3: inner Tithe never fired in the two runs that lost the
        ;; game). That violates the --persistent contract — "returns to you for a
        ;; real rez/fire decision": a 2nd unrezzed ICE the Corp hasn't spoken to
        ;; IS a real decision. Surface it like the no-strategy approach-ice path
        ;; (handle-corp-rez-decision); the Corp then rezzes it (plain `rez` /
        ;; re-enter `--rez "<this>"`) or declines for the rest of the run
        ;; (`--no-rez`). Print once per (position, ice) to avoid spam on re-entry.
        :else
        (let [status-key [:corp-rez-strategy-decision position ice-title]
              already-printed? (= @last-waiting-status status-key)]
          (when-not already-printed?
            (reset! last-waiting-status status-key)
            (println (format "   Rez decision: %s — approaching an unrezzed ICE not in your --rez list." ice-title))
            (println (format "      continue --rez \"%s\"   - rez it (keeps owning the run)" ice-title))
            (println           "      continue --no-rez       - decline this and the rest of the run"))
          {:status :decision-required
           :wake-reason :rez-ice
           :ice ice-title
           :position position
           :prompt my-prompt
           :message (format "Corp must decide: rez %s or continue" ice-title)})))))

(defn handle-corp-rez-decision
  "Priority 1.7: Corp at approach-ice WITHOUT strategy - pause for human decision."
  [{:keys [side strategy state]}]
  (when (and (= side "corp")
             (not (:no-rez strategy))
             (not (:rez strategy)))
    (let [decision (decisions/corp-run-decision state)]
      (when (= :rez-ice (:kind decision))
        (let [ice-title (get-in decision [:ice :title] "ICE")
              position (get-in decision [:ice :position])
              status-key [:corp-rez-decision position ice-title]
              already-printed? (= @last-waiting-status status-key)]
          (when-not already-printed?
            (reset! last-waiting-status status-key)
            (doseq [line (decisions/present-corp-run-decision decision)]
              (println line))
            (when-let [run-source (get-in state [:game-state :run :source-card :title])]
              (println (format "   Run started by: %s" run-source))))
          {:status :decision-required
           :wake-reason (:wake-reason decision)
           :decision decision
           :message (format "Corp must decide: rez %s or continue" ice-title)
           :ice ice-title
           :position position})))))

;; ============================================================================
;; Corp Fire Handlers
;; ============================================================================

(defn fire-unbroken-strategy-result
  "Pure: given whether the fired subroutine opened a NEW prompt the Corp must
   resolve (computed by the caller via core/new-prompt? to dodge stale
   prompt-state), decide what the autonomous --fire-unbroken strategy auto-fire
   should print and return.

   This is the strategy-path twin of card-actions' fire-subs-report (issue #24).
   The manual fire-subs path already surfaces a sub-opened prompt honestly; the
   pre-committed --fire-unbroken *strategy* used to send the command and return
   :action-taken unconditionally, so when a fired sub opens a prompt (e.g. Brân
   1.0's \"install an ice from HQ/Archives\" sub) the run loop marched on while
   the Corp sat on an unhandled prompt — the same flow-stall class #23 fixed, on
   the un-babysat path.

   Both branches keep :fired-at-encounter so the caller still records it (the ICE
   was fired; re-entry must not re-fire). Only :status differs: :decision-required
   pauses the loop to resolve the opened prompt; :action-taken lets it continue.

   A NEW prompt of type \"waiting\" is the OPPONENT's decision, not ours (#151
   item 3): Karunā's first sub hands the Runner 'trash 2 / jack out?', and our
   side sees a fresh eid'd 'Waiting for Runner to make a decision'. Announcing
   that as 'a prompt the Corp must resolve' with choose-value steering was a
   prompt-ownership lie that could have had the Corp poking at the Runner's
   prompt. It is an opponent wait (the loop idles on it), with the fire
   recorded.

   Returns {:lines [str...] :result <status-map>}."
  [ice-title sub-count enc-key new-prompt]
  (let [base {:action :auto-fired-subs
              :ice ice-title
              :sub-count sub-count
              :fired-at-encounter enc-key}]
    (cond
      (and (some? new-prompt) (state/waiting-prompt-type? (:prompt-type new-prompt)))
      {:lines [(format "⏳ A subroutine on %s handed the RUNNER a decision: %s"
                       ice-title (:msg new-prompt))
               "   Nothing to resolve on your side — waiting for the Runner."]
       :result (assoc base
                      :status :waiting-for-opponent
                      :wake-reason :waiting-for-opponent
                      :prompt new-prompt)}

      (some? new-prompt)
      {:lines [(format "⏸️  A subroutine on %s opened a prompt the Corp must resolve: %s"
                       ice-title (:msg new-prompt))
               ;; #339: named choose-value/choose-card for a prompt whose type
               ;; is unchecked (only the waiting arm above is excluded). No verb
               ;; named now — see the note in handle-paid-ability-window.
               "   Resolve it — run 'prompt' for its choices — then continue the run."]
       :result (assoc base
                      :status :decision-required
                      :wake-reason :sub-opened-prompt
                      :prompt new-prompt)}

      :else
      {:lines []
       :result (assoc base :status :action-taken)})))

(defn- automated-fire!
  "The Corp automation's FIRE of the encountered ICE's unbroken subs, for
   --fire-unbroken and --fire-if-asked. Returns the handler's result.

   Gated like a pass (design r2 I6): if the Corp holds a prompt it owes, the
   engine REFUSES `unbroken-subroutines` (game.core.actions
   play-unbroken-subroutines, \"You cannot fire subroutines while abilities are
   being resolved\"), yet this used to report the fire and return
   :fired-at-encounter, which the caller latches — so the Corp remembered a fire
   that never happened and lost those subs. Now: nothing sent, nothing latched,
   and the same terminal surface pass-priority! returns
   (ai-run-pass/own-prompt-surface).

   A `waiting` prompt (the opponent's checkpoint) is refused by the engine too,
   so it gets a non-terminal :waiting-for-opponent (as pass-priority!'s check 1)
   with a fire-specific :action/:message: no send, no latch.

   The latch also waited on nothing else: a fire the SOCKET refused (send-message!
   false) latched the same way. Now there is no :fired-at-encounter without a
   sent fire, and the refusal is an {:status :error :reason :send-failed} — the
   shape ai-basic-actions reports a refused send in — which is a terminal status
   of the run loop, instead of an :action-taken it re-ticked until it called the
   run :stuck.

   `announce` is printed only once the fire has been sent. On a sent fire, the
   pre-fire prompt is captured so that — if a fired sub OPENS a prompt (issue
   #24) — it surfaces as :decision-required instead of letting the loop march on
   (the same honest reporting the manual fire-subs path got in #23). The caller
   must set-strategy! the :fired-at-encounter the result carries."
  [gameid current-ice ice-title sub-count enc-key announce]
  (cond
    ;; The engine refuses a fire over ANY prompt but nil/:run, the opponent's
    ;; `waiting` checkpoint included — so no send, no latch, no announcement;
    ;; a non-terminal wait, as pass-priority! returns for the same prompt, but
    ;; worded for the FIRE. The message holds in both modes: a --persistent
    ;; loop sleeps and re-ticks on its own; a hand-driven one returns this
    ;; wait, and the seat's next command is that tick.
    (state/waiting-prompt-type? (:prompt-type (state/get-prompt)))
    {:status :waiting-for-opponent
     :action :fire-held-waiting-prompt
     :message (format (str "Fire on %s NOT sent: the Runner owes a decision on its own prompt, "
                           "and the engine refuses a fire until it is answered. Nothing is latched; "
                           "the first run tick after the Runner answers re-checks the fire "
                           "(a --persistent loop takes that tick itself; otherwise re-issue your command).")
                      ice-title)}

    (pass/own-blocking-prompt)
    (pass/own-prompt-surface)

    :else
      (let [card-ref (core/create-card-ref current-ice)
            old-prompt (state/get-prompt)
            sent (boolean (ws/send-message! :game/action
                                            {:gameid gameid
                                             :command "unbroken-subroutines"
                                             :args {:card card-ref}}))]
        (if-not sent
          ;; Reported as every other refused send is (ai-basic-actions): an
          ;; :error the run loop stops on, so the seat is told — not an
          ;; :action-taken it would re-tick to :stuck.
          (do (println (format "❌ ERROR: Failed to send the fire on %s (server unreachable?)" ice-title))
              {:status :error :reason :send-failed :ice ice-title})
          (do
            (println announce)
            (Thread/sleep core/medium-delay)
            (let [cur-prompt (state/get-prompt)
                  ;; eid-aware so a stale leftover prompt isn't mistaken for a
                  ;; sub-opened one (see core/new-prompt? rationale).
                  new-prompt (when (core/new-prompt? old-prompt cur-prompt) cur-prompt)
                  {:keys [lines result]} (fire-unbroken-strategy-result
                                          ice-title sub-count enc-key new-prompt)]
              (doseq [l lines] (println l))
              result))))))

(defn handle-corp-fire-unbroken
  "Priority 1.6: Corp fire-unbroken strategy - auto-fire unbroken subs.

   Waits for the Runner to be DONE with this encounter before firing
   (model-vs-model coordination). Done is either of two things, and for a long
   time this only knew one: the `tank` system message, or the encounter's pass
   ledger naming the Runner — which is all a plain `continue` leaves (#169)."
  [{:keys [side run-phase strategy state gameid]}]
  (when (and (= side "corp")
             ;; at-encounter?, not the phase string: the Corp twin of the Runner's
             ;; tank gap (#160). A forced encounter reads phase "success", so a
             ;; Corp running `monitor-run --persistent --fire-unbroken` never
             ;; recognised the fire decision and both seats waited on each other.
             (core/at-encounter? state run-phase)
             (:fire-unbroken strategy))
    (let [run (get-in state [:game-state :run])
          position (:position run)
          enc-key (core/encounter-key state)
          ;; Keyed on encounter IDENTITY, not :position: a forced encounter
          ;; leaves :position pointing elsewhere, so a position-keyed latch both
          ;; misses re-entries and blocks a genuinely new encounter (#160).
          already-fired-here? (= (:fired-at-encounter strategy) enc-key)
          current-ice (core/encountered-ice state)
          ice-title (:title current-ice "ICE")
          subroutines (:subroutines current-ice)
          ;; A :fired sub is RESOLVED, not fireable — exclude it, matching the
          ;; engine's resolve-unbroken-subs! and the sibling fire handlers. Without
          ;; this, a post-fire re-entry saw the fired sub as still fireable and
          ;; (when the fired-at latch was stale) re-sent the fire command, firing
          ;; the same sub twice. #71 (Diviner: 2 net damage from one subroutine).
          ;; core/fireable-subs: :resolve false subs are not resolvable by a fire
          ;; and counting them deadlocks the encounter (guest panel CRITICAL).
          unbroken-subs (core/fireable-subs current-ice)
          ;; The pass LEDGER authorizes as well as the tank signal does (#169) —
          ;; a plain `continue` emits no signal, so this gate refused to fire at
          ;; a window the Runner had already left and the loop idle-polled for a
          ;; signal that could never arrive. What each authorization COVERS
          ;; differs; see fire-authorization.
          authorization (decisions/fire-authorization state side ice-title)]
      (cond
        already-fired-here? nil
        (nil? current-ice)
        (do (println "   --fire-unbroken: no ICE is being encountered") nil)
        (empty? unbroken-subs) nil
        (not authorization) nil
        :else
        ;; Say which authorization, because "Runner signaled" about a Runner
        ;; who merely passed is a false claim about the other seat — the same
        ;; defect this issue fixes in the guidance text (#169, guest panel).
        (automated-fire! gameid current-ice ice-title (count unbroken-subs) enc-key
                         (format "   Strategy: --fire-unbroken, firing %d sub(s) on %s (%s)"
                                 (count unbroken-subs) ice-title
                                 (if (= :runner-passed authorization)
                                   "Runner passed the encounter"
                                   "Runner signaled")))))))

(defn handle-corp-fire-decision
  "Priority 1.7: Corp at encounter-ice with a fire decision nobody automated -
   pause for the seat to decide.

   Returns :decision-required once the Runner is done with the encounter (a
   `tank` signal OR a pass on the encounter ledger), :waiting-for-runner-signal
   while they are still deciding. Normally skipped for a --fire-unbroken seat,
   which fires at 1.6 instead — but NOT when that handler declined an authorized
   fire, because the alternative there is a silent idle (see the guard)."
  [{:keys [side strategy state]}]
  (when (= side "corp")
    (let [decision (decisions/corp-run-decision state)]
      (when (and (contains? #{:fire-unbroken :waiting-runner-signal} (:kind decision))
                 ;; A --fire-unbroken seat normally never reaches here: handler
                 ;; 1.6 fires and stops the chain. It reaches here only when 1.6
                 ;; DECLINED an authorized fire — a stale :fired-at-encounter
                 ;; latch after a re-encounter of the same card (#163) was the
                 ;; known way until the wire carried an encounter id (#197) —
                 ;; and surfacing that as a decision is better than
                 ;; the silent idle it used to be. While the Runner is merely
                 ;; still deciding, the old silence is kept.
                 (or (not (:fire-unbroken strategy))
                     (= :fire-unbroken (:kind decision))))
        (let [ice-title (get-in decision [:ice :title] "ICE")
              sub-count (get-in decision [:ice :unbroken-count] 0)
              position (get-in decision [:ice :position])
              status-key [:corp-fire-decision position ice-title (:kind decision)]
              already-printed? (= @last-waiting-status status-key)]
          (case (:kind decision)
            :fire-unbroken
            (do
              (when-not already-printed?
                (reset! last-waiting-status status-key)
                (doseq [line (decisions/present-corp-run-decision decision)]
                  (println line)))
              {:status :decision-required
               :wake-reason (:wake-reason decision)
               :decision decision
               :message (format "Corp must decide: fire %d sub(s) on %s or continue" sub-count ice-title)
               :ice ice-title
               :unbroken-count sub-count
               :position position})

            :waiting-runner-signal
            (do
              (when-not already-printed?
                (reset! last-waiting-status status-key)
                (doseq [line (decisions/present-corp-run-decision decision)]
                  (println (str "⏳ " line "..."))))
              {:status :waiting-for-runner-signal
               :wake-reason (:wake-reason decision)
               :decision decision
               :message (format "Waiting for Runner to break or signal on %s" ice-title)
               :ice ice-title
               :unbroken-count sub-count
               :position position})))))))

(defn handle-corp-fire-if-asked
  "Priority 1.65: Corp --fire-if-asked strategy - sleeps through run, wakes only for rez.
   Unlike --fire-unbroken which wakes for each fire decision, this:
   1. Silently waits while Runner breaks (no output)
   2. Auto-fires when the Runner SIGNALS via `tank`
   3. Surfaces a Runner who merely PASSED as a fire-or-pass decision rather than
      firing on it (#169): a pass is not an ask, and the wire cannot say which
      subroutines it covered (#177). It used to idle forever on such a pass
      waiting for a signal that could not come; falling through to
      handle-corp-fire-decision turns that into a wake. `--fire-unbroken` is the
      mode for a seat that wants a pass fired on regardless
   4. Auto-continues through empty windows
   5. ALWAYS wakes for rez decisions (rez is a real choice)"
  [{:keys [side run-phase my-prompt strategy state gameid]}]
  (when (and (= side "corp")
             (:fire-if-asked strategy))
    (let [run (get-in state [:game-state :run])
          position (:position run)
          current-ice (core/encountered-ice state)]
      (cond
        ;; Approach-ice with unrezzed ICE - WAKE UP for rez decision
        ;; Unless --rez or --no-rez strategy already handles it
        (and (= run-phase "approach-ice")
             current-ice
             (not (:rezzed current-ice))
             (not (:no-rez strategy))
             (not (:rez strategy)))
        nil  ; Fall through to rez-decision handler

        ;; Any live encounter — the normal phase OR a forced one (#160)
        (core/at-encounter? state run-phase)
        (let [ice-title (:title current-ice "ICE")
              subroutines (:subroutines current-ice)
              ;; core/fireable-subs — see handle-corp-fire-if-asked.
              unbroken-subs (core/fireable-subs current-ice)
              ;; Same two authorizations as --fire-unbroken above (#169), with
              ;; the same difference in what each one covers.
              authorization (decisions/fire-authorization state side ice-title)
              enc-key (core/encounter-key state)
              already-fired-here? (= (:fired-at-encounter strategy) enc-key)]
          (cond
            ;; Already fired at this position - continue
            already-fired-here?
            nil

            ;; No unbroken subs - silently continue
            (or (nil? current-ice) (empty? unbroken-subs))
            nil

            ;; The Runner PASSED rather than asked. "--fire-if-asked" means what
            ;; it says: a pass is not an ask, and firing on it can resolve a
            ;; subroutine that appeared after the pass, which the wire gives us
            ;; no way to tell apart (#169, three rounds; #177 for the engine-side
            ;; fix). Fall through — handle-corp-fire-decision surfaces it as the
            ;; Corp's own fire-or-pass decision, which is a WAKE, not the
            ;; idle-forever this issue is about. --fire-unbroken is the standing
            ;; commitment for a seat that wants it fired regardless.
            (= :runner-passed authorization)
            nil

            ;; The Runner asked for the subs to fire - auto-fire!
            (= :runner-signaled authorization)
            ;; Same gate and honest-prompt detection as --fire-unbroken.
            (automated-fire! gameid current-ice ice-title (count unbroken-subs) enc-key
                             (format "   --fire-if-asked: Runner signaled, firing %d sub(s) on %s"
                                     (count unbroken-subs) ice-title))

            ;; The Runner is still deciding - silently wait (poll again)
            :else
            {:status :waiting-for-runner-signal
             :wake-reason :waiting-for-opponent
             :message (format "Waiting for Runner to break or signal on %s" ice-title)
             :ice ice-title
             :position position}))

        ;; movement/pos-0 with an unrezzed upgrade in the attacked server's
        ;; root — the Manegarm window (#94). This is the Corp's LAST chance to
        ;; rez an approach-triggered upgrade (#67); sleep mode's own contract
        ;; is "ALWAYS wakes for rez decisions" and this IS one. Fall through so
        ;; handle-corp-server-upgrade-decision (later in the chain) can
        ;; auto-rez (--rez), or surface the decision. Without this guard the
        ;; empty-window branch below auto-continued through the window — even
        ;; past an explicit --rez "Manegarm Skunkworks" commitment (marquee
        ;; 6d8f4cf8, both seats observed the silent skip independently).
        ;; --no-rez keeps sleeping: declining is exactly what the pass does.
        (and (= run-phase "movement")
             (zero? (or position 0))
             (not (:no-rez strategy))
             (some #(and (= "Upgrade" (:type %)) (not (:rezzed %)))
                   (decisions/attacked-server-content state)))
        nil  ; Fall through to server-upgrade-decision handler

        ;; Other phases with an EMPTY RUN paid-ability window - auto-continue.
        ;; BUT NOT during success/access phases where Runner is active and Corp just waits,
        ;; and ONLY for a "run"-type prompt (mirrors can-auto-continue?): a
        ;; 'waiting' prompt also has empty :choices/:selectable, and continuing
        ;; on one re-fires the checkpoint the engine is blocked on — the #75
        ;; Manegarm duplicate-prompt wedge (this branch was the spam source at
        ;; movement/pos-0, five continues → five stacked Runner prompts).
        (and my-prompt
             (= "run" (:prompt-type my-prompt))
             (empty? (:choices my-prompt))
             (empty? (:selectable my-prompt))
             (not (#{"success" "access"} run-phase)))
        ;; Route through pass-priority! so the #75 waiting-prompt chokepoint
        ;; also covers this send (belt to the prompt-type guard above).
        (let [r (pass/pass-priority! gameid)]
          (if (= :action-taken (:status r))
            (assoc r :action :auto-continue-fire-if-asked)
            r))

        ;; Default - don't handle, let other handlers run
        :else nil))))

(defn handle-corp-all-subs-resolved
  "Priority 1.74: Corp at encounter-ice with nothing left to fire — every
   subroutine resolved (broken or fired), or the ICE never had one.

   The zero-subroutine half is #167. This handler and its Runner twin both
   required `(seq subroutines)`, so a Tour Guide with no rezzed assets — which
   really does have none — was a live both-must-pass window that neither seat's
   automation would close. `encounter-ice-active?` carries the weight the guard
   was meant to carry (a resolvable, engine-active ICE), and
   game.ai-zero-sub-encounter-wire-test pins the premise it rests on: on a
   resolved encounter summary an absent :subroutines key means the ICE has none,
   not that the summary is half-read.

   Passes AT MOST ONCE per window: if :no-action already records the Corp's pass,
   fall through instead of re-sending — the condition (all subs resolved) stays
   true after the pass, so without the guard this handler re-continued every loop
   iteration until the stuck-detector tripped (the frames-248-252 burst of #75).

   The pass it must look at is the ENCOUNTER's (#150): an encounter-ice pass is
   recorded on the current encounter ([:encounters :no-action]), not on the run,
   and the engine never resets it when subs fire. Reading only run-level
   :no-action left the guard blind, so every persistent tick re-entered here,
   printed 'All subs resolved on Tithe, Corp continuing', and THEN had the send
   suppressed by the sender's #98 chokepoint (which does read the encounter)
   — hundreds of lines until the 300s timeout, both Fable/Sol rematch games.
   Same predicate as the chokepoint (core/i-already-passed-run-window?), so the
   handler and the sender can no longer disagree; the waiting-prompt half of the
   chokepoint is mirrored too, so nothing is printed that is not going to be sent.
   Falling through lands in handle-corp-waiting-after-subs-fired's deduped
   'Waiting for Runner to continue past <ice>' idle wait."
  [{:keys [side run-phase state gameid my-prompt]}]
  (when (and (= side "corp")
             (core/at-encounter? state run-phase)
             (not (core/i-already-passed-run-window? state side))
             (not (state/waiting-prompt-type? (:prompt-type my-prompt))))
    (let [current-ice (core/encountered-ice state)
          subroutines (:subroutines current-ice)
          ;; core/fireable-subs: a sub the engine will not resolve is not
          ;; something this seat is still owed (guest panel CRITICAL).
          actionable-subs (core/fireable-subs current-ice)
          pass-key [(core/encounter-key state) (:cid current-ice)]]
      ;; No (seq subroutines) — a zero-sub encounter is still a window we owe a
      ;; pass at (#167).
      (when (and (core/encounter-ice-active? state current-ice) (empty? actionable-subs)
                 ;; Pass already SENT for this encounter, ack not yet in the
                 ;; mirror — fall through (idle), don't re-send/re-print.
                 (not (passed-encounter-recently? pass-key)))
        (let [ice-title (:title current-ice "ICE")
              all-broken? (every? :broken subroutines)
              all-fired? (every? :fired subroutines)]
          ;; (every? :broken []) is true, so the old single format would have
          ;; announced "All subs broken" about an ICE that never had one (#167).
          ;; Mixed broken+fired is neither "broken" nor "resolved" — the Runner
          ;; sibling misreported Brân 1.0 that way to a marquee seat (#198);
          ;; name both, with counts.
          ;; Printed only once pass-priority! reports a send: it can refuse
          ;; (our own blocking prompt — the Brân / Ansel install select, A2).
          (let [r (pass/pass-priority! gameid)]
            (when (pass/sent? r)
              (println (cond
                         (empty? subroutines)
                         (format "   %s has no subroutines, Corp continuing" ice-title)
                         all-broken?
                         (format "   All subs broken on %s, Corp continuing" ice-title)
                         all-fired?
                         (format "   All subs resolved on %s, Corp continuing" ice-title)
                         :else
                         (format "   All subs broken or fired on %s (%d broken, %d fired), Corp continuing"
                                 ice-title
                                 (count (filter :broken subroutines))
                                 (count (filter :fired subroutines))))))
            (when (= :action-taken (:status r))
              (latch-encounter-pass! pass-key (:sent r)))
            r))))))

(defn handle-corp-waiting-after-subs-fired
  "Priority 1.75: Corp at encounter-ice after subs have fired.
   If Runner hasn't passed yet, wait. If Runner already passed, continue.

   \"Has the Runner passed?\" is answered from the encounter's LEDGER, not from
   the log (#169). The log read was `#\"(?i)ai-runner has no further action\"` —
   the opponent's username baked into a regex, so it answered NO for a human
   opponent, for a renamed seat, and for anyone but our own bot, and the Corp
   then sat on a closing pass it owed. The ledger says the same thing without
   knowing anyone's name, and it is the key the engine's own
   `continue :encounter-ice` reads."
  [{:keys [side run-phase state gameid]}]
  (when (and (= side "corp")
             (core/at-encounter? state run-phase))
    (let [current-ice (core/encountered-ice state)
          ice-title (:title current-ice "ICE")
          log (get-in state [:game-state :log])
          recent-log (take 10 (reverse log))
          subs-resolved? (some #(re-find (re-pattern (str "(?i)resolves.*subroutines on " ice-title))
                                         (str (:text %)))
                               recent-log)]
      ;; subs-resolved? is a LOG heuristic and the log outlives the encounter:
      ;; a "resolves … subroutines on Tithe" line from encounter ONE is still
      ;; within the ten-entry window when Sisyphus Protocol re-encounters the
      ;; same card, and composing it with encounter TWO's ledger sent a pass that
      ;; left the fresh subroutines unresolved (guest panel MAJOR, #169). The
      ;; serialized subroutines are the authority on whether anything is left to
      ;; fire; the log only ever answered "did something fire recently".
      (when (and current-ice subs-resolved?
                 (empty? (core/fireable-subs-of
                                 (:subroutines current-ice))))
        (let [runner-passed? (core/opponent-passed-encounter? state side)
              position (get-in state [:game-state :run :position])
              pass-key [(core/encounter-key state) (:cid current-ice)]]
          (if (and runner-passed?
                   ;; Same sent-pass latch as handle-corp-all-subs-resolved
                   ;; (second guest pass): in the Runner-first ordering the log
                   ;; still says "has no further action" while our closing pass
                   ;; is in flight, and this branch re-sent off the log every
                   ;; tick — the burst just moved one handler down. While the
                   ;; latch holds, this is an opponent/ack wait, not a send.
                   (not (passed-encounter-recently? pass-key)))
            ;; Printed only once pass-priority! reports a send: it can refuse.
            (let [r (pass/pass-priority! gameid)]
              (when (pass/sent? r)
                (println (format "   Runner passed, Corp continuing past %s" ice-title)))
              (when (= :action-taken (:status r))
                (latch-encounter-pass! pass-key (:sent r)))
              r)
            (let [status-key [:corp-waiting-after-fire position ice-title]
                  already-printed? (= @last-waiting-status status-key)]
              (when-not already-printed?
                (reset! last-waiting-status status-key)
                (println (format "   Waiting for Runner to continue past %s (subs resolved)" ice-title)))
              {:status :waiting-for-opponent
               :wake-reason :waiting-for-opponent
               :message (format "Waiting for Runner to continue past %s" ice-title)
               :phase run-phase})))))))

(defn handle-corp-server-upgrade-decision
  "Wake (or auto-rez) at the pre-approach-server window when an unrezzed upgrade in
   the attacked server may matter.

   This window is movement/position-0 — the Corp's LAST chance to rez an
   APPROACH-triggered upgrade (Manegarm Skunkworks: \"whenever the Runner
   approaches this server\") so that its ability actually fires. The engine
   resolves :approach-server on the way out of this window; by the \"success\"
   phase it is too late (proven in game.ai-upgrade-rez-timing-test), which is why
   ai-run-corp-decisions/current-checkpoint no longer treats success as a rez
   window (issue #67).

   --no-rez (#57): a standing 'decline every rez' commitment — fall through
   (return nil) and let the normal empty-run-window auto-pass advance the run,
   exactly like an approach-ice rez window under --no-rez. Without it we'd
   re-present the same 'Server upgrade decision' every iteration (only a raw pass
   advanced it), a wedge risk for `monitor-run --persistent --no-rez`.

   --rez \"<upgrade>\": honour the whitelist HERE the way handle-corp-rez-strategy
   honours it for ICE at approach-ice — auto-rez the listed upgrade so an
   autonomous Corp that committed `--rez \"Manegarm Skunkworks\"` actually rezzes
   it at the only window where the ability fires. Guarded by cid (position is
   always 0 here, so the ICE handler's position key cannot tell a retry from a
   failed unaffordable rez): once we have attempted this cid and it is still
   unrezzed, decline and pass rather than re-sending the rez forever.

   With no whitelist (or an upgrade not on it), surface the decision so a
   human/policy can rez or pass."
  [{:keys [side state strategy gameid]}]
  (when (and (= side "corp")
             (not (:no-rez strategy)))
    (let [decision (decisions/corp-run-decision state)]
      (when (= :server-upgrade (:kind decision))
        (let [upgrades (filter #(and (= "Upgrade" (:type %)) (not (:rezzed %)))
                               (decisions/attacked-server-content state))
              ;; #151 item 14: consider EVERY unrezzed upgrade here, not only the
              ;; first (a listed second upgrade used to never auto-rez), and never
              ;; guess between installed copies of a name.
              verdict (fn [c] (rez-commitment-for strategy c state))
              tried (upgrade-attempted-cids strategy)
              ;; An untried committed upgrade is rezzed before any failed one is declined
              ;; (#151 item 14 panel: a failed first upgrade used to pass the window over
              ;; the rest). Tried cids are never re-sent.
              to-rez (first (filter #(and (= :commit (verdict %)) (not (contains? tried (:cid %)))) upgrades))
              attempted (first (filter #(and (contains? tried (:cid %)) (= :commit (verdict %))) upgrades))
              ambiguous (first (filter #(= :ambiguous (verdict %)) upgrades))
              upgrade (or to-rez attempted (first upgrades))
              card-title (or (:title upgrade) (get-in decision [:card :title] "upgrade"))
              cid (:cid upgrade)
              ;; Order of business (#151 item 14 panel round 2): rez an untried committed
              ;; upgrade; else, if an upgrade is still AMBIGUOUS, ask (a failed attempt
              ;; must not pass the window over a question the seat has not answered);
              ;; only then decline a failed attempt. A failed rez is never re-sent.
              should-rez? (boolean (or to-rez (and attempted (nil? ambiguous))))
              rez-already-attempted? (boolean (and (nil? to-rez) (nil? ambiguous) attempted))]
          (cond
            ;; --rez listed, already tried this cid, still unrezzed → the rez did
            ;; not take (almost always unaffordable). NEVER re-rez (that is the
            ;; wedge this guard exists to prevent): either pass so the run proceeds,
            ;; or, if it is not yet our priority, hold. This clause MUST precede the
            ;; auto-rez clause so a failed attempt can't fall through to a re-rez.
            (and should-rez? rez-already-attempted?)
            ;; Only pass when the Corp actually holds priority (Runner has passed
            ;; this window). In practice the empty-run-window that reaches this
            ;; handler at movement/pos-0 always implies the Runner has already
            ;; passed (verified live: the Corp gets no run prompt during the
            ;; Runner's active sub-step). But this decline is the one priority-
            ;; ADVANCING action the handler can take, so guard it explicitly:
            ;; without the guard a stale/transient empty-run prompt seen at a fresh
            ;; window (:no-action false/nil) could make the Corp pass on the
            ;; Runner's behalf and skip the Runner's pre-access window. If it is not
            ;; our priority, return nil and let the waiting/priority handlers run.
            (when (= "runner" (normalize-side (get-in state [:game-state :run :no-action])))
              (let [credits (get-in state [:game-state :corp :credit] 0)
                    status-key [:corp-upgrade-rez-failed cid]
                    already-printed? (= @last-waiting-status status-key)
                    r (pass/pass-priority! gameid)]
                ;; Printed only once pass-priority! reports a send: it can refuse.
                (when (and (pass/sent? r) (not already-printed?))
                  (reset! last-waiting-status status-key)
                  (println (format "   ⚠️  Rez of %s did not take — likely can't afford it (Corp has %d). Declining."
                                   card-title credits)))
                (decline-result r {:action :upgrade-rez-failed-declined :card card-title})))

            ;; --rez listed and not yet attempted → rez it now (the only window
            ;; where an approach-triggered ability fires).
            should-rez?
            (do
              (println (format "   Strategy: --rez, rezzing %s (pre-approach-server window)" card-title))
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "rez"
                                 :args {:card (core/create-card-ref upgrade)}})
              {:status :action-taken
               :action :auto-rezzed-upgrade
               :card card-title
               ;; Persisted by the wrapper in ai_runs so a failed (unaffordable)
               ;; rez is detected next pass instead of retried forever.
               :upgrade-rez-attempted cid})

            ;; Named, but more than one installed copy in scope (#151 item 14).
            ambiguous
            (let [title (:title ambiguous)
                  n (count (installed-copies state title (or (:rez-scope strategy) :this-run)))
                  status-key [:corp-upgrade-rez-ambiguous (:cid ambiguous)]
                  already-printed? (= @last-waiting-status status-key)]
              (when-not already-printed?
                (reset! last-waiting-status status-key)
                (println (format "   Server upgrade decision: %s — your --rez \"%s\" fits %d installed copies, so it will not guess."
                                 title title n))
                (if (< 1 (count (filter #(core/rez-set-names? [title] (:title %))
                                        (decisions/attacked-server-content state))))
                  ;; Two or more in THIS server: no name picks one (#151 item 14 panel).
                  (do
                    (println (format "      More than one %s is in this server, so a name cannot pick one. Rez it by hand:" title))
                    (println (format "      rez \"%s\"   - lists the copies with their [N]; then rez \"%s [N]\"" title title))
                    (println           "      continue --no-rez       - decline"))
                  (do
                    (println (format "      continue --rez \"%s\"   - rez the one in this server" title))
                    (println           "      continue --no-rez       - decline"))))
              {:status :decision-required
               :wake-reason (:wake-reason decision)
               :decision decision
               :message (format "Corp must decide: rez %s in this server or continue (--rez name fits %d installed copies)"
                                title n)
               :card title
               :server (:server decision)})

            ;; No whitelist commitment for this upgrade → surface for a decision.
            :else
            (let [status-key [:corp-server-upgrade-decision (:server decision) card-title]
                  already-printed? (= @last-waiting-status status-key)]
              (when-not already-printed?
                (reset! last-waiting-status status-key)
                (doseq [line (decisions/present-corp-run-decision decision)]
                  (println line)))
              {:status :decision-required
               :wake-reason (:wake-reason decision)
               :decision decision
               :message (format "Corp must decide: rez %s before access or continue" card-title)
               :card card-title
               :server (:server decision)})))))))

;; ============================================================================
;; General Priority Passing
;; ============================================================================

(defn handle-paid-ability-window
  "Priority 1.8: the general \"I have passed, the opponent has not\" handler.
   Detects when we've passed priority but opponent hasn't yet.
   Uses run-level `[:run :no-action]` as its source of truth — which is also what
   BOUNDS it to three phases. This line claimed \"ALL phases\" until #303 round 2
   caught it contradicting the measured reach 30 lines below: the engine writes
   that key in `continue :initiation`/`:approach-ice`/`:movement` only, and an
   ENCOUNTER's pass is recorded on the encounter instead ([:encounters :no-action],
   game.core.runs:432), which this handler never reads. So it cannot fire at
   encounter-ice at all.

   Reads `my-prompt` since #303, for ONE reason: to tell the two cases apart.
   The entry condition — we have passed, they have not — is true both when the
   opponent owes the window and when the thing stranding us is a prompt of our
   OWN, and until #303 this handler reported the first for both. That was two
   harms, not one wording slip:

     1. It named the wrong side. The opponent is not holding us up; they are
        waiting on us to answer. The misleading-output class.
     2. :waiting-for-opponent-paid-abilities is not in `terminal-status?`
        (ai-runs), so `auto-continue-loop!` re-read the same state and got the
        same answer to its iteration cap, sending nothing — and `ai-stall` scores
        the status a nudgeable wait, so an autonomous seat chat-nudged the
        OPPONENT (\"your move\") and then bailed the game on them, for a prompt it
        owed itself. This handler sits ABOVE every prompt-answering handler
        (handle-auto-choice, handle-real-decision), so nothing downstream could
        rescue the prompt once this one claimed the tick.

   Measured reach before the fix, over the windows the ENGINE CAN ACTUALLY REACH:
   9 of 12 reported the opponent wait with nothing sent. #301 had guarded one of
   them. The reachable set is {initiation, approach-ice, movement} x both sides x
   rezzed/unrezzed, because run-level `[:run :no-action]` — this handler's whole
   input — is written by exactly three engine arms, `continue :initiation`,
   `:approach-ice` and `:movement` (game.core.runs 177/298/531). `set-phase`
   resets it to false on entering any phase (runs.clj:98), `continue
   :encounter-ice` records its pass on the ENCOUNTER instead
   (`update-current-encounter ... :no-action`, runs.clj:432), and
   \"approach-server\" is a display label, not a wire phase. The three reachable
   windows that were already correct are owned by other handlers: #301's
   self-advance guard (runner/approach-ice/rezzed), #244's rez wait
   (runner/approach-ice/unrezzed) and the Corp's own rez decision
   (corp/approach-ice/unrezzed).

   An earlier draft of this docstring said \"22 of 24\", from a probe that also
   swept encounter-ice, approach-server and success with a run-level pass set.
   Those are states the client cannot be in, and a review seat refuted them at
   the engine line (#303 round 1) — the same class as #301 round 3's K1. The
   guard itself is phase-independent, so nothing about the fix rested on them.

   SCOPE, deliberately: it still CLAIMS the tick in both cases — only the report
   changes. #305 (#303 piece 2) asked for a DECLINE over our own prompt, which
   waited on the senders below having no prompt guard. Those `continue` senders
   now all go through ai-run-pass/pass-priority!, which refuses over our own
   blocking prompt, so #305 closes as \"keeps claiming the tick, nothing left to
   guard\": the claim stays because it is the truthful report, not because a
   sender below would pass over the prompt. (`handle-runner-tactics` still has no
   prompt guard of its own — #297, deferred; the engine refuses its ability.)

   WHICH SHAPES still report an opponent wait, because the guard is narrower than
   \"do we hold anything?\":
     nil       an empty window — the opponent genuinely owes it, and that wait is
               this handler's reason to exist.
     \"run\"     the engine's dummy RUN prompt, which `show-run-prompts` mints for
               BOTH seats on every run; it is what a seat normally HOLDS at these
               windows and its answer is `continue`. `engine-blocking-prompt?`
               admits {nil, :run} exactly so this cannot misfire.
     \"waiting\" the OPPONENT's checkpoint, which that predicate does NOT exclude
               (it is neither nil nor \"run\"). Excluded here explicitly — #301
               round 2's MAJOR, found by both vendors, where a surfacing arm
               inherited the predicate's whole set and claimed the opponent's
               checkpoint as our own decision. For this shape the opponent-wait
               message is TRUE, and non-terminal is correct: keep polling them."
  [{:keys [side run-phase state my-prompt]}]
  (let [run (get-in state [:game-state :run])
        no-action (:no-action run)
        no-action-str (normalize-side no-action)
        opp-side (core/other-side side)
        we-passed? (= no-action-str side)
        opp-passed? (= no-action-str opp-side)]
    (when (and we-passed? (not opp-passed?))
      (if (and (state/engine-blocking-prompt? my-prompt)
               (not (state/waiting-prompt-type? (:prompt-type my-prompt))))
        ;; Our own unanswered prompt. Printed every call rather than once per
        ;; status-key: the suppression below exists for an idle wait a poll loop
        ;; re-reads hundreds of times, and this is a terminal decision that stops
        ;; the loop, so it prints once per stop anyway — and a seat that calls
        ;; `continue` again needs to be told again.
        (do
          (println (format "🛑 We passed the %s window, but we are holding our own prompt"
                           run-phase))
          (when-let [msg (:msg my-prompt)]
            (println (format "   Prompt: %s" msg)))
          ;; #339. This sentence names NO answer verb, and that is the fix rather than a
          ;; weaker version of the old one. Three drafts were each wrong:
          ;;   1. `answer it (e.g. choose-value/choose-card)` — omitted `choose <N>`,
          ;;      the verb a non-select numbered prompt takes, and named `choose-card`,
          ;;      which is refused there.
          ;;   2. Listing all three verbs — still a CLAIM that one of them fits. A
          ;;      round-2 seat drove a select with one UUID-backed Done and no selectable
          ;;      cards (a shape named in surface-blocking-prompt's own docstring):
          ;;      `choose 0` and `choose-card 0` are both refused, only
          ;;      `choose-value "Done"` answers it.
          ;;   3. `choose-value <text>` unquoted — `dev/send_command`'s arm is
          ;;      `VALUE="${1:-}"`, one positional arg, so a label like `Server 10`
          ;;      arrives as `Server`. The text this replaced carried the inner quotes
          ;;      and was right about that; draft 3 was a REGRESSION.
          ;; So it points at `prompt` (no required argument, always runnable) and
          ;; promises nothing about what `prompt` prints — #323 settled on "one sentence
          ;; with no claim in it" after three rounds, and drafts 1-3 are that lesson
          ;; being relearned. The type is unchecked here, so any verb is a guess.
          ;; The `continue` tail STAYS. A round-2 seat refuted the case for
          ;; removing it: the ORDINARY pass route is suppressed before any send
          ;; — `ai_run_pass.clj:180` returns :continue-suppressed-already-passed
          ;; — so a seat following this line in the state that reaches it does
          ;; not advance the window. Driven in four we-passed states, nothing
          ;; was sent.
          ;;
          ;; NOT a general claim about `continue`, which an earlier draft of
          ;; this comment made and an advisor pass then refuted: the DELIBERATE
          ;; second pass does send it. `ai_runs.clj:1587` calls
          ;; `pass-priority! :second-pass? true`, whose own comment says it
          ;; "bypasses the #98 already-passed guard", and that is the #31
          ;; self-advance working as designed. So the engine's side-check-free
          ;; advance branch IS reachable — just not by this advice.
          ;;
          ;; The original error was reading the ENGINE's continue dispatch and
          ;; then reasoning about the PUBLIC command (`n-senders-one-command`),
          ;; and the seat still needs a way to resume after this terminal
          ;; :decision-required.
          (println "   → answer it — run 'prompt' for its choices — then continue")
          {:status :decision-required
           :wake-reason :blocking-prompt-at-run-window
           :action :awaiting-own-prompt
           :message (format (str "Passed priority at the %s window while holding our own %s "
                                 "prompt; it is unanswered, so answer it rather than treating "
                                 "this as a wait on %s (#303)")
                            run-phase
                            (or (:prompt-type my-prompt) "unknown")
                            opp-side)
           :prompt my-prompt
           :phase run-phase
           :we-passed true})
        (let [status-key [:waiting-for-opponent-paid-ability run-phase side]
              already-printed? (= @last-waiting-status status-key)]
          (when-not already-printed?
            (reset! last-waiting-status status-key)
            (println (format "   Waiting for %s paid abilities (%s phase)"
                            (clojure.string/capitalize opp-side) run-phase)))
          {:status :waiting-for-opponent-paid-abilities
           :wake-reason :waiting-for-opponent
           :message (format "Waiting for %s to pass or use paid abilities" opp-side)
           :phase run-phase
           :we-passed true})))))

;; ============================================================================
;; Utility for ai-runs integration
;; ============================================================================

(defn reset-waiting-status!
  "Reset the last-waiting-status atom (called when run ends or new run starts)."
  []
  (reset! last-waiting-status nil))
