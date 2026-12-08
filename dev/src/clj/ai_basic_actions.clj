(ns ai-basic-actions
  "Turn management and basic game actions (credit, draw, end turn)"
  (:require [ai-websocket-client-v2 :as ws]
            [ai-state :as state]
            [ai-core :as core]
            [clojure.string :as str]))

;; Forward declaration for function used in take-credit! and draw-card!
(declare check-auto-end-turn!)
(declare start-turn!)
(declare turn-started-since-last-opp-end?)
(declare get-my-username)
(declare open-phase-window)

(defn- refuse-no-seat!
  "One refusal for 'this client holds no side, so there is no turn of ours to
   act on' (#127). Deliberately does NOT claim the game is over: :side is nil
   for a spectator watching a live game and for a resync that landed a board
   before matching our uid, as well as for a REPL that never joined. Asserting
   a teardown in those states is the #125 mistake — a confident false claim
   whose remedy (reset.sh) destroys the game."
  [what]
  (println (format "⛔ Refusing %s: this client has no side — no turn of yours to act on." what))
  (if (get-in @state/client-state [:game-state])
    ;; #323, and the round-1 panel's F14: this arm names NO resync, in any
    ;; form. :side is nil here, which is exactly the state that CANNOT tell a
    ;; started game from a leftover board — `leave-game!` nils :gameid/:side and
    ;; deliberately KEEPS :game-state, so joining an unstarted lobby B leaves A's
    ;; board cached under B's :gameid. Making the advice runnable there is #321's
    ;; round-2 MAJOR (resync-game! -> clear-game-state! nils :lobby-state, the
    ;; server returns nothing for a lobby with no :state, and a healthy lobby
    ;; becomes a failed resync) — DRIVEN, not argued, after the first cut of this
    ;; fix armed it. Worse for a spectator: the CLI's resync runs
    ;; reconnect-game!, which writes :side from the username, so a watcher ends
    ;; up reading a seat's board as its own.
    ;;
    ;; Three drafts of the SENTENCE, each wrong in the same way — it predicted
    ;; something it had not driven. "'status' says which" (round-2 panel): false,
    ;; a spectator's `status` and a seatless seat's are byte-identical and
    ;; neither names the seat state. "may be spectating, or awaiting a seat"
    ;; (advisor pass): the two-item hedge reads as exhaustive and omits the
    ;; commonest state — post-teardown, where the client is neither, it LEFT.
    ;; What is left is the one fact every state here shares.
    (println "   A board is cached, but this client holds no side in it.")
    (println "   Not in a game. Join one, or ./dev/reset.sh for a fresh game."))
  (core/with-cursor {:status :error :reason :no-side}))

;; ============================================================================
;; Auto-Start Turn Helpers
;; ============================================================================

(defn- get-my-username
  "Get the username for the current side from game state.
   Falls back to UID if game state/username is missing.
   Crucial for correctly identifying own log messages.

   The lookup itself lives in core/my-username — #191 was a SECOND, hand-rolled
   copy of it drifting (it rebuilt the name from the side instead of reading it),
   which is #129's argument in miniature. Only the uid fallback is local, because
   only this caller wants one: a log scan that cannot name us should make no
   claim, but these callers are asking \"which lines are mine\" and the uid is a
   better-than-nothing answer."
  []
  (let [client-state @state/client-state]
    (or (core/my-username client-state)
        (:uid client-state))))

(defn- player-usernames
  "Author candidates for rendered game-log lines. Prefer the board's two player
   names; retain the authenticated uid as the same fallback get-my-username uses
   while a partial state is arriving.

   These names are a REQUIREMENT of every turn-boundary scan, not a tiebreak
   between candidates: since #230/#231 a boundary line whose author is not in
   this list is not a boundary at all. So a name missing here makes that
   player's starts and ends invisible, and the direction each consumer then
   fails in matters:

   - can-start-turn? / start-turn! refuse — and can-start-turn? refuses with
     :opponent-identity-unknown rather than claiming :turn-already-played.
   - opponent-turn-underway? loses only its LOG arm; it still answers true from
     the opponent's clicks or from :active-player, so the self-heal stays
     :confirmed-ended unless neither of those is present either (delta seat's
     correction to an earlier, wider claim here). In that narrow state the
     decision becomes :resend — and the send is still fenced by the off-turn
     :active-player guard and the engine's guarded-end-turn, so it costs a round
     trip rather than a second end-turn.
   - already-ended-this-turn? is unaffected by a missing OPPONENT name; it needs
     ours, and the uid fallback supplies it.

   The one wire window where a name is missing is an opponent who has LEFT
   (`web/lobby.clj` dissocs that side's :user). `strip-state` ships both
   usernames while they are seated, but the post-leave board still serializes
   FULLY — `public-states` plus the JSON round trip retains an unnameable
   opponent (round-3 seat, executed) — so this is not a partial-state-only
   window, and an earlier claim here that no full state could reach it was
   wrong."
  [client-state]
  (distinct
    (keep identity [(get-in client-state [:game-state :corp :user :username])
                    (get-in client-state [:game-state :runner :user :username])
                    (:uid client-state)])))

(defn- print-no-board-cause!
  "Say why there is no board, claiming only as much as the state actually shows.

   `:game-state` nil has a FOURTH reading the old enumeration missed: an ordinary
   UNSTARTED LOBBY. A seated player in a waiting room has a :gameid, a side and no
   board — the same signature — and telling it the game 'has ended, been purged, or
   the resync did not complete', with `reset.sh` as the remedy, destroys the healthy
   lobby it is sitting in. That is the #125 mistake exactly: a confident false claim
   whose suggested recovery is the destructive one.

   `:lobby-state` is the discriminator, the same one ai-connection's
   boardless-started-game? keys on: it is dissoc'd the moment a full game state
   arrives, so an unstarted lobby still carries it with :started false, while a
   started game that lost its board has none."
  [client-state]
  (let [lobby (:lobby-state client-state)]
    (if (and lobby (not (:started lobby)))
      (do
        (println "   The game has not started yet — you are seated in a lobby.")
        (println "💡 Check the seats with: ./dev/send_command <side> status")
        (println "   Both players ready:    ./dev/send_command <side> start-game"))
      (do
        (println "   The game has ended, been purged, or the resync did not complete.")
        (println "💡 Confirm with: ./dev/send_command <side> game-over-status")
        (println "   Fresh game:    ./dev/reset.sh")))))

(defn- opponent-mulligan-pending?
  "True when the opponent has NOT finished their opening mulligan. Delegates to the
   single definition in ai-state (see it for the why).

   A delegating `defn-`, NOT `(def x core/x)`: the latter captures the function
   VALUE, so with-redefs in tests silently misses it and a REPL :reload of the
   owning namespace leaves this bound to the stale fn. A real duplicate here is
   what drifted from the wake path and produced #87 (wait woke :my-turn-start,
   start-turn then errored :opponent-mulligan). One predicate, one answer."
  [client-state]
  (core/opponent-mulligan-pending? client-state))

(defn- my-mulligan-pending?
  "True when WE have not yet answered our own opening mulligan. Same delegating
   `defn-` discipline as its sibling above, for the same reason."
  [client-state]
  (state/my-mulligan-pending? client-state))

(defn can-start-turn?
  "Check if we CAN legally start our turn right now.

   Returns map with:
   - :can-start (boolean) - whether we can start turn
   - :reason (keyword) - why we can/can't start

   Reasons:
   - :turn-already-started - we already have clicks
   - :turn-already-played - we already started/played this turn (checked via logs)
   - :opponent-restarted - opponent started a new turn after ending (we missed window)
   - :opponent-mulligan - opponent hasn't finished their opening mulligan yet
   - :not-first-player - Runner trying to start first turn (Corp goes first)
   - :first-turn - Corp can start first turn
   - :opponent-has-clicks - opponent still has clicks remaining
   - :opponent-not-ended - opponent hasn't ended turn (not in recent log)
   - :opponent-identity-unknown - board present, but it does not name the opponent,
     so no log scan can see their boundaries AND the authority cannot affirm the
     boundary either. When the authority CAN affirm it, the one stale log-derived
     arm is skipped and the ordinary arms below it decide
   - :no-game-state - nothing to reason about (purged game, or resync in flight)
   - :ready - all checks passed, can start turn"
  []
  (let [client-state @state/client-state
        my-side (keyword (:side client-state))
        opp-side (if (= my-side :runner) :corp :runner)
        my-clicks (get-in client-state [:game-state my-side :click])
        opp-clicks (get-in client-state [:game-state opp-side :click])
        turn-number (get-in client-state [:game-state :turn] 0)
        log (get-in client-state [:game-state :log])
        recent-log (vec (take-last 100 log))
        my-username (get-my-username)
        usernames (player-usernames client-state)
        ;; For the ownership arm only, and deliberately NOT the `my-side` above:
        ;; that one is the house-style `(keyword (:side ...))` hand-roll #129
        ;; exists to retire, and reconnect-game! (the `make resume` path) writes
        ;; :side capitalized until the resync normalizes it, so it can be :Corp.
        ;;
        ;; Not claiming a bug in this arm from that — I checked, and there is
        ;; none: with :end-turn true the authority's deciding clause compares
        ;; NAMES, and "Corp" never equals the engine's lowercase active-player,
        ;; so the capitalized spelling makes it read TRUE and the arm simply
        ;; does not fire. It is used because a predicate whose whole purpose is
        ;; to be the one authority should be fed by the one derivation, not
        ;; because the hand-roll is known to break here. nil when the seat has
        ;; no side, which disables the arm rather than NPEing on (name nil).
        my-side-name (some-> (state/my-side-kw client-state) name)

        ;; Use extracted log analysis helpers
        opp-end-indices (core/find-end-turn-indices recent-log my-username usernames)
        last-opp-end-idx (last opp-end-indices)

        opp-start-indices (core/find-start-turn-indices recent-log
                                                        :exclude-username my-username
                                                        :usernames usernames)
        last-opp-start-idx (last opp-start-indices)

        ;; Check if opponent started AGAIN after ending (they're playing again, we missed window)
        opp-restarted? (and last-opp-end-idx
                            last-opp-start-idx
                            (> last-opp-start-idx last-opp-end-idx))

        is-first-turn? (and (= turn-number 0)
                            (or (nil? my-clicks) (= my-clicks 0))
                            (or (nil? opp-clicks) (= opp-clicks 0))
                            (empty? opp-end-indices))

        ;; Check if we effectively already played this turn
        already-played? (turn-started-since-last-opp-end?)

        ;; BOARD THAT CANNOT NAME THE OPPONENT. Since #230/#231 every log scan
        ;; resolves a boundary's author against the board's usernames, so a
        ;; missing opponent name does not leave their lines merely unattributed
        ;; — it makes them INVISIBLE, and every arm derived from them answers
        ;; from our half of the log alone. `strip-state` ships :username for both
        ;; sides while they are seated; a player who LEAVES has theirs dissoc'd
        ;; (`web/lobby.clj`), and that board still serializes fully. Turn 0 is
        ;; excluded: the Corp's first turn needs no opponent evidence, and
        ;; refusing it would wedge the one turn nobody has yet acted in.
        unnameable-opponent? (and (pos? turn-number)
                                  (nil? (get-in client-state
                                                [:game-state opp-side :user :username])))

        ;; The one thing that can still say whose boundary it is when the log
        ;; cannot: the #31/#68 authority, plus the engine flag it keys on.
        ;;
        ;; `:active-player` is required PRESENT, and this is not a second
        ;; ownership derivation — it is a precondition on the authority's own
        ;; input. Its "opponent ended" clause is `(and end-turn (not= my-side
        ;; active-player))`, which a nil active-player satisfies, so on a board
        ;; that has already lost one field a second missing field would read as
        ;; affirmation (round-3 seat, MAJOR, executed on a partial board).
        authority-affirms-boundary?
        (and (true? (get-in client-state [:game-state :end-turn]))
             (not (str/blank? (get-in client-state [:game-state :active-player])))
             (state/my-turn-to-act? client-state my-side-name))]

    (cond
      ;; NO GAME STATE — must mirror start-turn!'s first branch, or the fix is
      ;; only half applied. With :game-state nil every input below defaults to
      ;; the Corp-first-turn signature (turn 0, nil clicks, empty log), so this
      ;; answered {:can-start true :reason :first-turn}. That is the PREFLIGHT
      ;; the autonomous loops gate on — `(when (:can-start check) (start-turn!))`
      ;; in ai-goldfish-corp / ai-heuristic-corp — so guarding only the wire
      ;; leaves the bot announcing "Auto-starting turn", being refused, and
      ;; going round again: the house autonomous-spin shape, with the wire safe
      ;; and the seat still stuck. (Guest-panel pass 2, HIGH: half-applied fix.)
      ;; #142: `map?`, not `nil?`. A raw [alterations removals] diff vector is
      ;; truthy, so `nil?` waved it through and every field below still read as
      ;; its falsy default — the first-turn signature again, one step further out.
      (not (state/board? (:game-state client-state)))
      {:can-start false :reason :no-game-state}

      ;; NO SEAT — mirrors start-turn!'s own first refusal (`refuse-no-seat!`,
      ;; #127), which this had no counterpart for (round-3 fresh seat, MAJOR,
      ;; pre-existing). A nil :side coexists with a perfectly valid board — a
      ;; spectator is exactly that — and every arm below then reads its falsy
      ;; default (`my-clicks` nil, no start line, no end line authored by a name
      ;; we do not have) and falls through to :ready. The loops gate on
      ;; :can-start alone, so they auto-started, were refused :no-side at the
      ;; wire, and went round again.
      ;;
      ;; Ranked above the ownership arm below because it is a precondition FOR
      ;; it: with no side there is nobody to ask the authority about. Disabling
      ;; that arm on a nil side — which is what it did — leaves this state
      ;; answered by the fallthrough, which is the fail-open.
      (nil? my-side-name)
      {:can-start false :reason :no-side}

      ;; Already have clicks - turn already started
      (and my-clicks (> my-clicks 0))
      {:can-start false :reason :turn-already-started}

      ;; CANNOT NAME THE OPPONENT AND THE AUTHORITY CANNOT SAY EITHER. The arms
      ;; below that read the log answer from our half of it alone in this window;
      ;; already-played? is the one that then told the seat :turn-already-played
      ;; about a turn it had not played, with the authority saying the opposite
      ;; (2026-09-21 panel, both seats, executed). Say what is actually missing.
      ;;
      ;; Only when the authority cannot affirm the boundary. Round 2's CRITICAL:
      ;; the four autonomous loops gate on :can-start alone, so refusing a state
      ;; the WIRE accepts wedges them forever — and start-turn! accepts this one
      ;; whenever :end-turn is true (its recency arm is subordinate to the flag,
      ;; and its authority arm permits). "True but permanent" is not better than
      ;; "false but recoverable"; both are bugs.
      (and unnameable-opponent?
           (not authority-affirms-boundary?))
      {:can-start false :reason :opponent-identity-unknown}

      ;; Already played this turn (0 clicks but log shows we started) — unless
      ;; the opponent cannot be named, in which case the authority has already
      ;; affirmed the boundary is ours (the arm above refuses otherwise) and this
      ;; arm is reading half a log: our own start line is visible, and the
      ;; opponent's end — the thing that makes it stale — is not.
      ;;
      ;; Round 3's CRITICAL is why this is a SUBORDINATION and not an allow-arm
      ;; ranked above: an allow-arm answered :ready before the vetoes BELOW it
      ;; had been consulted, so an opponent who ended with clicks still in hand
      ;; and then left got a preflight :ready against a wire that refuses
      ;; :opponent-has-clicks — the same loop spin from the other end. Skipping
      ;; the ONE stale arm is all the permission this window needs; every arm
      ;; below still gets to refuse.
      ;;
      ;; Deliberately not the general delegation of turn ownership to the
      ;; authority — that is #233's question and Michael's call. This changes
      ;; nothing on any board that names both players.
      (and already-played?
           (not unnameable-opponent?))
      {:can-start false :reason :turn-already-played}

      ;; Opponent hasn't finished their opening mulligan — starting now races
      ;; ahead of mulligan resolution and wedges the turn (clicks granted, but
      ;; every action bounces off the pending-mulligan prompt).
      (opponent-mulligan-pending? client-state)
      {:can-start false :reason :opponent-mulligan}

      ;; We have not answered our OWN mulligan. The engine will not stop us —
      ;; it grants the clicks and takes the mandatory draw with the decision
      ;; still live, which is how a Corp came to keep a six-card starting hand.
      (my-mulligan-pending? client-state)
      {:can-start false :reason :my-mulligan}

      ;; Opponent started a new turn after ending the previous one
      opp-restarted?
      {:can-start false :reason :opponent-restarted}

      ;; First turn for Runner - can't start (Corp goes first)
      (and is-first-turn? (= my-side :runner))
      {:can-start false :reason :not-first-player}

      ;; First turn for Corp - can start
      is-first-turn?
      {:can-start true :reason :first-turn}

      ;; Opponent still has clicks
      (and opp-clicks (> opp-clicks 0))
      {:can-start false :reason :opponent-has-clicks}

      ;; NOT OUR BOUNDARY — the mirror of start-turn!'s #220 arm (round-2 fresh
      ;; seat, MAJOR). Subordinating the recency arm below to :end-turn removed
      ;; the only thing that refused the FINISHER once its own start line had
      ;; also scrolled out of the window: `already-played?` stops answering, the
      ;; recency arm is exempted, and the preflight returned :ready for a state
      ;; start-turn! refuses :not-your-turn. The loop then auto-starts, is
      ;; rejected at the wire, and goes round again — the wire stays safe and
      ;; the seat stays stuck, which is the exact shape the :no-game-state arm
      ;; at the top of this cond exists to prevent.
      ;;
      ;; Ranked ABOVE the recency arm, as in start-turn!: the flag plus the
      ;; authority is the answer, and a log window does not get a second
      ;; opinion in either direction.
      (and (true? (get-in client-state [:game-state :end-turn]))
           (not (state/my-turn-to-act? client-state my-side-name)))
      {:can-start false :reason :not-your-turn}

      ;; Opponent hasn't ended.
      ;;
      ;; Subordinate to :end-turn, for the same reason as the twin arm in
      ;; start-turn! (#226) — but this is the copy that actually wedges a seat.
      ;; The four autonomous loops (goldfish corp/runner, heuristic corp/runner)
      ;; gate on THIS function, not on start-turn!'s return, so a refusal here
      ;; is not a message to a human — it is a loop that never starts its turn
      ;; and has nothing available to change the state. It spins every tick.
      ;;
      ;; my-turn-to-act?'s own docstring promises that it and can-start-turn?
      ;; "agree by construction"; with :end-turn true and the opponent's end
      ;; line pushed out of the 100-entry window (chat, or a spectator, lands in
      ;; the same :log), they did not: the authority said our move, this said
      ;; :opponent-not-ended. Ask the authority instead of a recency proxy.
      ;;
      ;; `(not (true? ...))` rather than `false?`, as in start-turn!: an ABSENT
      ;; :end-turn must keep the recency arm, or a partial state would read as
      ;; :ready and the loop would send over an unknown boundary.
      (and (not (true? (get-in client-state [:game-state :end-turn])))
           (empty? opp-end-indices))
      {:can-start false :reason :opponent-not-ended}

      ;; All checks passed
      :else
      {:can-start true :reason :ready})))

(defn turn-refusal-message
  "The refusal `ensure-turn-started!` prints, for one `can-start-turn?` reason.

   Extracted from that `case` so the mapping can be tested per reason rather than
   only through a board that produces the reason.

   Every reason `can-start-turn?` can refuse with has an arm (#321). Most of them
   did not: the rest printed a bare \"Turn not ready\" with no state and no step.
   No count is given here on purpose — three drafts of this paragraph carried
   three different ones, each stale the moment an arm was added, and a count
   nobody re-derives is how the gap lasted in the first place. The completeness
   claim is `every-reachable-refusal-names-its-state`, which enumerates.

   The one that mattered was :my-mulligan, the state every reset.sh leaves the
   seat in, so the project's own documented starting position produced the least
   informative refusal in the file. Its sibling :opponent-mulligan, one arm above
   it in `can-start-turn?`, had always had real advice.

   :turn-already-started DOES reach here, and an earlier draft of this docstring
   said it could not. The argument was that it requires clicks > 0 while
   `ensure-turn-started!` returns true for clicks > 0 — true of one snapshot, and
   there are two: `ensure-turn-started!` derefs the state atom for its own
   `my-clicks`, then `can-start-turn?` derefs it again. A start-turn diff landing
   between the two reads — precisely the retry this function asks for with its
   'Start pending, retry it in a moment' branch — gives clicks 0 to the first and
   :turn-already-started from the second. Narrow, but it is the window the retry
   advice steers seats into, so it gets an arm (review finding, round 1).

   The DEFAULT names the reason it was given. That is the half that keeps this
   fixed: the old default discarded the keyword, so a state nobody had written an
   arm for was indistinguishable from one nobody had heard of, and the gap was
   invisible from the output. A reason added to `can-start-turn?` later degrades
   to diagnosable rather than silent.

   This docstring makes no claim about the commands the arms cite. Two drafts did
   — 'all nine were checked against dev/send_command', then a delegation to a
   test — and both were false in a way nothing caught: the first was true only of
   the labels' existence and not of the advised form (the round-1 MAJOR), and the
   second pointed at a test that checked neither. What each arm's text must be is
   pinned instead by `expected-refusal-messages` in ai_turn_validation_test, as
   whole strings, so changing one is a visible edit to a test rather than a claim
   in prose."
  [reason]
  (case reason
    :opponent-has-clicks
    "❌ Cannot perform action: Opponent still has clicks remaining\n   Wait for their turn to end first"

    :opponent-not-ended
    "❌ Cannot perform action: Opponent hasn't ended their turn yet\n   Wait for opponent to complete their turn"

    :not-first-player
    "❌ Cannot perform action: Corp goes first\n   Wait for Corp to start and complete their turn"

    :opponent-mulligan
    "❌ Cannot perform action: Opponent hasn't finished their opening mulligan\n   Wait until they keep/mulligan, then start your turn"

    ;; Say what is actually missing. Every turn-boundary scan needs the
    ;; opponent's name, so without it this seat cannot tell whose boundary
    ;; it is holding — and the recovery is to find out whether they are
    ;; still at the table, not to wait for a turn that may already be ours.
    :opponent-identity-unknown
    "❌ Cannot perform action: The board does not name your opponent\n   Their turn boundaries are invisible until it does — they may have left the game\n   Use 'peer-status' to check, then 'status'"

    ;; We owe our OWN opening mulligan. Ranked in importance above everything
    ;; else here because it is what reset.sh leaves behind, and because
    ;; my-mulligan-pending? is the ONLY thing refusing it: game.core has no
    ;; ordering check (the engine trusts the client), so a seat that works
    ;; around this guard really does start the turn and take the mandatory draw
    ;; with the decision still live — a kept six-card starting hand, observed on
    ;; game e753fdee. The recovery is one word, and the old message withheld it.
    :my-mulligan
    "❌ Cannot perform action: You have not answered your own opening mulligan\n   Use 'keep-hand' (or 'mulligan') first, then start your turn\n   The engine will NOT refuse a start here — it grants the clicks and takes the mandatory draw with the decision still live"

    ;; Deliberately does NOT say whose move it is. "Wait for the opponent" was
    ;; the first draft and it is false in states this reason covers: the seat's
    ;; own turn may not have ended (`:end-turn` false, own start line in the log,
    ;; 0 clicks), where nothing is owed by the opponent and the resolving action
    ;; is the seat's own end-turn — or a prompt may be sitting on the seat.
    ;; `start-turn!` splits this same state four ways; rather than restate that
    ;; split here and be wrong in the arm nobody pictured, this weakens the
    ;; sentence and names the command that reports the real answer (review
    ;; finding, round 1 MAJOR).
    :turn-already-played
    "❌ Cannot perform action: This turn has already been played\n   Use 'status' to see what it still owes — a prompt on you, your own end-turn, or the opponent's move"

    :opponent-restarted
    "❌ Cannot perform action: The opponent started another turn after ending the previous one\n   Your start window has passed — use 'wait' until they end again"

    :not-your-turn
    "❌ Cannot perform action: It is not your turn\n   Use 'wait' until the opponent ends their turn"

    ;; This arm names NO recovery command, on purpose, and says nothing about
    ;; what `status` will report. Third draft; the first two were both MAJOR.
    ;;
    ;; Draft 1 said bare 'resync'. `resync` requires a game-id ("Usage:
    ;; ./dev/send_command <side> resync <game-id>") and a client with no game state is
    ;; exactly the client that does not know one, so a seat following it got a
    ;; usage error.
    ;;
    ;; Draft 2 fixed the FORM ('list-lobbies', then 'resync <game-id>') and
    ;; thereby made the advice EXECUTABLE in a state it is wrong for: a seated
    ;; player in a lobby that has not started has a :gameid, a side and no board,
    ;; the same signature, and its recovery is start-game, not a rejoin.
    ;; Following draft 2 there runs resync-game! -> clear-game-state!, which nils
    ;; :lobby-state, and the server sends nothing for a lobby with no :state,
    ;; converting a healthy lobby into a failed resync. Draft 1 died harmlessly
    ;; on a usage error; fixing the form ARMED it.
    ;;
    ;; Draft 3 then tried to EXPLAIN the states instead, and that was wrong too:
    ;; it claimed `status` names which boardless state this is and the recovery
    ;; for each. It does not. A never-joined client prints "Not in a game", which
    ;; was not in the list; a kept gameid with no board prints a message that
    ;; explicitly declines to say which case it is; the word "ended" appears in
    ;; none of the outputs; and for the game-gone and resync-failed verdicts
    ;; `status` is refused by send_command's own gate before it runs. The draft
    ;; also credited `print-no-board-cause!` for what the seat would see, and
    ;; that function is never reached from `status` at all — its only callers are
    ;; start-turn! and end-turn!.
    ;;
    ;; What survives all three rounds is one sentence with no claim in it.
    :no-game-state
    "❌ Cannot perform action: This client has no game state\n   Start with 'status'"

    ;; A nil :side coexists with a perfectly valid board — a spectator is exactly
    ;; that — so the advice is about the SEAT, not the board.
    ;;
    ;; DEFERRED, named here rather than only in a review note (#323's "Related,
    ;; and worth doing together"): "rejoin as a player" carries NO command, which
    ;; is honest but unactionable. It stays that way on purpose. An actionable
    ;; rejoin route from this state runs the resync path, and that is exactly the
    ;; #321 round-2 / #323 hazard — a leftover board under an unstarted lobby's
    ;; :gameid cannot be told apart from a started game here, so a runnable
    ;; rejoin would convert a healthy lobby into a failed resync. Making this
    ;; actionable needs the states discriminated FIRST, which is its own change.
    ;; Note also that this text is unquoted, so ai-advice-dispatchable-test
    ;; cannot see it — the documented quoted-needle gap, with a live instance.
    :no-side
    "❌ Cannot perform action: This client holds no seat in the game\n   Without a side there is nothing to act as — use 'status' to check, then rejoin as a player"

    ;; Reachable only through the two-snapshot window described in the
    ;; docstring: our own read saw 0 clicks, the second read saw the start. The
    ;; action was NOT sent, and the recovery is to retry it — not to re-send
    ;; start-turn, which is already the standing advice for a pending start.
    :turn-already-started
    "❌ Cannot perform action: Your turn had not started when this was checked, and had by the time it was re-checked\n   Retry the action in a moment — do NOT re-send start-turn, the turn is starting"

    ;; Names the reason. See the docstring: discarding it is what let the missing
    ;; arms above stay missing without anything saying so.
    (str "❌ Cannot perform action: Turn not ready (no advice written for "
         (pr-str reason) ")\n   Report this with 'status' output — the state is"
         " refusable but undescribed (#321)")))

(defn ensure-turn-started!
  "Check if turn is started, and if not but we CAN start, auto-start it.

   This implements auto-start-turn behavior:
   - If turn already started (we have clicks), returns true
   - If turn not started but we CAN start (opponent ended), auto-starts and returns true
   - If turn not started and we CAN'T start, prints error and returns false

   Returns:
   - true if ready to proceed with action (turn is started)
   - false if cannot proceed (turn not started and can't auto-start)"
  []
  (let [client-state @state/client-state
        my-side (keyword (:side client-state))
        my-clicks (get-in client-state [:game-state my-side :click] 0)
        can-start-result (can-start-turn?)]
    (cond
      ;; Already have clicks - turn started, ready to go
      (> my-clicks 0)
      true

      ;; Can start turn - auto-start it
      (:can-start can-start-result)
      (do
        (println "")
        (println "💡 Auto-starting turn (opponent has ended, you haven't started yet)")
        (let [result (start-turn!)]
          (cond
            ;; Sent but not acknowledged (report-start-turn-sent!): the clicks
            ;; are not there yet, so the action this auto-start was for cannot
            ;; go out. Saying "started successfully" here and sending anyway
            ;; was the contradiction the guest panel caught (MAJOR).
            (and (= (:status result) :success) (false? (:confirmed result)))
            (do
              (println "⏳ Start pending — your action was NOT sent. Retry it in a moment (do not re-send start-turn).")
              false)

            (= (:status result) :success)
            (do
              (println "✅ Turn started successfully")
              true)

            :else
            (do
              (println "❌ Auto-start failed")
              false))))

      ;; Cannot start turn - show specific error
      :else
      (do
        (println "")
        (println (turn-refusal-message (:reason can-start-result)))
        false))))

(defn- extract-turn-from-log
  "Extract turn number from log text like 'started their turn 5'"
  [text]
  (when text
    (let [match (re-find #"turn (\d+)" text)]
      (when match
        (Integer/parseInt (second match))))))

(defn turn-started-since-last-opp-end?
  "Check if we have effectively started our turn since the last time the opponent ended theirs.
   Uses robust log index and turn number comparison to handle:
   - Corp/Runner turn structure asymmetry
   - Async log ordering race conditions"
  []
  (let [client-state @state/client-state
        my-side (keyword (:side client-state))
        log (get-in client-state [:game-state :log])
        recent-log (vec (take-last 100 log))
        my-username (get-my-username)
        usernames (player-usernames client-state)

        ;; Use extracted log analysis helpers
        opp-end-indices (core/find-end-turn-indices recent-log my-username usernames)
        last-opp-end-idx (last opp-end-indices)
        last-opp-end-turn (when last-opp-end-idx
                            (core/extract-turn-number (:text (get recent-log last-opp-end-idx))))

        my-start-indices (core/find-start-turn-indices recent-log
                                                       :include-username my-username
                                                       :usernames usernames)
        last-my-start-idx (last my-start-indices)
        last-my-start-turn (when last-my-start-idx
                             (core/extract-turn-number (:text (get recent-log last-my-start-idx))))]

    (cond
      ;; No opponent end found (e.g. Game Start, Corp Turn 1)
      (nil? last-opp-end-idx)
      (boolean last-my-start-idx)

      ;; No start found at all?
      (nil? last-my-start-idx)
      false

      ;; Normal case: Start is after End
      (> last-my-start-idx last-opp-end-idx)
      true

      ;; Async/Edge case: Start is before End (in logs)
      (< last-my-start-idx last-opp-end-idx)
      (if (nil? last-my-start-turn)
        false
        (cond
          ;; I started a later turn (Async race: Start T2 logged before Opp End T1)
          (> last-my-start-turn last-opp-end-turn)
          true

          ;; Same turn numbers
          (= last-my-start-turn last-opp-end-turn)
          (if (= my-side :runner)
            true  ; Runner: Corp End T1 -> I Start T1. My Start T1 is "since" Corp End T1.
            false) ; Corp: I Start T1 -> Runner End T1. My Start T1 is NOT "since" Runner End T1.

          :else
          false)))))


(defn- wait-for-state!
  "Poll the client state until `pred` holds or `timeout-ms` expires. Returns the
   state that satisfied `pred`, or nil on timeout.

   The general form of wait-for-vitals-change!, for the same reason it exists:
   a truthy send means the socket TOOK the message, and only a state that has
   MOVED means the engine ran it. Three commands here used to sleep a fixed
   delay and then read whatever was cached (#151 N1/N2/N3): end-turn printed
   '⏳ … has NOT ended yet — end it' after the turn had ended, start-turn said
   '0 clicks remaining' after granting 4, remove-tag said '1 → 1 tags' after
   removing one. Every one of those was the PRE-action board narrated in the
   past tense, because a diff that has not landed leaves every field at its old
   value — indistinguishable from a refusal by inspection."
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [s @state/client-state]
        (cond
          (pred s) s
          (>= (System/currentTimeMillis) deadline) nil
          :else (do (Thread/sleep 50) (recur)))))))

(declare phase-windows)   ; the window table, defined with the window commands below

(defn- report-start-turn-sent!
  "After a start-turn has been SENT: wait for the engine to grant the clicks
   before describing the turn, then report the mandatory draw and any open
   phase-1.2 window. Both start-turn! arms used to carry a copy of this block,
   each sleeping one second and then reading the cached state — which on a
   slow diff printed '🟢 Ready to start your turn - 0 clicks remaining' for a
   turn that HAD started (#151 N2). When nothing moves, say so; never read the
   pre-send board as the verdict."
  [my-side before-hand]
  (let [started? (fn [s]
                   (let [gs (:game-state s)]
                     (or (pos? (get-in gs [my-side :click] 0))
                         (false? (:end-turn gs))
                         ;; A phase-1.2 window held open FOR ME only exists
                         ;; because my turn started (the engine opens it from
                         ;; start-turn); it is an acknowledgement in its own
                         ;; right, whatever the click count reads.
                         (= my-side (:owner (open-phase-window :phase-12))))))]
    (if (wait-for-state! started? core/action-timeout)
      (do
        (core/show-turn-indicator)
        ;; For Corp, show what was drawn (mandatory draw) with card text
        (when (= my-side :corp)
          (let [after-state @state/client-state
                hand (get-in after-state [:game-state :corp :hand])
                after-hand (count hand)
                new-card (last hand)
                card-title (get new-card :title "Unknown")]
            (when (> after-hand before-hand)
              (println (str "🃏 Drew: " card-title))
              (core/show-card-on-first-sight! card-title))))
        (when-let [w (open-phase-window :phase-12)]
          (when (= (:owner w) my-side)
            (println "⏸️  Start-of-turn (phase 1.2) window is open — a card is holding it.")
            ;; #243: from the phase table, per side. Only the Corp has a mandatory
            ;; draw (game.core.turns gates it on (= side :corp)); a side-blind
            ;; line told a Runner its draw was still to come.
            (println (format "   Not happened yet: %s."
                             (get-in phase-windows [:phase-12 :what-it-unblocks my-side])))
            (println "   Use any start-of-turn paid abilities now, then 'end-phase-12'.")))
        (core/with-cursor {:status :success :confirmed true}))
      (do
        (println (format "⏳ start-turn sent, but the engine has not confirmed it yet (no clicks granted after %ds)."
                         (quot core/action-timeout 1000)))
        (println "   Do NOT re-send. Use 'status' (or 'wait') in a moment — the turn is either starting or was refused.")
        (core/with-cursor {:status :success :confirmed false})))))

(defn start-turn!
  "Start your turn (gains clicks, Corp draws mandatory card).
   Validates that opponent has finished their turn to prevent desync.

   Validates:
   - It's actually your turn (checks :active-player)
   - Opponent has 0 clicks remaining
   - Opponent's end-turn appears in recent log
   - You don't already have clicks (prevents double-start)

   Returns {:status :error} if validation fails, {:status :success} if successful."
  []
  ;; ONE snapshot: the guard and the body must classify the same state. Reading
  ;; the atom twice reopened the check/use race — a leave/resync landing between
  ;; the two reads gives the body a nil side and the NPE is back (second-pass
  ;; guest catch).
  (let [snapshot @state/client-state]
   (if-not (state/my-side-kw snapshot)
    ;; #127 (behavioural sweep): with a board cached but no seat, `my-clicks`
    ;; read nil and the arithmetic below NPE'd before any guard could refuse.
    (refuse-no-seat! "start-turn")
    (let [client-state snapshot
        gameid (:gameid client-state)
        my-side (state/my-side-kw client-state)
        opp-side (if (= my-side :runner) :corp :runner)
        my-clicks (get-in client-state [:game-state my-side :click])
        opp-clicks (get-in client-state [:game-state opp-side :click])
        turn-number (get-in client-state [:game-state :turn] 0)
        log (get-in client-state [:game-state :log])
        recent-log (take-last 50 log)
        ;; IMPORTANT: Check that OPPONENT ended, not just that someone ended
        ;; This prevents Corp from ending and immediately starting again
        my-username (get-my-username)
        usernames (player-usernames client-state)
        ;; Chat and command echoes share the log. Only a direct turn boundary
        ;; authored by a known player can establish that the opponent ended.
        opp-ended? (some #(let [text (:text %)]
                            (and text
                                 (core/system-authored? %)
                                 (core/turn-log-author text usernames :end)
                                 (or (nil? my-username)
                                     (not= my-username (core/turn-log-author text usernames :end)))))
                        recent-log)
        ;; Upstream's two-phase end-turn pauses on :corp-post-discard / :runner-post-discard
        ;; when a card sets :force-post-discard-{self,opponent}. While active, end-turn-continue
        ;; has not run, so starting our turn would desync. Narrower than the removed prompt
        ;; guard (keyed on a specific state flag, not any prompt) so autoresolve-fisk-ftt is
        ;; unaffected.
        post-discard-active? (or (get-in client-state [:game-state :corp-post-discard :active])
                                 (get-in client-state [:game-state :runner-post-discard :active]))
        ;; Opponent's opening mulligan still pending (our own prompt is the
        ;; "waiting for opponent to keep/mulligan" window). Starting now wedges
        ;; the turn — see opponent-mulligan-pending?.
        opp-mulligan-pending? (opponent-mulligan-pending? client-state)
        ;; Our OWN opening mulligan, still unanswered. Nothing downstream
        ;; refuses this — see my-mulligan-pending? — so this guard is the only
        ;; thing standing between the seat and a six-card starting hand.
        own-mulligan-pending? (my-mulligan-pending? client-state)
        ;; Turn 0 special case: no end-turn yet, both at 0 clicks (or nil before game starts)
        ;; CRITICAL: Must check turn = 0, otherwise Corp ending turn 1 looks like first-turn!
        is-first-turn? (and (= turn-number 0)
                           (or (nil? my-clicks) (= my-clicks 0))
                           (or (nil? opp-clicks) (= opp-clicks 0))
                           (not opp-ended?))]

    (cond
      ;; NO GAME STATE — the guard end-turn! already has, and start-turn! did not.
      ;; resync-game! clears :game-state but PRESERVES :gameid, so in that window
      ;; every value below reads as its falsy default: turn defaults to 0, clicks
      ;; are nil, no opponent end-turn is in the (empty) log — which is precisely
      ;; the is-first-turn? signature. start-turn then went out on the preserved
      ;; gameid, and if the real game is still at the mulligan it reproduces #131
      ;; through the back door.
      ;;
      ;; This is why the :keep guard alone is not enough: my-mulligan-pending? is
      ;; keyed on `false?`, so an ABSENT flag reads "not pending". That is the
      ;; right answer to "does the flag say unresolved?" and the wrong answer to
      ;; "may I send?". Unknown state is not permission — it needs its own
      ;; refusal, ahead of every branch that sends. (Guest-panel CRITICAL.)
      ;; #142: `map?`, not `nil?` — see can-start-turn?. A truthy non-board got
      ;; past this guard and put `start-turn` on the wire.
      (not (state/board? (:game-state client-state)))
      (do
        (println "⛔ Refusing start-turn: no game state — there is no turn to start.")
        (print-no-board-cause! client-state)
        (core/with-cursor {:status :error :reason :no-game-state}))

      ;; ERROR: Post-discard consent phase still active — opponent (or we) haven't acknowledged
      ;; the end-of-turn pause yet, so end-turn-continue hasn't run.
      post-discard-active?
      (do
        (println "❌ ERROR: Previous turn still resolving post-discard phase")
        (println "   A card requires both players to pass priority before the turn truly ends")
        ;; This window has no timer: 'wait' alone never clears it (see
        ;; game.ai-phase-windows-test). Name the command that does.
        (println "   Use 'end-post-discard' to pass — then 'wait' if the opponent still has to")
        (core/with-cursor {:status :error :reason :post-discard-pending}))

      ;; ERROR: Bug #11 fix - Runner trying to start first turn (Corp always goes first)
      (and is-first-turn?
           (= my-side :runner))
      (do
        (println "❌ ERROR: It's not your turn")
        (println "   Corp always goes first in turn 1")
        (println "   Wait for Corp to start and complete their turn")
        (core/with-cursor {:status :error :reason :not-your-turn :expected-side "corp"}))

      ;; ERROR: Opponent hasn't finished their opening mulligan yet. Starting
      ;; now races ahead of mulligan resolution and wedges the turn.
      opp-mulligan-pending?
      (do
        (println "❌ ERROR: Opponent hasn't finished their opening mulligan yet")
        (println "   Starting now would race ahead of mulligan resolution and wedge your turn")
        (println "   Use 'wait' until they keep/mulligan, then start-turn")
        (core/with-cursor {:status :error :reason :opponent-mulligan}))

      ;; ERROR: WE haven't answered our own opening mulligan. This must refuse
      ;; before the is-first-turn? branch below, which sends unconditionally:
      ;; the engine has no ordering check, so the send really starts the turn
      ;; and really takes the mandatory draw while "Keep hand?" is still live.
      ;; The seat then keeps a six-card hand — a permanent, game-affecting
      ;; advantage taken by following our own "Ready to start your turn" hint.
      own-mulligan-pending?
      (do
        (println "❌ ERROR: You haven't answered your own opening mulligan yet")
        (println "   Starting now would take your mandatory draw with 'Keep hand?' still open")
        (println "   Use 'keep-hand' (or 'mulligan') first, then start-turn")
        (core/with-cursor {:status :error :reason :my-mulligan}))

      ;; ALLOW: First turn (turn 0) - no prior end-turn exists
      is-first-turn?
      (let [before-hand (count (get-in client-state [:game-state my-side :hand]))
            sent? (ws/send-message! :game/action
                                    {:gameid gameid
                                     :command "start-turn"
                                     :args nil})]
        (if-not sent?
          (do
            (println "❌ ERROR: Failed to send start-turn (server unreachable?)")
            (println "   Check the game server is running, then retry")
            (core/with-cursor {:status :error :reason :send-failed}))
          (report-start-turn-sent! my-side before-hand)))

      ;; ERROR: Already have clicks (turn already started)
      (> my-clicks 0)
      (do
        (println (format "❌ ERROR: Turn already started (%d clicks remaining)" my-clicks))
        (println "   Complete your turn before starting a new one")
        (core/with-cursor {:status :error :reason :turn-already-started :clicks my-clicks}))

      ;; ERROR: Opponent hasn't ended turn yet
      (> opp-clicks 0)
      (do
        (println (format "❌ ERROR: Opponent still has %d click(s)" opp-clicks))
        (println (format "   Wait for %s to finish their turn first" (name opp-side)))
        (core/with-cursor {:status :error :reason :opponent-has-clicks :opp-clicks opp-clicks}))

      ;; #220: :end-turn says a real boundary exists; :active-player still
      ;; names the player who JUST ended until the next player starts.  An old
      ;; opponent "is ending" line anywhere in the log is therefore not turn
      ;; ownership.  Ask the same authority used by wait/status so the finisher
      ;; cannot start a second consecutive turn.
      (and (true? (get-in client-state [:game-state :end-turn]))
           (not (state/my-turn-to-act? client-state (name my-side))))
      (do
        (println "⛔ Refusing start-turn: this turn boundary belongs to your opponent.")
        (println (format "   Wait for %s to start and complete their turn." (name opp-side)))
        (core/with-cursor {:status :error
                           :reason :not-your-turn
                           :expected-side (name opp-side)}))

      ;; ERROR: Opponent end-turn not in recent log.
      ;;
      ;; #226: SUBORDINATE to the :end-turn arm above. This is a RECENCY test
      ;; standing in for an ordering question — the same shape as #220 itself,
      ;; and the same shape as the #31/#68 house rule that turn ownership has
      ;; one authority. When :end-turn is true the arm above has already asked
      ;; that authority (my-turn-to-act?, what `wait` and `status` answer with)
      ;; and declined to refuse; this arm must not then overrule it on the
      ;; grounds that the opponent's "is ending" line has scrolled out of a
      ;; 50-entry window. Chat is what scrolls it: the engine emits "is ending"
      ;; at end-turn-continue, after the discard step, so engine lines rarely
      ;; follow it — but chat shares the :log and a human or spectator can fill
      ;; the window while we are owed the start. The seat was then told
      ;; "Opponent hasn't ended their turn yet" about an opponent who ended —
      ;; a false statement, with no exit for an unattended seat, because the
      ;; two surfaces it would consult disagree with the one that refused it.
      ;;
      ;; Deliberately `(not (true? ...))`, not `false?`: the :end-turn FALSE
      ;; path keeps this arm, and so does an ABSENT :end-turn (older fixtures).
      ;; #220 left the false path alone because the no-turn-boundary arm below
      ;; gives it a more specific recovery, and that stays true.
      (and (not (true? (get-in client-state [:game-state :end-turn])))
           (not opp-ended?))
      (do
        (println "❌ ERROR: Opponent hasn't ended their turn yet")
        (println (format "   Recent log doesn't show %s ending turn" (name opp-side)))
        (println "   Wait for opponent to complete their turn")
        (core/with-cursor {:status :error :reason :opponent-not-ended}))

      ;; NO BOUNDARY (guest panel, #151 round 4). board.cljs renders Start Turn
      ;; only while the engine's :end-turn is TRUE; it is false for the whole of
      ;; a turn in progress and only flips at end-turn-continue. The #117
      ;; orphaned shape — my turn, 0 clicks, not ended — passed every check
      ;; above (the opponent's "is ending" line is still in the log window), so
      ;; the send went out, the engine no-op'd it (:turn-started is set), and
      ;; the acknowledgement wait was satisfied by the PRE-send state. Refuse
      ;; before the send, and say what the state is. Turn 0 is the is-first-turn?
      ;; arm above; a state without the key (older fixtures) is not refused.
      (and (pos? turn-number)
           (false? (get-in client-state [:game-state :end-turn])))
      (let [gs (:game-state client-state)
            my-prompt (state/get-prompt client-state)
            active-me? (= (str/lower-case (or (:active-player gs) "")) (name my-side))]
        (println "⛔ Refusing start-turn: no turn boundary — a turn is still in progress (the engine's :end-turn is not set).")
        ;; The recovery line must respect PROMPT OWNERSHIP before it reads the
        ;; active player (fresh-seat delta review, MAJOR): a Corp holding
        ;; Lightning Laboratory's derez choice inside the Runner's turn-end was
        ;; told to 'wait' for a resolution that waits on it, and an active
        ;; Corp with a waiting prompt was told to end a turn already ending.
        (println (cond
                   (and my-prompt (not (state/waiting-prompt-type? (:prompt-type my-prompt))))
                   (str "   A prompt is on YOU — resolve it first (see 'prompt'): " (:msg my-prompt))

                   my-prompt
                   "   You are waiting on the opponent's decision — use 'wait'."

                   ;; No phase-window arms here: a post-discard window is refused
                   ;; by the post-discard-active? arm above, and phase 1.2 opens
                   ;; only after the clicks are granted (turns.clj), so its owner
                   ;; hits the clicks guard and the other seat the opp-clicks
                   ;; guard — both earlier (round-3 seat: unreachable).
                   active-me?
                   "   It is YOUR turn, out of clicks and not ended — use 'end-turn' (or 'smart-end-turn')."

                   :else
                   "   The opponent's turn has not ended — use 'wait'."))
        (core/with-cursor {:status :error :reason :no-turn-boundary :turn turn-number}))

      ;; OK: All validations passed
      ;; active-player does not switch until start-turn succeeds.  The boundary
      ;; guard above accounts for that: the side owed the start is the one that
      ;; is NOT active while :end-turn is true.
      :else
      (let [before-hand (count (get-in client-state [:game-state my-side :hand]))
            sent? (ws/send-message! :game/action
                                    {:gameid gameid
                                     :command "start-turn"
                                     :args nil})]
        (if-not sent?
          ;; Send failed (e.g. server unreachable). Don't print the stale
          ;; "Ready to start your turn" indicator — that falsely looks like success.
          (do
            (println "❌ ERROR: Failed to send start-turn (server unreachable?)")
            (println "   Check the game server is running, then retry")
            (core/with-cursor {:status :error :reason :send-failed}))
          (report-start-turn-sent! my-side before-hand))))))))

;; ============================================================================
;; Phase windows (start-of-turn 1.2, and the forced post-discard pause)
;; ============================================================================
;;
;; The engine opens both windows on every turn boundary and, when no card is
;; holding one, closes it again in the same breath (turns.clj:136, :262) — which
;; is why tutorial-deck games never saw one. When a card DOES hold it open there
;; is no timer and no implicit exit: an explicit command is the only way out. The
;; reference client puts a button on each (`board.cljs/basic-actions`); we had
;; none, so a seat that hit one waited forever. Pinned in
;; game.ai-phase-windows-test.
;;
;; Which command to send is not a free choice — it mirrors the button:
;;   active player, no consent needed -> the plain "end" command
;;   consent needed (either seat)     -> the "pass-priority" command, and the
;;                                       window closes only once BOTH have passed.

(def ^:private phase-windows
  {:phase-12
   {:name "start-of-turn (phase 1.2)"
    :zone-keys {:corp :corp-phase-12 :runner :runner-phase-12}
    :end-command "end-phase-12"
    :pass-command "phase-12-pass-priority"
    :what-it-unblocks {:corp "the mandatory draw and every start-of-turn trigger"
                       :runner "the Runner's first click and every start-of-turn trigger"}}
   :post-discard
   {:name "end-of-turn (post-discard)"
    :zone-keys {:corp :corp-post-discard :runner :runner-post-discard}
    :end-command "end-post-discard"
    :pass-command "post-discard-pass-priority"
    :what-it-unblocks {:corp "the end of the Corp's turn"
                       :runner "the end of the Runner's turn"}}})

(defn open-phase-window
  "The open window of the given kind (:phase-12 / :post-discard), or nil.

   Returns {:owner :corp|:runner  ; whose phase it is — the active player
            :window {...}          ; the raw state map
            :requires-consent? bool
            :i-passed? bool}"
  [kind]
  (let [{:keys [zone-keys]} (get phase-windows kind)
        gs (get-in @state/client-state [:game-state])
        my-side (state/my-side-kw)]
    (some (fn [[owner k]]
            (let [w (get gs k)]
              (when (:active w)
                {:owner owner
                 :window w
                 :requires-consent? (boolean (:requires-consent w))
                 :i-passed? (boolean (get w my-side))})))
          zone-keys)))

(defn- close-phase-window!
  "Send the command that closes an open phase window, mirroring board.cljs."
  [kind]
  (let [{:keys [name end-command pass-command what-it-unblocks]} (get phase-windows kind)
        my-side (state/my-side-kw)
        ;; `name` is destructured above as the window's display String, so the
        ;; core fn must be qualified here (as it is at the not-my-window arm).
        opponent (some-> my-side clojure.core/name core/other-side)
        gameid (:gameid @state/client-state)
        {:keys [owner requires-consent? i-passed?] :as open} (open-phase-window kind)]
    (cond
      ;; No seat, no turn of ours to act on. This must come FIRST: with my-side
      ;; nil the two guards below both fall through on a consent-required window
      ;; (i-passed? reads (get w nil) => false, and the not-my-window arm is
      ;; disabled by the consent flag), so the seat would send a pass-priority
      ;; the server discards for a spectator and then report "✅ Passed".
      (nil? my-side)
      (refuse-no-seat! (:end-command (get phase-windows kind)))

      (nil? open)
      (do
        (println (format "❌ ERROR: No %s window is open" name))
        (println "   Nothing to close — check 'status' for what is actually blocking you")
        (core/with-cursor {:status :error :reason :no-window-open}))

      i-passed?
      (do
        (println (format "⏳ You have already passed the %s window" name))
        (println (format "   Waiting on %s to pass too — use 'wait'" opponent))
        (core/with-cursor {:status :waiting-input :reason :already-passed}))

      ;; The opponent's window, with no consent required, is not ours to close.
      (and (not= owner my-side) (not requires-consent?))
      (do
        (println (format "❌ ERROR: This %s window belongs to %s alone" name (clojure.core/name owner)))
        (println "   No card is forcing a shared window, so only they can close it — use 'wait'")
        (core/with-cursor {:status :error :reason :not-my-window}))

      :else
      (let [command (if requires-consent? pass-command end-command)
            sent? (ws/send-message! :game/action
                                    {:gameid gameid :command command :args nil})]
        (if-not sent?
          (do
            (println "❌ ERROR: Failed to send (server unreachable?)")
            (core/with-cursor {:status :error :reason :send-failed}))
          (do
            (Thread/sleep core/standard-delay)
            (let [still-open (open-phase-window kind)]
              (cond
                (nil? still-open)
                (do
                  (println (format "✅ Closed the %s window — this releases %s"
                                   name (get what-it-unblocks owner)))
                  (core/with-cursor {:status :success}))

                (:requires-consent? still-open)
                (do
                  (println (format "✅ Passed on the %s window" name))
                  (println (format "   It stays open until %s passes as well — use 'wait'" opponent))
                  (core/with-cursor {:status :waiting-input :reason :awaiting-opponent-pass}))

                :else
                (do
                  (println (format "⚠️  Sent '%s' but the %s window is still open" command name))
                  (println "   Check 'status'; this should not happen")
                  (core/with-cursor {:status :error :reason :window-still-open}))))))))))

(defn end-phase-12!
  "Close the start-of-turn (phase 1.2) window.

   Until this is sent, the active player's start-of-turn triggers (and, for the
   Corp, its mandatory draw) have not happened, however many clicks have been
   spent."
  []
  (close-phase-window! :phase-12))

(defn end-post-discard!
  "Close the forced end-of-turn (post-discard) window, so the turn can actually end."
  []
  (close-phase-window! :post-discard))

(defn indicate-action!
  "Signal you want to use a paid ability (pauses game for priority window)"
  []
  (let [client-state @state/client-state
        gameid (:gameid client-state)]
    (ws/send-message! :game/action
                      {:gameid gameid
                       :command "indicate-action"
                       :args nil})))

(defn- clicks-left
  "Clicks remaining for my side, or nil if unknown."
  []
  (let [s @state/client-state]
    (get-in s [:game-state (keyword (:side s)) :click])))

(defn- my-vitals
  "[credits clicks hand-size] for my side — the cheap observable proof that an
   action actually did something."
  []
  (let [s @state/client-state
        side (keyword (:side s))]
    [(get-in s [:game-state side :credit])
     (get-in s [:game-state side :click])
     (count (get-in s [:game-state side :hand]))]))

(defn- wait-for-vitals-change!
  "Poll until my vitals differ from `before`, or the timeout expires. Returns
   true if something moved.

   Replaces a bare `(Thread/sleep medium-delay)` + compare. That pattern cannot
   tell 'the engine refused this' from 'the state diff has not landed yet': the
   client applies each diff atomically via differ/patch, so a not-yet-arrived
   update leaves EVERY field at its old value, which is indistinguishable from a
   refusal by inspection. Waiting for a change and only then concluding
   'refused' makes the negative meaningful — and it also returns as soon as the
   diff lands, so the happy path gets faster, not slower."
  [before timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (not= before (my-vitals)) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 50) (recur))))))

(defn repeat-action!
  "Run a click action up to `n` times, stopping early on failure or when the
   clicks run out.

   The command log showed these arrive in BURSTS, not as deliberate repeats:
   take-credit ran back-to-back 125 times at a 2s median (98% inside 5s),
   advance 74 times at 1s, draw 56 times. That is one intent typed N times
   because the command took no count. (Contrast `status`, which repeats at a
   15s median — that is a seat waiting, a different problem.)

   Stopping on click exhaustion is load-bearing, not defensive: the underlying
   actions call check-auto-end-turn!, so the click that empties the pool can END
   THE TURN mid-loop. Continuing would then fire actions into the opponent's
   turn. The clicks check is skipped before the first action because the turn may
   legitimately not be started yet (the actions auto-start it)."
  [n action! label]
  ;; Pre-flight: say up front that the count exceeds the clicks in hand, rather
  ;; than discovering it N-1 actions in. Only when the turn is already started
  ;; (clicks > 0) — at 0 clicks we cannot distinguish 'spent' from 'not started
  ;; yet', and the actions auto-start the turn, so refusing there would break
  ;; the first action of a turn.
  (let [avail (clicks-left)]
    (when (and (some? avail) (pos? avail) (> n avail))
      (println (format "⚠️  Asked for %d %s but only %d click(s) in hand — will stop at %d"
                       n label avail avail))))
  (loop [done 0]
    (cond
      (>= done n)
      (do (when (> n 1) (println (format "✅ Completed %d %s" done label)))
          (core/with-cursor {:status :success :data {:times done :requested n}}))

      (and (pos? done) (some? (clicks-left)) (not (pos? (clicks-left))))
      (do (println (format "⏹️  Stopped after %d of %d %s — no clicks left" done n label))
          (core/with-cursor {:status :partial :data {:times done :requested n}}))

      :else
      (let [r (action!)]
        (if (= :success (:status r))
          (recur (inc done))
          (do (when (pos? done)
                (println (format "⏹️  Stopped after %d of %d %s" done n label)))
              (update r :data merge {:times done :requested n})))))))

(defn phase-locked?
  "True while a phase-1.2 or post-discard window is open — board.cljs's
   `phase-locked`, which hides EVERY basic-action button. The engine does not
   check it, and `start-turn` grants the clicks BEFORE opening the phase-1.2
   window (game.core.turns), so 'clicks>0' is not evidence the action phase has
   begun (#152 guest panel: a credit click inside an Anson Rose window goes
   through)."
  []
  (boolean (or (open-phase-window :phase-12) (open-phase-window :post-discard))))

(defn ensure-can-act!
  "ensure-turn-started! AND not phase-locked — the pre-send predicate of every
   basic action (credit / draw / purge / remove-tag / trash-resource / run),
   mirroring board.cljs's `(and (not phase-locked) (playable? …))`. Prints the
   refusal and returns false when locked."
  []
  (and (ensure-turn-started!)
       (if (phase-locked?)
         (let [w (or (open-phase-window :phase-12) (open-phase-window :post-discard))
               kind (if (open-phase-window :phase-12) "start-of-turn (phase 1.2)" "end-of-turn (post-discard)")
               closer (if (open-phase-window :phase-12) "end-phase-12" "end-post-discard")]
           (println (format "⛔ Refusing: the %s window is open — basic actions are locked until it closes." kind))
           (println (format "   Use '%s' (the active player) or 'wait' if it is the opponent's window to close.%s"
                            closer (if (:requires-consent? w) " This one needs both players to pass." "")))
           false)
         true)))

(defn take-credit!
  "Click for credit (shows before/after).
   Auto-starts turn if needed (opponent has ended and we haven't started yet).

   With `n`, clicks for credit up to n times (stops early if clicks run out)."
  ([n] (repeat-action! n take-credit! "credit clicks"))
  ([]
  (if (ensure-can-act!)
    (let [client-state @state/client-state
          side (:side client-state)
          before-credits (get-in client-state [:game-state (keyword side) :credit])
          before-clicks (get-in client-state [:game-state (keyword side) :click])
          vitals-before (my-vitals)
          gameid (:gameid client-state)]
      (ws/send-message! :game/action
                        {:gameid gameid
                         :command "credit"
                         :args nil})
      (wait-for-vitals-change! vitals-before core/action-timeout)
      (let [client-state @state/client-state
            side (:side client-state)
            after-credits (get-in client-state [:game-state (keyword side) :credit])
            after-clicks (get-in client-state [:game-state (keyword side) :click])]
        (core/show-before-after "💰 Credits" before-credits after-credits)
        (core/show-before-after "⏱️  Clicks" before-clicks after-clicks)
        ;; NEITHER credits NOR clicks moved => the engine refused the action
        ;; (e.g. clicking for credit during a run). Reporting :success here is
        ;; the misleading-output bug: `take-credit` mid-run printed
        ;; "💰 Credits: 2 → 2" and still claimed success. Harmless-looking alone,
        ;; but a count argument then repeats the no-op and cheerfully reports
        ;; "Completed 2 credit clicks". Both signals together, because a state
        ;; sync arriving late could leave one of them briefly stale.
        (if (and (= before-credits after-credits)
                 (= before-clicks after-clicks))
          (do (println "❌ No credit gained — action was refused (in a run? not your turn?)")
              (core/with-cursor {:status :error
                                 :reason "Credit action had no effect"
                                 :data {:before-credits before-credits
                                        :before-clicks before-clicks}}))
          (do
            ;; Show turn indicator only if we won't auto-end (which shows its own)
            (when (> after-clicks 0)
              (core/show-turn-indicator))
            (check-auto-end-turn!)
            (core/with-cursor
              {:status :success
               :data {:before-credits before-credits
                      :after-credits after-credits
                      :before-clicks before-clicks
                      :after-clicks after-clicks}})))))
    (core/with-cursor {:status :error :reason "Failed to start turn"}))))

(defn draw-card!
  "Draw a card (shows before/after).
   Auto-starts turn if needed (opponent has ended and we haven't started yet).

   With `n`, draws up to n times (stops early if clicks run out)."
  ([n] (repeat-action! n draw-card! "draws"))
  ([]
  (if (ensure-can-act!)
    (let [client-state @state/client-state
          side (:side client-state)
          hand-before (get-in client-state [:game-state (state/my-side-kw client-state) :hand])
          before-hand (count (get-in client-state [:game-state (keyword side) :hand]))
          before-clicks (get-in client-state [:game-state (keyword side) :click])
          ;; #127: through the authority, not a bare keyword-of-side.
          deck-count (get-in client-state [:game-state (state/my-side-kw client-state) :deck-count])
          vitals-before (my-vitals)
          gameid (:gameid client-state)]
     ;; #152: board.cljs enables Draw only while (pos? (:deck-count @me)).
     ;; (The basic action card's draw has :req (not-empty deck), so the engine
     ;; itself refuses the click-draw — only MANDATORY/effect draws deck the
     ;; Corp. The guard is a pure UI mirror that turns a silent engine no-op
     ;; into a named refusal; guest panel corrected my first, wrong rationale.)
     (if (and (some? deck-count) (not (pos? deck-count)))
       (do
         (println (format "❌ Cannot draw: your deck is empty (%s)."
                          (if (core/side= "Corp" side)
                            "R&D has no cards to draw"
                            "the stack has no cards to draw")))
         (core/with-cursor {:status :error :reason :deck-empty}))
      (do
      (ws/send-message! :game/action
                        {:gameid gameid
                         :command "draw"
                         :args nil})
      (wait-for-vitals-change! vitals-before core/action-timeout)
      (let [client-state @state/client-state
            side (:side client-state)
            hand (get-in client-state [:game-state (keyword side) :hand])
            after-hand (count hand)
            after-clicks (get-in client-state [:game-state (keyword side) :click])
            old-cids (set (keep :cid hand-before))
            newly-present (when (and (= before-hand (count old-cids))
                                     (every? :cid hand))
                            (filterv #(not (contains? old-cids (:cid %))) hand))
            drawn-count (- after-hand before-hand)]
        (println (str "🃏 Hand: " before-hand " → " after-hand " cards"))
        ;; Same no-op guard as take-credit!, and sharper here: "Drew: X" reads
        ;; the LAST card in hand, so a refused draw doesn't just claim success —
        ;; it names a card that was already there as the one just drawn.
        (if (and (= before-hand after-hand)
                 (= before-clicks after-clicks))
          (do (println "❌ No card drawn — action was refused (in a run? not your turn? deck empty?)")
              (core/with-cursor {:status :error
                                 :reason "Draw action had no effect"
                                 :data {:before-hand before-hand
                                        :before-clicks before-clicks}}))
          (do
            (if (and (pos? drawn-count)
                     (= drawn-count (count newly-present))
                     (every? :title newly-present))
              (do
                (println (str "   Drew: " (clojure.string/join ", " (map :title newly-present))))
                (doseq [card newly-present]
                  (core/show-card-on-first-sight! (:title card))))
              (println (if (pos? drawn-count)
                         (str "   Drew " drawn-count " cards")
                         "   Draw completed; hand count did not increase")))
            (core/show-before-after "⏱️  Clicks" before-clicks after-clicks)
            (check-auto-end-turn!)
            (core/with-cursor {:status :success :card-drawn (some-> newly-present last :title)})))))))
    (core/with-cursor {:status :error :reason "Failed to start turn"}))))

(defn- burn-clicks-for-credits!
  "Spend all remaining clicks taking credits. Used by force-end-turn.
   Returns the number of clicks burned."
  [gameid clicks]
  (when (> clicks 0)
    (println (format "💰 Burning %d click(s) for credits..." clicks))
    (dotimes [_ clicks]
      (ws/send-message! :game/action
                        {:gameid gameid
                         :command "credit"
                         :args nil})
      (Thread/sleep core/quick-delay)))
  clicks)

(defn- already-ended-this-turn?
  "True if our recent log contains 'is ending' from us — guard against
   sending a second end-turn message (which corrupts engine state)."
  [client-state]
  (let [log (get-in client-state [:game-state :log])
        recent-log (take-last 3 log)
        my-username (get-my-username)
        usernames (player-usernames client-state)]
    (boolean
      (some #(let [text (:text %)]
               (and text
                    (core/system-authored? %)
                    (core/turn-log-author text usernames :end)
                    my-username
                    (= my-username (core/turn-log-author text usernames :end))))
            recent-log))))

(defn- opponent-turn-underway?
  "Durable signal that our turn genuinely ended and the OPPONENT has taken over.
   Used so the end-turn self-heal won't re-send merely because our 'is ending'
   log line scrolled out of the recent window (vs. was actually rolled back):
   the same flurry of opponent log lines that could push our line out is itself
   proof the opponent is playing. True when the opponent has clicks, is the
   active player, or has a 'started their turn' line in the recent log."
  [client-state]
  (let [my-side (keyword (:side client-state))
        opp-side (if (= my-side :runner) :corp :runner)
        opp-clicks (get-in client-state [:game-state opp-side :click])
        active-player (get-in client-state [:game-state :active-player])
        log (get-in client-state [:game-state :log])
        recent (take-last 6 log)
        my-username (get-my-username)
        usernames (player-usernames client-state)
        opp-started? (some #(let [t (:text %)]
                              (and t
                                   (core/system-authored? %)
                                   (core/start-turn-log-line? t usernames)
                                   (or (nil? my-username)
                                       (not= my-username (core/turn-log-author t usernames :start)))))
                           recent)]
    (boolean
     (or (and opp-clicks (pos? opp-clicks))
         (and active-player (= active-player (name opp-side)))
         opp-started?))))

(defn end-turn-self-heal-decision
  "Decide what smart-end-turn! should do once it has re-read state after a short
   settle. The 'X is ending their turn' line can be an OPTIMISTIC client entry
   the server rolls back on a :game/error resync — observed when an end-turn is
   auto-fired during the unsettled window right after a last-click action whose
   resolution is still settling (a just-finished run/access, or an event like
   Wildcat Strike that forces the opponent to choose).

   Given the post-settle re-read, ANY of these means the turn really ended:
     :line-present?       our 'is ending' line still stands
     :opponent-underway?  turn moved on (our line may have scrolled out of window)
     :turn-advanced?      :turn incremented past where we started the end-turn
   If ALL are false the end-turn was rolled back (turn still open at 0 clicks) ->
   :resend, or the match deadlocks. :confirmed-ended must win on ANY evidence the
   turn ended, since a needless re-send is the double-end that corrupts engine
   state (per end-turn!'s Bug #2 guard)."
  [{:keys [line-present? opponent-underway? turn-advanced?]}]
  (if (or line-present? opponent-underway? turn-advanced?) :confirmed-ended :resend))

(defn recheck-end-turn-state
  "Re-read client state after a short settle and return the signals the self-heal
   decision needs: whether our end-turn log line still stands, whether the
   opponent has visibly taken over their turn, and whether :turn advanced past
   `entry-turn` (the turn number when we attempted the end). Pulled out as a
   public seam so smart-end-turn!'s self-heal branch is testable without racing
   real wire timing."
  [entry-turn]
  (Thread/sleep core/standard-delay)
  (let [cs @state/client-state]
    {:line-present? (already-ended-this-turn? cs)
     :opponent-underway? (opponent-turn-underway? cs)
     :turn-advanced? (boolean (and entry-turn
                                   (> (get-in cs [:game-state :turn] 0) entry-turn)))}))

(defn- report-end-turn-sent!
  "After an end-turn has been SENT: wait for the engine to acknowledge it
   before describing the board (#151 N1).

   The acknowledgement is any of: the engine's :end-turn flag flipping, our own
   'is ending their turn' log line, or a prompt of ours the end-turn opened
   (the hand-size discard). Until one of those lands the cached state is the
   PRE-send board — my turn, 0 clicks, not ended — and show-turn-indicator
   read it as '⏳ Your turn is out of clicks but has NOT ended yet — end it'.
   Every seat brief carries a hard rule against re-sending end-turn (an
   off-turn duplicate ends the OPPONENT's turn and has never been recovered
   from), and that line told the seat to do exactly that. Returns true when
   the engine acknowledged, false when it did not within core/action-timeout —
   and in that case says so, never a verdict read off stale state."
  [pre-state]
  (let [pre-prompt (state/get-prompt pre-state)
        my-side (state/my-side-kw pre-state)
        prompt-changed? (fn [s] (not= pre-prompt (state/get-prompt s)))
        ;; A held post-discard window is the engine's OTHER way of not
        ;; finishing an end-turn: with a force-post-discard flag set,
        ;; game.core.turns/end-turn opens the window and returns without
        ;; end-turn-continue — no :end-turn flip, no 'is ending' line, and
        ;; possibly no prompt. Reading that as 'unconfirmed' would tell the seat
        ;; to `wait` when the move is end-post-discard (#152's own guard text).
        post-discard-held? (fn [_] (= my-side (:owner (open-phase-window :post-discard))))
        acked? (fn [s] (or (get-in s [:game-state :end-turn])
                           (already-ended-this-turn? s)
                           (prompt-changed? s)
                           (post-discard-held? s)))]
    (if-let [s (wait-for-state! acked? core/action-timeout)]
      (let [p (state/get-prompt s)
            ended? (boolean (get-in s [:game-state :end-turn]))
            new-prompt? (and p (prompt-changed? s))]
        (cond
          ;; A prompt of ours arrived (the discard, or a trigger). Whatever its
          ;; origin, answering it is the next move. Say whether the turn is
          ;; over or still ending — the verb was wrong for a trigger prompt
          ;; landing in the same diff as the flag (guest panel).
          (and new-prompt? (not (state/waiting-prompt-type? (:prompt-type p))))
          (println (str (if ended?
                          "⏸️  Your turn has ended — a trigger prompt is waiting for you: "
                          "⏸️  Your turn is ending — a prompt is on you; resolve it first: ")
                        (:msg p)))

          (and (not ended?) (post-discard-held? s))
          (do (println "⏸️  Your turn is ending — paused in the end-of-turn (post-discard) window a card holds open.")
              (println "   Use 'end-post-discard' to finish it (or 'wait' if the opponent still has to pass)."))

          ;; The flag is authoritative; a waiting prompt of ours is the
          ;; opponent's end-of-turn trigger, which the indicator names.
          (or ended? new-prompt?)
          (core/show-turn-indicator)

          ;; Only our own "is ending" line has arrived. The engine writes it
          ;; BEFORE the end-of-turn triggers resolve and before :end-turn flips
          ;; (turn-message precedes the wait-for in end-turn-continue), and this
          ;; file already records that the line can be rolled back. Reading the
          ;; indicator here re-derives "out of clicks, NOT ended — end it" from
          ;; the pre-flip state: N1 by another door (guest panel, MAJOR).
          :else
          (do (println "⏳ Turn end in progress — the engine has logged your turn ending and is resolving end-of-turn triggers.")
              (println "   Do NOT re-send end-turn. Use 'wait' — it wakes when the turn is over.")))
        true)
      (do
        (println (format "⏳ end-turn sent, but the engine has not confirmed it yet (no turn-end in the state after %ds)."
                         (quot core/action-timeout 1000)))
        (println "   Do NOT re-send end-turn — a duplicate that lands off-turn ends the OPPONENT's turn and is unrecoverable.")
        (println "   Use 'wait' (or 'status') and look for your own 'is ending their turn' line.")
        false))))

(defn end-turn!
  "End turn (validates all clicks used unless forced).
   The game engine handles oversized hand by prompting for discard during end-turn.

   Options:
     :force - If true, burns remaining clicks for credits then ends turn
              (keeps game state consistent, unlike skipping clicks)

   Usage: (end-turn!)              ; Normal - errors if clicks remain
          (end-turn! :force true)  ; Forced - burns clicks, then ends"
  [& {:keys [force] :or {force false}}]
  (let [client-state @state/client-state
        ;; #127: through the authority, which LOWERCASES. The bare keyword-of
        ;; -:side derivation here was nil-guarded but not case-normalized, and
        ;; `reconnect-game!`
        ;; (the `make resume` path) writes a capitalized :side straight into
        ;; client-state. :Runner then misses [:game-state side-kw :click], so
        ;; `clicks` read nil and the no-game-state branch below fired on a
        ;; perfectly live game — telling the seat its game "has ended, been
        ;; purged, or the resync did not complete" and offering reset.sh, which
        ;; would destroy it. Note `my-turn?` two lines down already lower-cased
        ;; defensively; the lookup above it did not.
        side-kw (state/my-side-kw client-state)
        clicks (get-in client-state [:game-state side-kw :click])
        hand-size (count (get-in client-state [:game-state side-kw :hand]))
        max-hand-size (get-in client-state [:game-state side-kw :hand-size :total] 5)
        gameid (:gameid client-state)
        active-player (get-in client-state [:game-state :active-player])
        ;; nil active-player = pre-game / unpopulated mock; don't refuse on it.
        ;; nil side-kw must short-circuit too: `let` bindings all evaluate before
        ;; the cond below, so `(name nil)` here threw BEFORE the no-game guard
        ;; could refuse — making that guard unreachable for any state carrying an
        ;; active-player but no seat. Guest-panel catch; the NPE it was added to
        ;; kill simply moved two lines up.
        my-turn? (or (nil? active-player)
                     (nil? side-kw)
                     (= (str/lower-case (name side-kw))
                        (str/lower-case active-player)))]
    (cond
      ;; NO GAME STATE. Reached whenever the client has nothing to reason about:
      ;; a purged/ended lobby whose auto-resync failed, or a resync that landed
      ;; the game map without the side maps yet. `clicks` is nil there, and the
      ;; `(> clicks 0)` arm below threw a bare NullPointerException at the seat —
      ;; a stack trace carries no verdict and no recovery, so a seat can neither
      ;; act on it nor pattern-match it. Refuse, and refuse LOUDLY-BUT-CLEANLY:
      ;; with no game there is nothing to end, and pushing end-turn into the void
      ;; is how off-turn end-turns (the unrecoverable kind) get minted.
      (or (nil? clicks) (nil? side-kw))
      (do
        (println "⛔ Refusing end-turn: no game state — there is no turn to end.")
        (print-no-board-cause! client-state)
        (core/with-cursor {:status :error :reason :no-game-state}))

      ;; NO TURN IN PROGRESS (#133). The reference client renders End Turn only
      ;; while `:end-turn` is false (board.cljs `basic-actions`), and board.cljs
      ;; is the wire spec: the engine itself checks nothing. `:end-turn` is TRUE
      ;; from game creation (new-state ships it — that is what makes "Corp goes
      ;; first" fall out of the ordinary boundary rule) until the first
      ;; start-turn, and again from every end-turn until the next start-turn. So
      ;; while it is set there is no turn to end, whoever the active player is.
      ;;
      ;; This was not covered below. At turn 0 new-state's :active-player is
      ;; "runner", so the RUNNER seat passed the off-turn guard, the log held no
      ;; "is ending" line for the duplicate guard, clicks were 0, and the :else
      ;; arm SENT — the engine processed "ai-runner is ending their turn 0". That
      ;; phantom line then fed every log-scanning boundary predicate on both
      ;; seats, and the duplicate guard's "may have been rolled back" text is
      ;; what the issue was filed about. Refuse here, before the off-turn guard,
      ;; and say what the state IS rather than what it resembles: the Corp at
      ;; turn 0 is not "off-turn", it just has not started.
      (get-in client-state [:game-state :end-turn])
      (let [turn (get-in client-state [:game-state :turn] 0)
            post-discard? (or (get-in client-state [:game-state :corp-post-discard :active])
                              (get-in client-state [:game-state :runner-post-discard :active]))]
        (println "⛔ Refusing end-turn: no turn is in progress to end.")
        (cond
          (my-mulligan-pending? client-state)
          (do (println "   The game has not started — you still owe your opening mulligan decision.")
              (println "💡 Use: keep-hand  (or mulligan)"))

          (opponent-mulligan-pending? client-state)
          (do (println "   The game has not started — waiting for the opponent to keep or mulligan.")
              (println "💡 Use: wait"))

          (= 0 turn)
          (do (println "   Turn 1 has not started yet — the Corp goes first.")
              (println (if (= side-kw :corp) "💡 Use: start-turn" "💡 Use: wait")))

          post-discard?
          (do (println "   Your turn is ending, paused in the post-discard phase.")
              (println "💡 Use: end-post-discard"))

          my-turn?
          (println "   Your turn has already ended; the opponent has not started theirs yet.")

          :else
          (do (println "   The opponent's turn has ended and yours has not been started.")
              (println "💡 Use: start-turn")))
        (core/with-cursor {:status :error :reason :no-turn-in-progress :turn turn}))

      ;; OFF-TURN GUARD (game 02995207, turn 8). An end-turn sent while we are NOT
      ;; the active player ends the OPPONENT's turn, and the engine logs it under
      ;; OUR name — leaving no "<opponent> is ending" line at all. Every consumer
      ;; that derives turn state from the log then disagrees with :end-turn, and
      ;; the match wedges permanently. No game has ever been recovered from it.
      ;;
      ;; The Bug #2 guard below cannot catch this: it scans only the last 3 log
      ;; entries, so once the opponent takes a couple of actions our own "is ending"
      ;; line scrolls out of the window and the guard goes blind. This check keys on
      ;; :active-player instead, which does not scroll.
      (not my-turn?)
      (do
        (println "⛔ Refusing end-turn: it is not your turn.")
        (println (format "   Active player is %s; ending a turn you don't own corrupts engine state." active-player))
        (println "   If the game looks stuck, escalate to the umpire — do NOT re-send.")
        (core/with-cursor {:status :error :reason :not-my-turn :active-player active-player}))

      ;; #152: board.cljs disables End Turn while a phase-1.2 window is open
      ;; (`phase-locked`). The engine has no such check: an end-turn sent inside
      ;; the start-of-turn window discards and ends the turn with the action
      ;; phase never opened (the clicks ARE already granted — start-turn grants
      ;; them before opening the window — so a seat holding them could also
      ;; spend them there; see ensure-can-act!). Mirror the button.
      (open-phase-window :phase-12)
      (do
        (println "⛔ Refusing end-turn: the start-of-turn (phase 1.2) window is still open.")
        (println "   Ending now would skip your whole action phase (your clicks are already granted — the window just hasn't closed).")
        (println "   Use 'end-phase-12' (or pass priority if a card holds it open) and then take your turn.")
        (core/with-cursor {:status :error :reason :phase-12-open}))

      ;; Post-discard window open (a card forced it; :end-turn is still false and
      ;; our own "is ending" line may not be in the log yet): the turn is already
      ;; ENDING. A second end-turn here re-runs the discard step — the engine
      ;; gate (process-actions/guarded-end-turn) catches it, but deliverable 2 of
      ;; #152 is "refuse before the send".
      (open-phase-window :post-discard)
      (do
        (println "⛔ Refusing end-turn: your turn is already ending — the end-of-turn (post-discard) window is open.")
        (println "   Use 'end-post-discard' to finish it (or 'wait' if the opponent still has to pass).")
        (core/with-cursor {:status :error :reason :post-discard-open}))

      ;; Bug #2 guard: refuse to double-end the turn. The engine treats a
      ;; second end-turn message as state corruption and deadlocks the next
      ;; turn cycle (Run #4 1:11:32). Detected via our own recent log line.
      (already-ended-this-turn? client-state)
      (do
        (println "⚠️  Turn already ended — refusing duplicate end-turn (engine-corruption guard).")
        (println "   If the game is NOT advancing and you're still at 0 clicks, the prior")
        (println "   end-turn may have been rolled back — use smart-end-turn, which self-heals.")
        (core/with-cursor {:status :error :reason :already-ended}))

      ;; ERROR: clicks remaining and not forced
      (and (> clicks 0) (not force))
      (do
        (println (format "❌ ERROR: You still have %d click(s) remaining!" clicks))
        (println "   Use all clicks before ending turn, or use --force flag")
        (println "   Example: ./dev/send_command <side> end-turn --force")
        (core/with-cursor {:status :error :clicks-remaining clicks}))

      ;; FORCE: burn remaining clicks as credits first
      (and (> clicks 0) force)
      (do
        (burn-clicks-for-credits! gameid clicks)
        (Thread/sleep core/standard-delay)
        ;; Re-fetch state after burning clicks
        (let [client-state @state/client-state
              hand-size (count (get-in client-state [:game-state side-kw :hand]))]
          (when (> hand-size max-hand-size)
            (println (format "💡 Hand size %d exceeds max %d - game will prompt for discard" hand-size max-hand-size)))
          (ws/send-message! :game/action
                            {:gameid gameid
                             :command "end-turn"
                             :args nil})
          (let [confirmed? (report-end-turn-sent! client-state)]
            (core/with-cursor {:status :success :clicks-burned clicks :confirmed confirmed?}))))

      ;; OK: all clicks used
      :else
      (do
        (when (> hand-size max-hand-size)
          (println (format "💡 Hand size %d exceeds max %d - game will prompt for discard" hand-size max-hand-size)))
        (ws/send-message! :game/action
                          {:gameid gameid
                           :command "end-turn"
                           :args nil})
        (let [confirmed? (report-end-turn-sent! client-state)]
          (core/with-cursor {:status :success :confirmed confirmed?}))))))

(defn- arm-for
  "Build a deferred auto-end arm for CLIENT-STATE.

   Pinned to (gameid, turn, side) so a stale arm expires instead of firing an
   end-turn into somebody else's turn, plus a unique :token so that two arms for
   the SAME turn are never `=` — that token is what makes claim-deferred-arm!
   exclusive rather than ABA-vulnerable."
  [client-state side]
  {:turn (get-in client-state [:game-state :turn])
   :side side
   :gameid (:gameid client-state)
   :token (str (java.util.UUID/randomUUID))})

(defn- opponent-label
  "Human name of the other seat, for messages that must say WHO owes a decision.
   A message that only says 'a prompt is active' is what made #114 unreadable."
  [side]
  (if (= (keyword side) :corp) "Runner" "Corp"))

(defn check-auto-end-turn!
  "Proactively check if turn should auto-end after an action.
   Called automatically after clicks-consuming actions.

   Auto-ends when:
   - 0 clicks remaining
   - No active prompts
   - Not already ended (checks recent log)
   - No scorable agendas and no affordable end-of-turn rez (Corp only): both are
     moves that cost no click, so both hold the window open instead (#103/#271).

   With clicks STILL IN HAND this says NOTHING AT ALL, deliberately. Every arm
   here gates on clicks=0, so there is no auto-end to report on, and #271 round 1
   had me add a scorable-agenda note for that case on the reasoning that `advance`
   is what makes an agenda scorable. Both review seats and I then found five
   separate things wrong with it, the first being that the reasoning is false:
   ai_card_actions' advance ALREADY prints \"X is now SCORABLE!\" and the `score`
   command two lines before it calls this (ai_card_actions.clj:959). The rest:
   the arm had no prompt guard, so at clicks>0 under a prompt it offered a score
   board.cljs renders no button for; it fired from every click-consuming caller,
   not just advance, so a Corp deliberately holding an agenda got the block on
   every draw and credit; it reused the end-of-turn window's wording outside that
   window; and it had no already-ended? guard, which the engine can reach because
   end-turn-continue never touches [side :click].

   Note: Oversized hand is OK - game engine will prompt for discard during end-turn.
   This prevents the 'forgot to end-turn' stuck state.

   No side => no turn of ours to end, so this bails before reading the board
   (#127). It is called automatically after every clicks-consuming action, so
   the hand-rolled keyword-of-:side derivation it used to do threw a bare
   NPE at `(name side)` from INSIDE an install/play/advance whenever :side was
   nil — the state `leave-lobby!` leaves behind, or a REPL that never joined.
   `state/my-side-kw` is the guarded authority for this derivation (#125/#126)
   and also lowercases, which the hand-rolled copy did not: `reconnect-game!`
   writes a CAPITALIZED :side (\"Corp\"/\"Runner\") until the resync full-state
   normalizes it, and :Runner misses every [:game-state side ...] lookup while
   comparing \"Runner\" against an active-player of \"runner\" — a silent
   never-auto-ends, not a crash."
  []
  (let [client-state @state/client-state]
   (when-let [side (state/my-side-kw client-state)]
    (let [clicks (get-in client-state [:game-state side :click])
        prompt (get-in client-state [:game-state side :prompt-state])
        ;; :hand-count, the count the engine sends, with (count :hand) only as a
        ;; fallback.
        ;;
        ;; The old comment here justified this with fog of war — "our own hand
        ;; contents are hidden in wire state" — and that is FALSE. diffs.clj:
        ;;   (defn hand-summary [hand state same-side? side player]
        ;;     (if (or same-side? (:openhand player)) (cards-summary hand ...) []))
        ;; and the seat receives its own side's :corp-state / :runner-state, where
        ;; same-side? is true. Our own hand arrives with real cards; it is the
        ;; OPPONENT's that comes back []. (Our own DECK really is stripped —
        ;; deck-summary gates on :view-deck — so :deck-count stays mandatory there.)
        ;;
        ;; The marquee game B symptom the old comment cited — hand size reading 0,
        ;; so the discard forewarning never fired and the seat met the engine's
        ;; discard prompt unannounced — is better explained by the bug THIS commit
        ;; fixes: the side was derived by hand, so a capitalized :Corp missed the
        ;; [:game-state side :hand] lookup entirely and (count nil) is 0. Going
        ;; through my-side-kw is what actually closes it. (Review panel: correct
        ;; fix, wrong stated reason — and wrong load-bearing comments in this repo
        ;; have a track record of getting built on.)
        hand-size (or (get-in client-state [:game-state side :hand-count])
                      (count (get-in client-state [:game-state side :hand])))
        max-hand-size (get-in client-state [:game-state side :hand-size :total] 5)
        active-player (get-in client-state [:game-state :active-player])
        my-turn? (= (name side) active-player)
        ;; Check if WE already ended (not opponent) - prevents double auto-end.
        ;; Shared guard (see already-ended-this-turn?).
        already-ended? (already-ended-this-turn? client-state)
        ;; Active-run guard: never end turn while a run is in progress, even
        ;; with clicks=0 (paid abilities, breaker pumps, etc. can occur).
        active-run? (some? (get-in client-state [:game-state :run]))
        ;; Turn-started guard: prompt resolvers (mulligan keep-hand, etc.)
        ;; can fire this hook before our turn actually starts; firing end-turn
        ;; then is meaningless at best and confuses the engine at worst.
        turn-started? (turn-started-since-last-opp-end?)
        ;; Check for scorable agendas (Corp only)
        scorable-agendas (core/find-scorable-agendas)
        ;; End-of-turn paid window worth pausing for (#103, Corp only).
        eot-rezzables (core/find-eot-rezzable-cards)]

    (cond
      ;; Not our turn — never auto-end (issue #16: a forced prompt during the
      ;; opponent's turn must not trigger our end-turn).
      (not my-turn?)
      nil

      ;; Active run — never auto-end mid-run (defensive: callers should also
      ;; gate on this, but the check makes it impossible to leak).
      active-run?
      nil

      ;; Turn hasn't actually started — silent skip (don't even print).
      ;; This is the mulligan/pre-turn case from Run #5 take 3.
      (not turn-started?)
      nil

      ;; #114: the prompt is the OPPONENT's decision, not ours. A last click spent
      ;; on a card that hands the other seat a choice (Public Trail, tag punishment)
      ;; leaves us holding a :waiting pseudo-prompt with NO choices. The old code
      ;; lumped it in with real prompts and told us to `choose` — advice with no
      ;; referent, which sent the seat hunting and then into a wait loop.
      ;;
      ;; We still don't end the turn here: board.cljs' button-pane renders the
      ;; prompt div instead of basic-actions whenever a prompt is up, so a human
      ;; Corp in this spot has no End Turn button either. Instead ARM the re-check
      ;; — resume-deferred-auto-end! fires it off the diff that clears the prompt.
      ;; Without that arm the turn is orphaned at 0 clicks forever (Luna-vs-Luna
      ;; d840fc14 turn 10: both seats deadlocked until an umpire intervened).
      (and (= clicks 0)
           prompt
           (state/waiting-prompt-type? (:prompt-type prompt))
           (not already-ended?))
      (do
        (swap! state/client-state assoc :auto-end-deferred (arm-for client-state side))
        (println "")
        (println (format "⏸️  Turn not ended yet — the %s owes a decision (you are at 0 clicks)."
                         (opponent-label side)))
        (println (format "   Prompt: %s" (:msg prompt)))
        (println "   Nothing for you to do: you have no choices in this prompt.")
        ;; "resumes", not "will end" (#271 rounds 1 and 2). This promised the
        ;; turn would end as soon as they resolved it, which
        ;; resume-deferred-auto-end! does not guarantee: it re-enters
        ;; check-auto-end-turn!, which re-applies every guard afresh and so may
        ;; land in the obligations arm and HOLD the turn instead (r1, MAJOR;
        ;; already false for the rez half before #271, since this arm has always
        ;; preceded the paid-window arm).
        ;;
        ;; r1's fix was a BRANCH on the two detectors that said "It will NOT end
        ;; there" when either had something. Round 2 took two MAJORs off it from
        ;; both vendors: that is a prediction about a board the opponent has not
        ;; finished changing (a seat reproduced the turn auto-ending straight
        ;; after the line promised it would not), and it quoted two detectors
        ;; that allow false positives by design without their "MAY" hedge. The
        ;; branch is gone. The seat does not need to be told in advance which way
        ;; the re-check will go — the re-check prints what it actually did, with
        ;; the obligations arm's own hedged wording, at the moment it knows.
        ;; One true sentence beats a branch that is right twice and wrong twice.
        ;;
        ;; Where that print actually lands (r3, MINOR — the sentence above was
        ;; fine, this reason was not): resume-deferred-auto-end-async! wraps the
        ;; resume in a `future` on the websocket RECEIVE thread
        ;; (ai_websocket_client_v2.clj:30-43), so the obligations arm's println
        ;; goes to the REPL process stdout, NOT into any send_command reply. The
        ;; seat reads the hold off its next `wait`, through
        ;; core/end-turn-obligation-lines — which is exactly the surface the
        ;; obligations arm below is kept in step with via the shared
        ;; core/paid-window-* constants. So the argument holds, but it holds
        ;; because of `wait`, not because of this println.
        ;;
        ;; "once they have resolved EVERYTHING they owe", not "as soon as they
        ;; resolve it" (r3, MINOR): with a chain of opponent decisions the first
        ;; resolution leaves still-waiting? true, so the arm stays armed and
        ;; nothing happens yet. And "re-checked", not "resumes": the re-check is
        ;; what is guaranteed; what it then does is the cond's business.
        (println "   Your turn is re-checked automatically once they have resolved\n   everything they owe.")
        (flush)
        (core/with-cursor {:status :waiting-for-opponent :prompt prompt}))

      ;; Has prompt blocking - notify user
      (and (= clicks 0)
           prompt
           (not already-ended?))
      (do
        (println "")
        (println "⚠️  Cannot auto-end turn: Active prompt must be resolved first")
        (println (format "   Prompt: %s" (:msg prompt)))
        ;; #323 was that this said a BARE 'choose', which is a usage error. The
        ;; first cut of the fix made it 'choose <N>' — runnable, and WRONG for a
        ;; prompt that is not a numbered choice: round-1 panel F1 drove
        ;; `choose 0` into `choose-option!` on a select prompt and it was
        ;; refused, leaving the prompt pending. `prompt` here is ANY type, so
        ;; naming one answering command is a guess. This is the wording the
        ;; display surfaces already use for exactly this reason (ai_display's
        ;; "Use 'prompt' to see choices, then ..." line) — one phrasing, not a
        ;; fourth.
                ;; THE VERB LIST IS #350's, AND NO STATIC ORDER FIXES IT. Round 2 seats
        ;; measured that on a Done-only select prompt the first two verbs are
        ;; refused, in the order a seat tries them, so this list was reordered to
        ;; lead with `choose-value "<text>"` on the grounds that it is correct in
        ;; the most states. An advisor pass then drove the state that disproves
        ;; that: with one SELECTABLE card and EMPTY :choices, `choose-value`
        ;; leads and is refused, and `choose-card <N>` — last in the list — is the
        ;; answer. These surfaces span both shapes, so every fixed order is first-
        ;; wrong somewhere. The reorder was taken back out; the order here is the
        ;; one that predates this change.
        ;;
        ;; Deleting the list instead — #339's answer for its own surfaces, and what
        ;; a round-2 seat recommended — was also checked and rejected: `prompt`
        ;; prints no verb AT ALL for a select prompt with no selectable cards
        ;; (show-prompt-detailed names one only `when has-selectable`), driven.
        ;; That renderer gap is what #350 actually needs; this line is downstream
        ;; of it. The only thing this change does here is quote the placeholder.
(println "💡 Use 'prompt' to see choices, then 'choose <N>' / 'choose-card <N>' / 'choose-value \"<text>\"'")
        (flush))

      ;; End-of-turn obligations (#103 rez window, scorable agendas; merged by
      ;; #271). The last click is spent, but 0 clicks is not 0 moves: scoring
      ;; costs no click, and the end-of-turn paid window is still open with
      ;; something to spend it on. Auto-ending here silently throws that away —
      ;; marquee ac71ce63 lost a Nico Campaign rez to it and only recovered by
      ;; rezzing after the fact.
      ;;
      ;; ONE arm for both lists, because they are two facts about the SAME state.
      ;; The scorable half used to be its own arm at the top of this cond, and
      ;; naming the agenda suppressed the rezzables list completely: a Corp
      ;; holding a scorable agenda AND an affordable unrezzed card was never told
      ;; the #103 window existed — the window #103 was filed to protect (#271
      ;; defect 3).
      ;;
      ;; It also sits AFTER both prompt arms now. The scorable arm preceded them,
      ;; so a last click spent on a card that hands the Runner a decision landed
      ;; there instead: the seat was told to score and end the turn, the prompt
      ;; refuses both, and #114's resume-deferred-auto-end! was never armed —
      ;; which orphans the turn at 0 clicks forever (#271 defect 2). The prompt
      ;; arms tell the seat to resolve the prompt instead, and the #114 re-check
      ;; brings it back HERE once the board can act again.
      ;;
      ;; Hand control back instead of ending. This cannot wedge autonomous play:
      ;; the bots end their turn through smart-end-turn! (the explicit command,
      ;; which still ends — see its :else branch), and this is only the automatic
      ;; hook that fires from inside card actions. A seat that wants the turn over
      ;; just says end-turn.
      (and (= clicks 0)
           (nil? prompt)
           (not already-ended?)
           (or (seq scorable-agendas) (seq eot-rezzables)))
      (do
        (println "")
        ;; Same framing as ai-core/end-turn-obligation-lines, which answers this
        ;; same state on the next `wait`. Two surfaces, one answer.
        (println "⏸️  Turn NOT ended (0 clicks) — 0 clicks is not 0 moves:")
        (doseq [{:keys [title counters requirement]} scorable-agendas]
          ;; "MAY", for the same reason as the rez line below: find-scorable-agendas
          ;; does a bare counter check and ignores :cannot-score (Clot et al.), and
          ;; its own docstring asks callers to assume the agendas MIGHT be scorable.
          (println (format "   🎯 %s (%d/%d advancement) — you MAY be able to score this — check"
                           title counters requirement)))
        (doseq [{:keys [title cost]} eot-rezzables]
          ;; "may", matching ai-core's wake guidance: the same detector feeds
          ;; both, and it errs generous on purpose (restricted recurring
          ;; credits), so one categorical copy would just relocate the overclaim.
          (println (format "   💰 %s may still be rezzable for %d¢ — check" title cost)))
        ;; #269. The rez hint said "Rez now if you want it up on the Runner's
        ;; turn", then "Rez those first if you want them". Both steered the seat
        ;; toward rezzing; whether rezzing HERE is right is card-dependent, and
        ;; marquee aa73c305 turn 4 followed the old line and lost the card it
        ;; rezzed. The scorable hint said "scoring forfeits nothing", which is
        ;; false (Atlas, Vitruvius, Beale, Azef Protocol). Both wordings are
        ;; core/paid-window-{score-note,rez-offer} so this surface and the wake
        ;; guidance cannot drift; the per-card reasoning is in #269/#270, which is
        ;; where it belongs after three rounds found three sentences of it wrong.
        ;;
        ;; Emitted per list, not unconditionally: the score note is false
        ;; advertising with no agenda scorable, and the rez offer names a `rez`
        ;; with nothing to rez.
        (when (seq scorable-agendas)
          (println (str "💡 " core/paid-window-score-note)))
        (when (seq eot-rezzables)
          (println (str "💡 " core/paid-window-rez-offer)))
        (flush)
        ;; :status stays :paid-window — it names the end-of-turn window this arm
        ;; holds open, which is the same window either way. :scorable is new
        ;; alongside :rezzable so a cursor reader sees both obligations, not just
        ;; the one that used to reach here.
        (core/with-cursor {:status :paid-window
                           :scorable (mapv :title scorable-agendas)
                           :rezzable (mapv :title eot-rezzables)}))

      ;; Safe to auto-end
      (and (= clicks 0)
           (nil? prompt)
           (not already-ended?))
      (do
        (println "")
        ;; Say what was actually checked, and what is about to happen. The old line
        ;; asserted "no prompts" as a flat fact and then end-turn! immediately
        ;; produced the discard prompt — read as a desync by every seat that hit it
        ;; (#103 / Terra [184] item 4). "no prompts" was only ever a PRE-condition.
        (if (> hand-size max-hand-size)
          (do
            (println (format "💡 Hand size %d exceeds max %d - game will prompt for discard" hand-size max-hand-size))
            (println "💡 Auto-ending turn (0 clicks) — expect that discard prompt next"))
          (println "💡 Auto-ending turn (0 clicks, nothing pending)"))
        (flush)
        (end-turn!)))))))


(defn- claim-deferred-arm!
  "Atomically take ARMED off the client state. Returns true for the ONE caller
   that actually removed it, false for everyone else.

   This is the duplicate-end-turn interlock, and it has to be a claim rather than
   a check-then-clear. Diffs arrive in bursts and each armed one spawns a resume;
   two of them can read the same arm before either clears it, and both would then
   pass every downstream guard (the already-ended? log line has not come back yet)
   and send end-turn — which this codebase treats as unrecoverable engine
   corruption. Only the winner of this claim may proceed.

   Comparing against ARMED (rather than a blind dissoc) also stops a late thread
   from deleting a NEWER arm belonging to a later turn, which would silently
   re-open the very deadlock this fixes. Both failure modes were guest-panel
   CRITICALs on the first cut.

   The comparison relies on every arm carrying a unique :token — see arm-for.
   Without it the claim has an ABA hole: (gameid, turn, side) can be re-armed
   identically on the same turn (a card that hands the opponent two decisions in
   a row), so a second caller could match the re-armed value and win a claim the
   first caller had already taken."
  [armed]
  (let [[old _new] (swap-vals! state/client-state
                               (fn [s] (if (= (:auto-end-deferred s) armed)
                                         (dissoc s :auto-end-deferred)
                                         s)))]
    (= (:auto-end-deferred old) armed)))

(defn resume-deferred-auto-end!
  "#114 second half: re-run the auto-end check once the OPPONENT's decision clears.

   check-auto-end-turn! arms `:auto-end-deferred` when it declines to end over a
   :waiting pseudo-prompt. Nothing else re-evaluates that turn — maybe-auto-end-
   turn-after-prompt! only fires for the side that resolved a prompt, and the side
   that resolved this one is the opponent. So the orphaned turn needs a hook on
   incoming state: this is called from the :game/diff and :game/resync handlers.

   Safe to call on every state update: no arm means no work. The arm is pinned to
   the (gameid, turn, side) it was created for, so a stale one expires instead of
   firing an end-turn into somebody else's turn — the one unrecoverable mistake at
   this boundary (see end-turn!'s off-turn guard).

   The end-turn is gated on WINNING claim-deferred-arm!, not merely on having
   seen an arm — see that fn for why a check-then-clear is not enough."
  []
  ;; Read the arm fresh: never act on a value captured before we could have been
  ;; descheduled.
  (when-let [armed (:auto-end-deferred @state/client-state)]
    (let [client-state @state/client-state
          ;; #127: through the authority. This one never threw (every use is
          ;; nil-guarded) but it did not lowercase, so a capitalized :side made
          ;; the `prompt` lookup below read nil off :Runner — `still-waiting?`
          ;; then came back false and the #114 deferred resume would fire
          ;; end-turn while the opponent's prompt was in fact still up.
          side (state/my-side-kw client-state)
          gameid (:gameid client-state)
          turn (get-in client-state [:game-state :turn])
          active-player (get-in client-state [:game-state :active-player])
          my-turn? (boolean (and active-player
                                 side
                                 (= (str/lower-case (name side))
                                    (str/lower-case active-player))))
          prompt (get-in client-state [:game-state side :prompt-state])
          still-waiting? (boolean (and prompt
                                       (state/waiting-prompt-type? (:prompt-type prompt))))]
      (cond
        ;; Stale: the world moved on (different game, turn advanced, seat
        ;; changed, or it is no longer our turn). Drop the arm — never act on it.
        ;; The gameid pin matters because the arm now survives clear-game-state!:
        ;; turn numbers repeat across games, so (turn, side) alone would let an
        ;; arm from a dead game fire into a fresh one.
        (or (not= (:side armed) side)
            (not= (:turn armed) turn)
            (not= (:gameid armed) gameid)
            (not my-turn?))
        (do (claim-deferred-arm! armed)
            nil)

        ;; They haven't decided yet. Stay armed; most diffs in this window are
        ;; the opponent thinking out loud.
        still-waiting?
        nil

        ;; The block cleared. Only the thread that CLAIMS the arm may end the
        ;; turn; the losers of a concurrent burst fall out here having done
        ;; nothing. The winner then lets check-auto-end-turn! re-apply every
        ;; other guard (scorable agendas, paid window, already-ended) afresh.
        :else
        (when (claim-deferred-arm! armed)
          (check-auto-end-turn!))))))

(defn smart-end-turn!
  "Smart end-turn that checks if it's safe to end turn automatically.

   ✅ AUTO END-TURN when:
   - Turn has actually started (prevents premature end before start)
   - 0 clicks remaining
   - No active prompts (already handled mandatory discard, etc.)
   - No visible EOT triggers in installed cards

   ⚠️ PAUSE when:
   - Turn hasn't started yet
   - Active prompts (discard, ability choices)
   - Installed cards with end-of-turn effects
   - Credits/cards changed recently (possible EOT trigger)

   Usage: (smart-end-turn!)  ; Auto-end if safe, warn if not"
  []
  ;; ONE snapshot — see start-turn! for why the guard and the body may not read
  ;; the atom separately.
  (let [snapshot @state/client-state]
   (if-not (state/my-side-kw snapshot)
    ;; #127 (guest panel + behavioural sweep): this is the CLI's *recommended*
    ;; end-turn (dev/send_command:357) and what the heuristic bots call, and it
    ;; was the last unguarded copy. Its `my-turn?` binding is an `or` starting
    ;; with `(nil? active-player)`, which short-circuits away the throw when
    ;; there is no board at all — so it survived a bare sideless state and NPE'd
    ;; only on the one that still holds a cached board. That is exactly why the
    ;; sweep carries both fixtures.
    (refuse-no-seat! "smart-end-turn")
    (let [client-state snapshot
        side (state/my-side-kw client-state)
        clicks (get-in client-state [:game-state side :click])
        prompt (get-in client-state [:game-state side :prompt-state])
        hand-size (or (get-in client-state [:game-state side :hand-count]) 0)
        max-hand-size (or (get-in client-state [:game-state side :hand-size :total]) 5)
        installed (get-in client-state [:game-state side :installed])

        ;; Check if we've actually started our turn
        turn-started? (turn-started-since-last-opp-end?)

        ;; Off-turn guard input (see the cond's first branch).
        active-player (get-in client-state [:game-state :active-player])
        my-turn? (or (nil? active-player)
                     (= (str/lower-case (name side))
                        (str/lower-case active-player)))

        ;; Turn number at entry, so the self-heal re-read can detect a real
        ;; transition (:turn advanced) vs a rolled-back end-turn.
        turn (get-in client-state [:game-state :turn] 0)

        ;; Check if WE already ended (not opponent) - prevents double auto-end.
        ;; Shared guard so the initial check and the self-heal re-read agree.
        already-ended? (already-ended-this-turn? client-state)

        ;; Check for EOT-related conditions
        has-prompt? (some? prompt)
        over-hand-size? (> hand-size max-hand-size)

        ;; Simple heuristic: check if any installed card text contains "end of"
        ;; This is a rough approximation - not all cards are in client state with full text
        has-eot-trigger? (some (fn [card-list]
                                 (some (fn [card]
                                        (when-let [text (:text card)]
                                          (clojure.string/includes?
                                           (clojure.string/lower-case text)
                                           "end of")))
                                      card-list))
                              (vals installed))]

    (cond
      ;; OFF-TURN GUARD — mirrors end-turn!'s. Checked FIRST so the self-heal
      ;; below can never re-send into the opponent's turn. See end-turn! for why
      ;; this is fatal and why the log-scan guards cannot catch it.
      (not my-turn?)
      (do
        (println "⛔ Refusing end-turn: it is not your turn.")
        (println (format "   Active player is %s." active-player))
        (println "   If the game looks stuck, escalate to the umpire — do NOT re-send.")
        (core/with-cursor {:status :error :reason :not-my-turn :active-player active-player}))

      ;; Can't end: Turn hasn't started yet
      (not turn-started?)
      (do
        (println "⚠️  Cannot auto-end: Turn hasn't started yet")
        (core/with-cursor {:status :turn-not-started}))

      ;; Looks already-ended. But the "is ending" line can be an OPTIMISTIC entry
      ;; the server rolls back on a :game/error resync (end-turn auto-fired during
      ;; the unsettled priority window after a last-click opponent-decision event
      ;; like Wildcat Strike). Re-read after a short settle: a genuine line
      ;; persists (-> nothing to do); a rolled-back one vanishes (-> re-send, or
      ;; the agent-vs-agent match deadlocks with us stuck at 0 clicks and the
      ;; opponent correctly waiting on an end-turn that never landed).
      already-ended?
      (case (end-turn-self-heal-decision (recheck-end-turn-state turn))
        :confirmed-ended
        (do
          (println "ℹ️  Turn already ended — nothing to do.")
          (core/with-cursor {:status :already-ended}))
        :resend
        (do
          (println "↻ Prior end-turn was rolled back (resync) — re-sending end-turn.")
          (end-turn!)))

      ;; Can't end: clicks remaining
      (> clicks 0)
      (do
        (println "⚠️  Cannot auto-end: you still have clicks")
        (println (format "   %d click(s) remaining - use them or end-turn --force" clicks))
        (core/with-cursor {:status :clicks-remaining :clicks clicks}))

      ;; #114: opponent-owed prompt. "Resolve the prompt first" is false here —
      ;; there is nothing we can resolve. Arm the deferred re-check (a seat that
      ;; reaches this by typing end-turn explicitly, e.g. after a reconnect that
      ;; skipped the automatic hook, must still get the resume) and say who we
      ;; are actually waiting on.
      (and has-prompt? (state/waiting-prompt-type? (:prompt-type prompt)))
      (do
        (swap! state/client-state assoc :auto-end-deferred (arm-for client-state side))
        (println (format "⏸️  Cannot end yet — the %s owes a decision." (opponent-label side)))
        (println (format "   Prompt: %s" (:msg prompt)))
        (println "   You have no choices here. The turn ends automatically once they resolve it;")
        (println "   do NOT re-send end-turn.")
        (core/with-cursor {:status :waiting-for-opponent :prompt prompt}))

      ;; Pause: active prompt (discard, choices, etc.)
      has-prompt?
      (do
        (println "⚠️  Cannot auto-end: active prompt")
        (println (format "   Prompt: %s" (:msg prompt)))
        (println "   Resolve the prompt first, then end-turn manually")
        (core/with-cursor {:status :has-prompt :prompt prompt}))

      ;; Over hand size with no active discard prompt: end the turn anyway.
      ;; end-turn! triggers the engine's discard-to-hand-size prompt (see its
      ;; docstring), which the caller's prompt handler then resolves. Refusing
      ;; here deadlocks the autonomous loop, since the discard prompt only
      ;; appears AFTER end-turn is sent (the has-prompt? branch above already
      ;; pauses once that prompt exists).
      over-hand-size?
      (do
        (println (format "ℹ️  Over hand size (%d > %d) - ending turn to trigger discard prompt"
                         hand-size max-hand-size))
        (end-turn!))

      ;; Warn: possible EOT trigger
      has-eot-trigger?
      (do
        (println "⚠️  Possible end-of-turn effect detected")
        (println "   Installed cards may have EOT triggers")
        (println "   Proceeding with end-turn (effects will resolve)")
        (end-turn!))

      ;; Safe: auto end-turn
      :else
      (do
        (println "✅ Auto-ending turn (0 clicks, no prompts)")
        (end-turn!)))))))

;; Keep old function names for backwards compatibility
(defn take-credits []
  (take-credit!))

(defn draw-card []
  (draw-card!))

(defn end-turn []
  (end-turn!))

;; ============================================================================
;; Tag and Virus Actions
;; ============================================================================

(defn remove-tag!
  "Runner action: Pay $2 + click to remove a tag.
   Returns {:status :success} or {:status :error :reason ...}"
  []
  (if (ensure-can-act!)
    (let [client-state @state/client-state
          side (:side client-state)]
      (if (not= (clojure.string/lower-case (or side "")) "runner")
        (do
          (println "❌ Only Runner can remove tags")
          (core/with-cursor {:status :error :reason "Only Runner can remove tags"}))
        (let [tags (get-in client-state [:game-state :runner :tag :base] 0)
              credits (get-in client-state [:game-state :runner :credit] 0)
              clicks (get-in client-state [:game-state :runner :click] 0)]
          (cond
            (< tags 1)
            (do
              (println "❌ No tags to remove")
              (core/with-cursor {:status :error :reason "No tags to remove"}))

            (< credits 2)
            (do
              (println "❌ Need $2 to remove tag (have $" credits ")")
              (core/with-cursor {:status :error :reason "Need $2 to remove tag"}))

            (< clicks 1)
            (do
              (println "❌ Need 1 click to remove tag (have " clicks ")")
              (core/with-cursor {:status :error :reason "Need 1 click to remove tag"}))

            :else
            (let [gameid (:gameid client-state)
                  vitals-before (my-vitals)]
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "remove-tag"
                                 :args nil})
              ;; Wait for the state to MOVE before reporting it. A fixed sleep
              ;; then a read printed "Removed tag: 1 → 1 tags ($10 → $10)" —
              ;; the pre-action numbers under a past-tense verb (#151 N3).
              (if (wait-for-vitals-change! vitals-before core/action-timeout)
                (let [new-state @state/client-state
                      new-tags (get-in new-state [:game-state :runner :tag :base] 0)
                      new-credits (get-in new-state [:game-state :runner :credit] 0)]
                  (println (str "🏷️  Removed tag: " tags " → " new-tags " tags ($" credits " → $" new-credits ")"))
                  (check-auto-end-turn!)
                  (core/with-cursor {:status :success :tags-before tags :tags-after new-tags}))
                (do
                  (println (format "⏳ remove-tag sent, but the engine has not confirmed it yet (tags/credits/clicks unchanged after %ds)."
                                   (quot core/action-timeout 1000)))
                  (println "   Check 'status' before re-sending.")
                  (core/with-cursor {:status :error :reason :unconfirmed :tags-before tags}))))))))
    (core/with-cursor {:status :error :reason "Failed to start turn"})))

(defn concede!
  "Forfeit the game: the opponent is awarded the win with reason \"Concede\"
   (game/core/winning.clj:67-72). Irreversible from one seat — the engine's only
   reversal is the chat command /clear-win, which fires only when BOTH sides
   have sent it (commands.clj:508, winning.clj:78).

   Returns {:status :success} only when the engine recorded THIS seat's forfeit,
   and {:status :error :reason <one of>} otherwise:

     :no-game           no gameid, or nothing that is a board
     :stale-board       the cached board belongs to a different game than the
                        one this seat would send to
     :already-decided   the game is over already (a winner, or a tie)
     :not-sent          the socket would not take the action
     :unconfirmed       sent, and the engine reported no outcome in time
     :decided-otherwise the game ended, but not by this seat's concede

   #346 was one unconditional \"🏳️ Conceded game\", exit 0, covering all six.

   Every test below delegates to an authority rather than asking the question
   again, because three review rounds showed that each question I answered with
   a fresh predicate was wrong in a state I had not pictured:

   - \"is there a game\" → `state/board?` (#142: truthiness is not enough, a
     diff vector is truthy and is not a board).
   - \"is it the game I am sending to\" → the board's own :gameid, compared BY
     STRING. The client's is a UUID and the board's arrives through JSON as a
     string (the house comparison at ai_websocket_client_v2.clj:193); under `=`
     this test never holds and every real concede would time out. This one test
     replaces a `:started`-is-false check on :lobby-state, which a seat showed is
     DEAD on the wire: no server arm writes :started false — `lobby-summary`
     uses select-non-nil-keys, so an unstarted lobby simply has no :started key.
     It is the same test the confirmation needs, applied before the send.
   - \"is it over\" → `state/game-over?`, corrected in this change to read a tie
     the way the wire actually carries one. The first draft asked `(:winner gs)`,
     which a TIE never sets, and a seat drove a concede overwriting a recorded
     tie into a Runner win: round 2's CRITICAL.
   - \"did my action go out\" → `ws/send-message!`'s own return (:confirmed /
     :unconfirmed / **false** when the socket refused it).

   The success SENTENCE reports what the engine says and that the send went out;
   it claims no causation, because an opponent can win inside the same window and
   the engine's `win` then no-ops ours. The VERDICT is stricter than the
   sentence: :success needs the recorded reason to be \"Concede\" AND the winner
   to be the other side, because the opponent conceding inside the window records
   reason \"Concede\" with THIS seat as winner — a reason-only test would report
   that this seat forfeited a game it won.

   Known limit, not closable from here: `win` is guarded only by :winner, which a
   tie never sets, so a concede the SERVER processes after a tie still replaces
   the result however correct this client is. Refusing before the send narrows it
   to one round trip; closing it needs a refusal on the game thread."
  []
  (let [client-state @state/client-state
        gameid (:gameid client-state)
        gs (:game-state client-state)
        board-gameid (:gameid gs)]
    (cond
      ;; One refusal for every \"nothing to act in\" state, and ONE sentence.
      ;; `status` is the surface that already names the right next step for each
      ;; of them, including the lobby lines for a client with no game at all.
      ;; Naming a recovery here would have to be right about WHICH state this is,
      ;; and that is the branch #323 says not to write. The sentence deliberately
      ;; does not say \"there is nothing to concede\": a started game whose board
      ;; was cleared by a socket close reaches this arm too, and there IS a game
      ;; there — this seat just cannot see it.
      (or (nil? gameid) (not (state/board? gs)))
      (do
        (println "⛔ Refusing concede: this seat cannot see a game to concede. Nothing was sent.")
        ;; `status` is the one surface that enumerates the lobby states, and it
        ;; is still the right place to look — but it does not always carry a next
        ;; step (an advisor pass drove a left-but-cached finished game, where it
        ;; prints the old result and nothing else), so this says look, not
        ;; "and what to do about it".
        (println "   'status' is where to look at what this seat does hold.")
        (core/with-cursor {:status :error :reason :no-game}))

      ;; STALE BOARD. `leave-game!` keeps :game-state on purpose and the
      ;; :lobby/state handler swaps :gameid underneath it, so a seat that joins
      ;; any later lobby holds the PREVIOUS game's board under the new id. A seat
      ;; drove both harms: a concede sent into a lobby the engine holds no state
      ;; for, and an \"already over\" refusal quoting a game this seat is not in.
      (and board-gameid (not= (str board-gameid) (str gameid)))
      (do
        (println "⛔ Refusing concede: the cached board belongs to a different game than this seat's. Nothing was sent.")
        ;; NOT "'status' resyncs". Both seats drove this: sync-verdict! has no
        ;; gameid-mismatch arm, so a stale board answers :synced (or :game-over,
        ;; which --allow-decided lets through) and `status` prints the OLD game's
        ;; board, banner and all. A hint that names a recovery which does not
        ;; happen sends the seat round the same loop. This board is replaced when
        ;; the new lobby's game starts, and that is all this arm can truthfully
        ;; say.
        ;; NOT "'status' says where this seat stands" either. An advisor pass
        ;; drove it: with a FINISHED game A cached under unstarted lobby B's id,
        ;; `status` prints A's GAME OVER banner and never mentions B. What is
        ;; true of this state with no further claim is that the cached board
        ;; stays until this lobby's own game starts.
        (println "   This cached board stays until this lobby's game starts; nothing this seat can run replaces it sooner.")
        (core/with-cursor {:status :error :reason :stale-board}))

      ;; ALREADY DECIDED, winner or tie. Sending here is a no-op the engine logs
      ;; anyway (winning.clj logs the concede line before `win` drops it), and
      ;; dev/orchestrator/extract-results.sh scrapes that line — so a pointless
      ;; concede into a finished game can rewrite how the match is recorded.
      ;; `(name (:winner gs))` is NOT safe here: a tie has no winner.
      (state/game-over? gs)
      (do
        (println (format "⛔ Refusing concede: this game is already over (%s). Nothing was sent."
                         (let [w (:winner gs) r (:reason gs)]
                           (cond
                             (and w r) (format "%s wins, reason: %s" (name w) r)
                             w (str (name w) " wins")
                             :else (str "reason: " r)))))
        (println "   'game-over-status' prints the result.")
        (core/with-cursor {:status :error :reason :already-decided}))

      :else
      (let [sent (ws/send-message! :game/action
                                   {:gameid (if (string? gameid)
                                              (java.util.UUID/fromString gameid)
                                              gameid)
                                    :command "concede"
                                    :args nil})
            ;; AFTER the send, not before it. ws/send-message! blocks on its own
            ;; :aid ack and the resync it falls back to (~6.5s worst case), so a
            ;; deadline set in this let's first binding could be spent before the
            ;; outcome poll ran at all — a seat reproduced that with a delayed
            ;; send, and it falsified the very arithmetic I used to justify the
            ;; shell's TIMEOUT. The budget is for waiting on the ENGINE's
            ;; outcome, so it starts when the waiting does.
            deadline (+ (System/currentTimeMillis) core/action-timeout)]
        (if (false? sent)
          ;; `false` is send-message!'s \"the socket would not take it\". Not a
          ;; timeout and not an unconfirmed send: nothing went out, so neither
          ;; the claim nor the recovery for :unconfirmed applies.
          (do
            (println "❌ concede was NOT sent: the socket would not take it (the reconnect is exhausted).")
            ;; "attempts", not "re-establishes": `connect` reports success
            ;; without checking the result, and it dials the hard-coded base URL
            ;; whatever AI_BASE_URL says (#311). An advisor pass drove both.
            (println "   Nothing was forfeited. 'connect' attempts the socket again; check 'status' before concluding it worked.")
            (core/with-cursor {:status :error :reason :not-sent}))
          ;; The poll RETURNS the board it saw. Reading @client-state again after
          ;; it would be a second read of a mutable thing: a seat reproduced an
          ;; NPE where the close handler nil'd :game-state between the two.
          ;; An EDGE, not a level: the :already-decided arm above guarantees the
          ;; game was not over when the send went out. The board must still be
          ;; THIS game's — a seat drove a decided DIFFERENT game confirming the
          ;; pending concede.
          (let [observed (loop []
                           (let [now (:game-state @state/client-state)]
                             (cond
                               ;; POSITIVE identity, unlike the pre-send
                               ;; refusal. My first draft used the same leniency
                               ;; in both and argued symmetry; a seat drove a
                               ;; partial board with no :gameid confirming a
                               ;; concede for a different game, and the argument
                               ;; was wrong because a refusal and a confirmation
                               ;; are not the same claim. Refusing asks "is there
                               ;; evidence this is someone else's game" and an
                               ;; absent id is none; CONFIRMING asks "is there
                               ;; evidence the engine decided MY game" and an
                               ;; absent id is none of that either. Each side
                               ;; needs evidence for what it asserts. :gameid is
                               ;; on the serializer's state-keys whitelist, so a
                               ;; real board always carries one.
                               (and (state/board? now)
                                    (= (str (:gameid now)) (str gameid))
                                    (state/game-over? now))
                               now

                               (< (System/currentTimeMillis) deadline)
                               (do (Thread/sleep core/polling-delay) (recur))

                               :else nil)))]
            (if-not observed
              (do
                ;; "this seat has not SEEN an outcome", not "the engine has not
                ;; reported one". An advisor pass drove the difference: the
                ;; outcome can arrive during the blocking send and the close
                ;; handler can clear the board before the poll looks, and then
                ;; the engine HAS reported one. What this seat can say is what it
                ;; saw.
                (println (format "⏳ concede sent; this seat has not seen an outcome for this game (nothing after %ds)."
                                 (quot core/action-timeout 1000)))
                (println "   It may still land. Check 'game-over-status' before re-sending.")
                (core/with-cursor {:status :error :reason :unconfirmed}))
              (let [winner (:winner observed)
                    reason (:reason observed)
                    my-side (state/my-side-kw client-state)
                    ;; The wire's :winner may be a string or a keyword; compare
                    ;; by name.
                    winner-name (when winner (name winner))
                    ;; ONLY from a side that actually resolves. `reconnect-game!`
                    ;; can leave :side as \"Any Side\", which my-side-kw turns
                    ;; into a keyword that is neither :corp nor :runner — and a
                    ;; draft that guarded only nil picked \"corp\" as the
                    ;; opponent, so a genuine Corp forfeit came back
                    ;; :decided-otherwise, exit 1, with no hint why (seat
                    ;; finding). Unresolved is its own thing and says so below.
                    opponent (case my-side :corp "runner" :runner "corp" nil)
                    my-forfeit? (and (= reason "Concede")
                                     opponent
                                     (= winner-name opponent))]
                (println (str "🏳️  Game over — the engine reports "
                              (if winner-name (str winner-name " wins") "a tie")
                              (when-let [u (:winning-user observed)] (str " (" u ")"))
                              (when reason (str ", reason: " reason))
                              ". This seat's concede was sent."))
                (if my-forfeit?
                  (core/with-cursor {:status :success :winner winner})
                  (do
                    ;; NOT \"the concede did not decide the game\". That is a
                    ;; causal claim, and it is false in the race this fn's own
                    ;; docstring records: the poll can return on an intermediate
                    ;; tie while the server then processes the concede and
                    ;; records this seat's forfeit after all. What this seat can
                    ;; say is what the engine's record SAYS, and that it is not
                    ;; this seat's forfeit as recorded — two rounds were spent
                    ;; taking a causal claim out of the sentence above this one.
                    ;; Two corrections from an advisor pass. It promised that
                    ;; "'status' after a resync" could attribute the forfeit: a
                    ;; full resync PRESERVES "Any Side", so nothing this seat can
                    ;; run resolves it. And the unresolved branch called an
                    ;; Agenda win a forfeit, which it is not — only a "Concede"
                    ;; reason is anyone's forfeit, whoever's it is.
                    (println (cond
                               opponent
                               "   That is not recorded as this seat's forfeit."

                               (= reason "Concede")
                               (str "   A concede is recorded, but this seat's side is unresolved (:side is "
                                    (pr-str (:side client-state))
                                    "), so it cannot tell whose.")

                               :else
                               (str "   That outcome is not a concede by either side,"
                                    " so it is not this seat's forfeit.")))
                    (core/with-cursor {:status :error :reason :decided-otherwise
                                       :winner winner})))))))))))

(defn purge-viruses!
  "Corp action: Spend 3 clicks to purge all virus counters.
   Returns {:status :success} or {:status :error :reason ...}"
  []
  (if (ensure-can-act!)
    (let [client-state @state/client-state
          side (:side client-state)]
      (if (not= (clojure.string/lower-case (or side "")) "corp")
        (do
          (println "❌ Only Corp can purge viruses")
          (core/with-cursor {:status :error :reason "Only Corp can purge viruses"}))
        (let [clicks (get-in client-state [:game-state :corp :click] 0)]
          (if (< clicks 3)
            (do
              (println "❌ Need 3 clicks to purge (have " clicks ")")
              (core/with-cursor {:status :error :reason "Need 3 clicks to purge"}))
            (let [gameid (:gameid client-state)]
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "purge"
                                 :args nil})
              (Thread/sleep core/medium-delay)
              (println "🧹 Purged all virus counters")
              (check-auto-end-turn!)
              (core/with-cursor {:status :success}))))))
    (core/with-cursor {:status :error :reason "Failed to start turn"})))

(defn trash-resource!
  "Corp action: Pay $2 + click to trash a tagged runner's resource.
   Requires runner to be tagged. Creates a prompt to select which resource.
   Returns {:status :success} or {:status :error :reason ...} or {:status :waiting-input}"
  []
  (if (ensure-can-act!)
    (let [client-state @state/client-state
          side (:side client-state)]
      (if (not= (clojure.string/lower-case (or side "")) "corp")
        (do
          (println "❌ Only Corp can trash resources")
          (core/with-cursor {:status :error :reason "Only Corp can trash resources"}))
        (let [runner-tagged? (> (get-in client-state [:game-state :runner :tag :base] 0) 0)
              credits (get-in client-state [:game-state :corp :credit] 0)
              clicks (get-in client-state [:game-state :corp :click] 0)]
          (cond
            (not runner-tagged?)
            (do
              (println "❌ Runner must be tagged to trash resources")
              (core/with-cursor {:status :error :reason "Runner not tagged"}))

            (< credits 2)
            (do
              (println "❌ Need $2 to trash resource (have $" credits ")")
              (core/with-cursor {:status :error :reason "Need $2 to trash resource"}))

            (< clicks 1)
            (do
              (println "❌ Need 1 click to trash resource (have " clicks ")")
              (core/with-cursor {:status :error :reason "Need 1 click to trash resource"}))

            :else
            (let [gameid (:gameid client-state)
                  old-prompt (state/get-prompt)]
              (ws/send-message! :game/action
                                {:gameid gameid
                                 :command "trash-resource"
                                 :args nil})
              (Thread/sleep core/medium-delay)
              ;; The engine answers with a SELECT prompt ("Choose a resource to
              ;; trash") on our :prompt-state. #151 item 1: this used to read
              ;; [:game-state :corp :prompt] — not a wire key — so it was always
              ;; nil and "Trashed resource" printed before anything was trashed
              ;; (false success, #109 family). eid-aware via core/new-prompt? so a
              ;; stale leftover prompt is not mistaken for this one.
              ;;
              ;; The engine ALWAYS opens that prompt (even with one eligible
              ;; resource — it does not auto-select), so "no new prompt" never
              ;; means "trashed"; it means the diff hasn't landed yet or the
              ;; action was rejected. Poll a little longer, then say so (guest
              ;; panel) — never claim success here.
              (let [new-prompt (loop [tries 0]
                                 (let [cur (state/get-prompt)]
                                   (cond
                                     (core/new-prompt? old-prompt cur) cur
                                     (< tries 20) (do (Thread/sleep 100) (recur (inc tries)))
                                     :else nil)))]
                (if (and new-prompt (not (state/waiting-prompt-type? (:prompt-type new-prompt))))
                  (do
                    (println (str "🗑️  " (:msg new-prompt)))
                    (doseq [[idx cid] (map-indexed vector (:selectable new-prompt))]
                      (println (format "     %d. %s" idx
                                       (or (:title (core/find-card-by-cid cid)) (str "[cid " cid "]")))))
                    (println "   → choose-card <N> to pick the resource")
                    (core/with-cursor {:status :waiting-input :prompt new-prompt}))
                  (do
                    (println "⚠️  No 'Choose a resource to trash' prompt appeared — nothing was trashed.")
                    (println "   The action may have been rejected or is still in flight: check `prompt` / `status` before retrying.")
                    (core/with-cursor {:status :error :reason "No trash-resource prompt appeared"})))))))))
    (core/with-cursor {:status :error :reason "Failed to start turn"})))

;; ============================================================================
;; Emergency Game State Fix (CHEATING - Use Only for Broken States!)
;; ============================================================================

(defn fix-credits!
  "⚠️  CHEATING: Manually adjust credits for either side.

   THIS IS ONLY FOR FIXING ACCIDENTALLY BROKEN GAME STATES!
   Using this during normal play is cheating.

   Usage:
     (fix-credits! 5)       ; Set YOUR credits to 5
     (fix-credits! -2)      ; Subtract 2 from YOUR credits (delta mode)
     (fix-credits! +3)      ; Add 3 to YOUR credits (delta mode)
     (fix-credits! \"corp\" 10)   ; Set Corp's credits to 10
     (fix-credits! \"runner\" 5)  ; Set Runner's credits to 5

   Args:
     amount - Target credit value OR delta (+N/-N as string)
     side   - Optional: \"corp\" or \"runner\" (defaults to your side)"
  ([amount]
   (fix-credits! nil amount))
  ([side-arg amount]
   (println "")
   (println "⚠️  ============================================================")
   (println "⚠️  WARNING: CHEATING - MANUAL CREDIT ADJUSTMENT")
   (println "⚠️  This command is ONLY for fixing accidentally broken game states!")
   (println "⚠️  Using this during normal play is cheating.")
   (println "⚠️  ============================================================")
   (println "")
   (let [client-state @state/client-state
         gameid (:gameid client-state)
         my-side (:side client-state)
         ;; Determine target side
         target-side (cond
                      (nil? side-arg) my-side
                      (string? side-arg) (clojure.string/lower-case side-arg)
                      :else my-side)
         ;; Get current credits for target
         current-credits (get-in client-state [:game-state (keyword target-side) :credit] 0)
         ;; Parse amount - could be absolute or delta
         [_ delta-amount]
         (cond
           ;; String starting with + or - is delta mode
           (and (string? amount) (re-matches #"[+-]\d+" amount))
           [true (Integer/parseInt amount)]
           ;; Number is absolute mode (calculate delta)
           (number? amount)
           [false (- amount current-credits)]
           ;; String number is absolute
           (string? amount)
           [false (- (Integer/parseInt amount) current-credits)]
           :else
           [false 0])]
     (println (format "   Target: %s (currently %d credits)" target-side current-credits))
     (println (format "   Change: %s%d credits" (if (pos? delta-amount) "+" "") delta-amount))
     (println (format "   Result: %d credits" (+ current-credits delta-amount)))
     (println "")
     ;; Send the change command
     (ws/send-message! :game/action
                       {:gameid gameid
                        :command "change"
                        :args {:key :credit
                               :delta delta-amount}})
     ;; Wait for state update
     (Thread/sleep 500)
     (let [new-credits (get-in @state/client-state [:game-state (keyword target-side) :credit] 0)]
       (println (format "✅ Credits adjusted: %d → %d" current-credits new-credits))
       {:status :success
        :side target-side
        :old-credits current-credits
        :new-credits new-credits
        :delta delta-amount}))))

;; ============================================================================
;; Debug Helpers for Testing Discard Pile Interactions
;; ============================================================================

(defn discard-card!
  "DEBUG HELPER: Trash a card from hand to discard pile.
   Useful for testing effects that interact with Archives/Heap.

   Usage: (discard-card! \"Hedge Fund\")

   Returns {:status :success :card-discarded <name>} or {:status :error ...}"
  [card-name]
  (let [client-state @state/client-state
        side (:side client-state)
        side-kw (keyword side)
        hand (get-in client-state [:game-state side-kw :hand])
        card (first (filter #(= card-name (:title %)) hand))
        gameid (:gameid client-state)]
    (if card
      (do
        (ws/send-message! :game/action
                          {:gameid gameid
                           :command "trash"
                           :args {:card card}})
        (Thread/sleep core/medium-delay)
        ;; Verify it moved
        (let [new-state @state/client-state
              in-discard? (some #(= card-name (:title %))
                               (get-in new-state [:game-state side-kw :discard]))]
          (if in-discard?
            (do
              (println (format "🗑️  Discarded: %s" card-name))
              (core/with-cursor {:status :success :card-discarded card-name}))
            (do
              (println (format "⚠️  Trash command sent but card may not have moved: %s" card-name))
              (core/with-cursor {:status :error :reason "Card did not move to discard"})))))
      (do
        (println (format "❌ Card not in hand: %s" card-name))
        (core/with-cursor {:status :error :reason (str "Card not found: " card-name)})))))

(defn draw-to-card!
  "DEBUG HELPER: Draw cards until a specific card appears in hand.
   Returns error if card not found after drawing entire deck or running out of clicks.
   Max 45 draws as safety limit.

   Usage: (draw-to-card! \"Hedge Fund\")

   Returns {:status :success :card <name> :draws N} or {:status :error ...}"
  [card-name]
  (let [max-draws 45]
    (loop [draws 0]
      (let [client-state @state/client-state
            side (:side client-state)
            side-kw (keyword side)
            hand (get-in client-state [:game-state side-kw :hand])
            found (first (filter #(= card-name (:title %)) hand))
            ;; Use :deck-count - server doesn't expose actual deck contents
            deck-size (get-in client-state [:game-state side-kw :deck-count] 0)
            clicks (get-in client-state [:game-state side-kw :click] 0)]
        (cond
          found
          (do
            (println (format "✅ Found %s after %d draws" card-name draws))
            (core/with-cursor {:status :success :card card-name :draws draws}))

          (>= draws max-draws)
          (do
            (println (format "❌ Max draws (%d) reached, %s not found" max-draws card-name))
            (core/with-cursor {:status :error :reason "Max draws reached"}))

          (= deck-size 0)
          (do
            (println (format "❌ Deck empty, %s not found" card-name))
            (core/with-cursor {:status :error :reason "Deck empty"}))

          (<= clicks 0)
          (do
            (println (format "⏸️  Out of clicks after %d draws, %s not found (deck has %d cards)"
                           draws card-name deck-size))
            (core/with-cursor {:status :out-of-clicks :reason "Out of clicks" :draws draws :deck-remaining deck-size}))

          :else
          (do
            (draw-card!)
            (recur (inc draws))))))))
