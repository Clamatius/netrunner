(ns ai-prompts
  "Prompt handling, choices, mulligan, and discard management"
  (:require [ai-websocket-client-v2 :as ws]
            [ai-state :as state]
            [ai-core :as core]
            [clojure.string :as str]))

;; ============================================================================
;; Prompts & Choices
;; ============================================================================

(declare value-prompt-kind)

(defn- maybe-auto-end-turn-after-prompt!
  "After a prompt resolves, the run may have completed implicitly (e.g.,
   Conduit virus-counter prompt that fires as the run's last event). If the
   resolver doesn't trigger check-auto-end-turn! here, the runner client
   never sends end-turn and the engine deadlocks on the next turn cycle.
   See Bug #3 (Run #5). Deferred require avoids the ai_basic_actions ↔
   ai_prompts circular dependency."
  []
  (require '[ai-basic-actions :as basic])
  ((resolve 'ai-basic-actions/check-auto-end-turn!)))

(defn wait-for-prompt-change!
  "Wait for prompt state to change after making a choice.
   Returns true if prompt changed (different eid, disappeared, or message
   updated), false on timeout.

   This fixes the multi-step prompt sync issue (e.g., Mutual Favor): server
   processes choice → sends diff with new prompt → we wait for it.

   For multi-step prompts that re-use the same eid (e.g., credit-source
   prompts: \"Choose a credit providing card (0 of 4)\" → \"1 of 4\" → ...),
   the eid stays constant across iterations but the :msg field updates. We
   treat a :msg change as progress so we don't spuriously print 'Timeout'
   after each successful pay-step."
  [old-eid & {:keys [timeout-ms old-msg] :as opts :or {timeout-ms 3000}}]
  ;; A nil/absent :old-msg used to fall back to a read taken AFTER the choice
  ;; was already sent — a same-eid prompt whose :msg advanced faster than this
  ;; call starts (Mutual Favor, #97) had the NEW msg captured as baseline, so
  ;; the change was invisible and a resolved choice was reported 'NOT treating
  ;; as resolved'. Callers now pass the pre-send msg; the live read remains
  ;; only for callers that genuinely didn't supply the key.
  (let [baseline-msg (if (contains? opts :old-msg)
                       old-msg
                       (:msg (state/get-prompt)))]
    (loop [waited 0]
      (if (>= waited timeout-ms)
        (do
          ;; Only react if the prompt truly didn't move at all. Same eid AND
          ;; same msg AND still present.
          (let [final-prompt (state/get-prompt)]
            (when (and final-prompt
                       (= (:eid final-prompt) old-eid)
                       (= (:msg final-prompt) baseline-msg))
              (if (state/select-prompt-type? (:prompt-type final-prompt))
                ;; Expected for a partial multi-select: the server TOGGLES the
                ;; chosen card and only resolves once :max cards are selected,
                ;; so the prompt stays put. This is not a failure — do not warn
                ;; as if the select was rejected (issue #18).
                (println (str "ℹ️  Select prompt still open — card toggled but "
                              "selection not yet resolved. For multi-card selects "
                              "(e.g. discard down to N) use `multi-choose <i> <j> …` "
                              "to select all at once."))
                ;; Non-select prompt that genuinely didn't move = real stall.
                (println "⚠️  Timeout waiting for prompt change (prompt unchanged)"))))
          false)
        (let [current-prompt (state/get-prompt)
              current-eid (:eid current-prompt)
              current-msg (:msg current-prompt)]
          (if (or (nil? current-prompt)
                  (not= current-eid old-eid)
                  (not= current-msg baseline-msg))
            true  ; Prompt changed, disappeared, or message updated
            (do
              (Thread/sleep 100)
              (recur (+ waited 100)))))))))

(defn choose-by-index!
  "Make a choice from current prompt by index or UUID.
   Usage: (choose-by-index! 0)        ; choose first option
          (choose-by-index! \"uuid\")  ; choose by UUID

   For choosing by value text (e.g. \"Keep\", \"Steal\"), use choose-by-value! instead.
   Waits for prompt state to change after sending choice."
  [choice]
  (let [prompt (state/get-prompt)
        old-eid (:eid prompt)]
    (if prompt
      (do
        (ws/choose! choice)
        ;; Wait for prompt to change instead of fixed sleep. Only run the
        ;; auto-end-turn hook if the prompt actually moved/resolved — an
        ;; unchanged prompt is still blocking, so auto-end could never fire and
        ;; the hook would only print a spurious "resolve the prompt" warning.
        ;; (See choose-card! for the partial-multi-select case this bites.)
        (when (wait-for-prompt-change! old-eid :old-msg (:msg prompt))
          (maybe-auto-end-turn-after-prompt!))
        (core/with-cursor {:status :success}))
      (do
        (println "⚠️  No active prompt")
        (core/with-cursor {:status :error :reason "No active prompt"})))))

(defn- press-choice!
  "Send a choice-button press (by :uuid) for the current prompt, then wait for it
   to resolve. Works on ANY prompt type, including `select` prompts — their
   Done / decline / meta buttons live in :choices and are pressed via the same
   `choice` command as ordinary button prompts.

   `choose-option!` keeps its index-based select guard (a bare index is ambiguous
   between :choices and the selectable cards), so this shared helper is what lets
   `choose-by-value!` reach a NAMED button (e.g. \"Done\") on a select prompt —
   previously such a meta-option was unreachable, forcing the seat to over-select
   just to escape the prompt (laundry-list #5)."
  [choice]
  (let [client-state @state/client-state
        side (:side client-state)
        side-kw (when side (keyword (clojure.string/lower-case side)))
        gameid (:gameid client-state)
        prompt (get-in client-state [:game-state side-kw :prompt-state])
        old-eid (:eid prompt)
        old-msg (:msg prompt)
        old-cid (get-in prompt [:card :cid])
        old-choice-values (mapv :value (when (sequential? (:choices prompt)) (:choices prompt)))]
    (ws/send-message! :game/action
                      {:gameid gameid
                       :command "choice"
                       ;; :eid names the prompt we are answering. Without it the
                       ;; engine's resolve-prompt falls back to the HEAD of the
                       ;; prompt queue, which is not necessarily the one we
                       ;; rendered. The reference client always sends it.
                       :args {:choice {:uuid (:uuid choice)}
                              :eid old-eid}})
    ;; Report what actually happened, not what we attempted (#75): a choice the
    ;; engine rejects (e.g. an unpayable cost) or silently swallows leaves the
    ;; prompt unchanged — that must NOT read as success, and the success line
    ;; must not print before we know. Only run the auto-end hook if the prompt
    ;; actually moved (see choose-card!).
    (if (wait-for-prompt-change! old-eid :old-msg old-msg)
      ;; Capture the revealed prompt BEFORE the auto-end hook runs (guest
      ;; review): the hook can itself advance state, and duplicate detection
      ;; must observe the prompt the choice immediately revealed.
      (let [new-prompt (state/get-prompt)
            ;; Duplicate-instance detection (#75): the engine can mint STACKED
            ;; copies of the same prompt (marquee g2: five Manegarm 'Choose one'
            ;; prompts from Corp continue-spam). Resolving one pops it and an
            ;; identical-looking next instance surfaces (same msg + card, new
            ;; eid). Without saying so, the seat reads the stack as a no-op loop
            ;; and gives up — g2 was abandoned one answer short of draining it.
            ;; Fingerprint requires a PRESENT msg and card cid (guest review):
            ;; nil = nil must not identify two different card-less prompts that
            ;; share a generic msg like "Choose one".
            same-shape? (and new-prompt
                             (not= (:eid new-prompt) old-eid)
                             (some? old-msg)
                             (= (:msg new-prompt) old-msg)
                             (some? old-cid)
                             (= (get-in new-prompt [:card :cid]) old-cid))
            ;; A stacked duplicate re-poses the SAME decision, so its choice
            ;; VALUES match (uuids differ per instance — compare labels). A
            ;; same-shaped prompt whose choice list CHANGED is a legitimate
            ;; follow-up step of a repeating ability — e.g. the engine's
            ;; repeatable break flow (#96: Brân re-asks "Break a subroutine"
            ;; minus the sub just broken, another [click] per break). Calling
            ;; that a duplicate told seats to "drain" a prompt that was
            ;; actually offering more value, 9/9 breaks in marquee 30c4a1c0.
            new-choice-values (mapv :value (when (sequential? (:choices new-prompt)) (:choices new-prompt)))
            duplicate? (and same-shape? (= new-choice-values old-choice-values))
            follow-up? (and same-shape? (not= new-choice-values old-choice-values))]
        (println (str "✅ Chose: " (core/format-choice choice)))
        (when duplicate?
          (println (str "ℹ️  Your choice RESOLVED, but an identical duplicate prompt "
                        "appeared (new instance of the same card prompt — the engine "
                        "minted copies). Answer it again to drain the stack.")))
        (when follow-up?
          (println (str "➡️  Your choice RESOLVED and " (get-in new-prompt [:card :title])
                        " is asking a follow-up: same prompt, but the choice list "
                        "CHANGED (a repeating ability — e.g. break another subroutine, "
                        "paying its cost again). Re-read the choices before answering; "
                        "answer 'Done' (if offered) to stop repeating.")))
        ;; LAST, below the choice's own report (#253): the hook can END THE TURN,
        ;; and its banner is a CONSEQUENCE of this choice landing. Printed first
        ;; it read "💡 Auto-ending turn / ⏳ Waiting for runner" with the ✅ two
        ;; lines below it, so a seat scanning for "did my thing work?" saw a turn
        ;; end before any confirmation — the natural read being that something
        ;; else ended it. Nothing above depends on the hook having run:
        ;; `new-prompt` is captured before it (see the binding), and every line
        ;; here is already inside the wait-for-prompt-change! true arm, which is
        ;; what makes printing ✅ honest — not the statement order.
        (maybe-auto-end-turn-after-prompt!)
        (core/with-cursor (cond-> {:status :success :choice choice}
                            duplicate? (assoc :duplicate-prompt true)
                            follow-up? (assoc :follow-up-prompt true))))
      (do
        (println (str "⚠️  Choice sent but the prompt did not change — NOT treating as "
                      "resolved: " (core/format-choice choice)))
        (core/with-cursor {:status :waiting-input
                           :choice choice
                           :reason "Prompt unchanged after choice — it may have been rejected (e.g. unpayable cost) or swallowed"})))))

(defn choose-option!
  "Choose from prompt by index (side-aware).
   Waits for prompt state to change after sending choice.

   For prompts of type 'select' (card-selection prompts like Mutual Favor or
   Send a Message), use `choose-card!` to pick a card. To press a NAMED meta
   button on a select prompt (e.g. \"Done\" to stop selecting), use
   `choose-value \"Done\"` — a bare index here is refused because it's ambiguous
   between the choice buttons and the selectable cards."
  [index]
  (let [client-state @state/client-state
        side (:side client-state)
        side-kw (when side (keyword (clojure.string/lower-case side)))
        prompt (get-in client-state [:game-state side-kw :prompt-state])
        prompt-type (:prompt-type prompt)
        choices (:choices prompt)
        choice (when (sequential? choices) (nth choices index nil))
        choice-uuid (:uuid choice)]
    (cond
      (value-prompt-kind prompt)
      (do (println "❌ This prompt expects a value, not a numbered button. Use choose-value <number> or choose-value \"<card title>\".")
          (core/with-cursor {:status :error :reason "Use choose-value for value prompts"}))

      ;; Select prompts need choose-card, not choose. Warn LOUDLY rather than
      ;; silently picking a meta-choice (e.g. "Done") from :choices.
      ;;
      ;; Through select-prompt-type? rather than (= "select" prompt-type): the
      ;; wire sends the string but the server sets the keyword pre-serialization
      ;; and fixtures use either, and the bare string check silently misses the
      ;; keyword form — which now matters more, because a missed :select would
      ;; fall into the choice-less arm added below rather than into this warning.
      (state/select-prompt-type? prompt-type)
      (let [selectable (:selectable prompt)
            ;; Resolve ONCE and decide from :pickable, not from the raw count.
            ;;
            ;; Round 2, found by the model consulted about a different finding
            ;; and then driven here: with ZERO selectable cards this arm still
            ;; said "use choose-card <N>", which is wrong on its face — there
            ;; is no card to index — and then printed a "Selectable cards:"
            ;; heading with nothing under it.
            ;;
            ;; Round 2 again, astra, who drove the case the first fix missed:
            ;; :selectable can be NON-empty while every entry is a PHANTOM, a
            ;; CID absent from this seat's view. The raw count said 1, so the
            ;; arm said "use choose-card <N>", and `choose-card 0` answered
            ;; "Card resolution failed". `resolve-selectable` is the thing that
            ;; already classifies pickable from phantom, and this arm already
            ;; called it to print the list — so one call feeds both decisions
            ;; rather than a second, cruder notion of "has cards" beside it.
            resolved (core/resolve-selectable selectable)
            pickable (:pickable resolved)]
        (if (seq pickable)
          (println (format "⚠️  This is a SELECT prompt (%d selectable card(s)) — use choose-card <N>, not choose <N>."
                           (count pickable)))
          (println "⚠️  This is a SELECT prompt with no card you can pick — neither choose <N> nor choose-card <N> can answer it."))
        (when (seq choices)
          (println "    To press a meta-option below (e.g. stop selecting), use choose-value \"<label>\":")
          (doseq [[i c] (map-indexed vector choices)]
            (println (format "      • %s" (:value c)))))
        (when (seq selectable)
          (println "    Selectable cards:")
          ;; Kept on :selectable, not :pickable — print-selectable! carries the
          ;; phantom warning line, and a prompt of nothing but phantoms is
          ;; exactly when a seat needs to be told that.
          (core/print-selectable! resolved "      "))
        ;; One reason, true of both branches. astra (r2 MINOR): the branch that
        ;; has just said choose-card cannot answer was still returning
        ;; "Use choose-card for select prompts" to an API caller, which the
        ;; whole-output test cannot see. Sole consumer is this call site.
        (core/with-cursor {:status :error :reason "Index refused on a select prompt"}))

      choice-uuid
      (press-choice! choice)

      ;; #134: NOTHING TO CHOOSE. This used to share the arm below and report
      ;; "Invalid choice index", which is a claim about the index when the real
      ;; fact is that there is no decision pending — and the choice list that
      ;; makes that message useful is empty here, so the seat got a bare wrong
      ;; error. Believing it, the obvious recovery is to try 1, then 2, then 3.
      ;; `prompt` already phrases this state correctly; say the same thing.
      ;;
      ;; Keyed on (nil? prompt), NOT (empty? choices). "No choices" is not "no
      ;; prompt": the engine mints a CHOICE-LESS prompt for both seats on every
      ;; run (show-run-prompts passes nil in the choices position), and :waiting
      ;; prompts have the same shape. Keying on the choices denied a live prompt
      ;; while a run-priority decision was actually owed — trading a message that
      ;; blamed the index for one that denied the prompt exists, which is the
      ;; same class of false claim relocated. (Review panel, MAJOR.)
      (nil? prompt)
      (do
        (println "❌ Nothing to choose — no prompt is pending for you.")
        (println "   (The index is not the problem; there is no decision to answer.)")
        (println "💡 Check with 'prompt'. If it's your turn, act — see 'list-playables'.")
        (core/with-cursor {:status :error :reason "No prompt to choose from"}))

      ;; A LIVE prompt that carries no choices. There IS a decision here; it just
      ;; isn't answered with `choose`. Name the verb that applies, which is also
      ;; the contradictory-continue-verb complaint in #110.
      (empty? choices)
      (let [waiting? (state/waiting-prompt-type? prompt-type)
            run? (state/run-prompt-type? prompt-type)]
        (println (format "❌ This prompt has no numbered choices — 'choose' does not apply here.%s"
                         (if-let [m (:msg prompt)] (str "\n   Prompt: " m) "")))
        (cond
          waiting?
          (println "💡 You are WAITING on the opponent. Use 'wait' until it clears; don't act through it.")

          run?
          (println (str "💡 This is a run priority window. Use 'continue' to pass priority"
                        (if (= side-kw :corp)
                          " (or 'continue --rez <ice>' at the approach-ice window)."
                          " (or fire a break / paid ability first).")))

          :else
          (println "💡 Check with 'prompt' for what this window expects; 'continue' passes priority."))
        (core/with-cursor {:status :error :reason "Prompt has no choices"}))

      ;; A real prompt, a real index, out of range. Here the original message is
      ;; exactly right, and the list below is what makes it actionable.
      :else
      (do
        (println (str "❌ Invalid choice index: " index))
        (println "    Available choices:")
        (doseq [[i c] (map-indexed vector choices)]
          (println (format "      %d. %s" i (:value c))))
        (core/with-cursor {:status :error :reason "Invalid choice index"})))))

(defn normalize-choice-text
  "Lowercase and strip [] so a paraphrase like \"Gain 3 credits\" matches the
   wire label \"Gain 3 [Credits]\" (#101: icon tokens made choose-value reject
   anything short of the exact bracketed label — both guest models hit it)."
  [s]
  (-> (str s)
      (clojure.string/lower-case)
      (clojure.string/replace #"[\[\]]" "")))

(defn choice-match-text
  "Pure: the text a seat may address this choice by.

   A card-valued choice arrives from the wire as
   {:value {:cid .. :title .. :printed-title ..}} (diffs.clj/prompt-summary),
   and the title is the only part of that a seat can see or say. Stringifying
   the whole map instead -- which is what happened before -- had two costs:
   the exact-match pass could never fire on a card, leaving the collision it
   exists to prevent unguarded on the choices most likely to collide; and the
   :cid and the map's own key names became matchable text, so `choose \"c1\"`
   or `choose \"printed-title\"` pressed a card. (Panel, Fable 5.1.)"
  [choice]
  (let [v (:value choice)]
    (cond
      (and (map? v) (:title v)) (:title v)
      (some? v) v
      :else (or (:label choice) ""))))

(defn- match-candidates
  "Pure: [index normalized-text] for every choice, or nil for a needle that
   normalizes to blank. A blank needle would substring-match EVERY label and
   silently press option 0 — no match is the honest answer (guest review)."
  [choices needle]
  (when-not (clojure.string/blank? needle)
    (map-indexed
     (fn [idx choice]
       [idx (normalize-choice-text (choice-match-text choice))])
     choices)))

(defn choice-match-index
  "Pure: index of the choice whose :value/:label matches `value-text`,
   comparing bracket-stripped lowercase text. An EXACT match wins outright,
   wherever it sits in the list; only if none is exact does the first
   SUBSTRING match answer. nil when nothing matches.

   Exact-first is #204. Naming a choice is the cure for a list that renumbers
   between calls, but first-substring-wins made naming unsafe on exactly that
   prompt: a server list carrying both \"Server 10\" and \"Server 1\" resolved
   `choose \"Server 1\"` to whichever the engine happened to list first. An
   exact label is never the wrong answer, so it cannot be stolen by a longer
   one above it. Substring stays as the fallback — it is what lets the
   paraphrase \"draw\" reach \"Draw 2 cards\" (#101)."
  [choices value-text]
  (let [needle (normalize-choice-text value-text)
        candidates (match-candidates choices needle)]
    (when (seq candidates)
      (or (first (for [[idx text] candidates :when (= text needle)] idx))
          (first (for [[idx text] candidates
                       :when (clojure.string/includes? text needle)]
                   idx))))))

(defn choice-match-ambiguity
  "Pure: the DISTINCT labels `value-text` substring-matches when none matches
   exactly, or nil when it resolves unambiguously (or not at all).

   #204 asks the client to error when the named thing is not on offer.
   Exact-first stops a longer label stealing a shorter one, but it is silent
   when nothing matches exactly: `choose \"Server 1\"` against
   [\"Server 10\" \"Server 12\"] pressed Server 10 and reported
   `✅ Chose: Server 10` -- an honest echo of an act the seat did not ask
   for, which is how #204's marquee turn was actually lost. A needle matching
   several distinct labels and none of them exactly has named nothing.

   Identical labels are excluded deliberately: two choices reading
   \"Ghost Runner\" are the same act, so pressing either is not a guess."
  [choices value-text]
  (let [needle (normalize-choice-text value-text)
        hits (->> (match-candidates choices needle)
                  (filter (fn [[_ text]] (clojure.string/includes? text needle)))
                  (map second))]
    (when (and (seq hits)
               (not-any? #(= % needle) hits)
               (> (count (distinct hits)) 1))
      (vec (distinct hits)))))

(defn number-mismatch?
  "Pure: true when `needle` matches inside `label` but the seat named a NUMBER
   that is not the label's number -- the needle ends in a digit and the label
   continues with one. \"Server 1\" against \"Server 10\" is true;
   \"Server 10\" against \"Server 10\" is false.

   Round 3 (Fable 5.1) disproved by execution the claim that this shape cannot
   be told apart from #101's paraphrase path: the number match ends MID-TOKEN,
   the paraphrase ends at a token boundary. Their rule -- refuse on any
   alphanumeric successor -- is not adopted, because it also refuses
   \"Gain 3 credit\" against \"Gain 3 [Credits]\" on the letter 's', which a
   seat would plausibly type and mean. Restricted to digits, a false refusal
   would need the seat to name a number it did not mean."
  [label needle]
  (let [l (normalize-choice-text label)
        n (normalize-choice-text needle)]
    (when-let [i (clojure.string/index-of l n)]
      (boolean
       (and (seq n)
            (Character/isDigit ^char (last n))
            (when-let [after (get l (+ i (count n)))]
              (Character/isDigit ^char after)))))))

(defn value-prompt-kind
  "The primitive-choice branches in game.core.actions/resolve-prompt."
  [prompt]
  (let [choices (:choices prompt)]
    (cond
      (contains? #{:trace "trace"} (:prompt-type prompt)) :trace
      (and (map? choices) (contains? choices :number)) :number
      (= choices "credit") :credit
      (= choices :credit) :credit
      (and (map? choices) (contains? choices :counter)) :counter
      (and (map? choices) (contains? choices :card-title)) :card-title)))

(defn value-prompt-range
  "Inclusive bounds offered by board.cljs. Nil means no trustworthy ceiling."
  [client-state prompt]
  (let [side (state/my-side-kw client-state)
        choices (:choices prompt)]
    (case (value-prompt-kind prompt)
      :trace [0 choices]
      :number [(get choices :minimum 0) (:number choices)]
      :credit [0 (get-in client-state [:game-state side :credit])]
      :counter (let [cid (get-in prompt [:card :cid])
                     card (when cid (core/find-selectable-card-by-cid
                                      cid (:game-state client-state)))]
                 [0 (or (when (:zone card)
                          (get-in card [:counter (keyword (:counter choices))])) 0)])
      nil)))

(defn heuristic-value
  "Conservative answer for a bot; the card-title predicate stays engine-owned."
  [client-state prompt]
  (let [kind (value-prompt-kind prompt)
        [lo hi] (value-prompt-range client-state prompt)]
    (case kind
      :card-title (let [preferred (if (re-find #"(?i)agenda" (str (:msg prompt)))
                                    "Project Atlas"
                                    (if (= "corp" (:side client-state)) "Sure Gamble" "Hedge Fund"))
                        allowed (get-in prompt [:choices :autocomplete])]
                    (if (contains? (:choices prompt) :autocomplete)
                      (or (some #(when (= % preferred) %) allowed) (first allowed))
                      preferred))
      (:trace :credit :counter) "0"
      :number (when (and (number? lo) (number? hi))
                (str (min hi (max lo (get-in prompt [:choices :default] 0)))))
      nil)))

(defn- choose-primitive!
  [value-text]
  (let [cs @state/client-state
        prompt (state/get-prompt cs)
        kind (value-prompt-kind prompt)
        range (value-prompt-range cs prompt)
        default (get-in prompt [:choices :default] 0)
        parsed (when (and (not= kind :card-title)
                          (re-matches #"[0-9]+" (str value-text)))
                 (try (Long/parseLong (str value-text))
                      (catch NumberFormatException _ nil)))
        choice (if (= kind :card-title) value-text parsed)
        [lo hi] range
        allowed-titles (get-in prompt [:choices :autocomplete])
        title-matches (when (and (= kind :card-title) (string? value-text))
                        (filter #(= (str/lower-case value-text)
                                    (str/lower-case %)) allowed-titles))]
    (cond
      (= kind :card-title)
      (if (not= 1 (count title-matches))
        (do (println (format "❌ %s is not a valid card title for this prompt (check autocomplete); nothing sent." value-text))
            (when (> (count title-matches) 1)
              (println "   Ambiguous case-insensitive match; nothing sent."))
            (core/with-cursor {:status :error :reason "Card title not allowed by prompt"}))
        (let [choice (first title-matches)]
          (ws/send-message! :game/action
                            {:gameid (:gameid cs) :command "choice"
                             :args {:eid (:eid prompt) :choice choice}})
          (if (wait-for-prompt-change! (:eid prompt) :old-msg (:msg prompt))
            (do (println (format "✅ Named card: %s" choice))
                (maybe-auto-end-turn-after-prompt!)
                (core/with-cursor {:status :success :choice choice}))
            (do (println (format "⚠️  %s was not accepted; prompt unchanged. Check the card restriction and try another title." choice))
                (core/with-cursor {:status :waiting-input :reason "Card title rejected"})))))

      (or (nil? parsed) (not (number? lo)) (not (number? hi))
          (< parsed lo) (> parsed hi))
      (do (println (format "❌ Choose a whole number in range %s–%s (default %s); nothing sent."
                           (or lo "?") (or hi "?") default))
          (core/with-cursor {:status :error :reason "Number outside prompt range"}))

      :else
      (do
        (ws/send-message! :game/action
                          {:gameid (:gameid cs) :command "choice"
                           :args {:eid (:eid prompt) :choice choice}})
        (if (wait-for-prompt-change! (:eid prompt) :old-msg (:msg prompt))
          (do (println (format "✅ Chose number: %d" choice))
              (maybe-auto-end-turn-after-prompt!)
              (core/with-cursor {:status :success :choice choice}))
          (do (println (format "⚠️  %d was not accepted; prompt unchanged." choice))
              (core/with-cursor {:status :waiting-input :reason "Number rejected"})))))))

(defn- choose-labelled-value!
  "Choose from prompt by matching value/label text (case-insensitive substring
   match, tolerant of [icon] brackets — see choice-match-index).
   Usage: (choose-by-value! \"steal\") or (choose-by-value! \"keep\")

   Works on `select` prompts too: the Done / decline / meta buttons live in
   :choices, so `choose-value \"Done\"` presses them by name — the only way to
   reach a select prompt's meta-option (`choose <N>` is refused there as
   ambiguous, `choose-card <N>` only picks selectable cards)."
  [value-text]
  (let [client-state @state/client-state
        side (:side client-state)
        side-kw (when side (keyword (clojure.string/lower-case side)))
        prompt (get-in client-state [:game-state side-kw :prompt-state])
        choices (:choices prompt)
        ;; SHAPE FIRST, before the matcher touches :choices. Round 2, astra:
        ;; the refusal arm below was in the right place but these two bindings
        ;; were not — it drove :choices as a Long (a trace prompt arriving
        ;; between `choose-by-value!`'s own read of the prompt and this
        ;; function's re-read of it) and got
        ;;   Don't know how to create ISeq from: java.lang.Long
        ;; out of `choice-match-ambiguity`, BEFORE the cond could refuse it.
        ;; Two reads of one state, which is #97's shape.
        labelled? (and (sequential? choices) (seq choices))
        ambiguous (when labelled? (choice-match-ambiguity choices value-text))
        candidate-idx (when (and labelled? (not ambiguous))
                        (choice-match-index choices value-text))
        ;; A named number that is not the label's number is a server that is
        ;; not on offer, not a misspelling of one. Refuse it. (Round 3.)
        wrong-number (when candidate-idx
                       (let [c (nth choices candidate-idx)]
                         (when (number-mismatch? (choice-match-text c) value-text)
                           c)))
        matching-idx (when-not wrong-number candidate-idx)]
    (cond
      ;; NOTHING TO MATCH A LABEL AGAINST. Both #340 round-1 seats drove this
      ;; independently: a run-priority window, a waiting prompt and NO prompt
      ;; at all all reach the arms below, where the :else arm printed an empty
      ;; "Available choices:" list and then named a verb `choose-option!`
      ;; refuses in exactly those states ("'choose' does not apply here").
      ;;
      ;; FIRST arm rather than a branch inside :else, so the wrong-number and
      ;; ambiguous arms inherit it too. That is what makes
      ;; `core/choices-answer-verb`'s stated precondition TRUE at every call
      ;; site instead of merely documented there — my own round-1 finding was
      ;; that the docstring claimed more than the callers established.
      ;;
      ;; The advice names no answering verb and does not say which state this
      ;; is: `prompt` is correct for all three, and the three differ in what
      ;; comes next (continue / wait / nothing pending). `choose-option!`
      ;; already discriminates them for its own verb; duplicating that cond
      ;; here would be a second definition of it.
      (not labelled?)
      (do
        (println (format "❌ No labelled choices to match \"%s\" against." value-text))
        (println "   → Use 'prompt' to see what this window expects.")
        (core/with-cursor {:status :error :reason "Prompt has no choices"}))

      wrong-number
      (do
        (println (format "\u274c \"%s\" is not on offer here \u2014 nothing pressed."
                         value-text))
        (println "   The closest label names a different number:")
        (println (str "      " (core/format-choice wrong-number)))
        ;; MEASURED LIMIT (astra, round 2), not fixed here: a title carrying
        ;; LITERAL double quotes — Cerberus "Lady" H1 is a real card — cannot be
        ;; substituted into these quotes as printed. Bash folds
        ;; `choose-value "Cerberus "Lady" H1"` into the single word
        ;; `Cerberus Lady H1`. Usually that matches nothing and the client says
        ;; so. NOT ALWAYS, and a draft here claimed otherwise: an advisor pass
        ;; drove a third option named `Cerberus Lady H1 (other)` and the
        ;; stripped argument PRESSED IT. So this is a wrong-press path, not
        ;; merely an unusable hint. Filed as #351; the index fallback on the
        ;; ambiguous arm below is what a seat can still reach for.
        (println "   \u2192 Give the FULL label: choose-value \"<label>\"")
        (core/with-cursor {:status :error :reason "Named number is not on offer"}))

      ;; #204: press nothing rather than guess. Guessing here is how the
      ;; marquee turn was lost -- the wrong server was run and the echo
      ;; faithfully reported the wrong server.
      ambiguous
      (do
        (println (str "❌ \"" value-text "\" matches " (count ambiguous)
                      " different choices — nothing pressed."))
        (println "   It could have meant:")
        (doseq [[idx choice] (map-indexed vector choices)]
          (when (some #(= % (normalize-choice-text (choice-match-text choice))) ambiguous)
            (println (str "      " idx ". " (core/format-choice choice)))))
        ;; BOTH halves here, unlike the wrong-number arm above: this one
        ;; prints the candidates WITH their indices, so the index fallback is
        ;; actionable — and an advisor pass drove why that matters. With titles
        ;; carrying literal double quotes (Cerberus "Lady" H1 and Cerberus
        ;; "Rex" H2 are both real cards) the label path cannot be typed from
        ;; this advice at all, and the index still can. Round 2 removed the
        ;; index half, which over-corrected a round-1 finding that had only
        ;; asked for the LABEL half to come back. Type-keyed, because
        ;; `choose <N>` is refused on a select prompt — the whole of #340.
        (println (str "   → Give the full label, or press the one you meant with: "
                      (core/choices-answer-verb (:prompt-type prompt))))
        (core/with-cursor {:status :error :reason "Ambiguous choice label"}))

      matching-idx
      (let [chosen (nth choices matching-idx)
            exact? (= (normalize-choice-text (choice-match-text chosen))
                      (normalize-choice-text value-text))]
        ;; #204, fresh delta seat: the ambiguity refusal above needs TWO or more
        ;; candidates. With exactly one, `choose "Server 1"` against
        ;; ["Server 10"] pressed Server 10 and reported it as a plain success.
        ;; It cannot simply refuse ACROSS THE BOARD: for a word near-miss
        ;; ("trash the top" -> "Trash the top card") this is #101's paraphrase
        ;; path and refusing would break it, so the resolution stands and the
        ;; inexactness is SAID -- #204's other ask, make a mis-pick visible
        ;; immediately rather than three commands later.
        ;;
        ;; Round 2 of this review claimed here that the "Server 1" -> "Server
        ;; 10" case was INDISTINGUISHABLE from that paraphrase. It is not, and
        ;; a seat disproved it by execution rather than argument: the number
        ;; match ends mid-token. That case is refused above by
        ;; number-mismatch?, and only the genuinely ambiguous-by-shape
        ;; near-miss reaches this warning.
        (when-not exact?
          (println (format "⚠️  \"%s\" is not an exact label here — resolving to \"%s\"."
                           value-text (core/format-choice chosen)))
          (println "   If that is not what you meant, the full labels are in `prompt`."))
        (press-choice! chosen))

      :else
      (do
        (println (str "❌ No choice matching \"" value-text "\" found"))
        (println "Available choices:")
        (doseq [[idx choice] (map-indexed vector choices)]
          (println (str "  " idx ". " (core/format-choice choice))))
        (println (str "   → Press the choice you meant with: " (core/choices-answer-verb (:prompt-type prompt))))
        (core/with-cursor {:status :error :reason "No matching choice"})))))

(defn choose-by-value!
  "Answer a primitive value prompt or match a named choice button."
  [value-text]
  (if (value-prompt-kind (state/get-prompt))
    (choose-primitive! value-text)
    (choose-labelled-value! value-text)))

(defn- payment-progress
  "Report a per-credit payment step honestly, or nil if this wasn't one.

   `before` is the (core/credit-payment-prompt …) reading taken BEFORE the
   selection was sent; the current prompt supplies the after-reading. A payment
   prompt that is GONE means the cost settled, so the remainder was paid.

   Without this, a pay-all call that settled a 5-credit cost still printed
   '📇 Selected card: Overclock (index 0)' — true but useless for deciding
   whether another call is owed, which is exactly the question the per-credit
   prompt leaves open (#104, #110)."
  [before]
  (when before
    (let [after (core/credit-payment-prompt (:msg (state/get-prompt)))
          ;; Is the prompt still the SAME cost, or has the engine moved on to a
          ;; new one? An ability with two credit costs back to back shows a
          ;; second "0 of N" prompt, and naively diffing the counters against a
          ;; before-reading of "2 of 2" yields "Paid -2 [Credits]". Same cost
          ;; requires the same target AND a counter that did not go backwards.
          same-cost? (and after
                          (= (:target after) (:target before))
                          (>= (:paid after) (:paid before)))
          ;; Not the same cost (or no payment prompt left) ⇒ the one we were on
          ;; is finished, so everything that was outstanding on it got paid.
          paid-now (if same-cost?
                     (- (:paid after) (:paid before))
                     (- (:target before) (:paid before)))
          owed (if same-cost? (:remaining after) 0)]
      ;; "[Credits]" is the game's credit ICON, not a word: the engine writes it
      ;; unpluralised at every count ("1 [Credits] from bad publicity"), and the
      ;; prompt we are echoing says "(0 of 2 [Credits])". Pluralising it to
      ;; "[Credit]s" would emit a token the game never produces.
      (str (format "💳 Paid %d [Credits]" paid-now)
           (if (pos? owed)
             (format " — %d [Credits] still owed; choose another source (add --all to pay from one source until the cost is met)." owed)
             " — cost settled.")))))

(defn choose-card!
  "Choose a card from selectable cards in current prompt by index.
   Used for select prompts like 'Send a Message' (choose card to trash).

   Usage: (choose-card! 0)        ; Select first selectable card
          (choose-card! 2)        ; Select third selectable card
          (choose-card! 0 true)   ; PAY-ALL: take every remaining credit from
                                  ; this source in one call

   `pay-all?` is the seat's version of the human UI's shift-click. On the
   engine's per-credit payment prompt it keeps taking credits from the chosen
   source until the COST is met, so one call replaces one-call-per-credit
   (#104 Overclock ×5, #110 Unity ×2). It pays what is needed, not the card's
   whole balance — pick-credit-providing-cards exits at
   (<= target-count counter-count), so a richer source keeps the difference
   (pinned by game.ai-pay-all-test). It is
   inert on every other prompt — only pick-credit-providing-cards reads the
   flag — so passing it where it does nothing costs a redundant selection, not a
   wrong one."
  ([index] (choose-card! index false))
  ([index pay-all?]
   (let [client-state @state/client-state
         side-str (:side client-state)
         side (when side-str (keyword (clojure.string/lower-case side-str)))
         prompt (get-in client-state [:game-state side :prompt-state])
         selectable (:selectable prompt)
         eid (:eid prompt)]
     (cond
       ;; choose-card resolves a card-targeting prompt. The canonical wire type is
       ;; "select", but some engine prompts (e.g. Mutual Favor's stack search) carry
       ;; :selectable cards under a different :prompt-type ("other"). Gate on the
       ;; PRESENCE of selectable cards, not the type string, so choose-card works
       ;; wherever there are cards to pick — and steer text-choice prompts to
       ;; `choose` rather than the misleading "No select prompt active". (backlog #3)
       (empty? selectable)
       (do
         (if (and prompt (sequential? (:choices prompt)) (seq (:choices prompt)))
           (do (println "❌ This prompt has text choices, not selectable cards.")
               (println (str "   → Use 'prompt' to see the choices, then: " (core/choices-answer-verb (:prompt-type prompt)))))
           (println "❌ No selectable cards in current prompt"))
         (when prompt
           (println (format "   Current prompt type: %s" (:prompt-type prompt))))
         (core/with-cursor {:status :error :reason "No selectable cards"}))

       (not (< -1 index (count selectable)))
       (do
         (println (format "❌ Invalid index: %d (only %d selectable cards, use 0-%d)"
                          index (count selectable) (dec (count selectable))))
         (core/with-cursor {:status :error :reason "Invalid index"}))

       :else
       (let [cid-or-card (nth selectable index)
             ;; Selectable can be CID strings or card maps - resolve CIDs to cards.
             ;; Use the selectable-aware resolver so a FACE-DOWN card at a breach
             ;; (title-less in the Runner's view) still resolves — the title-gated
             ;; find-card-by-cid dropped it and wedged multi-card remote breaches. (#70)
             card (if (string? cid-or-card)
                    (core/find-selectable-card-by-cid cid-or-card)
                    cid-or-card)]
         ;; Card-shape guard mirrors resolve-selectable: a real pick has :title OR
         ;; :zone. This keeps a raw junk map that the engine might drop directly
         ;; into :selectable from reaching select-card! by index. (#70 review)
         (if (and (map? card) (or (:title card) (:zone card)))
           ;; Don't claim success before the prompt confirms registration: print
           ;; the confirmation only AFTER the prompt moves. A non-select prompt
           ;; that doesn't move means choose-card was the WRONG verb (the engine
           ;; wanted a text choice) — error + steer to `choose`, instead of the
           ;; old "📇 Selecting card …" + spurious :success on a stall. (issue #40)
           (let [select? (state/select-prompt-type? (:prompt-type prompt))
                 ;; Captured BEFORE the send: the success branch diffs it against
                 ;; the post-send prompt to report credits actually paid.
                 pay-before (core/credit-payment-prompt (:msg prompt))]
             (ws/select-card! card eid pay-all?)
             (cond
               ;; Prompt moved → selection registered and resolved. Only here is it
               ;; safe to run the auto-end-turn hook (a partial multi-select leaves
               ;; the prompt put — see the select? branch). (#18 tail)
               (wait-for-prompt-change! eid :old-msg (:msg prompt))
               (do
                 ;; On a payment prompt "Selected card: X" understates what
                 ;; happened — with pay-all? one call can settle the whole cost.
                 ;; Report the credits, and say plainly whether more are owed.
                 (if-let [paid (payment-progress pay-before)]
                   (println paid)
                   (println (format "📇 Selected card: %s (index %d)" (core/format-selectable-card card) index)))
                 (maybe-auto-end-turn-after-prompt!)
                 (core/with-cursor {:status :success :card card}))

               ;; Unchanged but a genuine multi-select toggle (discard-to-N): the
               ;; server accumulates selections to :max and only then resolves.
               ;; wait-for-prompt-change! already printed the multi-choose tip.
               select?
               (do
                 (println (format "📇 Toggled card: %s (index %d) — more selections needed"
                                  (core/format-selectable-card card) index))
                 (core/with-cursor {:status :success :card card}))

               ;; Unchanged on a NON-select prompt: choose-card is the wrong verb
               ;; here (this prompt resolves by text choice). (issue #40)
               :else
               (do
                 (println (format "↪️  choose-card %d did not register — this prompt isn't a card-select."
                                  index))
                 (if (and (sequential? (:choices prompt)) (seq (:choices prompt)))
                   (println "   → It's a numbered CHOICE prompt. Use:  choose <N>")
                   (println "   → Use 'prompt' to inspect, then choose / choose-value."))
                 (core/with-cursor {:status :error
                                    :reason "Not a card-select prompt — use choose"}))))
           (let [{:keys [pickable]} (core/resolve-selectable selectable)
                 pickable-idxs (map :idx pickable)]
             (println (format "❌ Index %d isn't a card you can select — it's hidden/opponent (not in your view)." index))
             (if (seq pickable-idxs)
               (println (format "   Selectable indices: %s. Use 'prompt' to see them by name."
                                (clojure.string/join ", " pickable-idxs)))
               (println "   No selectable cards resolve from this seat — use 'prompt' / choose-value for meta-options."))
             (core/with-cursor {:status :error :reason "Card resolution failed"}))))))))

(defn- find-card-in-selectable
  "Find a card in the selectable list by name (case-insensitive substring match).
   Returns the resolved card map or nil."
  [card-name selectable]
  (let [name-lower (clojure.string/lower-case (str card-name))]
    (first
     (keep (fn [cid-or-card]
             (let [card (if (string? cid-or-card)
                          (core/find-card-by-cid cid-or-card)
                          cid-or-card)]
               (when (and card
                          (clojure.string/includes?
                           (clojure.string/lower-case (str (:title card)))
                           name-lower))
                 card)))
           selectable))))

(defn multi-choose!
  "Select multiple cards from a select prompt (e.g., discard to hand size).
   Cards can be specified by name (substring match) or index.

   Usage: (multi-choose! \"Hedge Fund\" \"IPO\" \"Rashida\")    ; By name
          (multi-choose! 0 1 2 3)                              ; By index
          (multi-choose! \"Hedge Fund\" 1 \"IPO\")             ; Mixed

   The prompt auto-resolves when enough cards are selected."
  [& card-refs]
  (let [client-state @state/client-state
        side-str (:side client-state)
        side (when side-str (keyword (clojure.string/lower-case side-str)))
        prompt (get-in client-state [:game-state side :prompt-state])
        selectable (:selectable prompt)
        eid (:eid prompt)]
    (cond
      ;; Gate on the PRESENCE of selectable cards, not the :prompt-type string,
      ;; so multi-choose works on card-targeting prompts that aren't typed
      ;; "select" (mirrors choose-card!; see backlog #3).
      (empty? selectable)
      (do
        (if (and prompt (sequential? (:choices prompt)) (seq (:choices prompt)))
          (do (println "❌ This prompt has text choices, not selectable cards.")
              (println (str "   → Use 'prompt' to see the choices, then: " (core/choices-answer-verb (:prompt-type prompt)))))
          (println "❌ No selectable cards in current prompt"))
        (when prompt
          (println (format "   Current prompt type: %s" (:prompt-type prompt))))
        (core/with-cursor {:status :error :reason "No selectable cards"}))

      (empty? card-refs)
      (do
        (println "❌ No cards specified")
        (println "   Usage: (multi-choose! \"Card Name\" \"Another Card\" ...)")
        (println "      or: (multi-choose! 0 1 2 ...)  ; by index")
        (core/with-cursor {:status :error :reason "No cards specified"}))

      :else
      (let [;; Resolve selectable CIDs to cards upfront. Use the selectable-aware
            ;; resolver so a title-less FACE-DOWN card at a breach still
            ;; index-selects, mirroring choose-card! (#70). Name matching against
            ;; such a card is impossible anyway (no title), so this only affects
            ;; by-index selection, which is what we want.
            resolved-selectable (map (fn [cid-or-card]
                                       (if (string? cid-or-card)
                                         (core/find-selectable-card-by-cid cid-or-card)
                                         cid-or-card))
                                     selectable)
            ;; Track cards to select - find each referenced card
            cards-to-select
            (reduce
             (fn [acc card-ref]
               (cond
                 ;; By index
                 (number? card-ref)
                 (if (< -1 card-ref (count selectable))
                   (let [card (nth resolved-selectable card-ref)]
                     (if card
                       (conj acc {:card card :ref card-ref})
                       (do (println (format "⚠️  Could not resolve card at index %d" card-ref))
                           acc)))
                   (do (println (format "⚠️  Invalid index: %d" card-ref))
                       acc))

                 ;; By name
                 (string? card-ref)
                 (if-let [card (find-card-in-selectable card-ref resolved-selectable)]
                   (conj acc {:card card :ref card-ref})
                   (do (println (format "⚠️  No selectable card matching: %s" card-ref))
                       acc))

                 :else
                 (do (println (format "⚠️  Invalid card reference: %s" card-ref))
                     acc)))
             []
             card-refs)]

        (if (empty? cards-to-select)
          (do
            (println "❌ No valid cards found to select")
            (core/with-cursor {:status :error :reason "No valid cards found"}))
          (let [select? (state/select-prompt-type? (:prompt-type prompt))]
            (println (format "📇 Selecting %d card(s)..." (count cards-to-select)))
            (doseq [{:keys [card ref]} cards-to-select]
              (println (format "   → %s" (core/format-selectable-card card)))
              (ws/select-card! card eid)
              (Thread/sleep core/short-delay))
            ;; Don't claim completion before the prompt confirms it. Only report
            ;; success once the prompt actually moves/resolves. If it stays put the
            ;; selection did NOT resolve — saying "Selection complete" there is the
            ;; misleading-output bug that drove a marquee discard-to-5 misplay
            ;; (cards still in hand, prompt still open). Mirrors choose-card! (#40).
            (cond
              (wait-for-prompt-change! eid :old-msg (:msg prompt))
              (do
                (println "✅ Selection complete")
                (core/with-cursor {:status :success :selected (count cards-to-select)}))

              ;; Select-type prompt still open: cards were toggled but :max not yet
              ;; reached. wait-for-prompt-change! already printed the steer.
              select?
              (do
                (println (format "⏳ %d card(s) toggled but the prompt is still open — selection not resolved."
                                (count cards-to-select)))
                (println "   → Select the remaining card(s), or use choose-value \"Done\" if the count is already right.")
                (core/with-cursor {:status :waiting-input :selected (count cards-to-select)}))

              ;; Non-select prompt that didn't move: multi-choose was the wrong verb.
              :else
              (do
                (println "↪️  multi-choose did not register — this prompt isn't a card-select.")
                (if (and (sequential? (:choices prompt)) (seq (:choices prompt)))
                  (println "   → It's a numbered CHOICE prompt. Use:  choose <N>")
                  (println "   → Use 'prompt' to inspect, then choose / choose-value."))
                (core/with-cursor {:status :error
                                   :reason "Not a card-select prompt — use choose"})))))))))

;; ============================================================================
;; Mulligan
;; ============================================================================

(def ^:private mulligan-sync-wait-checks
  "How many polling checks (~500ms each) keep-hand/mulligan wait for an opening
   prompt to appear when NONE is cached yet. Only fires on a genuinely-empty
   prompt-state (e.g. the brief window right after a client reconnect, before the
   initial game-state has synced). The far more common 'no mulligan prompt' cause
   — the opponent hasn't finished their own mulligan yet — leaves a 'waiting'
   prompt in cache, so get-prompt returns non-nil and this wait is skipped.
   4 checks ≈ 2s."
  4)

(defn- waiting-for-opponent-mulligan?
  "True when `prompt` is the opening-mulligan 'waiting for opponent to keep hand
   or mulligan' window. The Corp resolves its opening mulligan first, so a Runner
   that calls keep-hand/mulligan before the Corp has decided genuinely has no
   mulligan prompt yet — just this waiting one. Detecting it lets us say 'wait for
   them' instead of the misleading 'No mulligan prompt active'.

   Delegates to ai-state's matcher rather than re-inlining the regex — #87 was
   caused by exactly this predicate existing in more than one place."
  [prompt]
  (state/mulligan-wait-prompt? prompt))

(defn keep-hand
  "Keep hand during mulligan"
  []
  (let [prompt (or (state/get-prompt)
                   (core/wait-for-prompt mulligan-sync-wait-checks))
        prompt-type (:prompt-type prompt)
        client-state @state/client-state
        side-str (:side client-state)
        ;; Normalize side to lowercase to match game state keys (:runner, :corp)
        side (when side-str (keyword (clojure.string/lower-case side-str)))
        hand (get-in client-state [:game-state side :hand])
        hand-size (count hand)]
    (if (and prompt (or (= "mulligan" prompt-type) (= :mulligan prompt-type)))
      ;; Mulligan prompts are just normal choice prompts
      ;; Option 0 is always "Keep", option 1 is always "Mulligan"
      (do
        (println (str "✅ Kept starting hand (" hand-size " cards)"))
        ;; Show card text for each card in hand (first time only)
        (doseq [card hand]
          (core/show-card-on-first-sight! (:title card)))
        (choose-option! 0)
        (core/with-cursor
          {:status :success
           :data {:action :keep-hand}}))
      (if (waiting-for-opponent-mulligan? prompt)
        (do
          (println "⏳ Opponent hasn't finished their opening mulligan yet (Corp decides first).\n   Wait for them to keep/mulligan, then run keep-hand again.")
          (core/with-cursor
            {:status :error
             :reason "Opponent mulligan pending"}))
        (do
          (println "⚠️  No mulligan prompt active")
          (core/with-cursor
            {:status :error
             :reason "No mulligan prompt active"}))))))

(defn mulligan
  "Mulligan (redraw) hand"
  []
  (let [prompt (or (state/get-prompt)
                   (core/wait-for-prompt mulligan-sync-wait-checks))
        prompt-type (:prompt-type prompt)
        client-state @state/client-state
        side-str (:side client-state)
        ;; Normalize side to lowercase to match game state keys (:runner, :corp)
        side (when side-str (keyword (clojure.string/lower-case side-str)))
        hand-size (count (get-in client-state [:game-state side :hand]))]
    (if (and prompt (or (= "mulligan" prompt-type) (= :mulligan prompt-type)))
      ;; Mulligan prompts are just normal choice prompts
      ;; Option 0 is always "Keep", option 1 is always "Mulligan"
      (do
        (println (str "🔄 Mulligan - redrawing " hand-size " cards"))
        (choose-option! 1)
        ;; Wait for state to update with new hand
        (Thread/sleep core/standard-delay)
        ;; Show card text for each card in new hand (first time only)
        (let [new-hand (get-in @state/client-state [:game-state side :hand])]
          (doseq [card new-hand]
            (core/show-card-on-first-sight! (:title card))))
        (core/with-cursor
          {:status :success
           :data {:action :mulligan}}))
      (if (waiting-for-opponent-mulligan? prompt)
        (do
          (println "⏳ Opponent hasn't finished their opening mulligan yet (Corp decides first).\n   Wait for them to keep/mulligan, then run mulligan again.")
          (core/with-cursor
            {:status :error
             :reason "Opponent mulligan pending"}))
        (do
          (println "⚠️  No mulligan prompt active")
          (core/with-cursor
            {:status :error
             :reason "No mulligan prompt active"}))))))

(defn auto-keep-mulligan
  "Automatically handle mulligan by keeping hand"
  []
  (loop [checks 0]
    (when (< checks 20)
      (Thread/sleep core/short-delay)
      (let [prompt (state/get-prompt)
            prompt-type (:prompt-type prompt)]
        (if (and prompt (or (= "mulligan" prompt-type) (= :mulligan prompt-type)))
          (keep-hand)
          (recur (inc checks)))))))

;; ============================================================================
;; Discard Handling
;; ============================================================================

(defn discard-to-hand-size!
  "Discard cards down to maximum hand size
   Auto-detects side and discards until at or below max hand size.

   Returns the number discarded (0 when there was genuinely nothing to do), or
   NIL when it declined because the state is unreadable — no side, no board, or
   a discard prompt on a board that reports no max hand size (#127). Callers in
   autonomous loops must branch on that: 0 is truthy in Clojure, nil is not, so
   `(some? (discard-to-hand-size!))` is 'this prompt is dealt with'."
  []
  (let [client-state @state/client-state
        side (state/my-side-kw client-state)]
    (if (nil? side)
      ;; #127: "No cards to discard" is a lie here — we have no seat to discard
      ;; FROM. Say which of the two it is rather than reporting a clean no-op.
      (do
        ;; #142: `board?`, not truthiness — a raw diff vector in :game-state
        ;; would otherwise be reported to the seat as "a board is still cached".
        (println (if (state/board? (:game-state client-state))
                   ;; #323 was the bare 'resync' here. Round-1 panel F14: this
                   ;; is the same sideless-with-board state as refuse-no-seat!,
                   ;; so the same answer: no resync in any form, and no claim
                   ;; about what another surface would print.
                   ;; A runnable resync here is #321's round-2 MAJOR for a
                   ;; leftover board under an unstarted lobby's :gameid, and for
                   ;; a spectator it acquires a seat's side.
                   ;; Round-2 panel: "'status' says whether a seat is coming"
                   ;; was false. No claim about another surface's output.
                   "❌ This client has no side, so there is no hand to discard from (a board is still cached, but there is no seat to discard for)."
                   "❌ Not in a game — nothing to discard."))
        nil)
      (let [discarded (ws/handle-discard-prompt! side)]
        (when (= 0 discarded)
          (println "No cards to discard"))
        discarded))))

(defn discard-specific-cards!
  "Discard specific cards by index positions

   Usage: (discard-specific-cards! [0 2 4])  ; Discard cards at indices 0, 2, 4"
  [indices]
  (let [client-state @state/client-state
        side-str (:side client-state)
        side (when side-str (keyword (clojure.string/lower-case side-str)))
        gs (state/get-game-state)
        prompt (get-in gs [side :prompt-state])
        hand (get-in gs [side :hand])]
    (if (and (= "select" (:prompt-type prompt))
             (seq indices))
      (let [cards-to-discard (map #(nth hand % nil) indices)
            valid-cards (filter some? cards-to-discard)]
        (doseq [card valid-cards]
          (ws/select-card! card (:eid prompt))
          (Thread/sleep core/quick-delay))
        (core/with-cursor {:status :success :discarded (count valid-cards)}))
      (do
        (println "❌ No discard prompt active or no indices provided")
        (core/with-cursor {:status :error :reason "No discard prompt or no indices"})))))

(def select-register-timeout-ms
  "How long send-discard-plan! waits for one select to show up in client state
   before it sends the next card."
  3000)

(defn- discard-count-required
  "How many cards a discard prompt wants in total, from its message, or nil when it
   does not say. The wire does not carry the engine's :max (diffs.clj prompt-keys);
   the end-of-turn prompt reads \"Discard down to N card(s)\" (turns.clj), so the
   count is hand size minus N, clamped as the engine clamps. \"Choose N cards to
   discard\" (Harvester, SYN Attack) says N outright."
  [prompt hand-count]
  (let [msg (str (:msg prompt))]
    (if-let [[_ n] (re-find #"(?i)discard down to (-?\d+)" msg)]
      ;; Mirror turns.clj exactly: :max (- cur-hand-size (max hand-size 0)). A
      ;; negative hand size means the whole hand, not hand + |N| (#203 panel).
      (max 0 (- hand-count (max 0 (Long/parseLong n))))
      (when-let [[_ n] (re-find #"(?i)choose (\d+) cards? to discard" msg)]
        (Long/parseLong n)))))

(defn- plan-discard
  "Settle EVERY named card against the whole prompt before anything is sent (#203).
   Returns {:to-send [cards]} or {:error [lines]}. Pure.

   `required` is how many cards the prompt wants in total, or nil when the prompt
   does not say (see discard-count-required).

   Names are exact titles (case/diacritic-blind), never substrings. The engine's
   select TOGGLES and resolves the moment :max cards are selected, so:
     - a named copy the wire already marks :selected counts toward the request and
       is not re-sent (re-sending deselects it);
     - a selected card nobody named, or one this seat cannot see, is a conflict —
       it would be discarded too;
     - naming more copies than there are, or a title that is not there, sends
       nothing;
     - asking for more than `required` (counting what is already selected) sends
       nothing: the extra select would land after the prompt resolved, and on an
       unknown eid the engine's select answers the NEXT pending selection instead;
     - with no `required`, more than one card to send is a guess, so it sends nothing.
   Loose, copy-by-copy resolution discarded the wrong card in several ways across
   review rounds; these are the rules that replaced it."
  [names cards required]
  (let [titled (filter :title cards)
        by-title (group-by #(core/fold-card-name (:title %)) titled)
        order (distinct (map core/fold-card-name names))
        wanted (frequencies (map core/fold-card-name names))
        typed (into {} (map (juxt core/fold-card-name identity)) (reverse names))
        spell (fn [k] (or (:title (first (by-title k))) (typed k)))
        quote-all (fn [ks] (clojure.string/join ", " (map #(str "\"" (spell %) "\"") ks)))
        unknown (remove by-title order)
        short (filter #(< (count (by-title %)) (wanted %)) (filter by-title order))
        over (filter #(> (count (filter :selected (by-title %))) (wanted %)) (filter by-title order))
        stray (remove #(contains? wanted (core/fold-card-name (:title %))) (filter :selected titled))
        unseen-selected (filter #(and (:selected %) (not (:title %))) cards)
        selected-total (count (filter :selected cards))
        hand-line (str "   Discardable: "
                       (clojure.string/join ", " (sort (distinct (map :title titled)))))
        to-send (vec (mapcat (fn [k]
                               (let [copies (by-title k)
                                     already (count (filter :selected copies))]
                                 (take (- (wanted k) already) (remove :selected copies))))
                             order))]
    (cond
      (seq unknown)
      {:error [(str "❌ Not the exact title of a card you can discard: " (quote-all unknown)
                    " — nothing discarded.")
               hand-line]}

      (seq short)
      {:error [(str "❌ You named more copies than you hold: "
                    (clojure.string/join ", " (map #(format "%d × %s (you have %d)" (wanted %) (spell %)
                                                           (count (by-title %)))
                                                   short))
                    " — nothing discarded.")
               hand-line]}

      (seq unseen-selected)
      {:error ["❌ A card this seat cannot see is already selected on this prompt — the engine would discard it too. Run `prompt` to inspect it. Nothing discarded."]}

      (seq stray)
      {:error [(str "❌ Already selected on this prompt but not in your list: "
                    (clojure.string/join ", " (map :title stray))
                    " — the engine would discard it too. Name it as well, or toggle it off with choose-card. Nothing discarded.")]}

      (seq over)
      {:error [(str "❌ More copies are already selected than you named: " (quote-all over)
                    " — toggle the extra off with choose-card. Nothing discarded.")]}

      (and required (> (+ selected-total (count to-send)) required))
      {:error [(if (zero? required)
                 "❌ By your cached hand this prompt wants no more cards, so the cache is stale — nothing discarded. Run `status` to resync, then retry."
                 (format "❌ This prompt wants %d card(s)%s; you named %d — nothing discarded."
                         required
                         (if (pos? selected-total) (format " (%d already selected)" selected-total) "")
                         (count names)))]}

      (and (nil? required) (> (count to-send) 1))
      {:error ["❌ This prompt does not say how many cards it wants, so `discard` takes one card at a time here — name one card and re-run. Nothing discarded."]}

      :else
      {:to-send to-send})))

(defn- await-select-registered!
  "After one select, wait until client state shows it: :registered when the card is
   now :selected, :prompt-moved when the prompt is gone or replaced, :timeout
   otherwise. The cached :eid lags the engine, so another select is only safe once
   the previous one is visible (#203 panel)."
  [eid cid]
  (loop [waited 0]
    (let [prompt (state/get-prompt)
          side (state/my-side-kw @state/client-state)
          card (some #(when (= cid (:cid %)) %) (get-in (state/get-game-state) [side :hand]))]
      (cond
        (or (nil? prompt) (not= eid (:eid prompt))) :prompt-moved
        (:selected card) :registered
        (>= waited select-register-timeout-ms) :timeout
        :else (do (Thread/sleep 25) (recur (+ waited 25)))))))

(defn- send-discard-plan!
  "Send a settled discard plan one select at a time. Each card after the first goes
   only once the previous select is visible in client state, and sending stops if
   the prompt has moved: a select sent into a resolved prompt is answered by the
   engine's next pending selection. Reports only what the prompt confirms."
  [prompt to-send]
  (let [eid (:eid prompt)
        select? (state/select-prompt-type? (:prompt-type prompt))]
    (if (empty? to-send)
      (do
        (println "ℹ️  Every named card is already selected — nothing to send.")
        (core/with-cursor {:status :success :selected 0}))
      (let [_ (println (format "📇 Discarding %d card(s)..." (count to-send)))
            {:keys [sent stop]}
            (reduce (fn [{:keys [sent]} card]
                      (let [wait (when (pos? sent)
                                   (await-select-registered! eid (:cid (nth to-send (dec sent)))))]
                        (if (and wait (not= :registered wait))
                          (reduced {:sent sent :stop wait})
                          (do
                            (println (format "   → %s" (core/format-selectable-card card)))
                            (ws/select-card! card eid)
                            {:sent (inc sent) :stop nil}))))
                    {:sent 0 :stop nil}
                    to-send)]
        (cond
          (= :timeout stop)
          (do
            (println (format "⚠️  Selected %d of %d card(s), then stopped: that select was not confirmed within %dms (it may already have resolved the prompt), and another select could land on a different prompt."
                             sent (count to-send) select-register-timeout-ms))
            (println "   Run `prompt` to see what is selected, then name the rest.")
            (core/with-cursor {:status :error
                               :reason "Select not confirmed; stopped before sending the rest"
                               :selected sent}))

          (= :prompt-moved stop)
          (do
            (println (format "⚠️  The discard prompt resolved after %d of %d card(s); the rest were NOT sent."
                             sent (count to-send)))
            (println "   Run `status` to see what was discarded.")
            (core/with-cursor {:status :error
                               :reason "Prompt resolved before every named card was sent"
                               :selected sent}))

          (wait-for-prompt-change! eid :old-msg (:msg prompt))
          (do
            (println "✅ Discard complete")
            (core/with-cursor {:status :success :selected sent}))

          select?
          (do
            (println (format "⏳ %d card(s) toggled but the discard prompt is still open — it wants more cards." sent))
            (println "   Run `prompt` to see how many, then name the rest.")
            (core/with-cursor {:status :waiting-input :selected sent}))

          :else
          (do
            (println "↪️  The selection did not register — run `prompt` to inspect.")
            (core/with-cursor {:status :error :reason "Discard selection did not register"})))))))

(defn discard-by-names!
  "Answer an open discard-from-hand prompt by card NAME.
   Repeat a name to discard several copies: (discard-by-names! [\"Sure Gamble\" \"Sure Gamble\"])

   Usage: (discard-by-names! [\"Sure Gamble\" \"Diesel\"])

   This used to refuse on every select prompt (\"Use choose-card …\") and error on
   everything else, so it had no path that discarded anything — the end-of-turn
   discard it exists for was always refused, and two models on both sides reached
   for it first (#203). Names are settled by plan-discard (exact titles, the whole
   prompt at once) and sent by send-discard-plan!.

   Only a prompt whose pickable cards are all IN HAND and whose message says
   discard is answered: install-from-hand and reveal prompts also pick hand cards
   (~115 engine prompts choose {:card in-hand?}), and a select over installed cards
   (Send a Message's trash) is not a discard at all."
  [card-names]
  (let [names-vec (if (vector? card-names) card-names [card-names])
        side (state/my-side-kw @state/client-state)
        prompt (get-in (state/get-game-state) [side :prompt-state])
        cards (map :card (:pickable (core/resolve-selectable (:selectable prompt))))
        in-hand? (fn [card] (= "hand" (some-> card :zone first name)))
        ;; The EOT prompt reads "Discard down to N cards" (turns.clj).
        discard-msg? (re-find #"(?i)discard" (str (:msg prompt)))]
    (cond
      (and (seq cards) (every? in-hand? cards) discard-msg?)
      (let [hand-count (count (get-in (state/get-game-state) [side :hand]))
            {:keys [error to-send]} (plan-discard names-vec cards
                                                  (discard-count-required prompt hand-count))]
        (if error
          (do
            (doseq [line error] (println line))
            (core/with-cursor {:status :error :reason "Named cards do not fit the discard prompt"}))
          (send-discard-plan! prompt to-send)))

      (and (seq cards) (every? in-hand? cards))
      (do
        (println (format "❌ The open prompt (\"%s\") picks cards from your hand, but it is not a discard." (:msg prompt)))
        (println "   Run `prompt` to see it, then answer with choose-card <index> / multi-choose.")
        (core/with-cursor {:status :error :reason "Open prompt is not a discard"}))

      (seq cards)
      (do
        (println "❌ The open prompt selects cards that are NOT in your hand — `discard` only answers a discard-from-hand prompt.")
        (println "   Run `prompt` to see it, then answer with choose-card <index> / multi-choose.")
        (core/with-cursor {:status :error :reason "Open prompt is not a discard from hand"}))

      (seq (:selectable prompt))
      (do
        (println "❌ A prompt is open, but none of its selectable cards are visible from this seat.")
        (println "   Run `prompt` to inspect it.")
        (core/with-cursor {:status :error :reason "No selectable card visible from this seat"}))

      :else
      (do
        (println "❌ No discard prompt open - nothing to discard")
        (core/with-cursor {:status :error :reason "No discard prompt open"})))))

;; ============================================================================
;; Auto-resolve Info Prompts
;; ============================================================================

(defn ok-only-prompt?
  "Check if current prompt is an info-only prompt with just 'OK' as option"
  []
  (let [prompt (state/get-prompt)
        choices (:choices prompt)]
    (and prompt
         (sequential? choices)
         (= 1 (count choices))
         (= "OK" (:value (first choices))))))

(defn auto-resolve-ok-prompt!
  "Auto-resolve any 'OK-only' info prompt (like trash confirmation).
   Returns true if a prompt was resolved, false otherwise."
  []
  (if (ok-only-prompt?)
    (let [prompt (state/get-prompt)]
      (println (str "   ℹ️  " (:msg prompt)))
      (choose-option! 0)
      (core/with-cursor {:status :success :resolved true}))
    (core/with-cursor {:status :no-op :resolved false})))
