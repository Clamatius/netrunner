(ns ai-advice-dispatchable-test
  "Seat-facing guidance must name commands a seat can actually RUN (#323).

   `dev/send_command` refuses 28 commands that are given no argument, with its
   own `Usage:` line. Guidance text that advises one of them BARE therefore
   sends a seat to a usage error and no recovery. That had shipped on eight
   surfaces at once, and it is not a wording nit: it was #321's round-1 MAJOR in
   `ensure-turn-started!`, fixed there, and still live one surface over in
   `no-side-here!` — which is #323. Guidance text is code (house rule); nothing
   was checking it.

   Two things are asserted, and the split matters because only one of them can
   be decided mechanically.

   1. THE HARD RULE. Some required arguments a seat can supply from what is in
      front of it — `choose <N>` takes an index `prompt` just printed. One it
      cannot: a GAME ID is not on the board, so `resync` / `join` advised bare
      are unrecoverable, not merely terse. Which commands those are is DERIVED
      from send_command's own usage strings (`<game-id>` in the required slot),
      not listed here — a hand-kept list is #324's defect, and adding a 13th
      entry to one of those leaves the suite green.

   2. THE PINNED INVENTORY. Every seat-facing mention of an arg-requiring
      command, with the shape of what follows it. The shapes are classified
      mechanically; the SET is pinned. A new mention, or a changed one, fails
      here and has to be looked at — which is the only way a sibling surface
      stops being discovered years later by a review seat reading a neighbour.

   Scope, stated rather than left to be assumed: DOCSTRINGS ARE EXCLUDED. They
   are operator prose read in a REPL, where the call is `(resync-game! id)` and
   not the CLI verb; what a seat reads is what reaches stdout. Strings are taken
   from the READER (`check-ai-sweep/read-forms`, the same one `make check`'s gate
   uses), so comments cannot satisfy or trip this guard — a guard a comment can
   satisfy is a house failure mode we have already paid for."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.java.io :as io]
            [clojure.set]
            [clojure.string :as str]
            [ai-basic-actions]
            [ai-card-actions]
            [ai-core]
            [ai-display]
            [ai-prompts]
            [ai-run-corp-handlers]
            [ai-run-pass]
            [ai-state :as state]
            [ai-websocket-client-v2]
            [check-ai-sweep :as sweep]
            [test-helpers :as helpers]))

;; ============================================================================
;; What the dispatcher actually demands
;; ============================================================================

(def ^:private usage-line-re
  "`dev/send_command`'s own refusal for a missing argument. Every one of these
   sits behind a `[[ -z \"$VAR\" ]]` test, so the command named in it requires
   at least one argument.

   #347 round 1: the path is part of this pattern and it moved. These usage
   strings used to spell the command PATHLESS (`Usage: send_command
   $CLIENT_NAME ...`), which a seat copying them from the repo root cannot run —
   exit 127, the defect #347 is about. They now carry `./dev/send_command`, and
   this regex had to follow. The prefix is matched LOOSELY (anything up to the
   command word) rather than pinned to today's spelling, because this extractor
   is the instrument the hard rule below depends on: a spelling change must not
   be able to silently empty it. `the-dispatcher-extractor-reads-the-dispatcher`
   is what caught the stale version — it asserts, both ways, that the extractor
   finds real argument-taking commands and not argument-free ones."
  #"error \"Usage: \S*send_command \$CLIENT_NAME ([a-z0-9][a-z0-9-]*)([^\"]*)\"")

(defn arg-requiring-commands
  "command -> the argument text its usage line prints, read from the dispatcher."
  []
  (into (sorted-map)
        (for [[_ cmd args] (re-seq usage-line-re (slurp "dev/send_command"))]
          [cmd (str/trim args)])))

(defn id-commands
  "The commands whose REQUIRED argument is a game id — the one argument a seat
   cannot read off its own board. Derived from the usage text, so a new
   id-taking command joins this set by existing."
  [cmds]
  (into (sorted-set)
        (for [[cmd args] cmds
              :when (str/starts-with? args "<game-id>")]
          cmd)))

;; ============================================================================
;; What a seat actually reads
;; ============================================================================

(def ^:private docstring-heads '#{defn defn- defmacro})

(defn printed-strings
  "Every string literal in `form` except a docstring (see the ns docstring).

   Round-1 panel F5: the first cut treated index 2 as a docstring whenever it
   was a string, so `(def msg \"   → 'resync' ...\")` — a three-element def whose
   VALUE is seat-facing text — was dropped, and a `(println msg)` beside it was
   invisible to both rules. A docstring is only a docstring when something
   FOLLOWS it, so the arity is the discriminator."
  [form]
  (cond
    (string? form) [form]
    (map? form) (mapcat printed-strings (for [[k v] form :when (not= :doc k)] v))
    (seq? form)
    (let [v (vec form)
          docstring? (and (or (contains? docstring-heads (first v)) (= 'def (first v)))
                          (string? (get v 2))
                          (> (count v) 3))]
      (mapcat printed-strings (if docstring? (subvec v 3) v)))
    (coll? form) (mapcat printed-strings form)
    :else []))

(defn- ai-source-files []
  (sort-by #(.getName %)
           (filter #(str/ends-with? (.getName %) ".clj")
                   (file-seq (io/file "dev/src/clj")))))

(defn- arg-shape
  "How a seat would have to read what follows a quoted command mention.

     :supplied    — a value is interpolated (`%s`) or concatenated (the string
                    ENDS at the command, so the next `str` argument is the value)
     :placeholder — a `<slot>` the seat substitutes from what it can see
     :bare        — the quote CLOSES with no argument inside it; as printed this
                    is a usage error

   `quote-char` is the quote the mention OPENED with, and `tail` is everything
   after the command name. Round-1 panel F3: the first cut asked only whether
   the tail started with `<` or a double quote, so `\"resync\"` — a bare mention
   closing its own double quote — classified `:placeholder` and the hard rule
   never fired on it. The closing quote must be read as the quote that opened."
  [quote-char tail]
  (cond
    (re-find #"^\s*%[sd]" tail) :supplied
    ;; The opening quote closing again means nothing was said inside it.
    (str/starts-with? tail (str quote-char)) :bare
    (re-find #"^\s*[<\"]" tail) :placeholder
    ;; Ran off the end of the string: the value is concatenated by the caller.
    (re-find #"^\s*$" tail) :supplied
    :else :bare))

(defn- mentions-in
  "Every quoted mention of `cmd` in `s`, as [shape tail]. `re-seq`, not
   `re-find`: round-1 panel F3/F7 showed that classifying only the FIRST
   mention let `\"'resync %s' ... or plain 'resync'\"` pass on its first half
   while the second half was never examined."
  [cmd s]
  (let [q (java.util.regex.Pattern/quote cmd)
        ;; LOOKAHEAD, not a consuming group. Round-2 panel F3: with `(.{0,24})`
        ;; the first mention's tail SWALLOWED an adjacent second mention, so
        ;; "Try 'resync %s' first or 'resync' now." returned ONE mention
        ;; (:supplied) and the hard rule stayed green. Worse, the unit test for
        ;; the round-1 fix passed only because its fixture happened to put 25+
        ;; characters between the two mentions — a fixture chosen to agree with
        ;; the fix. The case below is now the panel's own string.
        ;; (?s) so the tail crosses a NEWLINE: without it `.` stops at one and
        ;; "run 'resync\n' again" classified :supplied (advisor pass).
        re (re-pattern (str "(?s)(['`\"])" q "(?![a-z0-9-])(?=(.{0,24}))"))]
    (for [[_ quote-char tail] (re-seq re s)]
      [(arg-shape quote-char tail) tail])))

(defn advice-mentions
  "Every seat-facing mention of an arg-requiring command, as
   #{[file command shape whole-string]}.

   Round-1 panel F11: the first cut keyed on [file command shape] alone, so
   adding `Use 'choose' to respond` to a file that already contributed
   [\"ai_display.clj\" \"choose\" :bare] left the guard green while the new line
   produced a usage error — an existing mention masked a new broken one. The
   WHOLE STRING is therefore part of the key, which also makes the pin below
   readable as what a seat actually sees rather than as a tally."
  []
  (let [cmds (arg-requiring-commands)]
    (into (sorted-set)
          (for [f (ai-source-files)
                s (distinct (mapcat printed-strings
                                    (sweep/read-forms (.getPath f) (slurp f))))
                [cmd _] cmds
                [shape _] (mentions-in cmd s)]
            [(.getName f) cmd shape s]))))

(defn bare-id-command-mentions
  "Every seat-facing mention of a GAME-ID command that closes its quote with no
   id, as #{[file command whole-string]}.

   The whole sentence, not a shape: whether naming `resync` is ADVICE (run this)
   or a STATEMENT (it has already been spent, do not ask again) cannot be read
   off the shape, and guessing it either way is how the class survived. So each
   one is pinned in full and carries a verdict."
  []
  (let [ids (id-commands (arg-requiring-commands))]
    (into (sorted-set)
          (for [f (ai-source-files)
                s (distinct (mapcat printed-strings
                                    (sweep/read-forms (.getPath f) (slurp f))))
                cmd ids
                [shape _] (mentions-in cmd s)
                :when (= :bare shape)]
            [(.getName f) cmd s]))))

;; ============================================================================
;; 0. The extractor, before anything that rests on it
;; ============================================================================

(deftest the-dispatcher-extractor-reads-the-dispatcher
  (testing "it found commands at all, and they are the dispatcher's own"
    (let [cmds (arg-requiring-commands)]
      (is (seq cmds) "no usage lines parsed — the extractor is reading nothing")
      ;; Non-vacuity, both directions: three commands that DO demand an argument
      ;; and three that do not. A regex that matched everything or nothing passes
      ;; neither half.
      (doseq [c ["resync" "join" "choose-card" "install" "use-ability"]]
        (is (contains? cmds c) (str c " requires an argument and was not extracted")))
      (doseq [c ["status" "board" "end-turn" "continue" "prompt" "wait"]]
        (is (not (contains? cmds c))
            (str c " takes no required argument; extracting it would make the rule too broad")))))

  (testing "the id-commands are derived from the usage text, not listed"
    (let [cmds (arg-requiring-commands)
          ids (id-commands cmds)]
      (is (= #{"join" "resync"} ids)
          (str "the set of game-id commands moved; if a command was added or its "
               "usage text changed, re-read the hard rule below — got " (pr-str ids)))
      ;; The derivation must be ABOUT the usage text. If send_command stopped
      ;; saying <game-id>, this must notice rather than keep a stale answer.
      (is (str/starts-with? (get cmds "resync") "<game-id>")
          (str "resync's usage text no longer leads with <game-id>: "
               (pr-str (get cmds "resync")))))))

(deftest the-shape-classifier-agrees-with-what-a-seat-would-type
  (let [shape #'ai-advice-dispatchable-test/arg-shape]
    (testing "an interpolated or concatenated value is runnable"
      (is (= :supplied (shape \' " %s'.")))
      (is (= :supplied (shape \` "")))        ; `(str "... `resync " gameid)`
      (is (= :supplied (shape \` " "))))
    (testing "a placeholder is the seat's to fill"
      (is (= :placeholder (shape \` " <N>` to select")))
      (is (= :placeholder (shape \` " \"<breaker>\" <n>`"))))
    (testing "a quote that closes having said nothing is a usage error as printed"
      (is (= :bare (shape \` "`.")))
      (is (= :bare (shape \' "' to re-request the full")))
      (is (= :bare (shape \` "` can resolve")))
      (is (= :bare (shape \' "' does not apply."))))
    (testing "F3: a DOUBLE-quoted bare mention closes its own quote; it is not a placeholder"
      ;; The first cut asked only whether the tail began with `<` or `\"`, so
      ;; `\"resync\"` read as a <placeholder> and the hard rule never fired.
      (is (= :bare (shape \" "\" to re-request the state"))))))

(deftest every-mention-in-a-string-is-classified-not-just-the-first
  (testing "F3/F7: a bare mention AFTER a supplied one is still seen"
    ;; `re-find` stopped at the first hit, so this string passed on its first
    ;; half while its second half shipped a usage error.
    (let [ms (#'ai-advice-dispatchable-test/mentions-in
              "resync"
              "   → 'resync %s' if seated; otherwise plain 'resync' re-requests it")]
      (is (= 2 (count ms)) (pr-str ms))
      (is (= [:supplied :bare] (mapv first ms)) (pr-str ms))))
  (testing "F3 (round 2): including when the two mentions are ADJACENT"
    ;; The round-1 fixture put 25+ characters between the mentions, so it passed
    ;; over a consuming tail group. This is the panel's string, where the second
    ;; mention falls INSIDE the first's 24-character tail.
    (let [ms (#'ai-advice-dispatchable-test/mentions-in
              "resync" "Try 'resync %s' first or 'resync' now.")]
      (is (= 2 (count ms)) (pr-str ms))
      (is (= [:supplied :bare] (mapv first ms)) (pr-str ms))))
  (testing "and across a NEWLINE in the tail (advisor pass)"
    ;; Without (?s) the tail stopped at the newline and this read :supplied,
    ;; i.e. as though a value followed.
    (let [ms (#'ai-advice-dispatchable-test/mentions-in "resync" "run 'resync\n' again")]
      (is (= [:bare] (mapv first ms)) (pr-str ms)))))

(deftest a-def-whose-value-is-seat-facing-text-is-not-mistaken-for-a-docstring
  (testing "F5: a three-element def has a VALUE at index 2, not a docstring"
    (is (= ["try 'resync' now"]
           (#'ai-advice-dispatchable-test/printed-strings '(def msg "try 'resync' now")))))
  (testing "and a four-element def still has its docstring excluded"
    (is (= ["v"]
           (#'ai-advice-dispatchable-test/printed-strings '(def msg "the docstring" "v"))))))

;; ============================================================================
;; 1. The hard rule
;; ============================================================================

(def bare-id-command-exemptions
  "The only seat-facing lines allowed to name a game-id command without an id,
   each because it is a STATEMENT about that command rather than advice to run
   it. Pinned whole: if the wording changes, the verdict is re-decided rather
   than inherited.

   Everything NOT in here must carry the id. `ai-core/resync-command` is the one
   definition of the runnable form."
  {["ai_core.clj" "resync"
    "   → The one automatic `resync` has already been tried for this encounter. `board` and `log`:"]
   (str ":not-advice — this arm exists because the automatic resync is SPENT. "
        "Its whole point is that asking for another is the repeat the PM ruled "
        "out, so making it runnable would invert the sentence.")})

(deftest no-seat-facing-text-advises-a-game-id-command-bare
  (let [found (bare-id-command-mentions)
        unexplained (remove #(contains? bare-id-command-exemptions %) found)]
    (testing "a seat can run every resync/join it is pointed at"
      (is (empty? unexplained)
          (str "a seat following this gets \"Usage: send_command <side> resync "
               "<game-id>\" and no recovery (#323). The id is in `:gameid` at "
               "almost every state that reaches these lines — call "
               "`ai-core/resync-command`, rather than adding a second fallback "
               "policy here. If the line is a STATEMENT and not advice, record it "
               "in bare-id-command-exemptions with its reason. Unexplained: "
               (pr-str unexplained))))
    (testing "and every exemption still describes a line that is in the tree"
      ;; An exemption whose sentence has been reworded is an exemption for
      ;; nothing, and would silently cover the reworded line's successor.
      (is (empty? (remove (set found) (keys bare-id-command-exemptions)))
          (str "exempted lines no longer exist as pinned — re-decide rather than "
               "carry the exemption forward: "
               (pr-str (remove (set found) (keys bare-id-command-exemptions))))))))

;; ============================================================================
;; 2. The pinned inventory
;; ============================================================================

(def expected-advice-mentions
  "Every seat-facing mention of an arg-requiring command in dev/src/clj, as
   [file command shape WHOLE-STRING].

   Pinned so a new surface cannot quietly join the family. The eight that #323
   is about were each defensible where they sat, and the class was only found
   because a review seat happened to read a neighbour of the one under review.
   That is not a detection mechanism.

   The string is part of the key, not decoration: round-1 panel F11 showed that
   keying on [file command shape] alone let a NEW bare advisory hide behind an
   existing entry with the same triple.

   RESIDUAL LIMIT, measured by the round-2 panel (F5) rather than guessed: text
   that is BYTE-IDENTICAL to an already-pinned string still hides, because the
   set is keyed on the string and `distinct` collapses the duplicates. Printing
   the pinned \"'choose' does not apply\" sentence from a second site and state
   leaves this green. Closing it needs a per-OCCURRENCE key (a line number),
   which the form walker discards — so it is DOCUMENTED, not fixed, and the
   claim \"a new advisory cannot hide behind an existing entry\" is narrowed to:
   it cannot hide behind an entry whose text DIFFERS.

   A failure here is not automatically a defect — a `:placeholder` is usually
   right, and a `:bare` mention is often a STATEMENT (\"'choose' does not apply\",
   \"Nothing left that `fire-subs` can resolve\") rather than advice. It is a
   prompt to CLASSIFY the new line: if it tells a seat to run something, it must
   be runnable as printed. Note that only the game-id commands are gated
   automatically (section 1); the rest rely on this read."
  (sorted-set
   ["ai_basic_actions.clj" "choose" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'"]
   ["ai_basic_actions.clj" "choose-card" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'"]
   ["ai_basic_actions.clj" "choose-value" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'"]
   ["ai_core.clj" "choose-card" :bare " — that is the real index to pass to `choose-card`,"]
   ["ai_core.clj" "fire-subs" :placeholder "       Corp at an ICE encounter: `fire-subs <ice>` to fire unbroken subs, then `continue`)."]
   ["ai_core.clj" "resync" :bare "   → The one automatic `resync` has already been tried for this encounter. `board` and `log`:"]
   ["ai_core.clj" "resync" :supplied "   → `continue` / `monitor-run` will `resync "]
   ["ai_core.clj" "rez" :placeholder "A rez here is optional: 'rez <name>' rezzes, 'end-turn' closes the window"]
   ["ai_display.clj" "abilities" :placeholder "      • Break it with an icebreaker — `abilities \"<breaker>\"` then `use-ability \"<breaker>\" <n>`; that path does not depend on the phase."]
   ["ai_display.clj" "choose" :bare "   ⏸️  This is a RUN priority window%s — NOT a choose-prompt; 'choose' does not apply."]
   ["ai_display.clj" "choose" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'."]
   ["ai_display.clj" "choose" :placeholder "`choose <N>`"]
   ["ai_display.clj" "choose-card" :placeholder "     • Selectable cards block → use `choose-card <N>`"]
   ["ai_display.clj" "choose-card" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'."]
   ["ai_display.clj" "choose-value" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value <text>'."]
   ["ai_display.clj" "choose-value" :placeholder "`choose-value \"<label>\"`"]
   ["ai_display.clj" "fire-subs" :bare "      • Nothing left that `fire-subs` can resolve — `continue` closes your half of the window."]
   ["ai_display.clj" "join" :placeholder "   → 'list-lobbies' then 'join <game-id> <side>', or ./dev/reset.sh for a fresh game."]
   ["ai_display.clj" "resync" :supplied "   → Retry the command; if it keeps failing: 'status', then 'resync %s'."]
   ["ai_display.clj" "use-ability" :placeholder "      • Break it with an icebreaker — `abilities \"<breaker>\"` then `use-ability \"<breaker>\" <n>`; that path does not depend on the phase."]
   ["ai_prompts.clj" "choose" :bare "❌ This prompt has no numbered choices — 'choose' does not apply here.%s"]
   ["ai_prompts.clj" "multi-choose" :placeholder "(e.g. discard down to N) use `multi-choose <i> <j> …` "]
   ["ai_run_runner_handlers.clj" "abilities" :placeholder "              (run 'abilities \"<breaker>\"' to see options)"]
   ["ai_runs.clj" "choose-card" :placeholder "   → Use 'choose-card <index>' to select"]
   ["ai_runs.clj" "run" :placeholder "Start a run with `run <server>`."]))

(deftest the-advice-inventory-is-what-it-was-pinned-to-be
  (let [actual (advice-mentions)]
    (testing "nothing new joined the family unclassified"
      (is (empty? (clojure.set/difference actual expected-advice-mentions))
           (str "NEW seat-facing advice mentions. Classify each: does it tell a "
                "seat to run something, and is that runnable as printed? "
                (pr-str (clojure.set/difference actual expected-advice-mentions)))))
    (testing "and nothing pinned vanished without the pin being updated"
      (is (empty? (clojure.set/difference expected-advice-mentions actual))
           (str "pinned mentions are gone from the tree. If that was the point "
                "(a fix), delete them from expected-advice-mentions. "
                (pr-str (clojure.set/difference expected-advice-mentions actual)))))))
;; ============================================================================
;; 3. What the surfaces actually PRINT, driven
;; ============================================================================
;;
;; Round-1 panel F12: the guard is static text analysis, so it cannot see what a
;; `%s` renders to — replacing `(core/resync-command state)` with the literal
;; "resync" put the original broken sentence back on stdout with both checks
;; still green. Static analysis cannot close that; driving the surface can. These
;; call the real functions and read what a seat would read.

(def ^:private a-board {:corp {:credit 5} :runner {:credit 5}})

(defn- printed [f & args] (with-out-str (apply f args)))


(deftest the-run-window-and-install-surfaces-name-no-answer-verb
  ;; #339. These five surfaces each named an answer verb for a prompt whose type
  ;; the call site had not checked. #339's audit said the auto-end arm was "the
  ;; only one"; it was framed on SINGLE-verb advisories, so the two-verb ones
  ;; were outside it. Two more (`ai_card_actions`) were then missed again by an
  ;; enumeration built from section 2's QUOTED inventory, and found by review
  ;; seats grepping the source — including the manual twin of a surface this
  ;; change had just fixed.
  ;;
  ;; Why none of them names a verb now, rather than naming the right one: the
  ;; split is at least three-way (select -> choose-card / choose-value by label;
  ;; non-select numbered -> choose <N> or choose-value by value; value-kind ->
  ;; choose-value <number>), `state/select-prompt-type?` is a two-way test, and a
  ;; round-2 seat drove a select with one UUID-backed Done where `choose 0` AND
  ;; `choose-card 0` are both refused. Listing all three verbs is still a claim
  ;; that one of them fits, and that claim was false. Pinned WHOLE by equality,
  ;; because a token probe cannot see a false promise (#323 round 2).
  (let [numbered {:prompt-type "other"
                  :msg "Pick one"
                  ;; :uuid on each choice, because a round-2 seat found the
                  ;; earlier fixture carried :value alone — `choose-option! 0`
                  ;; answered "Invalid choice index: 0" against the very option
                  ;; the surface advertised, so every wording assertion passed
                  ;; over a prompt that could not be answered at all.
                  :choices [{:value "A" :uuid "u-a"} {:value "B" :uuid "u-b"}]}
        answer-verbs #"choose-card|choose-value|choose <N>"]
    ;; Preconditions: this really is the unchecked family, and really is
    ;; answerable. Without these the assertions below can pass vacuously.
    (is (not (state/select-prompt-type? (:prompt-type numbered))))
    (is (nil? (ai-prompts/value-prompt-kind numbered))
        "fixture became a value prompt, which ai_run_pass branches on separately")
    (is (every? :uuid (:choices numbered)) "fixture options must be answerable")

    (testing "ai_run_pass/surface-blocking-prompt's fallback arm"
      (is (= (str "🛑 Holding our own prompt at the approach-ice window"
                  " - not passing priority over it\n"
                  "   Prompt: Pick one\n"
                  "   → answer it — run 'prompt' for its choices — then continue\n")
             (printed ai-run-pass/surface-blocking-prompt numbered "approach-ice"))))

    (testing "and its two value-kind arms are untouched — they DO discriminate"
      ;; BOTH arms, because an advisor pass caught this label promising two and
      ;; driving only the card-title one.
      (let [card-title {:prompt-type "other" :msg "Name a card"
                        :choices {:card-title true}}
            numeric {:prompt-type "other" :msg "How many?"
                     :choices {:number 3}}]
        (is (= :card-title (ai-prompts/value-prompt-kind card-title)))
        (is (= :number (ai-prompts/value-prompt-kind numeric)))
        ;; The card-title arm keeps its INNER quotes, which is the point of J3:
        ;; send_command's choose-value arm reads ONE positional argument, so a
        ;; multi-word title must arrive quoted.
        (is (re-find #"choose-value \"<card title>\""
                     (printed ai-run-pass/surface-blocking-prompt card-title "approach-ice")))
        ;; The numeric arm needs none: a number carries no spaces.
        (is (re-find #"choose-value <number>"
                     (printed ai-run-pass/surface-blocking-prompt numeric "approach-ice")))))

    (testing "ai_run_corp_handlers/handle-paid-ability-window — and it KEEPS its continue"
      (is (state/engine-blocking-prompt? numbered)
          "fixture no longer reaches the own-prompt arm")
      (let [out (printed ai-run-corp-handlers/handle-paid-ability-window
                         {:side "Corp" :run-phase "approach-ice" :my-prompt numbered
                          :state {:game-state {:run {:no-action "Corp"}}}})]
        (is (= (str "🛑 We passed the approach-ice window,"
                    " but we are holding our own prompt\n"
                    "   Prompt: Pick one\n"
                    "   → answer it — run 'prompt' for its choices — then continue\n")
               out)
            out)
        ;; An earlier draft REMOVED this tail, reasoning that a continue here
        ;; advances the window past the opponent. A seat refuted it: the CLI
        ;; continue is suppressed by pass-priority!'s already-passed check
        ;; (:continue-suppressed-already-passed) and never reaches the engine.
        ;; Asserted so the unnecessary removal cannot come back.
        (is (re-find #"then continue" out)
            (str "the resume instruction must stay: " out))))

    (testing "ai_run_corp_handlers/fire-unbroken-strategy-result (automated fire)"
      (is (= ["⏸️  A subroutine on Palisade opened a prompt the Corp must resolve: Pick one"
              "   Resolve it — run 'prompt' for its choices — then continue the run."]
             (:lines (ai-run-corp-handlers/fire-unbroken-strategy-result
                      "Palisade" 1 "enc-1" numbered)))))

    (testing "ai_card_actions/fire-subs-report — the MANUAL twin (round-2 MAJOR)"
      (let [lines (:lines (ai-card-actions/fire-subs-report "Palisade" 0 1 [] numbered))]
        (is (= ["⏸️  A subroutine needs input before the rest can fire: Pick one"
                "   Resolve it — run 'prompt' for its choices — then firing continues."]
               (vec (take-last 2 lines)))
            (pr-str lines))))

    (testing "ai_card_actions/handle-install-waiting! — the verb list is DELETED, not corrected"
      ;; Its cond never consults value-prompt-kind, so naming exact verbs was a
      ;; prediction and wrong on {:choices {:number 3}}. show-pending-prompt!
      ;; runs below for this state and prints the real instruction.
      (let [prompt (assoc numbered :eid "e-1")]
        (helpers/with-mock-state {:side "corp"
                                  :game-state {:corp {:prompt-state prompt}}}
          (let [out (printed (var-get #'ai-card-actions/handle-install-waiting!)
                             "Hedge Fund" "Server 1" prompt)]
            (is (re-find #"waiting for you to answer a prompt" out)
                (str "fixture no longer reaches the normalized-server arm: " out))
            (is (not (re-find #"run 'prompt', then choose" out))
                (str "the duplicated verb list is back: " out))))))

    (testing "and NONE of the five names an answer verb"
      ;; One absence sweep over all five, so a verb creeping back into any of
      ;; them fails here even if its own equality case was updated to match.
      (doseq [[label out]
              [["surface-blocking-prompt"
                (printed ai-run-pass/surface-blocking-prompt numbered "approach-ice")]
               ["handle-paid-ability-window"
                (printed ai-run-corp-handlers/handle-paid-ability-window
                         {:side "Corp" :run-phase "approach-ice" :my-prompt numbered
                          :state {:game-state {:run {:no-action "Corp"}}}})]
               ["fire-unbroken-strategy-result"
                (str/join "\n" (:lines (ai-run-corp-handlers/fire-unbroken-strategy-result
                                        "Palisade" 1 "enc-1" numbered)))]
               ["fire-subs-report"
                (str/join "\n" (:lines (ai-card-actions/fire-subs-report
                                        "Palisade" 0 1 [] numbered)))]]]
        (is (not (re-find answer-verbs out))
            (str label " names an answer verb for an unchecked prompt type: " out))))))


(deftest the-ambiguous-states-name-no-resync-at-all
  ;; THE REGRESSION TEST FOR THE ROUND-1 MAJOR (F9/F14), reproduced before it
  ;; was written: `leave-game!` nils :gameid/:side and KEEPS :game-state, so
  ;; after leaving game A and joining UNSTARTED lobby B the client holds B's
  ;; :gameid, A's board and no side. The first cut printed a runnable
  ;; `resync B` there; following it nils :lobby-state and converts a healthy
  ;; lobby into a failed resync (#321's round-2 MAJOR).
  ;;
  ;; The sentences are pinned WHOLE, not probed for a token. Round-2 panel F6:
  ;; the first rewrite asserted only that the word "status" appeared, and the
  ;; sentence around it made three claims about what `status` prints that are
  ;; all false. A token probe cannot see a false promise.
  (let [leftover {:gameid "B-999"
                  :lobby-state {:started false}
                  :game-state a-board
                  :side nil}]
    (testing "no-side-here! on a leftover board under an unstarted lobby"
      (let [out (printed (var-get #'ai-display/no-side-here!) leftover "the hand")]
        (is (= (str "⚠️  In a game, but no seat identified — the hand needs a side.\n"
                    "   The board is here; our uid matched neither player (stripped user info?).\n"
                    "   → This client holds a cached board and no side; nothing here can be acted on.\n")
               out)
            out)))
    (testing "and the same state through refuse-no-seat!"
      (helpers/with-mock-state leftover
        (let [out (printed (var-get #'ai-basic-actions/refuse-no-seat!) "the action")]
          (is (= (str "⛔ Refusing the action: this client has no side — no turn of yours to act on.\n"
                      "   A board is cached, but this client holds no side in it.\n")
                 out)
              out))))
    (testing "and through the sideless discard refusal"
      (helpers/with-mock-state leftover
        (let [out (printed (var-get #'ai-prompts/discard-to-hand-size!))]
          (is (= (str "❌ This client has no side, so there is no hand to discard from "
                      "(a board is still cached, but there is no seat to discard for).\n")
                 out)
              out))))
    (testing "no surface in this family names resync in any form"
      (helpers/with-mock-state leftover
        (let [outs [(printed (var-get #'ai-display/no-side-here!) leftover "the hand")
                    (printed (var-get #'ai-basic-actions/refuse-no-seat!) "the action")
                    (printed (var-get #'ai-prompts/discard-to-hand-size!))]]
          (doseq [out outs]
            (is (not (re-find #"(?i)resync" out))
                (str "resync cannot be told apart from a started game here: " out))))))))

(deftest a-spectator-is-never-sent-through-the-seat-resync
  ;; F2/F14b: the CLI `resync` runs reconnect-game!, which writes :side from the
  ;; username — so a watcher acquires a seat's side and this very view becomes
  ;; unreachable. The REPL form is what belongs beside the other REPL form.
  (testing "the keep-open-decklists arm names the REPL call, not the seat command"
    (let [out (printed ai-display/show-decklist
                       {:gameid "G-5" :side nil :spectator true
                        :game-state (assoc a-board :decklists {})})]
      (is (re-find #"\(ai-connection/resync-game! \"G-5\"\)" out) out)
      (is (not (re-find #"(?m)'resync |`resync " out))
          (str "a spectator must not be given the seat's resync: " out)))))

(deftest every-resync-command-caller-prints-a-runnable-resync
  ;; Round-2 panel F4: the first cut of this section covered the three decklist
  ;; arms and missed the FOURTH caller, the websocket discard hint — so the
  ;; exact F12 mutation (helper call -> literal "resync") still shipped green
  ;; there. Every caller is driven here; adding a fifth without a case will
  ;; leave that caller uncovered, which is why they are listed by name:
  ;; show-decklist x3, handle-discard-prompt!.
  (testing "show-decklist's three seated arms"
    (doseq [[label decklists] [["none published" nil]
                               ["ours missing" {:runner []}]
                               ["ours empty" {:corp []}]]]
      (let [out (printed ai-display/show-decklist
                         {:gameid "G-7" :side "Corp"
                          :game-state (assoc a-board :decklists decklists)})]
        (is (re-find #"resync G-7" out) (str label " -> " out))
        ;; The bare verb is what #323 was; it must not come back.
        (is (not (re-find #"`resync`|'resync'" out)) (str label " -> " out)))))
  (testing "and the websocket discard hint, when the board reports no hand-size max"
    ;; The hint needs a SELECT prompt and NO readable hand-size max: the
    ;; function refuses rather than guessing which cards to bin, and that
    ;; refusal is where it prints the resync hint. No :hand-size key here.
    (helpers/with-mock-state {:gameid "G-9" :side "Corp"
                              :game-state {:corp {:prompt-state {:prompt-type "select"}
                                                  :hand [{:title "Hedge Fund"}]}}}
      (let [out (printed (var-get #'ai-websocket-client-v2/handle-discard-prompt!)
                         :corp)]
        ;; Reaching the hint needs a select prompt and a nil hand-size max; if
        ;; the fixture stops producing that state the assertion below fails
        ;; rather than passing vacuously.
        (is (re-find #"no max hand size|resync" out)
            (str "fixture no longer reaches the no-hand-size-max hint: " out))
        (when (re-find #"resync" out)
          (is (re-find #"resync G-9" out) out)
          (is (not (re-find #"'resync'" out)) out)))))
  (testing "and no surface ever prints `resync null` when no id is held"
    (let [out (printed ai-display/show-decklist
                       {:gameid nil :side "Corp"
                        :game-state (assoc a-board :decklists nil)})]
      (is (not (re-find #"null" out)) out))))

;; ============================================================================
;; 4. The helper the fixes rest on
;; ============================================================================

(deftest resync-command-is-runnable-whenever-an-id-is-held
  (testing "it prints the id the client holds"
    (is (= "resync abc-123" (#'ai-core/resync-command {:gameid "abc-123"}))))
  (testing "and never `resync null` when there is none (post-teardown client)"
    (let [out (#'ai-core/resync-command {:game-state {} :gameid nil})]
      (is (not (re-find #"null" out)) out)
      (is (= "resync <game-id>" out) out))))
