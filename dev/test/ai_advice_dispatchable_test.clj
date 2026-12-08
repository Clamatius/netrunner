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
  ;; The argument tail allows ESCAPED quotes. Round 2, astra: quoting
  ;; choose-value's placeholder in its own usage line (`choose-value
  ;; \"<value>\"`) made `([^\"]*)` stop at the first escaped quote, so
  ;; (get (arg-requiring-commands) "choose-value") became a lone backslash.
  ;; The command-membership checks stayed green, which is why nothing caught
  ;; it: the thing that broke was the argument mapping three other claims
  ;; read. A fix that quotes a placeholder must not blind the instrument that
  ;; reads placeholders.
  #"error \"Usage: \S*send_command \$CLIENT_NAME ([a-z0-9][a-z0-9-]*)((?:[^\"\\]|\\.)*)\"")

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
               (pr-str (get cmds "resync"))))))

  (testing "an ESCAPED quote in a usage line does not truncate the argument text"
    ;; Round 2, astra. #341 quoted choose-value's placeholder in its own usage
    ;; line, and the tail pattern then stopped at the first `\"`: this map's
    ;; value for choose-value became a lone backslash while every
    ;; command-MEMBERSHIP check above stayed green. The argument text is what
    ;; `id-commands` reads, so a fix that quotes a placeholder must not blind
    ;; the reader that looks at placeholders.
    ;; The map holds the usage line's SOURCE text, so the quotes arrive with
    ;; the backslashes bash needs inside its own double-quoted string. What
    ;; matters is that the whole placeholder survives: before the fix this was
    ;; "\\" — one backslash and nothing else.
    (let [cmds (arg-requiring-commands)]
      (is (= "\\\"<value>\\\"" (get cmds "choose-value"))
          (str "choose-value's usage argument did not read back whole: "
               (pr-str (get cmds "choose-value")))))))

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
   ["ai_basic_actions.clj" "choose" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'"]
   ["ai_basic_actions.clj" "choose-card" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'"]
   ["ai_basic_actions.clj" "choose-value" :placeholder "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'"]
   ["ai_core.clj" "choose-card" :bare " — that is the real index to pass to `choose-card`,"]
   ["ai_core.clj" "fire-subs" :placeholder "       Corp at an ICE encounter: `fire-subs <ice>` to fire unbroken subs, then `continue`)."]
   ["ai_core.clj" "resync" :bare "   → The one automatic `resync` has already been tried for this encounter. `board` and `log`:"]
   ["ai_core.clj" "resync" :supplied "   → `continue` / `monitor-run` will `resync "]
   ["ai_core.clj" "rez" :placeholder "A rez here is optional: 'rez <name>' rezzes, 'end-turn' closes the window"]
   ["ai_display.clj" "abilities" :placeholder "      • Break it with an icebreaker — `abilities \"<breaker>\"` then `use-ability \"<breaker>\" <n>`; that path does not depend on the phase."]
   ["ai_display.clj" "choose" :bare "   ⏸️  This is a RUN priority window%s — NOT a choose-prompt; 'choose' does not apply."]
   ["ai_display.clj" "choose" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'."]
   ["ai_display.clj" "choose" :placeholder "`choose <N>`"]
   ["ai_display.clj" "choose-card" :placeholder "     • Selectable cards block → use `choose-card <N>`"]
   ["ai_display.clj" "choose-card" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'."]
   ["ai_display.clj" "choose-value" :placeholder "   Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'."]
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

(defmacro ^:private with-out-str-discarded
  "Evaluate `body` with stdout swallowed, returning its VALUE. The surfaces in
   this file are asserted on what they print; a handler's return map is read by
   API callers instead, and an advisor pass found a round-2 MINOR that lived
   only there."
  [& body]
  `(let [r# (volatile! nil)]
     (with-out-str (vreset! r# (do ~@body)))
     @r#))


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


(deftest the-recovery-arms-name-the-verb-the-prompt-actually-takes
  ;; #340. Five recovery arms advised `choose <N>` for a prompt whose type the
  ;; call site had not checked, and `choose-option!`'s SECOND cond arm refuses
  ;; EVERY select prompt outright, index irrelevant. So the hint named the one
  ;; verb that cannot work, in the place a seat reads only after it has already
  ;; failed once — which is where an autonomous loop starts thrashing.
  ;;
  ;; THE FILED SITE LIST WAS INCOMPLETE, re-measured rather than taken: #340
  ;; names three arms. `choose-labelled-value!` has THREE of its own —
  ;; wrong-number and ambiguous as well as the no-match :else — and that
  ;; function's docstring says in the same breath that `choose <N>` "is refused
  ;; there as ambiguous". Two arms were advising against their own docstring.
  ;;
  ;; (#340 also states that #339 left these lines pinned in a "section 2b
  ;; unquoted inventory". There is no such section, here or anywhere in the
  ;; history: `mentions-in` matches only QUOTED command names, and all five of
  ;; these spell `choose` bare, so the cluster was never covered. THAT IS
  ;; STILL TRUE AFTER THIS CHANGE — section 2 cannot see any of the strings
  ;; below, and widening its extractor is #349, deliberately not done here.
  ;; This driven test is the only thing pinning them. Round 1 of this change
  ;; carried a sentence here claiming section 2 had been widened; it had not,
  ;; and both seats caught it.)
  ;;
  ;; WHICH VERB EACH ARM NAMES IS DECIDED BY WHAT THE ARM ALREADY PRINTED, not
  ;; by the prompt type alone. Round 1 keyed all five on the type and both
  ;; seats found the same consequence: :538 prints the closest LABEL and no
  ;; index, so `choose <N>` there has no N to give, and the client's own #204
  ;; steer says to answer by name anyway because lists renumber between
  ;; renders. So:
  ;;   :538       — a label is on screen and an index is NOT → name the label
  ;;                verb unconditionally. Correct on both prompt types:
  ;;                `press-choice!` works on any type.
  ;;   :552       — both are on screen (its own expected string below pins
  ;;                `0. Server 10` / `1. Server 12`), so this one rests on #204
  ;;                alone: an index is a position in THIS render and some lists
  ;;                renumber between calls, so name the label. Round 2, fable:
  ;;                round 1 recorded the :538 reason for both, which was simply
  ;;                false of :552 — the same class as the comment r1 caught.
  ;;   :586       — the whole list is printed WITH indices and no single label
  ;;                is "the closest" → the type-keyed verb.
  ;;   :671, :791 — nothing is printed at all → `prompt` first, then the
  ;;                type-keyed verb.
  ;;
  ;; Why a two-way BRANCH where #339 chose to name no verb: #339's surfaces
  ;; face a three-way family (select / numbered / value-kind), so no verb is
  ;; safe for all of it. The three arms that take the branch are reached only
  ;; with a SEQUENTIAL non-empty :choices, which excludes the value-kind family
  ;; (its :choices is a MAP) and, since round 2, the choice-less states as
  ;; well. What remains is exactly the question `state/select-prompt-type?`
  ;; answers.
  (let [prompt-of (fn [prompt-type choices]
                    {:prompt-type prompt-type :eid "e-1" :msg "Choose a server"
                     :selectable [] :choices choices})
        ;; "Server 1" against ["Server 10"] is the wrong-number arm; against
        ;; ["Server 10" "Server 12"] it is the ambiguous arm (two distinct
        ;; inexact hits); "bogus" against anything is the no-match :else.
        near {:value "Server 10" :uuid "u-10"}
        near-2 {:value "Server 12" :uuid "u-12"}
        done {:value "Done" :uuid "u-done"}
        label-verb "   → Give the FULL label: choose-value \"<label>\"\n"
        drive (fn [prompt f & args]
                (helpers/with-mock-state
                 (helpers/mock-client-state :side "runner" :prompt prompt)
                 (with-out-str (apply f args))))]

    ;; ------------------------------------------------------------------
    ;; Preconditions, driven against the real dispatcher. Without these the
    ;; wording assertions below can all pass over a premise that has changed.
    ;; ------------------------------------------------------------------
    (testing "the premise: a bare index is refused on a select prompt, pinned WHOLE"
      ;; Pinned whole rather than by substring, because round 2 found a defect
      ;; INSIDE this very refusal that a substring probe could not see: with
      ;; zero selectable cards it said "use choose-card <N>" — there being no
      ;; card to index — and then printed a "Selectable cards:" heading with
      ;; nothing under it. Found by the model consulted about a DIFFERENT
      ;; finding, then driven against the real handler before being believed.
      (is (= (str "⚠️  This is a SELECT prompt with no card you can pick — neither choose <N> nor choose-card <N> can answer it.\n"
                  "    To press a meta-option below (e.g. stop selecting), use choose-value \"<label>\":\n"
                  "      • Done\n")
             (drive (prompt-of "select" [done]) ai-prompts/choose-option! 0))
          "choose-option! no longer refuses a select prompt — #340's premise is gone"))

    (testing "the select refusal's RETURN value matches what it printed"
      ;; Advisor pass: every assertion on this arm captured stdout, so a return
      ;; to :reason "Use choose-card for select prompts" — the round-2 MINOR —
      ;; would not have been noticed. The reason is what an API caller reads.
      (doseq [[label prompt] [["no pickable cards" (prompt-of "select" [done])]
                              ["with a pickable card"
                               (assoc (prompt-of "select" [done])
                                      :selectable [{:cid "c-1" :title "Sure Gamble"}])]]]
        (let [result (helpers/with-mock-state
                      (helpers/mock-client-state :side "runner" :prompt prompt)
                      (with-out-str-discarded (ai-prompts/choose-option! 0)))]
          (is (= {:status :error :reason "Index refused on a select prompt"}
                 (select-keys result [:status :reason]))
              (str label ": " (pr-str result))))))

    (testing "and a selectable list of nothing but PHANTOMS is not sent to choose-card"
      ;; astra's round-2 MAJOR, which the first cut of this fix missed: the raw
      ;; count said 1, so the arm said "use choose-card <N>", and
      ;; `choose-card 0` then answered "Card resolution failed". A phantom is a
      ;; CID absent from this seat's view — here, one that resolves against an
      ;; empty board.
      (let [phantom (assoc (prompt-of "select" [done]) :selectable ["cid-not-in-view"])
            out (drive phantom ai-prompts/choose-option! 0)]
        (is (str/includes? out "no card you can pick")
            (str "a phantom-only selectable list still claims a pickable card: " out))
        (is (not (re-find #"use choose-card <N>, not choose <N>" out))
            (str "a phantom-only selectable list is steered to choose-card: " out))))

    (testing "and that refusal WITH selectable cards still names choose-card"
      ;; The differential control. A one-sided branch is satisfied by anything
      ;; that always takes the same arm, so the populated case is driven too.
      (let [populated (assoc (prompt-of "select" [done])
                             :selectable [{:cid "c-1" :title "Sure Gamble"}])
            out (drive populated ai-prompts/choose-option! 0)]
        (is (str/includes? out "(1 selectable card(s)) — use choose-card <N>, not choose <N>.")
            (str "the populated branch lost its verb: " out))
        (is (str/includes? out "Selectable cards:")
            (str "the populated branch lost its card list: " out))))

    (testing "the other half of the premise: the non-select fixture IS answerable by index"
      (with-redefs [ai-websocket-client-v2/send-message! (fn [_evt _data] true)
                    ai-prompts/wait-for-prompt-change! (fn [_eid & _] true)
                    ai-basic-actions/check-auto-end-turn! (fn [] nil)]
        (let [out (drive (prompt-of "other" [done]) ai-prompts/choose-option! 0)]
          (is (str/includes? out "✅ Chose:")
              (str "the non-select fixture cannot be answered by index either, "
                   "so naming `choose <N>` for it would be just as false: " out)))))

    (testing "neither fixture is a value prompt, where NO verb below applies"
      (is (nil? (ai-prompts/value-prompt-kind (prompt-of "select" [done]))))
      (is (nil? (ai-prompts/value-prompt-kind (prompt-of "other" [done]))))
      ;; The value-kind shapes are NOT a list of maps, which is what the
      ;; helper's docstring used to say. A trace ceiling is a LONG and a credit
      ;; prompt's :choices is the KEYWORD :credit. The Long is in the
      ;; no-choices matrix below because it is not value-kind and so reaches
      ;; the label path; :credit is NOT, because it routes to choose-primitive!
      ;; before ever getting there. Asserted so the matrix cannot quietly start
      ;; claiming otherwise.
      (is (nil? (ai-prompts/value-prompt-kind {:prompt-type "other" :choices 5})))
      (is (= :credit (ai-prompts/value-prompt-kind {:prompt-type "other" :choices :credit})))
      (is (= :trace (ai-prompts/value-prompt-kind {:prompt-type "trace" :choices 5})))
      (is (state/select-prompt-type? "select"))
      (is (not (state/select-prompt-type? "other"))))

    ;; ------------------------------------------------------------------
    ;; The arms, pinned WHOLE. A token probe cannot see a false promise
    ;; (#323 round 2), and these are recovery sentences — the wording is the
    ;; deliverable.
    ;; ------------------------------------------------------------------
    (testing "choose-labelled-value!'s wrong-number arm names the label, on both types"
      (doseq [prompt-type ["select" "other"]]
        (is (= (str "❌ \"Server 1\" is not on offer here — nothing pressed.\n"
                    "   The closest label names a different number:\n"
                    "      Server 10\n"
                    label-verb)
               (drive (prompt-of prompt-type [near]) ai-prompts/choose-by-value! "Server 1"))
            (str "wrong-number arm, prompt-type " prompt-type))))

    (testing "choose-labelled-value!'s ambiguous arm keeps BOTH halves, type-keyed"
      ;; Unlike the wrong-number arm, this one has printed the indices, so the
      ;; index fallback is actionable and stays — an advisor pass drove a
      ;; quote-carrying title where the LABEL half cannot be typed at all.
      ;; Which verb the second half names is still the #340 question.
      (doseq [[prompt-type verb] [["select" "choose-value \"<label>\""]
                                  ["other" "choose <N>"]]]
        (is (= (str "❌ \"Server 1\" matches 2 different choices — nothing pressed.\n"
                    "   It could have meant:\n"
                    "      0. Server 10\n"
                    "      1. Server 12\n"
                    "   → Give the full label, or press the one you meant with: " verb "\n")
               (drive (prompt-of prompt-type [near near-2])
                      ai-prompts/choose-by-value! "Server 1"))
            (str "ambiguous arm, prompt-type " prompt-type))))

    (testing "choose-labelled-value!'s no-match arm — #340's own driven case"
      (is (= (str "❌ No choice matching \"bogus\" found\n"
                  "Available choices:\n"
                  "  0. Done\n"
                  "   → Press the choice you meant with: choose-value \"<label>\"\n")
             (drive (prompt-of "select" [done]) ai-prompts/choose-by-value! "bogus")))
      (is (= (str "❌ No choice matching \"bogus\" found\n"
                  "Available choices:\n"
                  "  0. Done\n"
                  "   → Press the choice you meant with: choose <N>\n")
             (drive (prompt-of "other" [done]) ai-prompts/choose-by-value! "bogus"))))

    (testing "choose-card!'s empty-selectable arm"
      (is (= (str "❌ This prompt has text choices, not selectable cards.\n"
                  "   → Use 'prompt' to see the choices, then: choose-value \"<label>\"\n"
                  "   Current prompt type: select\n")
             (drive (prompt-of "select" [done]) ai-prompts/choose-card! 0)))
      (is (= (str "❌ This prompt has text choices, not selectable cards.\n"
                  "   → Use 'prompt' to see the choices, then: choose <N>\n"
                  "   Current prompt type: other\n")
             (drive (prompt-of "other" [done]) ai-prompts/choose-card! 0))))

    (testing "multi-choose!'s empty-selectable arm"
      (is (= (str "❌ This prompt has text choices, not selectable cards.\n"
                  "   → Use 'prompt' to see the choices, then: choose-value \"<label>\"\n"
                  "   Current prompt type: select\n")
             (drive (prompt-of "select" [done]) ai-prompts/multi-choose! "Done")))
      (is (= (str "❌ This prompt has text choices, not selectable cards.\n"
                  "   → Use 'prompt' to see the choices, then: choose <N>\n"
                  "   Current prompt type: other\n")
             (drive (prompt-of "other" [done]) ai-prompts/multi-choose! "Done"))))

    ;; ------------------------------------------------------------------
    ;; ROUND-2 MAJOR, found by BOTH seats and driven by both: these arms are
    ;; reached with no choices to match a label against — a run-priority
    ;; window, a waiting prompt, and no prompt at all — where the :else arm
    ;; printed an EMPTY "Available choices:" list and then named a verb
    ;; `choose-option!` refuses in those very states. No fixture here carried
    ;; choices, which is how it passed.
    ;; ------------------------------------------------------------------
    (testing "a prompt with no choices gets no answering verb at all"
      (doseq [[label prompt]
              [["run-priority window" {:prompt-type "run" :msg "You are approaching Archives"
                                       :eid "e-1"}]
               ["waiting prompt" {:prompt-type "waiting" :msg "Waiting for Corp" :eid "e-1"}]
               ["choices present but EMPTY" {:prompt-type "other" :msg "Pick one"
                                             :eid "e-1" :choices []}]
               ["choices a MAP, not a list" {:prompt-type "other" :msg "Pick one"
                                             :eid "e-1" :choices {:some "map"}}]
               ;; THE CASE THE ROUND-2 MAJOR WAS ABOUT, which the round-2
               ;; fixture set still did not drive (advisor pass): a trace
               ;; prompt arriving between `choose-by-value!`'s read and this
               ;; function's re-read carries :choices as a LONG. Before the
               ;; shape test moved above the matcher this threw
               ;; "Don't know how to create ISeq from: java.lang.Long".
               ["choices a LONG (trace ceiling)" {:prompt-type "other" :msg "Trace"
                                                  :eid "e-1" :choices 5}]

               ["no prompt at all" nil]]]
        (is (= (str "❌ No labelled choices to match \"bogus\" against.\n"
                    "   → Use 'prompt' to see what this window expects.\n")
               (drive prompt ai-prompts/choose-by-value! "bogus"))
            (str label))))

    (testing "and the dispatcher really does refuse `choose` in those states"
      ;; The premise of the round-2 finding, driven rather than asserted, for
      ;; the two states that carry a live prompt.
      (is (str/includes? (drive {:prompt-type "run" :msg "r" :eid "e-1"}
                                ai-prompts/choose-option! 0)
                         "'choose' does not apply here"))
      (is (str/includes? (drive {:prompt-type "waiting" :msg "w" :eid "e-1"}
                                ai-prompts/choose-option! 0)
                         "'choose' does not apply here"))
      (is (str/includes? (drive nil ai-prompts/choose-option! 0)
                         "no prompt is pending for you")))

    ;; ------------------------------------------------------------------
    ;; One absence sweep over every output a refused verb could creep back
    ;; into, so a regression fails here even if that arm's own equality case
    ;; was updated to match it.
    ;; ------------------------------------------------------------------
    (testing "no recovery on a select or choice-less prompt names a refused verb"
      (doseq [[label out]
              [["wrong-number/select" (drive (prompt-of "select" [near])
                                             ai-prompts/choose-by-value! "Server 1")]
               ["ambiguous/select" (drive (prompt-of "select" [near near-2])
                                          ai-prompts/choose-by-value! "Server 1")]
               ["no-match/select" (drive (prompt-of "select" [done])
                                         ai-prompts/choose-by-value! "bogus")]
               ["choose-card/select" (drive (prompt-of "select" [done])
                                            ai-prompts/choose-card! 0)]
               ["multi-choose/select" (drive (prompt-of "select" [done])
                                             ai-prompts/multi-choose! "Done")]
               ["run window" (drive {:prompt-type "run" :msg "r" :eid "e-1"}
                                    ai-prompts/choose-by-value! "bogus")]
               ["waiting prompt" (drive {:prompt-type "waiting" :msg "w" :eid "e-1"}
                                        ai-prompts/choose-by-value! "bogus")]
               ["no prompt" (drive nil ai-prompts/choose-by-value! "bogus")]]]
        ;; `choose-card <N>` is refused on the select rows too: those arms are
        ;; reached BECAUSE :selectable is empty, so there is no card to index.
        (is (not (re-find #"choose <N>|choose-card <N>" out))
            (str label " advises a verb this prompt refuses: " out))))))


(deftest no-printed-string-spells-a-text-capable-placeholder-unquoted
  ;; #341, generalised. The defect was `'choose-value <text>'` on the
  ;; most-copied advisory line: `dev/send_command`'s choose-value arm reads ONE
  ;; positional argument, so a seat substituting a multi-word label loses
  ;; everything after the first space — silently, and plausibly, because a
  ;; leading word like "Server" or "Sure" is often a real prefix.
  ;;
  ;; Pinning the two fixed lines individually is not enough, and a review seat
  ;; measured why: it mutated the THIRD house-standard line
  ;; (`ai_display.clj`'s diagnose-blocker surface, which was already correct)
  ;; back to the unquoted spelling and the whole namespace stayed green — no
  ;; test named that string. Section 2 cannot cover it either: the line spells
  ;; `choose-value` bare, and `mentions-in` requires an opening quote (#349).
  ;;
  ;; So this is a shape rule over every printed string instead, which needs no
  ;; list to maintain and catches the next site as well as these three. It uses
  ;; the same reader as section 2, so comments and docstrings cannot satisfy or
  ;; trip it.
  (let [;; `choose-value`, then an optional opening quote, a <slot>, and an
        ;; optional CLOSING quote. Round 2, astra: the first cut checked only
        ;; the opening one, so it passed `choose-value \"<text>` — which is
        ;; unrunnable as printed — after a seat removed just the closing
        ;; quote. Both or neither.
        re #"choose-value\s+(\"?)<([^>]*)>(\"?)"
        ;; A number is the one slot that needs no quotes: it cannot contain a
        ;; space, so the shell cannot split it. Everything else a seat
        ;; substitutes here — a card title, a server name, a button label — can
        ;; and usually does.
        space-free #{"number"}
        scanned (for [f (ai-source-files)
                      s (distinct (mapcat printed-strings
                                          (sweep/read-forms (.getPath f) (slurp f))))
                      m (re-seq re s)]
                  [(.getName f) m s])
        ;; ONE predicate, used by the corpus scan AND by the two-way test of
        ;; the needle below. They were two copies for one round and promptly
        ;; disagreed: the corpus rule was tightened and the test's copy was
        ;; not, so the tightening's own assertion failed. A rule with a second
        ;; copy is the defect class this whole file is about.
        ;;
        ;; A <number> needs no quotes, but ONE quote is not "no quotes" — an
        ;; advisor pass rewrote the numeric advice to `choose-value \"<number>`
        ;; and every assertion passed, because the exception skipped the check
        ;; entirely. Bash cannot run that line either.
        offending? (fn [open slot close]
                     (if (space-free slot)
                       (not= open close)                      ; unmatched quote
                       (not (and (= "\"" open) (= "\"" close)))))
        offenders (for [[file [_ open slot close] s] scanned
                        :when (offending? open slot close)]
                    [file slot s])]
    (is (empty? offenders)
        (str "a printed string offers `choose-value <" "slot>` with no inner "
             "quotes for a slot that can contain a space. send_command reads "
             "ONE positional argument, so a seat copying this loses everything "
             "after the first space (#341). Spell it choose-value \"<slot>\". "
             (pr-str (vec offenders))))

    ;; THE CORPUS, not just the needle. Round 2, fable: the round-1 comment
    ;; claimed this "cannot pass by matching nothing", and the only thing
    ;; asserted was the needle against three inline literals — an emptied or
    ;; moved `ai-source-files` would yield zero offenders and pass. So assert
    ;; the scan actually found the real mentions it is here to watch.
    (testing "the scan reaches a corpus that contains the mentions it guards"
      (is (<= 3 (count scanned))
          (str "the scan found almost nothing, so `empty? offenders` says "
               "nothing about the tree: " (pr-str (vec scanned))))
      ;; An advisor pass narrowed `ai-source-files` to ai_display.clj alone and
      ;; every assertion still passed, silently dropping the auto-end surface
      ;; from the guard. A count cannot see that; the FILE SET can. Derived
      ;; from the directory rather than listed, so it is not a second
      ;; hand-maintained inventory (#324's defect).
      (is (= (set (map #(.getName %)
                       (filter #(str/ends-with? (.getName %) ".clj")
                               (file-seq (io/file "dev/src/clj")))))
             (set (map #(.getName %) (ai-source-files))))
          "ai-source-files no longer covers every .clj under dev/src/clj")
      (is (some (fn [[_ [_ _ slot _] _]] (= "number" slot)) scanned)
          "the legitimate <number> mentions are gone from the corpus")
      (is (some (fn [[_ [_ open _ close] _]] (and (= "\"" open) (= "\"" close))) scanned)
          "no correctly-quoted mention is in the corpus either"))

    ;; MEASURED LIMIT, stated rather than left to be found: this cannot see a
    ;; placeholder SPLIT ACROSS STRING LITERALS. fable mutated
    ;; `ai_display.clj` to `(str "… choose-value " "<text>")` and the
    ;; namespace stayed green, and `ai_display.clj`'s #204 steer already builds
    ;; its verb and placeholder from separate literals, so the house style has
    ;; that shape. Closing it needs the walker to concatenate adjacent literals
    ;; inside a `str`, which is a change to section 2's reader, not to this
    ;; rule. Not fixed; the claim is narrowed to a placeholder written in ONE
    ;; literal.
    (testing "the needle finds what it should and spares what it should"
      (let [offends? (fn [line]
                       (seq (for [[_ open slot close] (re-seq re line)
                                  :when (offending? open slot close)]
                              slot)))]
        (is (offends? "then 'choose-value <text>'")
            "the needle no longer sees the defect it was written for")
        (is (offends? "then choose-value \"<text>")
            "a MISSING CLOSING quote is not flagged — astra's round-2 mutant")
        (is (offends? "then choose-value <text>\"")
            "a missing OPENING quote is not flagged")
        (is (not (offends? "then choose-value \"<text>\""))
            "the FIXED spelling is being flagged")
        (is (not (offends? "→ choose-value <number>, then continue"))
            "the legitimate <number> form is being flagged")
        (is (offends? "→ choose-value \"<number>, then continue")
            "an UNMATCHED quote on <number> is not flagged — the advisor's mutant")))))


(deftest the-two-selector-steer-agrees-with-the-one-definition
  ;; The two literals at ai_display.clj:3078 stay literal so section 2's static
  ;; inventory can still see them (see the comment there). The cost of a copy is
  ;; drift, so the copy is pinned AGAINST `core/choices-answer-verb` here rather
  ;; than merely against itself: if the one definition changes and this surface
  ;; does not, this fails.
  (doseq [prompt-type ["select" "other"]]
    (let [prompt {:prompt-type prompt-type
                  :msg "Choose a card"
                  :eid "e-1"
                  :choices [{:value "Done" :uuid "u-done"}]
                  :selectable [{:cid "c-1" :title "Sure Gamble"}]}
          out (with-out-str
                (ai-display/show-prompt-detailed
                 {:side "runner"
                  :gameid "g-1"
                  :game-state {:active-player "runner"
                               :runner {:credit 5 :click 3 :hand [] :rig {}
                                        :prompt-state prompt}
                               :corp {:credit 5 :servers {}}}}))
          verb (str "`" (ai-core/choices-answer-verb prompt-type) "`")]
      ;; Precondition: this really is the TWO-selector branch, which is the one
      ;; that names a verb per block. Without it the assertion below passes on
      ;; any output that merely fails to contradict it.
      (is (str/includes? out "This prompt has TWO selectors")
          (str "fixture no longer reaches the two-selector steer for "
               prompt-type ": " out))
      (is (str/includes? out (str "Choices block below → use " verb))
          (str "the inline copy has drifted from core/choices-answer-verb for "
               prompt-type " (expected " verb "): " out))
      ;; And the refused verb is not offered for the Choices block. Scoped to
      ;; that line: `choose-card <N>` is correct on the SELECTABLE line here,
      ;; so an output-wide absence sweep would be wrong.
      (when (state/select-prompt-type? prompt-type)
        (is (not (str/includes? out "Choices block below → use `choose <N>`"))
            (str "a select prompt's Choices block is steered to a refused "
                 "verb: " out))))))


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
