(ns ai-card-actions
  "Card manipulation - play, install, use abilities, rez, trash, advance, score"
  (:require [ai-websocket-client-v2 :as ws]
            [ai-state :as state]
            [ai-core :as core]
            [ai-basic-actions :as basic]
            [ai-prompts :as prompts]
            [jinteki.cards :as cards]))

;; ============================================================================
;; Card Actions
;; ============================================================================

(defn- format-credit-line
  "Format the post-play credit-change line, or nil when credits didn't move.

   The delta is NET: it already has the card's play cost subtracted. A card that
   reads 'Gain 5' but costs 1 to play nets +4, which previously looked like an
   engine miscount to the seat (laundry-list #6). When the card had a play cost
   we now spell that out — 'after N to play' — so the gross card text and the net
   swing reconcile without mental math."
  [before after card-cost]
  (let [delta (- after before)]
    (when (not= delta 0)
      (str "   💰 Credits: " before " → " after
           " (" (if (pos? delta) "+" "") delta " net"
           (when (and card-cost (pos? card-cost))
             (str ", after " card-cost " to play"))
           ")"))))

(defn- show-pending-prompt!
  "Use the same renderer as `prompt`, including number and select command hints."
  []
  ((requiring-resolve 'ai-display/show-prompt-detailed)
   @state/client-state {:full? true}))

(defn play-card!
  "Play a card from hand by name or index.
   Auto-starts turn if needed (opponent has ended and we haven't started yet).
   Usage: (play-card! \"Sure Gamble\")
          (play-card! 0)"
  [name-or-index]
  (if (nil? name-or-index)
    (do
      (println "❌ Cannot play card: invalid input (nil)")
      {:status :error :reason :invalid-input})
  ;; Check for pre-existing blocking prompt before attempting action
  (let [existing-prompt (state/get-prompt)]
    (if (and existing-prompt
             (not (state/waiting-prompt-type? (:prompt-type existing-prompt))))
      (do
        (println (str "❌ Cannot play card: Active prompt must be answered first"))
        (println (str "   Prompt: " (:msg existing-prompt)))
        (flush)
        {:status :error
         :reason "Active prompt must be answered first"
         :prompt existing-prompt})
      (if (basic/ensure-turn-started!)
        (let [card (core/find-card-in-hand name-or-index)]
          (if card
            (let [client-state @state/client-state
                  side (keyword (:side client-state))
                  credits (get-in client-state [:game-state side :credit])
                  card-cost (:cost card)
                  card-title (:title card)]
              ;; Pre-check: can we afford this card?
              (if (and card-cost (> card-cost credits))
                (do
                  (println (str "❌ Cannot play: " card-title))
                  (println (str "   Insufficient credits: need " card-cost ", have " credits))
                  {:status :error
                   :reason (str "Insufficient credits: need " card-cost ", have " credits)})
                ;; Can afford (or card is free), proceed
                (let [before-state (core/capture-state-snapshot)
                      before-credits credits
                      before-clicks (get-in client-state [:game-state side :click])
                      gameid (:gameid client-state)
                      card-ref (core/create-card-ref card)
                      card-zone (:zone card)
                      ;; Capture log size AND prompt BEFORE sending to avoid race
                      ;; conditions: a reply that beats verification would
                      ;; otherwise become its own baseline (#105).
                      initial-log-size (core/get-log-size)
                      pre-prompt (state/get-prompt)]
                  (ws/send-message! :game/action
                                    {:gameid gameid
                                     :command "play"
                                     :args {:card card-ref}})
              ;; Wait and verify action - now returns status map
              (let [result (core/verify-action-in-log card-title card-zone core/action-timeout
                                                      {:pre-log-size initial-log-size
                                                       :pre-prompt pre-prompt
                                                       :card-cid (:cid card)})]
                (case (:status result)
                  :success
                  (let [after-state @state/client-state
                        after-credits (get-in after-state [:game-state side :credit])
                        after-clicks (get-in after-state [:game-state side :click])
                        ;; Check if playing created a prompt
                        new-prompt (state/get-prompt)]
                    (println (str "🃏 Played: " card-title))
                    (when-let [credit-line (format-credit-line before-credits after-credits card-cost)]
                      (println credit-line))
                    (core/show-before-after "⏱️  Clicks" before-clicks after-clicks)
                    ;; Show prompt if card created one (e.g., Jailbreak asking for server)
                    (when (and new-prompt (not (state/waiting-prompt-type? (:prompt-type new-prompt))))
                      ;; ai-display already owns this renderer and depends on
                      ;; ai-prompts. Resolve lazily to avoid a namespace cycle.
                      ((requiring-resolve 'ai-display/show-prompt-detailed) after-state {:full? true}))
                    ;; Show turn indicator only if we won't auto-end (which shows its own)
                    (when (and (> after-clicks 0) (nil? new-prompt))
                      (core/show-turn-indicator))
                    (flush)
                    ;; Auto-end turn if no clicks remaining (will show its own indicator)
                    (basic/check-auto-end-turn!)
                    {:status :success
                     :data {:card-title card-title}})

                  :waiting-input
                  (let [prompt (:prompt result)]
                    (println (str "⏸️  Play of " card-title " pending on your prompt:"))
                    (show-pending-prompt!)
                    (core/show-turn-indicator)
                    (flush)
                    {:status :waiting-input
                     :card-title card-title
                     :prompt prompt})

                  :error
                  (do
                    (println (str "❌ Failed to play: " card-title))
                    (println (str "   Reason: " (:reason result)))
                    (core/show-turn-indicator)
                    (flush)
                    result)))))) ; close let, if (afford check)
            (do
              (println (str "❌ Card not found in hand: " name-or-index))
              (flush)
              {:status :error
               :reason (str "Card not found in hand: " name-or-index)})))
        (do
          (flush)
          {:status :error
           :reason "Failed to start turn"})))))) ; close defn

;; ============================================================================
;; Install Card Helpers (extracted to reduce nesting)
;; ============================================================================

(defn- validate-install-server
  "Validate server name for Corp installs. Returns error map or nil."
  [server client-state]
  (when (and server (core/side= "Corp" (:side client-state)))
    (core/validate-server-name server)))

(defn- validate-install-rules
  "Validate Corp install rules (baby-proofing). Returns error map or nil."
  [card normalized-server overwrite? client-state]
  (when (and (core/side= "Corp" (:side client-state))
             (not overwrite?))
    (core/validate-corp-install card normalized-server)))

(defn- handle-install-success!
  "Handle successful install: print feedback, auto-resolve prompts, check auto-end."
  [card-title card-type normalized-server before-clicks before-credits card-cost side overwrite?]
  (let [after-state @state/client-state
        after-clicks (get-in after-state [:game-state side :click])
        after-credits (get-in after-state [:game-state side :credit])]
    (if normalized-server
      (println (str "📥 Installed: " card-title " on " normalized-server))
      (println (str "📥 Installed: " card-title " (" card-type ")")))
    ;; Show credits spent if any
    (when (and card-cost (> card-cost 0))
      (core/show-before-after "💰 Credits" before-credits after-credits))
    (core/show-before-after "⏱️  Clicks" before-clicks after-clicks)
    ;; Auto-resolve any OK-only prompts (e.g., trash confirmation from overwrite)
    (when overwrite?
      (prompts/auto-resolve-ok-prompt!))
    ;; Show turn indicator only if we won't auto-end (which shows its own)
    (when (> after-clicks 0)
      (core/show-turn-indicator))
    (flush)
    ;; Auto-end turn if no clicks remaining (will show its own indicator)
    (basic/check-auto-end-turn!)
    {:status :success
     :data {:card-title card-title :server normalized-server}}))

(defn- handle-install-waiting!
  "Handle install waiting for input. Name the decision that is actually pending
   (#151 item 21): with no server given the engine asks where; with one given,
   the pending prompt is something else — for --overwrite it is the OK
   confirmation of the trash — and calling that 'server selection' names a
   decision the seat already made. Nor is the card 'Installed:' yet."
  [card-title normalized-server prompt]
  (let [wire-prompt (state/get-prompt)]
    (if (or (nil? wire-prompt) (not= (:eid prompt) (:eid wire-prompt)))
      (do
        (println (str "⏳ Install of " card-title ": "
                      (if wire-prompt
                        "prompt changed; run 'prompt' for the current decision."
                        "selection prompt resolved; check board for final install state.")))
        {:status :prompt-resolved :card-title card-title})
  (let [prompt wire-prompt
        ;; diffs.clj serializes card-valued choices as {:cid :title ...} maps;
        ;; a hint must never print raw EDN (guest panel), so only a plain
        ;; string value earns the choose-value line.
        choices (map #(cond (string? %) % (map? %) (:value %) :else nil)
                     (when (sequential? (:choices prompt)) (:choices prompt)))
        sole-choice (when (and (= 1 (count choices)) (string? (first choices)))
                      (first choices))]
    (println (str "⏸️  Install of " card-title " pending - "
                  (cond
                    ;; Ownership first: a passive waiting prompt is the
                    ;; OPPONENT's decision (guest panel).
                    (state/waiting-prompt-type? (:prompt-type prompt)) "waiting for the opponent"
                    (and (state/select-prompt-type? (:prompt-type prompt))
                         (seq (:selectable prompt)))
                    "choose a card with choose-card <index>; run 'prompt' to see selectable cards."
                    (state/select-prompt-type? (:prompt-type prompt))
                    "run 'prompt' to inspect the card selection."
                    sole-choice (str "waiting for your confirmation → choose-value \"" sole-choice "\"")
                    ;; #339: this named `choose-card <N>`, which choose-card!
                    ;; REFUSES on a non-select prompt, and omitted the index
                    ;; verb. The first fix named exact verbs instead, arguing the
                    ;; cond above guarantees them — it does not: it never
                    ;; consults value-prompt-kind, and both seats drove
                    ;; {:choices {:number 3}} where `choose 0` is refused.
                    ;; So the verb list is DELETED, not corrected:
                    ;; show-pending-prompt! runs a few lines below for exactly
                    ;; this state and prints the instruction for the prompt that
                    ;; is actually up.
                    normalized-server "waiting for you to answer a prompt"
                    :else "waiting for server selection")))
  (println (str "   Prompt: " (:msg prompt)))
  (when-not (state/waiting-prompt-type? (:prompt-type prompt))
    (show-pending-prompt!))
  (core/show-turn-indicator)
  (flush)
  {:status :waiting-input
   :card-title card-title
   :prompt prompt}))))

(defn- handle-install-error!
  "Handle failed install."
  [card-title result]
  (println (str "❌ Failed to install: " card-title))
  (println (str "   Reason: " (:reason result)))
  (core/show-turn-indicator)
  (flush)
  result)

(defn- execute-install!
  "Execute the install action and handle the result."
  [card normalized-server overwrite?]
  (let [client-state @state/client-state
        side (keyword (:side client-state))
        card-title (:title card)
        card-type (:type card)
        card-cost (or (:cost card) 0)
        before-clicks (get-in client-state [:game-state side :click])
        before-credits (get-in client-state [:game-state side :credit])
        gameid (:gameid client-state)
        card-ref (core/create-card-ref card)
        card-zone (:zone card)
        args (if normalized-server
               {:card card-ref :server normalized-server}
               {:card card-ref})
        ;; Capture log size AND prompt BEFORE sending to avoid race conditions.
        ;; Installing ICE/assets/upgrades without a server opens a location
        ;; prompt; if that reply beat verification, the prompt became its own
        ;; baseline and a working install false-failed as a timeout (#105).
        initial-log-size (core/get-log-size)
        pre-prompt (state/get-prompt)]
    (ws/send-message! :game/action
                      {:gameid gameid
                       :command "play"
                       :args args})
    ;; Wait and verify action
    (let [result (core/verify-action-in-log card-title card-zone core/action-timeout
                                            {:pre-log-size initial-log-size
                                             :pre-prompt pre-prompt
                                             :card-cid (:cid card)})]
      (case (:status result)
        :success      (handle-install-success! card-title card-type normalized-server before-clicks before-credits card-cost side overwrite?)
        :waiting-input (handle-install-waiting! card-title normalized-server (:prompt result))
        :error        (handle-install-error! card-title result)))))

(defn install-card!
  "Install a card from hand by name or index.
   Auto-starts turn if needed (opponent has ended and we haven't started yet).
   For Corp: must specify server location
   For Runner: server is optional (auto-installs to appropriate location)

   Server values:
   - Central servers: \"HQ\", \"R&D\", \"Archives\"
   - New remote: \"New remote\"
   - Existing remotes: \"Server 1\", \"Server 2\", etc.

   Options:
   - :overwrite true - Allow overwriting existing asset/agenda in remote

   Usage: (install-card! \"Palisade\" \"HQ\")         ; Corp ICE on HQ
          (install-card! \"Urtica Cipher\" \"New remote\") ; Corp asset in new remote
          (install-card! 0 \"R&D\")                   ; Corp install by index
          (install-card! \"Unity\")                   ; Runner install
          (install-card! \"Agenda\" \"Server 1\" :overwrite true) ; Overwrite existing"
  ([name-or-index]
   (install-card! name-or-index nil {}))
  ([name-or-index server]
   (install-card! name-or-index server {}))
  ([name-or-index server opts]
   (let [opts (if (keyword? opts) {opts true} opts)
         overwrite? (:overwrite opts)]
     ;; Check for blocking prompt
     (if-let [prompt-error (core/check-blocking-prompt "install card")]
       prompt-error
       ;; Ensure turn is started
       (if-not (basic/ensure-turn-started!)
         {:status :error :reason "Failed to start turn"}
         ;; Find the card
         (if-let [card (core/find-card-in-hand name-or-index)]
           (let [client-state @state/client-state
                 normalized-server (when server
                                     (:normalized (core/normalize-server-name server)))
                 server-error (validate-install-server server client-state)
                 install-error (when-not server-error
                                 (validate-install-rules card normalized-server overwrite? client-state))]
             ;; Check validations
             (cond
               server-error
               (do
                 (println (str "❌ Invalid server: " (:reason server-error)))
                 (when-let [hint (:hint server-error)]
                   (println (str "   💡 " hint)))
                 (flush)
                 {:status :error
                  :reason (:reason server-error)
                  :existing (:existing server-error)})

               install-error
               (do
                 (println (str "⚠️  Blocked install: " (:reason install-error)))
                 (when-let [hint (:hint install-error)]
                   (println (str "   💡 " hint)))
                 (println "   Use --overwrite flag to proceed anyway")
                 (flush)
                 {:status :blocked
                  :reason (:reason install-error)
                  :hint "Use --overwrite to install anyway (will trash existing card)"})

               :else
               (execute-install! card normalized-server overwrite?)))
           ;; Card not found
           (do
             (println (str "❌ Card not found in hand: " name-or-index))
             (flush)
             {:status :error
              :reason (str "Card not found in hand: " name-or-index)})))))))

;; ============================================================================
;; Card Abilities
;; ============================================================================

(declare use-runner-ability!)

(defn- ambiguous-or-missing-error
  "Honest error result for a nil installed-card lookup, scoped to the zones the
   caller searched: ambiguity gets a disambiguate hint (the list is already
   printed), absence gets not-found. Delegates to ai-core, which owns both
   lookups — this used to count CORP installs only, so a Runner seat holding two
   Leeches was told its Leech was not installed (#151 item 5)."
  [card-name scopes]
  (core/report-installed-lookup-miss! card-name scopes))

(defn use-ability!
  "Use an installed card's ability, or an own card in a fallback ability zone. Returns status map:
   - {:status :success} - ability fired
   - {:status :waiting-input :prompt ...} - created a prompt (e.g., choose target)
   - {:status :error :reason ...} - failed

   Usage: (use-ability! \"Smartware Distributor\" 0)
          (use-ability! \"Sure Gamble\" 1)"
  [card-name ability-index]
  (let [client-state @state/client-state
        side (:side client-state)
        card (core/find-ability-card card-name)]
    (if card
      (let [gameid (:gameid client-state)
            card-ref (core/create-card-ref card)
            ;; Check if this ability is dynamic (e.g., auto-pump, auto-pump-and-break)
            abilities (:abilities card)
            ability (when (and abilities (< ability-index (count abilities)))
                     (nth abilities ability-index))
            ability-label (when ability (:label ability))
            dynamic-type (:dynamic ability)
            ;; #116: a break outside a live ENCOUNTER cannot succeed — break-sub's
            ;; :break-req requires one — so report the rules cause instead of
            ;; sending and then blaming a timeout on the game log.
            break-block (when (and ability (core/break-ability? ability))
                          (core/break-refusal-lines ability (state/get-game-state)))
            ;; Capture state BEFORE sending to avoid race condition where
            ;; response arrives before we start polling (fixes false timeouts)
            pre-log-size (core/get-log-size)
            pre-prompt (state/get-prompt)]
        (if break-block
          (do
            (println (format "❌ Cannot use %s's break ability right now: %s"
                             card-name (or ability-label (str "#" ability-index))))
            (doseq [line break-block] (println (str "   " line)))
            (flush)
            {:status :error
             :reason (str "Break ability is not legal at this run phase: "
                          (first break-block))
             :card-name card-name})
          (do
            ;; Send the ability command
            (if dynamic-type
              ;; Use dynamic-ability command for abilities with :dynamic field
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "dynamic-ability"
                                 :args {:card card-ref
                                        :dynamic dynamic-type}})
              ;; Use regular ability command for normal abilities
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "ability"
                                 :args {:card card-ref
                                        :ability ability-index}}))
            ;; Verify the ability fired by checking game log
            (let [result (core/verify-ability-in-log card-name core/action-timeout
                                                      {:pre-log-size pre-log-size
                                                       :pre-prompt pre-prompt})]
              (case (:status result)
                :success
                (do
                  (if ability-label
                    (println (str "⚡ Used ability: " card-name " - " ability-label))
                    (println (str "⚡ Used ability #" ability-index " on " card-name)))
                  ;; Auto-end turn if this was a click ability and no clicks remaining
                  ;; Skip during runs (breaker abilities) and for non-click abilities
                  (let [cost-label (str (:cost-label ability ""))]
                    (when (and (clojure.string/includes? cost-label "[Click]")
                               (not (some? (get-in @state/client-state [:game-state :run]))))
                      (basic/check-auto-end-turn!))))

                :waiting-input
                (println (str "⏳ Ability triggered prompt: " card-name " - "
                              (or ability-label (str "#" ability-index))))

                :error
                (do
                  (println (str "❌ Ability failed: " card-name " - " (:reason result)))
                  ;; #116: the timeout wording describes our detection mechanism, not
                  ;; the cause. When the server already told us the ability isn't
                  ;; usable, say so — a retry is the wrong response.
                  (doseq [line (core/ability-failure-lines ability)] (println line))))
              result))))
      ;; Own-side lookup missed. From the Runner seat the card may be a Corp
      ;; card whose printed ability is Runner-usable (bioroid click-to-break,
      ;; issue #95) — route to the runner-ability command instead of
      ;; dead-ending; a Corp card's :abilities aren't the Runner's to use.
      (if-let [corp-card (and (not (core/side= "Corp" side))
                              (zero? (core/ability-title-match-count card-name))
                              (core/find-installed-corp-card card-name))]
        (if (seq (:runner-abilities corp-card))
          (do
            (println (str "ℹ️  " card-name " is a Corp card — using its Runner-usable ability"))
            (use-runner-ability! card-name ability-index))
          (do
            (println (str "❌ " card-name " is a Corp card with no Runner-usable abilities"))
            (flush)
            {:status :error :reason (str "No runner-abilities on Corp card: " card-name)}))
        ;; A Corp seat searched only its own servers; a Runner seat searched
        ;; its rig AND (for the bioroid fallback just above) the Corp's cards.
        (core/report-ability-lookup-miss! card-name)))))

(defn use-runner-ability!
  "Use a Runner-usable ability printed on a Corp card (e.g. bioroid
   click-to-break during an encounter). The index addresses the card's
   :runner-abilities vector, NOT its :abilities vector.

   Returns a status map like use-ability!:
   - {:status :success} - ability fired (verified in game log)
   - {:status :waiting-input :prompt ...} - created a prompt
   - {:status :error :reason ...} - failed

   Usage: (use-runner-ability! \"Brân 1.0\" 0)"
  [card-name ability-index]
  (let [client-state @state/client-state
        card (core/find-installed-corp-card card-name)
        runner-abilities (:runner-abilities card)
        ability (when card (nth runner-abilities ability-index nil))
        break-block (when (core/break-ability? ability)
                      (core/break-refusal-lines ability (state/get-game-state)))]
    (cond
      (not card)
      ;; find-installed-corp-card is the only lookup here, whatever our side.
      (ambiguous-or-missing-error card-name [:corp])

      (not ability)
      (do
        (if (seq runner-abilities)
          (println (format "❌ %s has no runner-ability %d (it has %d: 0-%d)"
                           card-name ability-index
                           (count runner-abilities) (dec (count runner-abilities))))
          (println (str "❌ " card-name " has no Runner-usable abilities"
                        " (only bioroids and similar cards do)")))
        (flush)
        {:status :error :reason (str "No runner-ability " ability-index " on " card-name)})

      ;; #116: bioroid click-to-break is `bioroid-break` (game.core.ice), which
      ;; wraps `break-sub` and adds a `currently-encountering-card` requirement —
      ;; so it is constrained MORE strictly than an ordinary breaker, not less.
      ;; I originally withheld this refusal here for lack of evidence; both guest
      ;; seats independently checked the engine and supplied it.
      break-block
      (do
        (println (format "❌ Cannot use %s's break ability right now: %s"
                         card-name (:label ability)))
        (doseq [line break-block] (println (str "   " line)))
        (flush)
        {:status :error
         :reason (str "Break ability is not legal right now: " (first break-block))
         :card-name card-name})

      :else
      (let [gameid (:gameid client-state)
            card-ref (core/create-card-ref card)
            ;; Capture state BEFORE sending (same race guard as use-ability!)
            pre-log-size (core/get-log-size)
            pre-prompt (state/get-prompt)]
        (ws/send-message! :game/action
                          {:gameid gameid
                           :command "runner-ability"
                           :args {:card card-ref
                                  :ability ability-index}})
        (let [result (core/verify-ability-in-log card-name core/action-timeout
                                                 {:pre-log-size pre-log-size
                                                  :pre-prompt pre-prompt})]
          (case (:status result)
            :success
            (println (str "⚡ Used runner ability: " card-name " - " (:label ability)))

            :waiting-input
            (println (str "⏳ Runner ability triggered prompt: " card-name " - " (:label ability)))

            :error
            (do
              (println (str "❌ Runner ability failed: " card-name " - " (:reason result)))
              ;; #116: :runner-abilities go through the same core/diffs
              ;; abilities-summary, so :playable is populated here too.
              (doseq [line (core/ability-failure-lines ability)] (println line))))
          (flush)
          result)))))

(defn trash-installed!
  "Trash an installed card via the plain trash action — which the game offers
   ONLY for ICE and Programs (board.cljs card-menu actions); other types are
   refused before the send (#152).

   Usage: (trash-installed! \"Palisade\")
          (trash-installed! \"Daily Casts\")"
  [card-name]
  (let [client-state @state/client-state
        side (:side client-state)
        ;; Find card in appropriate location based on side. Use core/side= —
        ;; client-state stores :side lowercase ("corp"), so a strict
        ;; (= "Corp" side) is always false and would search the Runner rig,
        ;; missing every Corp card to trash. (issue #69, same defect)
        card (if (core/side= "Corp" side)
               (core/find-installed-corp-card card-name)
               (core/find-installed-card card-name))
        ;; #152: board.cljs offers the plain "trash" action ONLY for ICE and
        ;; Programs (card-menu actions, board.cljs ~line 110); the engine's
        ;; trash-button trashes whatever it is handed. Any other own card
        ;; (asset, upgrade, agenda, hardware, resource) is not legally
        ;; discardable this way — mirror the menu (guest-panel HIGH).
        trashable-type? (contains? #{"ICE" "Program"} (:type card))]
    (cond
      (and card (not trashable-type?))
      (do
        (println (format "❌ Cannot trash %s: the game offers a plain trash action only for ICE and Programs (this is a%s %s)."
                         card-name (if (re-find #"^[AEIOUaeiou]" (str (:type card))) "n" "") (:type card)))
        (println "   Cards of other types leave play only through their own abilities, the opponent's actions, or card effects.")
        (core/with-cursor {:status :error :reason :not-trashable-type :type (:type card)}))

      card
      (let [gameid (:gameid client-state)
            card-ref (core/create-card-ref card)
            card-type (:type card)
            card-zone (:zone card)]
        (ws/send-message! :game/action
                          {:gameid gameid
                           :command "trash"
                           :args {:card card-ref}})
        (Thread/sleep core/medium-delay)
        (println (str "🗑️  Trashed: " card-name " (" card-type ")")))
      :else
      ;; Ambiguity is not absence: the duplicate-title list has already been
      ;; printed by the lookup, and "not found" underneath it contradicts it
      ;; (#151 item 5). Scope to the side this seat actually searched.
      (core/report-installed-lookup-miss! card-name
                                          (if (core/side= "Corp" side)
                                            [:corp]
                                            [:runner])))))

(defn rez-card!
  "Rez an installed Corp card (ICE, asset, or upgrade)

   Supports [N] suffix for multiple copies: \"Palisade [1]\"

   Phase validation: ICE can only be rezzed during approach-ice phase.

   Usage: (rez-card! \"Prisec\")
          (rez-card! \"Palisade [1]\")"
  [card-name]
  (let [client-state @state/client-state
        side (:side client-state)
        before-credits (get-in client-state [:game-state :corp :credit])]
    (if (not (core/side= "Corp" side))
      (println "❌ Only Corp can rez cards")
      (let [card (core/find-installed-corp-card card-name :prefer-unrezzed? true)]
        (if card
          (let [gameid (:gameid client-state)
                card-ref (core/create-card-ref card)
                rez-cost (:cost card)
                card-type (:type card)
                ;; Phase validation for ICE rez
                run (get-in client-state [:game-state :run])
                run-phase (when run
                            (or (:phase run)
                                (some-> run :run-phase name)))
                ;; Bug #1 (Run #4): ICE may only be rezzed during approach-ice.
                ;; Rezzing ICE outside a run strictly wastes credits and leaks
                ;; information for nothing. The prior `(nil? run)` allow-clause
                ;; was annotated "shouldn't happen but allow" — Run #4 proved
                ;; it does happen and needs blocking.
                is-ice? (= card-type "ICE")
                valid-ice-rez? (or (not is-ice?)
                                   (= run-phase "approach-ice"))
                same-rezzed? (some (fn [other]
                                     (and (:rezzed other)
                                          (some? (:code card))
                                          (not= (:cid card) (:cid other))
                                          (= (:code card) (:code other))))
                                   (filter #(not (contains? #{"Runner" :runner} (:side %)))
                                           (mapcat state/card-and-hosted
                                                   (mapcat #(concat (:ices %) (:content %))
                                                           (vals (state/corp-servers))))))
                _ (when same-rezzed? (core/load-cards-from-api!))
                unique-conflict? (and same-rezzed?
                                      (:uniqueness (get @cards/all-cards (:title card))))]
            (cond
              (not valid-ice-rez?)
              (do
                (if (nil? run)
                  (do
                    (println "❌ Cannot rez ICE: no active run")
                    (println "   → ICE may only be rezzed during approach-ice phase"))
                  (do
                    (println (format "❌ Cannot rez ICE during %s phase" run-phase))
                    (println "   → ICE can only be rezzed during approach-ice phase")))
                nil)
              unique-conflict?
              (do
                (println (str "❌ Cannot rez " card-name ": this card is unique and another copy is already rezzed."))
                {:status :error :reason :unique-rez-conflict :card-name card-name})
              :else
              ;; Ground truth for a rez is the card's own :rezzed flag flipping
              ;; in client state — NOT the log. verify-action-in-log's name
              ;; check scans the last 5 log lines, which routinely already
              ;; mention the card (a derez, a rez-decision hint, embedded
              ;; effect text), and its result map is always truthy besides —
              ;; so a REFUSED rez (e.g. can't afford it mid-run) printed
              ;; "🔴 Rezzed" instantly (#86). False success on a critical,
              ;; time-sensitive action is exactly the shape that tempts the
              ;; banned re-send.
              (let [cid (:cid card)
                    deadline (+ (System/currentTimeMillis) core/action-timeout)]
                (ws/send-message! :game/action
                                  {:gameid gameid
                                   :command "rez"
                                   :args {:card card-ref}})
                (loop []
                  (cond
                    (:rezzed (core/find-card-by-cid cid))
                    (let [after-credits (get-in @state/client-state [:game-state :corp :credit])]
                      (println (str "🔴 Rezzed: " card-name))
                      (when rez-cost
                        (println (str "   💰 Cost: " rez-cost "₵ (remaining: " after-credits "₵)")))
                      {:status :success :card-name card-name})

                    (< (System/currentTimeMillis) deadline)
                    (do (Thread/sleep core/polling-delay) (recur))

                    :else
                    ;; Timeout only proves the client did not SEE the rez land
                    ;; — don't assert why (codex review: an affordability claim
                    ;; here would itself be misleading output). State what is
                    ;; known, give the context a seat needs to diagnose, and
                    ;; warn off the blind re-send.
                    (let [credits (get-in @state/client-state [:game-state :corp :credit])]
                      (println (str "⚠️  Rez NOT confirmed: " card-name " still shows unrezzed."))
                      (println (format "   Either the server refused it (can you afford it? base cost %s, you have %s — mid-run surcharges like Tread Lightly's +3 raise the real cost) or the update is delayed."
                                       (or rez-cost "?") (or credits "?")))
                      (println "   Check `board` and the log before deciding — do not re-send blindly.")
                      {:status :error :reason :rez-not-confirmed :card-name card-name}))))))
          ;; A miss is ambiguity OR absence. find-installed-corp-card has already printed
          ;; the copies when there are several, so "not found" under that list was a
          ;; contradiction — and the #151 item 14 pause text sends seats to `rez "X"`.
          (core/report-installed-lookup-miss! card-name [:corp]))))))

(defn let-subs-fire!
  "Signal intent to let unbroken subroutines fire (Runner only)
   Sends a system message to indicate Runner is allowing subs to fire

   Usage: (let-subs-fire! \"Whitespace\")
          (let-subs-fire! \"IP Block\")"
  [ice-name]
  (let [client-state @state/client-state
        side (:side client-state)
        gameid (:gameid client-state)]
    (if (not (core/side= "Runner" side))
      (println "❌ Only Runner can let subroutines fire")
      (do
        (ws/send-message! :game/action
                          {:gameid gameid
                           :command "system-msg"
                           :args {:msg (str "indicates to fire all unbroken subroutines on " ice-name)}})
        (Thread/sleep core/short-delay)))))

(defn- auto-pass-window?
  "Mirrors the enable condition of the web UI's 'Auto-pass priority' button
   (board.cljs corp-run-div): a run is live, it is not at success, and at most
   one encounter is open. A live run always carries :server — a :run holding
   only the flag is the phantom #221 left behind, not a run."
  [game-state]
  (let [run (:run game-state)]
    (boolean
      (and (:server run)
           (not= "success" (core/normalize-phase (:phase run)))
           (<= (get-in game-state [:encounters :encounter-count] 0) 1)))))

(defn toggle-auto-no-action!
  "Toggle auto-pass priority during runs (Corp only)
   When enabled, automatically passes on all rez/paid ability windows
   Prompt changes to 'Stop Auto-passing Priority' when active

   Refused outside a run (#221): the engine's toggle used to CREATE a :run
   there, and a truthy :run refuses every click action for the rest of the game.

   Usage: (toggle-auto-no-action!)"
  []
  (let [client-state @state/client-state
        side (:side client-state)
        gameid (:gameid client-state)]
    (cond
      (not (core/side= "Corp" side))
      (println "❌ Only Corp can toggle auto-pass priority")

      (not (auto-pass-window? (:game-state client-state)))
      (println "❌ auto-pass toggles only during a run, before success and outside nested encounters — nothing sent")

      :else
      (let [was-on? (boolean (get-in client-state [:game-state :run :corp-auto-no-action]))]
        (if-not (ws/send-message! :game/action
                                  {:gameid gameid
                                   :command "toggle-auto-no-action"
                                   :args nil})
          (println "❌ auto-pass toggle NOT sent — the connection refused it")
          ;; Says what was ASKED, not what applied: the engine drops the toggle
          ;; if the run ended before it arrived, and a read after the sleep can
          ;; still show the pre-send board.
          (do
            (println (str "📤 Sent auto-pass toggle: was " (if was-on? "ON" "OFF")
                          ", requested " (if was-on? "OFF" "ON")
                          " for this run only — it resets when the run ends"))
            (Thread/sleep core/quick-delay)))))))

(defn fire-subs-report
  "Pure: decide what to print and return after firing unbroken subroutines.

   The subtle case this exists for: a fired subroutine can OPEN A PROMPT (e.g.
   Brân 1.0's \"install an ice from HQ/Archives\" sub), which pauses sub
   resolution until the Corp resolves it. In that window there are often no new
   *log* entries yet, so the naive \"no new log entries\" branch wrongly reports
   \"subs already broken or run already ended\" — leaving the Corp sitting on an
   unhandled prompt while believing the fire was a no-op (a flow stall on the
   blessed Corp defense path). Detecting the newly-opened prompt and surfacing it
   is the honest signal.

   Inputs:
     ice-title    - ICE name (string)
     old-cursor   - cursor before firing (int)
     new-cursor   - cursor after firing (int)
     new-entries  - already-sliced new log entries (seq of {:text ...})
     new-prompt   - a genuinely NEW prompt our side must resolve, or nil
                    (caller computes via core/new-prompt? to dodge stale state)
   Returns {:lines [str...] :result <status-map>}."
  [ice-title old-cursor new-cursor new-entries new-prompt]
  (let [header (format "✅ Fire request acknowledged (cursor %d → %d)" old-cursor new-cursor)
        entry-lines (map #(str "  • " (:text %)) new-entries)]
    (cond
      ;; A new WAITING prompt is the Runner's decision (Karunā's 'jack out?'),
      ;; not ours — say so; do not steer the Corp at choose-value (#151 item 3).
      (and (some? new-prompt) (state/waiting-prompt-type? (:prompt-type new-prompt)))
      {:lines (concat [header]
                      entry-lines
                      [(str "⏳ A subroutine handed the RUNNER a decision: " (:msg new-prompt))
                       "   Nothing to resolve on your side — `wait` (or `monitor-run`) for them."])
       :result {:status :success :ice ice-title :opponent-prompt new-prompt}}

      ;; A subroutine opened a prompt; the rest can't fire until it's resolved.
      (some? new-prompt)
      {:lines (concat [header]
                      entry-lines
                      [(str "⏸️  A subroutine needs input before the rest can fire: "
                            (:msg new-prompt))
                       ;; #339, round-2 MAJOR (both vendors): this is the MANUAL
                       ;; twin that fire-unbroken-strategy-result's docstring
                       ;; names, and the first pass of this fix changed only the
                       ;; automated side — the orphaned-sibling failure the issue
                       ;; is about, committed while fixing it. Same treatment:
                       ;; no verb named for an unchecked prompt type.
                       "   Resolve it — run 'prompt' for its choices — then firing continues."])
       :result {:status :waiting-input :ice ice-title :prompt new-prompt}}

      (seq new-entries)
      {:lines (cons header entry-lines)
       :result {:status :success :ice ice-title}}

      :else
      {:lines [header
               "  (no new log entries — subs were already broken, or the run had already ended)"]
       :result {:status :success :ice ice-title}})))

(defn fire-unbroken-subs!
  "Fire unbroken subroutines on ICE (Corp only)
   Used during runs when Runner doesn't/can't break all subs

   Usage: (fire-unbroken-subs! \"Palisade\")
          (fire-unbroken-subs! \"IP Block\")"
  [ice-name]
  (let [client-state @state/client-state
        side (:side client-state)]
    (if (not (core/side= "Corp" side))
      (do (println "❌ Only Corp can fire ICE subroutines")
          (core/with-cursor {:status :error :reason "Wrong side"}))
      (let [enc-summary (get-in client-state [:game-state :encounters :ice])
            ;; The encountered ICE may not be INSTALLED at all: a forced
            ;; encounter on access (Archangel, Chrysalis, Herald, Sapper) puts
            ;; the accessed card under [:encounters :ice] — with :cid and subs —
            ;; while it sits in R&D/HQ/Archives (second guest pass, CRITICAL).
            installed (core/find-installed-corp-card ice-name)
            ;; Resolve by the ENCOUNTERED cid (third guest pass): if the named
            ;; ICE is the one being encountered, take the installed copy only
            ;; when it IS that card (same :cid — the full card, richer than the
            ;; summary); a same-title installed copy must not shadow an
            ;; encountered non-installed one (accessed Archangel vs an installed
            ;; Archangel). Otherwise the installed lookup as before.
            card (if (and enc-summary (= ice-name (:title enc-summary)))
                   (if (and installed (= (:cid installed) (:cid enc-summary)))
                     installed
                     enc-summary)
                   installed)
            ;; #152: board.cljs enables "Fire unbroken subroutines" ONLY during an
            ;; encounter with THIS ice and only while it has an unbroken, unfired,
            ;; resolvable sub. The engine's play-unbroken-subroutines checks
            ;; neither (only "no blocking prompt"), so an unguarded send fires the
            ;; subs of any rezzed ice at any time — an illegal move no human can
            ;; make. Mirror the button's enable condition before the send.
            ;; The encountered ICE is the wire's [:encounters :ice] FIRST (a
            ;; forced encounter — Ganked!, Archangel on access — has it with the run
            ;; at position 0 / success / absent; guest-panel CRITICAL), then the
            ;; position-derived ICE at encounter-ice. Same authority as #100.
            ;;
            ;; core/encountered-ice, not a local copy of it (#198): the copy fell
            ;; back to the position-derived card whenever the summary lacked
            ;; :ice, so at an UNNAMEABLE encounter (summary present, card
            ;; unresolvable) `fire-subs <outer ice>` passed this cid gate and put
            ;; unbroken-subroutines on the wire for a card nobody was
            ;; encountering. The engine trusts the client here.
            enc-ice (when (or (core/encounter-window? client-state)
                              (= "encounter-ice" (get-in client-state [:game-state :run :phase])))
                      (core/encountered-ice client-state))
            unnameable? (core/unnameable-encounter? client-state)
            encountering-this? (and card enc-ice (= (:cid card) (:cid enc-ice)))
            fireable (when card
                       (filter #(and (not (:broken %)) (not (:fired %)) (:resolve % true))
                               (:subroutines card)))]
        (cond
          ;; Before the not-found arm: at an unnameable encounter the named card
          ;; may well be found installed, and it is still not the one being
          ;; encountered. Refuse on the state, not on the lookup.
          unnameable?
          (do (doseq [l (core/unnameable-encounter-lines client-state)]
                (println l))
              (core/with-cursor {:status :error :reason :unnameable-encounter}))

          (not card)
          (core/with-cursor (core/report-installed-lookup-miss! ice-name [:corp]))

          (not encountering-this?)
          (do (println (format "❌ Cannot fire %s's subroutines: the Runner is not encountering it." (:title card)))
              (println (if enc-ice
                         (format "   The current encounter is %s — subs fire only on the ICE being encountered." (:title enc-ice "another ICE"))
                         "   Subroutines fire only during an ICE encounter (the Runner must be at encounter-ice)."))
              (core/with-cursor {:status :error :reason :not-encountering}))

          (empty? fireable)
          (do (println (format "❌ %s has no unbroken, unfired subroutines to fire." (:title card)))
              (core/with-cursor {:status :error :reason :nothing-to-fire}))

          :else
          (let [gameid (:gameid client-state)
                card-ref (core/create-card-ref card)
                old-cursor (state/get-cursor)
                old-prompt (state/get-prompt)
                old-log-count (count (get-in client-state [:game-state :log]))]
            (println (str "⚡ Firing unbroken subroutines on " (:title card) "..."))
            (ws/send-message! :game/action
                              {:gameid gameid
                               :command "unbroken-subroutines"
                               :args {:card card-ref}})
            (Thread/sleep core/medium-delay)
            (let [new-state @state/client-state
                  new-cursor (state/get-cursor)
                  new-log (get-in new-state [:game-state :log])
                  new-entries (drop old-log-count new-log)
                  cur-prompt (state/get-prompt)
                  ;; eid-aware so a stale leftover prompt isn't mistaken for a
                  ;; sub-opened one (see core/new-prompt? rationale).
                  new-prompt (when (core/new-prompt? old-prompt cur-prompt) cur-prompt)
                  {:keys [lines result]} (fire-subs-report
                                          (:title card) old-cursor new-cursor
                                          new-entries new-prompt)]
              (doseq [l lines] (println l))
              (core/with-cursor result))))))))

(defn advance-card!
  "Advance an installed Corp card (agenda, ICE, or asset).
   Auto-starts turn if needed (opponent has ended and we haven't started yet).
   Costs 1 click and 1 credit per advancement counter.

   By default, blocks advancing past the requirement (overadvancement).
   Use {:overadvance true} to allow advancing past requirement.

   Usage: (advance-card! \"Project Vitruvius\")
          (advance-card! \"Oaktown Renovation\")
          (advance-card! \"Send a Message\" {:overadvance true})"
  ([card-name] (advance-card! card-name {}))
  ([card-name opts]
  (when (basic/ensure-turn-started!)
    (let [client-state @state/client-state
          side (:side client-state)
          overadvance? (:overadvance opts)]
      (if (not (core/side= "Corp" side))
        (println "❌ Only Corp can advance cards")
        (let [card (core/find-installed-corp-card card-name)
              before-counters (or (:advance-counter card) 0)
              before-credits (get-in client-state [:game-state :corp :credit])
              before-clicks (get-in client-state [:game-state :corp :click])
              advancement-requirement (:advancementcost card)
              ;; Check for overadvancement (already at or past requirement)
              would-overadvance? (and advancement-requirement
                                      (>= before-counters advancement-requirement))]
          (cond
            ;; Card not found
            (not card)
            (core/report-installed-lookup-miss! card-name [:corp])

            ;; Would overadvance but flag not set
            (and would-overadvance? (not overadvance?))
            (do
              (println (str "⚠️  Blocked: " card-name " already at " before-counters
                           "/" advancement-requirement " counters (fully advanced)"))
              (println "    Use --overadvance to advance past requirement")
              (flush)
              {:status :blocked :reason :overadvance})

            ;; Proceed with advance
            :else
            (let [gameid (:gameid client-state)
                  card-ref (core/create-card-ref card)
                  ;; Capture log size AND prompt BEFORE sending to avoid race conditions (#105)
                  initial-log-size (core/get-log-size)
                  pre-prompt (state/get-prompt)]
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "advance"
                                 :args {:card card-ref}})
              ;; Wait and verify action appeared in log
              ;; Note: Card doesn't change zones, so we pass its current zone
              (let [result (core/verify-action-in-log card-name (:zone card) 3000
                                                      {:pre-log-size initial-log-size
                                                       :pre-prompt pre-prompt
                                                       :card-cid (:cid card)})]
                (case (:status result)
                  :success
                  (let [after-state @state/client-state
                        updated-card (core/find-installed-corp-card card-name)
                        after-counters (or (:advance-counter updated-card) 0)
                        after-credits (get-in after-state [:game-state :corp :credit])
                        after-clicks (get-in after-state [:game-state :corp :click])
                        ;; Check if agenda is now scorable
                        is-agenda (= "Agenda" (:type card))
                        is-scorable (and is-agenda
                                        advancement-requirement
                                        (>= after-counters advancement-requirement))]
                    (println (str "⏫ Advanced: " card-name " (" after-counters
                                 (when advancement-requirement (str "/" advancement-requirement))
                                 " counters)"))
                    ;; Show scorable indicator if applicable
                    (when is-scorable
                      (println (str "   🎯 " card-name " is now SCORABLE!"))
                      (println (format "   💡 Use: score \"%s\"" card-name)))
                    (core/show-before-after "💰 Credits" before-credits after-credits)
                    (core/show-before-after "⏱️  Clicks" before-clicks after-clicks)
                    (flush)
                    ;; The auto-end hook. Nothing is "blocked" here, which is
                    ;; what this comment claimed for months (#271 quotes it as
                    ;; part of defect 1) — and it does not HOLD the turn either,
                    ;; which is what I replaced that claim with in #271 round 1
                    ;; (round 2, both vendors). With clicks left it says nothing at
                    ;; all. At 0 clicks it picks ONE of three: auto-end (no
                    ;; scorable agenda AND nothing affordable to rez), defer to an
                    ;; active prompt, or hold the end-of-turn window open and name
                    ;; what it still offers. Read its cond for which.
                    ;;
                    ;; Stated as the condition, not as examples: r1 wrote
                    ;; "advancing ICE, or an agenda to 1/3" here and a seat pointed
                    ;; out that advancing ICE on the last click HOLDS the turn
                    ;; whenever an affordable unrezzed card is on the board — the
                    ;; #103 case this issue exists to protect. An example gets read
                    ;; as the rule.
                    (basic/check-auto-end-turn!))
                  :waiting-input
                  (do
                    (println (str "⏸️  Advance of " card-name " pending on your prompt:"))
                    (show-pending-prompt!)
                    (flush)
                    result)
                  :error
                  (do
                    (println (str "⚠️  Sent advance command for: " card-name " - but action not confirmed in game log (may have failed)"))
                    (flush)
                    result)))))))))))

(defn advance-card-times!
  "Advance `card-name` up to `n` times, stopping early on failure or when the
   clicks run out.

   Advancing is the burstiest command in the log: 74 back-to-back repeats at a
   1s median, and `advance` is followed by `score` P=0.33 (n=45) — the whole
   sequence is one intent — get this to scorable — typed one click at a time.
   Overadvance protection still applies per step via advance-card!, so a count
   cannot push a card past its requirement unless {:overadvance true} is set."
  ([card-name n] (advance-card-times! card-name n {}))
  ([card-name n opts]
   (basic/repeat-action! n #(advance-card! card-name opts) "advancements")))

(defn score-agenda!
  "Score an installed agenda (Corp only)
   Agenda must have enough advancement counters to be scored

   Usage: (score-agenda! \"Project Vitruvius\")
          (score-agenda! \"Send a Message\")"
  [card-name]
  (let [client-state @state/client-state
        side (:side client-state)
        before-score (or (get-in client-state [:game-state :corp :agenda-point]) 0)]
    (if (not (core/side= "Corp" side))
      (println "❌ Only Corp can score agendas")
      (let [card (core/find-installed-corp-card card-name)]
        (if card
          (if (= "Agenda" (:type card))
            (let [;; board.cljs (and the engine) score against the CURRENT requirement
                  ;; (SanSan City Grid etc.), falling back to the printed cost —
                  ;; comparing against :advancementcost alone refused legal scores
                  ;; (#152 guest-panel CRITICAL).
                  requirement (or (:current-advancement-requirement card) (:advancementcost card))
                  counters (or (:advance-counter card) 0)]
              ;; Pre-check: an agenda with fewer advancement counters than its
              ;; requirement is not scoreable — the engine will refuse. Catch it
              ;; here so we never send a doomed score command (and never print a
              ;; phantom "Scored"). Marquee game-2 surfaced score printing
              ;; "🎯 Scored (+N points)" on an under-advanced Superconducting Hub
              ;; that did NOT actually score.
              (if (and requirement (< counters requirement))
                (println (str "❌ " card-name " is not scoreable yet: " counters "/" requirement
                              " advancement counters (needs " (- requirement counters) " more)."))
                (let [gameid (:gameid client-state)
                      card-ref (core/create-card-ref card)
                      agenda-points (:agendapoints card)
                      ;; Capture log size AND prompt BEFORE sending to avoid race conditions (#105)
                      initial-log-size (core/get-log-size)
                      pre-prompt (state/get-prompt)]
                  (ws/send-message! :game/action
                                    {:gameid gameid
                                     :command "score"
                                     :args {:card card-ref}})
                  ;; Let the action settle, then VERIFY BY SCORE DELTA — not just
                  ;; by the card name appearing in the log (which false-positives
                  ;; on prior scores / "cannot score" messages). Only a real
                  ;; increase in Corp agenda points means the agenda scored.
                  (let [verification (core/verify-action-in-log card-name (:zone card) core/action-timeout
                                                               {:pre-log-size initial-log-size
                                                                :pre-prompt pre-prompt
                                                                :card-cid (:cid card)})
                        after-state @state/client-state
                        after-score (or (get-in after-state [:game-state :corp :agenda-point]) 0)
                        runner-score (or (get-in after-state [:game-state :runner :agenda-point]) 0)]
                    (cond
                      (> after-score before-score)
                      (do
                        (println (str "🎯 Scored: " card-name
                                     (when agenda-points (str " (+" agenda-points " points)"))))
                        (println (str "   📊 Score: Corp " after-score " - " runner-score " Runner")))
                      (= :waiting-input (:status verification))
                      (do
                        (println (str "⏸️  Score of " card-name " pending on your prompt:"))
                        (show-pending-prompt!)
                        verification)
                      :else
                      (println (str "⚠️  " card-name " did NOT score (Corp agenda points unchanged at "
                                   before-score "). The engine refused it — check advancement counters/timing.")))))))
            (println (str "❌ Card is not an Agenda: " (:title card) " (type: " (:type card) ")")))
          (core/report-installed-lookup-miss! card-name [:corp]))))))
