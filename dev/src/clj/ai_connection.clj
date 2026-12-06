(ns ai-connection
  "Lobby management, game connection, and dev/testing commands"
  (:require [ai-websocket-client-v2 :as ws]
            [ai-state :as state]
            [ai-display :as display]
            [ai-core :as core]))

;; ============================================================================
;; Lobby Operations (Implementations)
;; ============================================================================

(defn request-lobby-list!
  "Request the list of available games"
  []
  (ws/send-message! :lobby/list nil))

(def ^:dynamic *seat-discovery-timeout-ms*
  "How long to wait for the server to reveal our seat after a :lobby/list
   request (#88). The server is local; the push normally lands in tens of ms.
   The full timeout is only paid when we are NOT seated (nothing arrives)."
  2000)

(def ^:dynamic *create-confirm-timeout-ms*
  "How long to wait for the :lobby/state confirmation after :lobby/create
   before diagnosing the silence (#88)."
  5000)

(defn- poll-until
  "Poll pred every 100ms up to timeout-ms. Returns pred's truthy value, or nil."
  [pred timeout-ms]
  (loop [waited 0]
    (or (pred)
        (when (< waited timeout-ms)
          (Thread/sleep 100)
          (recur (+ waited 100))))))

(defn- discover-seat!
  "Ask the server which lobby our uid is seated in, if any (#88).
   A :lobby/list request makes the server push :lobby/state for the seated
   lobby (web/lobby send-lobby-list), which sets our :gameid — that is the
   discovery channel. It works even for a zombie lobby whose player usernames
   were stripped on disconnect, because the server keys the seat on uid.
   Returns the seated gameid, or nil if unseated.
   CAVEAT: polls local :gameid, so a pre-set value satisfies it immediately —
   callers must clear (or know) local :gameid first for this to reflect the
   server rather than echo the client."
  []
  (request-lobby-list!)
  (poll-until #(:gameid @state/client-state) *seat-discovery-timeout-ms*))

(defn leave-game!
  "Explicitly leave the lobby we're seated in, discovering the seat server-side
   when this client doesn't know it (fresh client after a bounce — #88).
   The last player leaving closes the lobby properly (stats/replays flush),
   which is the sanctioned teardown for an abandoned game.
   Verifies against the server that the seat is actually gone.
   Returns true if unseated (or never seated), false if the seat persists."
  []
  (let [known (:gameid @state/client-state)
        ;; A #93 GAME-GONE verdict means the server already closed this lobby;
        ;; the leave below is then a server-side no-op (review catch: claiming
        ;; "Left lobby" for it would narrate an action that never happened).
        ;; Still SEND the leave — the verdict can be false (see the bare
        ;; [:lobby/state] ambiguity notes in ai-websocket-client-v2), and a
        ;; leave against a live lobby is the real teardown.
        was-gone? (boolean (:lobby-gone? @state/client-state))
        gameid (or known (discover-seat!))]
    (if-not gameid
      (do (println "ℹ️  Not seated in any lobby — nothing to leave")
          true)
      (do
        (when-not known
          (println "🪑 Server seats us in lobby" (str gameid) "— leaving it"))
        (ws/send-message! :lobby/leave {:gameid (state/normalize-gameid gameid)})
        (Thread/sleep core/standard-delay)
        (swap! state/client-state assoc :gameid nil :side nil :lobby-state nil)
        (swap! state/client-state dissoc :lobby-gone? :spectator :spectator-perspective)
        ;; Verify: if the server still seats us, discovery re-sets :gameid.
        ;; (Ordering is sound: the server's lobby pool is single-threaded, so
        ;; our leave is processed before the verification list request.)
        (if-let [still-seated (discover-seat!)]
          (do (println "❌ Leave did not take — server still seats us in" (str still-seated))
              false)
          (do (println (if was-gone?
                         (str "✅ Unseated — lobby " gameid " was already closed server-side")
                         (str "✅ Left lobby " gameid)))
              true))))))

(defn create-lobby!
  "Create a new game lobby
   Usage: (create-lobby! \"My Test Game\")
          (create-lobby! {:title \"My Game\" :side \"Corp\" :format \"startup\"})
   Options:
     :title - game title (required)
     :side - \"Corp\", \"Runner\", or \"Any Side\" (default: \"Any Side\")
     :format - game format (default: \"system-gateway\" for beginner fixed decks)
     :gateway-type - \"Beginner\" or \"Intermediate\" (default: \"Intermediate\")
     :room - \"casual\" or \"competitive\" (default: \"casual\")
     :allow-spectator - allow spectators (default: true)
     :spectatorhands - spectators can see hands (default: true for AI testing)
     :save-replay - save replay (default: true)"
  ([title-or-options]
   (let [options (if (map? title-or-options)
                  title-or-options
                  {:title title-or-options :side "Any Side"})
         {:keys [title side format gateway-type room allow-spectator spectatorhands save-replay]
          :or {side "Any Side"
               format "system-gateway"
               gateway-type "Intermediate"
               room "casual"
               allow-spectator true
               spectatorhands true
               save-replay true}} options]
     (if-not title
       (println "❌ Error: :title is required")
       (let [{:keys [gameid spectator lobby-gone?]} @state/client-state]
         (if (and gameid (not spectator) (not lobby-gone?))
           ;; The server refuses creation for a uid already seated as a player,
           ;; and it refuses SILENTLY (#88) — say so up front instead.
           ;; :lobby-gone? exempts the post-#93 stale state (the GAME-GONE
           ;; verdict keeps :gameid for reporting, but the server no longer
           ;; seats us, so it would ACCEPT a create — review catch).
           (do (println "❌ Already seated in lobby" (str gameid) "— the server will refuse to create another.")
               (println "   Run leave-game first (reset.sh does this automatically).")
               false)
           (let [prior-gameid gameid ; nil unless spectating
                 lobby-options (assoc options
                                      :side side
                                      :format format
                                      :gateway-type gateway-type
                                      :room room
                                      :allow-spectator allow-spectator
                                      :spectatorhands spectatorhands
                                      :save-replay save-replay)]
             (ws/send-message! :lobby/create lobby-options)
             (println "🎮 Creating lobby:" title)
             (println "   Format:" format (when (= format "system-gateway") (str "(" gateway-type ")")))
             ;; On success the server pushes :lobby/state with the new gameid.
             ;; On a seat-block it sends NOTHING (register-lobby returns the map
             ;; unchanged and try-create-lobby skips every send) — so silence
             ;; must be diagnosed, not reported as success (#88).
             ;;
             ;; (not :started) is the created-lobby discriminator (review
             ;; catch): a fresh lobby is never started, while every lobby the
             ;; disconnect-keepalive retains IS — so a concurrent :lobby/state
             ;; push revealing a zombie seat cannot be mistaken for our
             ;; confirmation.
             (let [created? (fn []
                              (let [{:keys [gameid lobby-state]} @state/client-state]
                                (and gameid lobby-state
                                     (not= gameid prior-gameid)
                                     (not (:started lobby-state)))))
                   confirm! (fn []
                              (println "✅ Lobby created:" (str (:gameid @state/client-state)))
                              true)]
               (if (poll-until created? *create-confirm-timeout-ms*)
                 (confirm!)
                 (let [blocking (discover-seat!)]
                   (cond
                     ;; The confirmation can land while we probe (review catch:
                     ;; without this re-check a slow create would be reported as
                     ;; a refusal naming the FRESH lobby as the blocker, with
                     ;; advice that would destroy it).
                     (created?)
                     (confirm!)

                     (and blocking (not= blocking prior-gameid))
                     (do (println "❌ Create refused: our uid is already seated in lobby" (str blocking))
                         (println "   Run leave-game first (reset.sh does this automatically).")
                         false)

                     :else
                     (do (println "❌ No confirmation from server — creation blocked or server unreachable.")
                         false))))))))))))

(defn join-game!
  "Join a game by ID
   Options:
     :gameid - game ID to join
     :side - \"Corp\" or \"Runner\" or \"Any Side\"
     :password - optional password"
  [{:keys [gameid side password]}]
  (let [request-side (or side "Any Side")]
    (ws/send-message! :lobby/join
                     (cond-> {:gameid gameid
                              :request-side request-side}
                       password (assoc :password password)))
    (println "🎮 Attempting to join game" gameid "as" request-side)))

(def ^:dynamic *deck-confirm-timeout-ms*
  "How long to wait for the :lobby/state push that shows our deck seated."
  5000)

(defn select-deck!
  "Select a deck we own for the lobby we are seated in (Constructed lobbies
   have no precon, so both seats must do this before start-game).
   deck-id is the mongo id `dev/seed-decks.sh` prints.

   A refusal is invisible to this client — an id it can't find for our
   username, or a deck illegal for the lobby's format, just re-pushes the lobby
   unchanged (handle-select-deck), and the server's ?reply-fn verdict never
   reaches us (send-message! takes no callback) — so success is our player
   carrying that deck's id in the lobby state, not the send. Returns true/false."
  [deck-id]
  (let [{:keys [gameid username]} @state/client-state
        my-deck (fn []
                  (let [me (some #(when (= username (get-in % [:user :username])) %)
                                 (get-in @state/client-state [:lobby-state :players]))]
                    (when (= deck-id (get-in me [:deck :_id]))
                      (:deck me))))]
    (if-not gameid
      (do (println "❌ Not in a lobby — create or join one first.") false)
      (do (ws/send-message! :lobby/deck {:gameid gameid :deck-id deck-id})
          (if-let [deck (poll-until my-deck *deck-confirm-timeout-ms*)]
            (do (println "✅ Deck selected:" (:name deck)) true)
            (do (println "❌ Deck" deck-id "not seated — the server refuses silently when the id")
                (println "   isn't owned by" username "or the deck is illegal for this lobby's format.")
                (println "   Re-run dev/seed-decks.sh: it prints the id AND the server's legality verdict.")
                false))))))

(defn watch-game!
  "Join a game as a spectator
   Options:
     :gameid      - game ID to watch
     :perspective - \"Corp\", \"Runner\", or nil for neutral view
     :password    - optional password if game is password-protected

   Spectators receive game state updates but cannot take actions.
   With a perspective, you see that side's hidden information."
  [{:keys [gameid perspective password]}]
  (let [uuid-gameid (state/normalize-gameid gameid)]
    ;; A spectator has NO side, and the board we may still be caching belongs to
    ;; the game we just LEFT (`leave-game!` nils :gameid/:side but deliberately
    ;; keeps :game-state for post-game inspection). Until this game's first full
    ;; state arrives, every board-reading display would otherwise describe the
    ;; previous game as if it were this one — `decklist` in particular would
    ;; classify the old redacted list as "both lists retained" (round-3 guest
    ;; MAJOR). Mark the watch and clear BEFORE sending, as `resync-game!` does:
    ;; the reply lands on the socket receive thread, and a clear that runs after
    ;; the send can wipe the very state the reply delivered (round-3b MINOR).
    ;; clear-game-state! preserves the spectator keys.
    (swap! state/client-state assoc
           :gameid uuid-gameid
           :side nil
           :spectator true
           :spectator-perspective perspective)
    (state/clear-game-state!)
    (ws/send-message! :lobby/watch
                      (cond-> {:gameid uuid-gameid}
                        perspective (assoc :request-side perspective)
                        password (assoc :password password)))
    (println "👁️  Spectating game" uuid-gameid
             (if perspective (str "(" perspective " perspective)") "(neutral view)"))))

(defn resync-game!
  "Request full game state resync (for reconnecting to started games).
   Clears cached state first to prevent stale data issues.
   Usage: (resync-game! gameid)"
  [gameid]
  (let [uuid-gameid (state/normalize-gameid gameid)]
    ;; Clear stale state before resync to prevent diff application issues
    (state/clear-game-state!)
    (swap! state/client-state assoc :gameid uuid-gameid)
    (ws/send-message! :game/resync {:gameid uuid-gameid})
    (println "🔄 Requesting game state resync for" uuid-gameid)))

(defn list-lobbies
  "Request and display the list of available games"
  []
  (println "Requesting lobby list...")
  (request-lobby-list!)
  (Thread/sleep core/short-delay)
  (display/show-games))

;; ============================================================================
;; Helpers
;; ============================================================================

(defn- wait-for-condition
  "Wait up to timeout-ms for predicate to return true"
  [pred timeout-ms label]
  (print (str "⏳ Waiting for " label "..."))
  (flush)
  (loop [waited 0]
    (if (pred)
      (do (println " Done!") true)
      (if (>= waited timeout-ms)
        (do (println (str "\n❌ Timed out waiting for: " label))
            false)
        (do (print ".")
            (flush)
            (Thread/sleep core/polling-delay)
            (recur (+ waited 200)))))))

(defn- in-lobby-players?
  "Check if our username appears in the lobby-state's players list"
  []
  (let [lobby-state (:lobby-state @state/client-state)
        my-username (:username @state/client-state)
        players (:players lobby-state)]
    (when (and my-username players)
      (some #(= my-username (get-in % [:user :username])) players))))

(defn- lobby-state-has-gameid?
  "Check if we have a lobby-state with matching gameid (for started games)"
  []
  (let [lobby-state (:lobby-state @state/client-state)
        expected-gameid (:gameid @state/client-state)
        lobby-gameid (:gameid lobby-state)]
    (and expected-gameid lobby-gameid
         (= (str expected-gameid) (str lobby-gameid)))))

(defn- wait-for-in-lobby
  "Wait until we're confirmed in the lobby (players list or gameid match).
   For pre-start games, checks players list. For started games, checks gameid match.
   Returns true if we're in the lobby, false on timeout."
  [timeout-ms]
  (wait-for-condition
    #(or (in-lobby-players?) (lobby-state-has-gameid?))
    timeout-ms
    "lobby confirmation"))

;; ============================================================================
;; Game Connection (Higher-Level)
;; ============================================================================

(defn in-game?
  "Check if currently in a game (has gameid)"
  []
  (some? (:gameid @state/client-state)))

(defn has-game-state?
  "Check if we have an actual BOARD (not just a gameid, and not just something
   truthy sitting in :game-state).

   This is `do-rejoin-resync!`'s wait condition — the thing that decides whether
   a resync landed. `some?` was fooled by the `[alterations removals]` vector a
   mid-resync `:game/diff` used to leave behind (#142), so the resync reported
   ✅ and returned :synced over a cleared cache."
  []
  (state/board? (state/get-game-state)))

(defn connect-game!
  "Join a game by ID (with wait and status display)
   Usage: (connect-game! \"game-uuid\" \"Corp\")
          (connect-game! \"game-uuid\") ; defaults to Corp"
  ([gameid] (connect-game! gameid "Corp"))
  ([gameid side]
   (let [uuid (state/normalize-gameid gameid)]
     (join-game! {:gameid uuid :side side}))

   (if (wait-for-condition in-game? 5000 "game join")
     (display/show-status)
     (println "❌ Failed to join game"))))

(defn- detect-side-from-username
  "Detect side from username pattern.
   ai-runner -> Runner, ai-corp -> Corp
   Returns capitalized for server communication (server case-matches on these)."
  []
  (let [username (:username @state/client-state)]
    (cond
      (and username (clojure.string/includes? username "runner")) "Runner"
      (and username (clojure.string/includes? username "corp")) "Corp"
      :else nil)))

(defn reconnect-game!
  "Rejoin an already-started game by requesting full state resync (with wait)
   Usage: (reconnect-game! \"game-uuid\")"
  [gameid]
  (let [uuid-gameid (state/normalize-gameid gameid)
        ;; Try to determine side from: 1) existing state, 2) username, 3) default to Any
        my-side (or (:side @state/client-state)
                    (detect-side-from-username)
                    "Any Side")]
    (println "🔄 Reconnecting as" my-side)
    ;; Set gameid first so server knows which game we're asking about
    (swap! state/client-state assoc :gameid uuid-gameid :side my-side)
    ;; Try to join the game (this registers us as a player again)
    (join-game! {:gameid uuid-gameid :side my-side})
    ;; Give server time to process join
    (Thread/sleep 1000)
    ;; Request full state resync
    (resync-game! gameid)
    ;; Wait for game-state to arrive (longer timeout for network latency)
    (if (wait-for-condition has-game-state? 8000 "state resync")
      (display/show-status)
      (do
        (println "❌ Failed to resync game state")
        (println "💡 Try: ./dev/send_command <side> status")))))

(defn lobby-ready-to-start?
  "Check if the current lobby is ready to start a game.
   Validates: 2 players, both have decks with identities, one Corp + one Runner."
  []
  (let [client @state/client-state
        lobby (:lobby-state client)]
    (and lobby
         (= 2 (count (:players lobby)))
         (not (:started lobby))
         (every? :side (:players lobby))
         (every? :deck (:players lobby))
         (every? #(get-in % [:deck :identity]) (:players lobby))
         (let [sides (set (map :side (:players lobby)))]
           (and (contains? sides "Corp")
                (contains? sides "Runner"))))))

(defn auto-start-if-ready!
  "Check if lobby is ready and auto-start the game if safe.
   Returns :started if game was started, :not-ready if not ready, :already-started if started."
  []
  (let [client @state/client-state
        lobby (:lobby-state client)
        gameid (:gameid client)]
    (cond
      (not lobby)
      (do (println "❌ Not in a lobby")
          {:status :no-lobby})

      (:started lobby)
      (do (println "ℹ️  Game already started")
          {:status :already-started})

      (not (lobby-ready-to-start?))
      (let [players (count (:players lobby))
            with-decks (count (filter :deck (:players lobby)))]
        (println (format "⏳ Lobby not ready: %d/2 players, %d with decks" players with-decks))
        {:status :not-ready :players players :with-decks with-decks})

      :else
      (do
        (println "✅ Lobby ready! Auto-starting game...")
        (ws/send-message! :game/start {:gameid gameid})
        (Thread/sleep core/standard-delay)
        {:status :started}))))

(defn send-chat!
  "Send a chat message to the game
   Usage: (send-chat! \"Hello, world!\")"
  [message]
  (let [gs (state/get-game-state)
        gameid (:gameid gs)]
    (if gameid
      (ws/send-message! :game/say
        {:gameid (state/normalize-gameid gameid)
         :msg message})
      (println "❌ Not in a game"))))

(defn send-ping!
  "Send a 'ping' signal to wake up opponent's wait-for-relevant-diff.
   Use this for AI coordination when no game state change occurs.
   Usage: (send-ping!)"
  []
  (send-chat! "ping"))

;; ============================================================================
;; Dev/Testing Commands
;; ============================================================================

(defn change!
  "Dev command to modify game state - changes key by delta
   Example: (change! :credit 10) to add 10 credits
   Example: (change! :click 2) to add 2 clicks

   WARNING: This is a testing backdoor and will appear in game log!"
  [key delta]
  (let [client @state/client-state
        gameid (:gameid client)]
    (ws/send-message! :game/action
                      {:gameid gameid
                       :command "change"
                       :args {:key key :delta delta}})
    (Thread/sleep core/quick-delay)))

;; ============================================================================
;; Staleness Detection & Auto-Recovery
;; ============================================================================

(defn find-our-game
  "Look through lobby list to find a game where we're a player.
   Returns gameid if found, nil otherwise.
   Useful for auto-recovery when we've been marked as 'left' but can rejoin."
  []
  (let [lobby-list (:lobby-list @state/client-state)
        ;; Get username from client-id (server transforms 'ai-client-xxx' to 'AI-xxx')
        ;; or fall back to stored username if using session auth
        client-id (:client-id @state/client-state)
        my-name (or (:username @state/client-state)
                    (when client-id
                      (clojure.string/replace client-id "ai-client-" "AI-")))]
    (when (and lobby-list my-name)
      (->> lobby-list
           (filter (fn [game]
                    ;; Player structure is {:user {:username "AI-xxx" ...} :side "Corp" ...}
                    (some #(= my-name (get-in % [:user :username]))
                          (:players game))))
           first
           :gameid))))

(defn verify-in-game!
  "Verify we're actually in the game by checking lobby list.
   Returns true if we're in the game, false if we've been kicked.
   Refreshes lobby list as a side effect."
  []
  (let [my-gameid (:gameid @state/client-state)]
    (when my-gameid
      ;; Request fresh lobby list
      (request-lobby-list!)
      (Thread/sleep 500)
      (let [found-gameid (find-our-game)]
        (= (str my-gameid) (str found-gameid))))))

(defn- boardless-started-game?
  "Seated in a game that has STARTED, but holding no board.

   This is what a failed resync leaves behind: `resync-game!` clears the cache
   before requesting a replacement, and `:gameid` survives. Being in the lobby is
   not the same as having a board, so `verify-in-game!` — which only consults the
   lobby list — happily calls that state 'in the game'. Without this check the
   invocation AFTER a :resync-failed gets :synced and acts on the cleared state,
   which is the very thing the refusal was protecting it from (2nd-pass panel).

   The signature is the ABSENCE of :lobby-state: it is dissoc'd the moment a full
   game state arrives, so a started game that lost its cache has neither, whereas
   an unstarted lobby still has its :lobby-state (and correctly has no board).
   A lobby list requested in between re-sets :lobby-state, hence the :started arm."
  []
  (let [{:keys [gameid game-state lobby-state]} @state/client-state]
    (boolean (and gameid
                  ;; #142: not `nil?` — a mid-resync :game/diff could leave a raw
                  ;; [alterations removals] vector here, which is boardless in
                  ;; every sense that matters and was not nil in the only sense
                  ;; this gate tested.
                  (not (state/board? game-state))
                  (or (nil? lobby-state) (:started lobby-state))))))

(defn- teardown-verdict
  "Classify a rejoin that came back empty-handed: the game we wanted is not there.
   A DECIDED game outranks a closed lobby — a normal ending tears the lobby down
   too, and a seat that just lost/won needs the RESULT, not 'run reset.sh'. Same
   precedence game-over-status and the wake ladder use (game-over first,
   lobby-gone second); inverting it would hide a finished game's result behind a
   teardown message.

   Reads the cached snapshot on purpose: #93's teardown leaves it in place, which
   is exactly why the winner is still readable here."
  []
  (if (state/game-over?) :game-over :game-gone))

(defonce ^{:doc "True while resync-and-wait! has cleared the board and is waiting
   for the replacement (#198). sync-verdict!'s boardless branch reads it: the
   empty window is intentional and already being repaired, so a concurrent
   command waits for THIS resync instead of starting a rejoin-plus-resync that
   would clear the board the first one just landed."}
  resync-in-flight? (atom false))

(defn resync-and-wait!
  "ONE resync of the seated game, waited for: `resync-game!` (which CLEARS the
   cached board before asking for a fresh one) followed by the same board wait
   `do-rejoin-resync!` uses, and the stale flag cleared on success. Returns a
   verdict, never a boolean:

     :synced        - a board landed; the caller may read it
     :resync-failed - the board did not arrive in time. The client is EMPTY now
                      (that is what resync-game! does), so the caller must not
                      take another board-reading step on this tick — a run loop
                      that did so read the empty window as 'run complete' (#198
                      plan review, two seats independently).

   Exists so the run automation's one-shot recovery at an unnameable encounter
   (#198) does not re-implement this sequence with a shorter wait and no verdict.
   The rejoin half of `do-rejoin-resync!` is deliberately not here: the seat IS
   seated (the board it holds is live, just missing a card). A rejoin does NOT
   unseat an already-seated player (code review drove web.lobby/handle-join-lobby
   to check); the hazard is OVERLAPPING recovery — a second resync clearing the
   board the first one just landed, so both report :resync-failed over a board
   that arrived. Hence `resync-in-flight?`, which `sync-verdict!` honours: a
   concurrent command on this seat during the wait joins this resync's outcome
   instead of starting a rejoin-plus-resync of its own."
  [gameid]
  (reset! resync-in-flight? true)
  (try
    (resync-game! gameid)
    (if (wait-for-condition has-game-state? 8000 "state resync")
      (do (state/clear-stale-flag!)
          :synced)
      (do (println "❌ Resync sent but state did not arrive in time")
          :resync-failed))
    (finally
      (reset! resync-in-flight? false))))

(defn- do-rejoin-resync!
  "Internal: Perform the rejoin and resync sequence.
   Returns a verdict keyword (see `sync-verdict!`), not a boolean — callers need
   to tell 'this game is gone' apart from 'the resync did not land this time'."
  []
  ;; Request lobby list to find our game
  (request-lobby-list!)
  (Thread/sleep 500)

  (let [;; First check if we're still in game (maybe different game)
        my-gameid (:gameid @state/client-state)
        ;; Then look for a game we could be in
        found-gameid (find-our-game)
        ;; Use the game we found, or our current gameid as fallback
        target-gameid (or found-gameid my-gameid)]
    (if target-gameid
      (let [my-side (or (:side @state/client-state) "Runner")]
        (println "   Rejoining game:" target-gameid)
        ;; Rejoin the game
        (join-game! {:gameid target-gameid :side my-side})
        ;; Wait for server to confirm we're in the lobby (event-driven, not time-based)
        ;; This prevents a race condition where resync arrives before join is processed
        (if (wait-for-in-lobby 5000)
          (do
            ;; Now safe to request full state resync
            (resync-game! target-gameid)
            ;; Wait for game-state to actually arrive — not a fixed sleep, since
            ;; large resyncs can exceed any timer we pick and callers will then
            ;; see empty :corp/:runner maps (clicks nil, hand []).
            (if (wait-for-condition has-game-state? 8000 "state resync")
              (do
                (state/clear-stale-flag!)
                (println "✅ Resynced successfully")
                :synced)
              (do
                (println "❌ Resync sent but state did not arrive in time")
                :resync-failed)))
          (if (nil? found-gameid)
            ;; We never found our game in the lobby and were rejoining the stale
            ;; gameid (a corpse). The join was NOT confirmed — almost certainly the
            ;; game was idle-purged. Say so honestly instead of "Join succeeded".
            (do
              (println "❌ Game appears to be gone — not found in the lobby, and rejoining the stale id was not confirmed.")
              (println "   Most likely idle-purged (long pauses end the game). Run: ./dev/reset.sh for a fresh game.")
              (teardown-verdict))
            (do
              (println "❌ Rejoin not confirmed in lobby within 5s — resync skipped (transient; retry the command).")
              :resync-failed))))
      (do
        (println "❌ Could not find any game to rejoin")
        (println "   Try: 'list-lobbies' to see what the server still has.")
        (teardown-verdict)))))

(defn sync-verdict!
  "Check for staleness, auto-resync if detected, and CLASSIFY the outcome.

   This is the authoritative answer to \"is there a game to act in?\" — the
   question #109 showed nothing between the surfaces agreed on. Callers that act
   MUST honour it; `dev/send_command`'s ensure_connection is the enforcement
   point and refuses the command rather than letting it invent an explanation
   from cleared state ('deck empty?', 'Invalid choice index').

   Returns one of:
     :synced        - in sync, or the resync worked. Safe to act.
     :game-over     - the game is DECIDED. Nothing to send; the seat wants the
                      result (game-over-status), not a reconnect.
     :game-gone     - the server no longer hosts this game (#93 teardown, or an
                      idle purge). PROBE-confirmed, not merely the cached
                      :lobby-gone? flag — we tried the rejoin first, so a false
                      teardown verdict still recovers instead of locking the seat out.
     :resync-failed - transient: the rejoin or the state did not land in time.
                      The game may well be alive — but `resync-game!` CLEARS the
                      cached state before requesting a fresh one, so the client is
                      deliberately empty here, which is #109's exact precondition.
                      Retry, don't act: \"the game might be fine\" is not \"this
                      invocation has a board to act on\".

   Checks the same staleness indicators as before:
   1. diff-mismatch flag (set when diffs for wrong game arrive)
   2. Kicked from game (we have gameid but aren't in lobby list)"
  []
  (cond
    ;; Check basic staleness indicators first (cheap check)
    (state/stale?)
    (do
      (println "⚠️  Stale state detected (diff mismatch) - auto-resyncing...")
      (do-rejoin-resync!))

    ;; If we think we're in a game, verify we actually are
    ;; This catches "kicked from game" scenarios
    (:gameid @state/client-state)
    (cond
      ;; A resync-and-wait! is already clearing-and-refilling the board (#198).
      ;; Join its outcome rather than stacking a rejoin+resync on top: the
      ;; second recovery cleared the board the first had just landed and both
      ;; reported :resync-failed over a board that arrived (code review, REPL).
      ;; FIRST, ahead of the kicked check: the seat was on a live board a moment
      ;; ago, and a lobby-list round trip that fails transiently while the
      ;; resync is in flight must not turn into a rejoin either.
      @resync-in-flight?
      (do
        (println "⏳ A resync is already in flight on this seat — waiting for it rather than starting another...")
        (if (wait-for-condition has-game-state? 8000 "in-flight resync")
          :synced
          :resync-failed))

      (not (verify-in-game!))
      (do
        (println "⚠️  Kicked from game detected - auto-resyncing...")
        (do-rejoin-resync!))

      ;; In the lobby, but with no board — don't call that synced.
      (boardless-started-game?)
      (do
        (println "⚠️  Seated but holding no board state (a previous resync cleared it) - auto-resyncing...")
        (do-rejoin-resync!))

      :else :synced)

    ;; No game state at all - nothing to sync. NOT :game-gone: a fresh client
    ;; before its first join is unsynced, not bereaved, and gating it would
    ;; block the very commands (create-game/join) that fix it.
    :else :synced))

(defn ensure-synced!
  "Boolean facade over `sync-verdict!` — true if we're synced (or successfully
   resynced), false if we can't recover. Kept because seats and `ai-actions`
   call it as a predicate; anything that needs to know WHY should ask
   `sync-verdict!` instead (a keyword verdict is truthy, so callers must not
   swap one for the other blind).

   Performs these recovery steps when stale:
   1. Request lobby list to find our game
   2. Rejoin the game
   3. Request full state resync
   4. Clear staleness flags"
  []
  (= :synced (sync-verdict!)))
