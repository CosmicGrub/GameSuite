package com.gamesuite.games.uno

import androidx.compose.runtime.mutableStateOf
import com.gamesuite.core.*
import com.gamesuite.settings.CpuDifficulty
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Full UNO implementation: standard 108-card deck, classic rules plus
 * togglable house rules (draw stacking, 7-0, jump-in), CPU bots, and team
 * play. All state changes go through a single UnoState snapshot in
 * `state` (Compose-observable) so the UI stays a pure function of state.
 *
 * Call configureRules()/configurePlayers() are not needed — rules come from
 * `rules` (set before startMatch) and players come from GameContext.
 *
 * NETWORKED PLAY (PlayMode.LOCAL_AD_HOC): host-authoritative. Only the host
 * (context.localPlayerIndex == 0, by the lobby's own convention — see
 * NearbyHostLobbyScreen/NearbyJoinLobbyScreen) ever actually runs this
 * engine; every other device is a pure renderer of the host's broadcast
 * UnoState, and turns its own local player's taps into an Intent sent to
 * the host instead of mutating anything itself. See UnoNetMessage.kt's
 * KDoc for why a replicated-simulation design (every device running the
 * rules independently) doesn't work here: dealNewRound() shuffles with
 * local RNG, so independent devices would deal themselves different hands
 * for "the same" game — an instant desync. Every public mutating entry
 * point below starts with the same guard: a non-host device in a networked
 * game sends an Intent and returns without touching local state; a host
 * (networked or not) and any device in a non-networked game runs exactly
 * the same logic as before this pass, just routed through commitState()
 * instead of a bare `state.value =` so a host's mutation also broadcasts.
 */
class UnoGame : GameModule, ResumableGame {
    override val gameId = "uno"
    override val displayName = "UNO"
    override val category = GameCategory.CARD
    override val minPlayers = 2
    override val maxPlayers = 10
    override val supportedModes = listOf(
        PlayMode.SINGLE_DEVICE_PASS_AND_PLAY,
        PlayMode.SINGLE_PLAYER_VS_BOT,
        PlayMode.LOCAL_AD_HOC,
        // Roadmap item 12: the same host-authoritative UnoNetMessage flow already
        // proven over Nearby (LOCAL_AD_HOC) works unmodified over OnlineTransport —
        // both are just MultiplayerTransport, which is all this class ever talks to.
        PlayMode.ONLINE
    )

    /** Set before startMatch() to pick house rules / team play. Defaults to classic rules. */
    var rules: UnoRules = UnoRules()

    /** Set before startMatch() (mirrors `rules`) — defaults to MEDIUM, same as AppSettings'
     *  own default. This is the fix for the audited finding that UNO's bot was the one CPU
     *  opponent in the suite that ignored the app-wide "Default CPU difficulty" setting. */
    var difficulty: CpuDifficulty = CpuDifficulty.MEDIUM

    val state = mutableStateOf<UnoState?>(null)

    private lateinit var context: GameContext
    private var onMatchEnd: ((GameResult) -> Unit)? = null
    private var drawPile: MutableList<UnoCard> = mutableListOf()

    // ---- Networked play bookkeeping ----
    // PlayMode.ONLINE is included here (and was NOT before this fix) — supportedModes has
    // always advertised ONLINE and the class KDoc always claimed "works unmodified over
    // OnlineTransport", but this getter and init()'s listener registration below only ever
    // matched LOCAL_AD_HOC, so tapping "Play UNO (online)" silently ran two independent,
    // un-networked single-player games that never saw each other's moves.
    private val isNetworked: Boolean
        get() = context.activeMode == PlayMode.LOCAL_AD_HOC || context.activeMode == PlayMode.ONLINE
    private val isHost: Boolean get() = context.localPlayerIndex == 0

    /** True on a device that WATCHES a networked game without a seat (localPlayerIndex == -1, absent from
     *  [GameContext.players]): it renders the host's spectator-redacted state and can never act. */
    val isSpectator: Boolean get() = isNetworked && context.localPlayerIndex < 0

    /** Host only: ids of non-seated room members (spectators) that asked for state and now receive every
     *  commit, redacted by [unoRedactForSpectator]. The relay does not tell a host about spectators, so a
     *  spectator announces itself by sending [UnoNetMessage.RequestState]. */
    private val spectatorIds = LinkedHashSet<String>()
    private var stateVersion = com.gamesuite.core.SyncEpoch.base()
    private var lastAppliedRemoteVersion = 0

    override fun init(context: GameContext) {
        this.context = context
        if (isNetworked) {
            context.transport.onMessageReceived { fromPlayerId, payload -> handleNetworkMessage(fromPlayerId, payload) }
            if (!isHost) {
                // Covers the startup race where this device's listener registers after
                // the host has already dealt and broadcast the opening StateSync — ask
                // directly instead of waiting forever on a broadcast that already
                // happened before anything here could hear it.
                sendToHost(UnoNetMessage.RequestState)
            }
            // Fires after a network blip the transport recovered from on its own (see
            // MultiplayerTransport.onReconnected's KDoc / OnlineTransport's retry logic) — a
            // guest may have missed broadcasts while disconnected, so ask again exactly like
            // startup does; the host instead proactively re-broadcasts, since some guest's
            // connection to the RELAY may have stayed up the whole time even though the HOST's
            // own connection was the one that dropped, in which case no guest would ever think
            // to ask.
            context.transport.onReconnected {
                if (isHost) {
                    state.value?.let { broadcastState(it, toPlayerId = null) }
                } else {
                    sendToHost(UnoNetMessage.RequestState)
                }
            }
            // Previously a dead hook (the audited "onPlayerJoined/onPlayerLeft implemented by
            // every transport but consumed by no game" finding) — surfacing a permanent
            // departure into the status line the UI already renders (s.lastAction) is enough to
            // make a vanished opponent visible without a new UI element. Host-only: a guest's
            // own local reaction here would just be overwritten by the host's next real
            // StateSync anyway, since commitState() is what actually re-broadcasts to everyone.
            if (isHost) {
                context.transport.onPlayerLeft { playerId ->
                    // A watcher leaving is not a player leaving: the match is unaffected.
                    if (spectatorIds.remove(playerId)) return@onPlayerLeft
                    val s = state.value ?: return@onPlayerLeft
                    val name = s.players.firstOrNull { it.playerId == playerId }?.displayName ?: playerId
                    commitState(s.copy(lastAction = "$name disconnected"), awaitingDrawDecision = s.awaitingDrawDecision)
                }
            }
        }
    }

    // ---- Resume (local modes only) ----

    /** Null when there is nothing to save: no round dealt yet, the match is over, or a networked
     *  mode (that state lives with the other players). Carries the draw pile ORDER so a resumed
     *  game continues with exactly the cards that were coming. */
    override fun snapshot(): String? {
        val s = state.value ?: return null
        if (s.matchOver) return null
        if (context.activeMode != PlayMode.SINGLE_PLAYER_VS_BOT && context.activeMode != PlayMode.SINGLE_DEVICE_PASS_AND_PLAY) return null
        return try {
            unoSnapshotJson.encodeToString(
                UnoSnapshot.serializer(),
                UnoSnapshot(
                    roster = context.players.map { UnoSnapshotSeat(it.playerId, it.isBot) },
                    state = s,
                    drawPile = drawPile.toList(),
                    rules = rules,
                    difficulty = difficulty.name
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    /** All-or-nothing: every check runs before any field of this engine is touched. */
    override fun restore(snapshot: String): Boolean {
        return try {
            val snap = unoSnapshotJson.decodeFromString(UnoSnapshot.serializer(), snapshot)
            if (!isUnoSnapshotValid(snap)) return false
            rules = snap.rules
            difficulty = CpuDifficulty.values().firstOrNull { it.name == snap.difficulty } ?: difficulty
            drawPile = snap.drawPile.toMutableList()
            state.value = snap.state.copy(drawPileSize = drawPile.size)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isUnoSnapshotValid(snap: UnoSnapshot): Boolean {
        val roster = context.players
        val st = snap.state
        if (isNetworked) return false
        if (st.matchOver) return false
        if (snap.roster.size != roster.size || st.players.size != roster.size) return false
        if (!roster.indices.all { snap.roster[it].playerId == roster[it].playerId && snap.roster[it].isBot == roster[it].isBot }) return false
        if (!roster.indices.all { st.players[it].playerId == roster[it].playerId && st.players[it].isBot == roster[it].isBot }) return false
        if (st.currentPlayerIndex !in st.players.indices) return false
        if (st.direction != 1 && st.direction != -1) return false
        if (st.discardPile.isEmpty()) return false
        if (st.awaitingChallenge) {
            val victim = st.challengeVictimIndex
            val by = st.challengePlayedByIndex
            if (victim == null || by == null || victim !in st.players.indices || by !in st.players.indices) return false
        }
        if (snap.rules.handSize !in UNO_MIN_HAND_SIZE..UNO_MAX_HAND_SIZE) return false
        if (snap.rules.targetScore !in setOf(0, 200, 300, 500)) return false
        // The saved teams must agree with the roster this launch built.
        val teamsOk = roster.indices.all { st.players[it].teamId == (if (snap.rules.teamPlay) roster[it].teamId else -1) }
        if (!teamsOk) return false
        // Every card exactly once: unique ids, the whole 108-card deck accounted for.
        val all = st.players.flatMap { it.hand } + st.discardPile + snap.drawPile
        if (all.size != UnoDeck.standardDeck().size) return false
        if (all.map { it.instanceId }.toSet().size != all.size) return false
        return true
    }

    fun setOnMatchEnd(listener: (GameResult) -> Unit) {
        onMatchEnd = listener
    }

    override fun startMatch() {
        if (isNetworked && !isHost) return // guest: wait for the host's broadcast (or its RequestState reply)
        dealNewRound(previousCumulative = emptyMap(), newRoundNumber = 1)
    }

    /** Official UNO plays multiple rounds/hands to 500 cumulative points — call this after a round ends
     * (roundOver=true, matchOver=false) to redeal and continue with the same cumulative scores. */
    fun startNextRound() {
        if (isNetworked && !isHost) return
        val s = state.value ?: return
        if (!s.roundOver || s.matchOver) return
        dealNewRound(previousCumulative = s.cumulativeScores, newRoundNumber = s.roundNumber + 1)
    }

    private fun dealNewRound(previousCumulative: Map<String, Int>, newRoundNumber: Int) {
        val deck = UnoDeck.standardDeck().apply { shuffle() }
        drawPile = deck

        val dealt = rules.dealtHandSize(context.players.size)
        val players = context.players.mapIndexed { index, info ->
            UnoPlayerState(
                playerId = info.playerId,
                displayName = info.displayName,
                isBot = info.isBot,
                teamId = if (rules.teamPlay) info.teamId else -1,
                hand = drawFromPile(dealt)
            )
        }

        val firstDiscard = flipInitialCard()

        commitState(
            UnoState(
                players = players,
                drawPileSize = drawPile.size,
                discardPile = listOf(firstDiscard),
                currentColor = if (firstDiscard.isWild) UnoColor.RED else firstDiscard.color,
                currentPlayerIndex = 0,
                direction = 1,
                pendingDraw = 0,
                awaitingColorChoice = firstDiscard.isWild,
                lastAction = "Round $newRoundNumber started",
                cumulativeScores = previousCumulative,
                roundNumber = newRoundNumber
            )
        )

        // Apply the opening card's effect (skip/reverse/draw two) same as any played card, minus the player who "played" it.
        applyOpeningEffect(firstDiscard)
    }

    override fun pause() {}
    override fun resume() {}

    override fun endMatch(result: GameResult) {
        state.value?.copy(matchOver = true)?.let { commitState(it) }
        onMatchEnd?.invoke(result)
    }

    // ---- Player actions (called from UI or bot loop) ----

    fun playCard(playerIndex: Int, card: UnoCard) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.PlayCard(playerIndex, card.instanceId))
            return
        }
        val s = state.value ?: return
        if (s.roundOver || s.matchOver || s.awaitingColorChoice || s.awaitingChallenge) return
        if (playerIndex != s.currentPlayerIndex) return // use jumpIn() for out-of-turn plays
        val player = s.players[playerIndex]
        if (!player.hand.any { it.instanceId == card.instanceId }) return
        if (!isLegalPlay(card, s)) return

        val newHand = player.hand.filterNot { it.instanceId == card.instanceId }
        var updatedPlayers = s.players.toMutableList()
        updatedPlayers[playerIndex] = player.copy(
            hand = newHand,
            calledUno = if (newHand.size != 1) false else player.calledUno
        )

        var newColor = if (card.isWild) s.currentColor else card.color
        var newPendingDraw = s.pendingDraw

        // Resolve non-color-choice effects immediately; wild cards pause for color choice.
        // Built from currentDiscardPile(), not a pre-draw snapshot -- see ensureDrawPile()'s
        // own comment. No draw has happened yet on this branch, so currentDiscardPile() here
        // is just s.discardPile, same as before; using it anyway keeps this in lockstep with
        // the branch below rather than relying on two different-looking but equivalent reads.
        if (card.isWild) {
            commitState(
                s.copy(
                    players = updatedPlayers,
                    discardPile = currentDiscardPile() + card,
                    awaitingColorChoice = true,
                    pendingDraw = if (card.rank == UnoRank.WILD_DRAW_FOUR) {
                        if (rules.stackDraw) s.pendingDraw + 4 else 4
                    } else s.pendingDraw,
                    // Remember the color that was in play before this Wild Draw Four overrode it —
                    // needed to judge a Challenge (official rule: Wild Draw Four is only legal to
                    // play when you have no card matching THIS color).
                    colorBeforeWildDrawFour = if (card.rank == UnoRank.WILD_DRAW_FOUR) s.currentColor else null,
                    lastAction = "${player.displayName} played ${card.displayLabel()}"
                )
            )
            checkWinAfterPlay(playerIndex, newHand)
            return
        }

        if (card.rank == UnoRank.DRAW_TWO) {
            newPendingDraw = if (rules.stackDraw) s.pendingDraw + 2 else 2
        }

        var nextIndex = playerIndex
        var direction = s.direction
        var actionLog = "${player.displayName} played ${card.displayLabel()}"

        when (card.rank) {
            UnoRank.REVERSE -> {
                direction = -direction
                if (s.players.size == 2) {
                    // Acts as Skip with 2 players.
                    nextIndex = advanceIndex(playerIndex, direction, s.players.size)
                }
            }
            UnoRank.SKIP -> {
                nextIndex = advanceIndex(playerIndex, direction, s.players.size)
            }
            UnoRank.SEVEN -> {} // handled below if rules.sevenZero
            else -> {}
        }

        // A last card wins on the hands as they stand: swapping or rotating first would hand the winner
        // someone else's cards and score the round against the wrong hands.
        if (rules.sevenZero && newHand.isNotEmpty() && card.rank == UnoRank.SEVEN) {
            // Bot auto-picks a target; human UI should call swapHands() itself before this returns
            // in a full implementation. For now, auto-target lowest-hand opponent for both bots and humans.
            val targetIdx = UnoBot.chooseSwapTarget(s.copy(players = updatedPlayers), playerIndex)
            val tmp = updatedPlayers[playerIndex].hand
            updatedPlayers[playerIndex] = withNewHand(updatedPlayers[playerIndex], updatedPlayers[targetIdx].hand)
            updatedPlayers[targetIdx] = withNewHand(updatedPlayers[targetIdx], tmp)
            actionLog += " and swapped hands with ${updatedPlayers[targetIdx].displayName}"
        }
        if (rules.sevenZero && newHand.isNotEmpty() && card.rank == UnoRank.ZERO) {
            updatedPlayers = rotateHands(updatedPlayers, direction)
            actionLog += " and rotated all hands"
        }

        // Draw Two without stacking: next player draws immediately and is skipped.
        if (card.rank == UnoRank.DRAW_TWO && !rules.stackDraw) {
            val victimIndex = advanceIndex(playerIndex, direction, s.players.size)
            val drawn = drawFromPile(2)
            updatedPlayers[victimIndex] = updatedPlayers[victimIndex].copy(
                hand = updatedPlayers[victimIndex].hand + drawn,
                calledUno = false
            )
            nextIndex = advanceIndex(victimIndex, direction, s.players.size)
            newPendingDraw = 0
        } else if (card.rank != UnoRank.DRAW_TWO) {
            nextIndex = advanceIndex(nextIndex, direction, s.players.size)
        }
        // else: stacking DRAW_TWO just passes the obligation on, handled by nextIndex advance below.
        if (card.rank == UnoRank.DRAW_TWO && rules.stackDraw) {
            nextIndex = advanceIndex(playerIndex, direction, s.players.size)
        }

        commitState(
            s.copy(
                players = updatedPlayers,
                // currentDiscardPile(), not the pre-draw `s.discardPile` -- the DRAW_TWO
                // branch above may have triggered a reshuffle via drawFromPile(2); this must
                // observe that, not silently revert it. See ensureDrawPile()'s own comment.
                discardPile = currentDiscardPile() + card,
                currentColor = newColor,
                currentPlayerIndex = nextIndex,
                direction = direction,
                pendingDraw = newPendingDraw,
                drawPileSize = drawPile.size,
                lastAction = actionLog
            )
        )

        checkWinAfterPlay(playerIndex, newHand)
    }

    /** Called after a Wild/Wild Draw Four is played, by the UI (color picker) or the bot. */
    fun chooseColor(color: UnoColor) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.ChooseColor(color))
            return
        }
        val s = state.value ?: return
        if (s.roundOver || s.matchOver) return // a last-card Wild leaves awaitingColorChoice set on a finished round
        if (!s.awaitingColorChoice) return

        val playedCard = s.discardPile.last()

        if (playedCard.rank == UnoRank.WILD_DRAW_FOUR && !rules.stackDraw) {
            // Don't auto-resolve the draw — pause for the victim to accept or Challenge (official rule).
            val victimIndex = advanceIndex(s.currentPlayerIndex, s.direction, s.players.size)
            commitState(
                s.copy(
                    currentColor = color,
                    awaitingColorChoice = false,
                    awaitingChallenge = true,
                    challengeVictimIndex = victimIndex,
                    challengePlayedByIndex = s.currentPlayerIndex,
                    currentPlayerIndex = victimIndex,
                    lastAction = "${s.players[victimIndex].displayName}: accept the draw 4, or Challenge?"
                )
            )
            return
        }

        val nextIndex = advanceIndex(s.currentPlayerIndex, s.direction, s.players.size)
        commitState(
            s.copy(
                currentColor = color,
                currentPlayerIndex = nextIndex,
                awaitingColorChoice = false,
                lastAction = "Color changed to $color"
            )
        )
    }

    /**
     * Resolves a pending Wild Draw Four Challenge. accept=true: the victim just draws 4 and
     * loses their turn. accept=false (Challenge): if the player who played the Wild Draw Four
     * DID have a card matching the prior color (an illegal play), they draw 4 instead and the
     * victim's turn proceeds normally; if the play was legal, the challenge fails and the victim
     * draws 6 instead of 4.
     */
    fun resolveChallenge(accept: Boolean) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.ResolveChallenge(accept))
            return
        }
        val s = state.value ?: return
        if (s.roundOver || s.matchOver) return
        if (!s.awaitingChallenge) return
        val victimIndex = s.challengeVictimIndex ?: return
        val playedByIndex = s.challengePlayedByIndex ?: return
        val colorBefore = s.colorBeforeWildDrawFour

        val updatedPlayers = s.players.toMutableList()
        val nextIndex: Int
        val actionLog: String

        if (accept) {
            updatedPlayers[victimIndex] = updatedPlayers[victimIndex].copy(
                hand = updatedPlayers[victimIndex].hand + drawFromPile(4),
                calledUno = false
            )
            nextIndex = advanceIndex(victimIndex, s.direction, s.players.size)
            actionLog = "${s.players[victimIndex].displayName} draws 4"
        } else {
            val playedByHadMatch = colorBefore != null &&
                updatedPlayers[playedByIndex].hand.any { !it.isWild && it.color == colorBefore }

            if (playedByHadMatch) {
                updatedPlayers[playedByIndex] = updatedPlayers[playedByIndex].copy(
                    hand = updatedPlayers[playedByIndex].hand + drawFromPile(4),
                    calledUno = false
                )
                nextIndex = victimIndex
                actionLog = "Challenge succeeds! ${updatedPlayers[playedByIndex].displayName} draws 4"
            } else {
                updatedPlayers[victimIndex] = updatedPlayers[victimIndex].copy(
                    hand = updatedPlayers[victimIndex].hand + drawFromPile(6),
                    calledUno = false
                )
                nextIndex = advanceIndex(victimIndex, s.direction, s.players.size)
                actionLog = "Challenge fails — ${updatedPlayers[victimIndex].displayName} draws 6"
            }
        }

        commitState(
            s.copy(
                players = updatedPlayers,
                // currentDiscardPile(), not the implicit pre-draw `s.discardPile` a bare
                // copy() would inherit -- every branch above drew via drawFromPile(), which
                // may have reshuffled. See ensureDrawPile()'s own comment.
                discardPile = currentDiscardPile(),
                awaitingChallenge = false,
                challengeVictimIndex = null,
                challengePlayedByIndex = null,
                colorBeforeWildDrawFour = null,
                pendingDraw = 0,
                currentPlayerIndex = nextIndex,
                drawPileSize = drawPile.size,
                lastAction = actionLog
            )
        )
    }

    /** Out-of-turn play: any player holding an exact color+rank match of the top card may jump in (rules.jumpIn only). */
    fun jumpIn(playerIndex: Int, card: UnoCard) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.JumpIn(playerIndex, card.instanceId))
            return
        }
        val s = state.value ?: return
        if (!rules.jumpIn) return
        if (s.roundOver || s.matchOver || s.awaitingColorChoice || s.awaitingChallenge) return
        if (playerIndex == s.currentPlayerIndex) return // that's just their normal turn, not a jump
        val top = s.topCard
        if (card.color != top.color || card.rank != top.rank) return
        if (!s.players[playerIndex].hand.any { it.instanceId == card.instanceId }) return

        commitState(
            s.copy(
                currentPlayerIndex = playerIndex,
                lastAction = "${s.players[playerIndex].displayName} jumped in!"
            )
        )
        playCard(playerIndex, card)
    }

    fun drawCard(playerIndex: Int) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.DrawCard(playerIndex))
            return
        }
        val s = state.value ?: return
        // s.awaitingDrawDecision guards the exact hole an audit found: without it, a player who
        // just drew a playable card (turn stays on them, awaitingDrawDecision=true -- see this
        // function's own KDoc) could call drawCard() again before resolving that play-or-keep
        // decision, since none of the OTHER guard flags below change from drawing. Nothing else
        // enforces "at most one draw per turn" -- the UI's Draw button has no separate turn-state
        // gate of its own, and a networked DrawCard intent reaches here after only a sender-identity
        // check in applyIntent(), not a decision-state one. keepDrawnCard() already requires this
        // same flag to be true to proceed; drawCard() must require the opposite.
        if (s.roundOver || s.matchOver || s.awaitingColorChoice || s.awaitingChallenge || s.awaitingDrawDecision || playerIndex != s.currentPlayerIndex) return

        val player = s.players[playerIndex]
        val updatedPlayers = s.players.toMutableList()

        if (s.pendingDraw > 0) {
            val drawn = drawFromPile(s.pendingDraw)
            updatedPlayers[playerIndex] = player.copy(hand = player.hand + drawn, calledUno = false)
            val nextIndex = advanceIndex(playerIndex, s.direction, s.players.size)
            commitState(
                s.copy(
                    players = updatedPlayers,
                    // currentDiscardPile() -- drawFromPile(s.pendingDraw) above may have
                    // reshuffled. See ensureDrawPile()'s own comment.
                    discardPile = currentDiscardPile(),
                    pendingDraw = 0,
                    currentPlayerIndex = nextIndex,
                    drawPileSize = drawPile.size,
                    lastAction = "${player.displayName} drew ${s.pendingDraw}"
                )
            )
            return
        }

        // Draw-until-playable house rule: keep drawing until a playable card turns up (or nothing is
        // left). Every card goes into the hand; the last one drawn is the one that decides the turn.
        val alsoDrawn = mutableListOf<UnoCard>()
        var drawn = drawFromPile(1).firstOrNull()
        if (rules.drawUntilPlayable) {
            while (drawn != null && !isLegalPlay(drawn, s)) {
                alsoDrawn.add(drawn)
                drawn = drawFromPile(1).firstOrNull()
            }
        }
        if (drawn == null && alsoDrawn.isNotEmpty()) {
            // Drew the whole pile without finding a play: keep what was drawn and pass the turn.
            updatedPlayers[playerIndex] = player.copy(hand = player.hand + alsoDrawn, calledUno = false)
            commitState(
                s.copy(
                    players = updatedPlayers,
                    discardPile = currentDiscardPile(),
                    currentPlayerIndex = advanceIndex(playerIndex, s.direction, s.players.size),
                    drawPileSize = drawPile.size,
                    lastAction = "${player.displayName} drew ${alsoDrawn.size} cards, none playable"
                )
            )
            return
        }
        if (drawn == null) {
            // Truly nothing left to draw -- the draw pile AND the discard pile (which would
            // otherwise reshuffle back in, see ensureDrawPile()) are both exhausted. An
            // extremely rare state (every one of the deck's 108 cards would need to be either
            // in a hand or the single live top-of-discard card at once), but a real one:
            // this used to call drawFromPile(1).first(), which throws
            // NoSuchElementException on an empty result and crashes the app. Passing the
            // turn with nothing drawn -- the same "can't give what doesn't exist" outcome
            // every other drawFromPile() caller already tolerates silently -- is the only
            // sane alternative to a crash.
            commitState(
                s.copy(
                    discardPile = currentDiscardPile(),
                    currentPlayerIndex = advanceIndex(playerIndex, s.direction, s.players.size),
                    drawPileSize = drawPile.size,
                    lastAction = "${player.displayName} couldn't draw — no cards left"
                )
            )
            return
        }
        val newHand = player.hand + alsoDrawn + drawn
        updatedPlayers[playerIndex] = player.copy(hand = newHand, calledUno = false)

        // Official UNO: playing a card you just drew is always the player's OPTION, never
        // mandatory (see UnoRules.forcePlayDrawnCard's KDoc) — so the turn stays on this
        // player whenever the drawn card is actually playable, regardless of the house rule,
        // giving them a real chance to act on it. What the flag controls is whether they may
        // explicitly DECLINE without playing it: true leaves no such escape (they must
        // eventually play the only legal card they have, same as before this pass); false
        // additionally lets the UI offer keepDrawnCard() to end the turn without spending it.
        val stillPlayable = isLegalPlay(drawn, s)
        val advanceTurn = !stillPlayable

        commitState(
            s.copy(
                players = updatedPlayers,
                // currentDiscardPile() -- drawFromPile(1) above may have reshuffled.
                // See ensureDrawPile()'s own comment.
                discardPile = currentDiscardPile(),
                currentPlayerIndex = if (advanceTurn) advanceIndex(playerIndex, s.direction, s.players.size) else playerIndex,
                drawPileSize = drawPile.size,
                lastAction = if (alsoDrawn.isEmpty()) "${player.displayName} drew a card"
                    else "${player.displayName} drew ${alsoDrawn.size + 1} cards"
            ),
            awaitingDrawDecision = !advanceTurn
        )
    }

    /** Declines to play a card just drawn that was legal to play — only valid when the house
     *  rule doesn't force it (rules.forcePlayDrawnCard == false). Ends the turn exactly like
     *  playing a card would, without spending it. See UnoState.awaitingDrawDecision. */
    fun keepDrawnCard(playerIndex: Int) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.KeepDrawnCard(playerIndex))
            return
        }
        if (rules.forcePlayDrawnCard) return
        val s = state.value ?: return
        if (s.roundOver || s.matchOver || s.awaitingColorChoice || s.awaitingChallenge) return
        if (playerIndex != s.currentPlayerIndex || !s.awaitingDrawDecision) return

        commitState(
            s.copy(
                currentPlayerIndex = advanceIndex(playerIndex, s.direction, s.players.size),
                lastAction = "${s.players[playerIndex].displayName} kept the drawn card"
            )
        )
    }

    /** Player declares "UNO" — call any time their hand is at (or about to reach) 1 card. */
    fun callUno(playerIndex: Int) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.CallUno(playerIndex))
            return
        }
        val s = state.value ?: return
        val updated = s.players.toMutableList()
        updated[playerIndex] = updated[playerIndex].copy(calledUno = true)
        // Not a turn action: must not wipe another seat's pending draw decision (else a second draw opens).
        commitState(
            s.copy(players = updated, lastAction = "${updated[playerIndex].displayName} called UNO!"),
            awaitingDrawDecision = s.awaitingDrawDecision
        )
    }

    /** Any player may catch another who has 1 card and never called UNO — penalty: draw 2.
     *  Official rule: this is only enforceable before the next player in turn order begins their
     *  own turn, not indefinitely — see [UnoPlayerState.catchWindowClosesAfterPlayerIndex]'s own
     *  KDoc for how that window is tracked and closed. */
    fun catchUnoFailure(accuserIndex: Int, targetIndex: Int) {
        if (isNetworked && !isHost) {
            sendIntent(UnoIntentPayload.CatchUnoFailure(accuserIndex, targetIndex))
            return
        }
        val s = state.value ?: return
        if (s.roundOver || s.matchOver) return
        // A forged CatchUnoFailure intent from a guest carries an arbitrary target index; bound it so it
        // is dropped instead of throwing on the host.
        if (accuserIndex !in s.players.indices || targetIndex !in s.players.indices) return
        if (accuserIndex == targetIndex) return
        val target = s.players[targetIndex]
        if (target.hand.size != 1 || target.calledUno) return
        if (target.catchWindowClosesAfterPlayerIndex != s.currentPlayerIndex) return

        val updated = s.players.toMutableList()
        updated[targetIndex] = target.copy(hand = target.hand + drawFromPile(2), calledUno = false)
        commitState(
            s.copy(
                players = updated,
                // currentDiscardPile() -- drawFromPile(2) above may have reshuffled.
                // See ensureDrawPile()'s own comment.
                discardPile = currentDiscardPile(),
                drawPileSize = drawPile.size,
                lastAction = "${s.players[accuserIndex].displayName} caught ${target.displayName} — draw 2 penalty"
            ),
            awaitingDrawDecision = s.awaitingDrawDecision // a catch never advances the turn, so it keeps the drawer's pending decision
        )
    }

    // ---- Bot driver ----

    /** Call from the UI (e.g. a LaunchedEffect) when the current player is a bot. In networked
     *  play only the HOST's UI drives bot seats (the host is the single authority for "who runs
     *  the bot"; the lobby's computer fill adds them), and a guest never calls this. See
     *  docs/roadmap/WAVE-5-MULTIPLAYER-DESIGN.md section 11.
     *
     *  [chainDrawnPlay]: when the bot's draw turns up a playable card the turn stays with it (see below).
     *  True (the default) plays that card in the same call, so headless callers get a whole turn from one
     *  call. The UI passes false and drives the follow-up itself on the next tick, so the draw and the
     *  play are two separate states the table can animate -- rendered from one call, a bot's
     *  draw-then-play showed as a card popping onto the pile from a seat whose count never changed. */
    fun playBotTurn(chainDrawnPlay: Boolean = true) {
        if (isNetworked && !isHost) return // only the host drives computer seats
        val s = state.value ?: return
        if (s.matchOver) return

        if (s.awaitingChallenge) {
            // Bounded heuristic: bots always accept rather than challenge (no bluff-reading logic).
            val victimIndex = s.challengeVictimIndex ?: return
            if (s.players[victimIndex].isBot) resolveChallenge(accept = true)
            return
        }

        if (s.awaitingColorChoice) {
            val botIndex = s.currentPlayerIndex
            chooseColor(UnoBot.chooseColor(s.players[botIndex].hand))
            return
        }

        val botIndex = s.currentPlayerIndex
        val bot = s.players[botIndex]
        if (!bot.isBot) return

        val move = UnoBot.chooseMove(bot.hand, s, rules, difficulty)
        if (move != null) {
            playCard(botIndex, move)
            if (state.value?.players?.get(botIndex)?.hand?.size == 1) {
                callUno(botIndex)
            }
        } else {
            drawCard(botIndex)
            // Whenever the drawn card turns out to be playable, drawCard() deliberately leaves
            // currentPlayerIndex on this bot instead of advancing the turn (see its own KDoc —
            // this holds regardless of rules.forcePlayDrawnCard, which only changes whether a
            // HUMAN gets to explicitly decline via keepDrawnCard()). That's an unchanged Int, so
            // the UI's LaunchedEffect (keyed on currentPlayerIndex among other state fields)
            // won't recompose/re-fire to call us again — drive the bot's follow-up decision
            // ourselves so its turn actually completes. Bots always play the drawn card when it's
            // their only legal option (chooseMove has nothing else to pick from by construction),
            // never invoking keepDrawnCard() themselves.
            val after = state.value
            if (chainDrawnPlay && after != null && !after.roundOver && !after.matchOver && after.currentPlayerIndex == botIndex) {
                playBotTurn()
            }
        }
    }

    // ---- Networked play internals ----

    /** Every mutation funnels through here instead of a bare `state.value =` — the one
     *  place that also broadcasts the result when this device is the networked host.
     *  [awaitingDrawDecision] defaults to false so every turn-advancing caller gets it reset for free
     *  without needing to remember to do so on every individual `s.copy(...)` call site. The two
     *  exceptions: drawCard()'s own single-draw branch sets it, and the NON-turn commits that can land
     *  while another seat's draw decision is pending (callUno, catchUnoFailure, the host's
     *  onPlayerLeft) pass the current value through. A new commit that does not advance the turn must
     *  do the same, or it silently re-opens a second draw for the pending drawer. */
    private fun commitState(newState: UnoState, awaitingDrawDecision: Boolean = false) {
        val finalState = applyCatchWindowBookkeeping(newState.copy(awaitingDrawDecision = awaitingDrawDecision))
        state.value = finalState
        if (isNetworked && isHost) {
            stateVersion++
            broadcastState(finalState, toPlayerId = null)
        }
    }

    /** Stamps/clears [UnoPlayerState.catchWindowClosesAfterPlayerIndex] on every commit, purely
     *  as a function of the final state's own shape — deliberately not special-cased per calling
     *  branch (playCard/jumpIn/chooseColor/resolveChallenge all funnel through the one
     *  [commitState] this runs inside of), so a hand reaching one card via ANY path (a normal
     *  play, a jump-in, a 7-0 swap/rotate landing someone else at one card) gets the exact same
     *  correct treatment for free.
     *
     *  Deliberately skipped entirely while [UnoState.awaitingColorChoice] or
     *  [UnoState.awaitingChallenge] is true: a Wild/Wild Draw Four's own color pick (and, for a
     *  non-stacked Wild Draw Four, the challenge decision after it) can take one or two more
     *  commits before [UnoState.currentPlayerIndex] reflects who ACTUALLY plays next — stamping
     *  early would record the wrong seat as "the next player" and let the window close too soon,
     *  or never really open at all. The first commit that reaches a clean, fully-resolved state
     *  is what actually stamps the deadline, whichever card/rule chain produced it.
     *
     *  Once stamped, a player's own window is left untouched on every later commit (the `else`
     *  branch below) for as long as they stay at exactly one card without having called — this is
     *  what makes the window actually EXPIRE rather than perpetually re-opening: only the very
     *  first clean commit after they reach one card ever writes a value, so once
     *  [UnoState.currentPlayerIndex] moves on to someone else, [catchUnoFailure]'s own equality
     *  check on the still-stale stored value correctly starts failing. */
    private fun applyCatchWindowBookkeeping(newState: UnoState): UnoState {
        if (newState.awaitingColorChoice || newState.awaitingChallenge) return newState
        var changed = false
        val updatedPlayers = newState.players.map { p ->
            when {
                p.hand.size != 1 || p.calledUno -> {
                    if (p.catchWindowClosesAfterPlayerIndex == null) p
                    else { changed = true; p.copy(catchWindowClosesAfterPlayerIndex = null) }
                }
                p.catchWindowClosesAfterPlayerIndex == null -> {
                    changed = true
                    p.copy(catchWindowClosesAfterPlayerIndex = newState.currentPlayerIndex)
                }
                else -> p
            }
        }
        return if (changed) newState.copy(players = updatedPlayers) else newState
    }

    private fun broadcastState(s: UnoState, toPlayerId: String?) {
        if (toPlayerId != null) {
            // Not in the roster = a watcher: it gets the public view only, never a seat's hand.
            if (context.players.any { it.playerId == toPlayerId }) sendStateTo(toPlayerId, s)
            else sendSpectatorState(toPlayerId, s)
            return
        }
        // Broadcast to everyone except the host itself — the host's own `state.value` was
        // already set directly by commitState() above, and every recipient gets a copy
        // redacted specifically for them (see sendStateTo/redactHandsExcept): full hand
        // contents are never sent to a peer for a seat that isn't theirs. This is the fix
        // for the audited "every device receives every other player's real cards, not just
        // counts" finding — before this pass, one identical fully-visible UnoState was sent
        // to all peers, so a modified client could trivially read everyone's hand.
        val hostId = context.players[0].playerId
        context.players.forEach { recipient ->
            if (recipient.playerId != hostId) sendStateTo(recipient.playerId, s)
        }
        spectatorIds.toList().forEach { sendSpectatorState(it, s) }
    }

    /** The same authoritative StateSync stream the seats get, but built from [unoRedactForSpectator]. */
    private fun sendSpectatorState(spectatorId: String, s: UnoState) {
        val message: UnoNetMessage = UnoNetMessage.StateSync(stateVersion, unoRedactForSpectator(s))
        val payload = Json.encodeToString(message).toByteArray(Charsets.UTF_8)
        context.transport.send(fromPlayerId = context.players[0].playerId, toPlayerId = spectatorId, payload = payload)
    }

    private fun sendStateTo(recipientPlayerId: String, s: UnoState) {
        val redacted = redactHandsExcept(s, keepPlayerId = recipientPlayerId)
        val message: UnoNetMessage = UnoNetMessage.StateSync(stateVersion, redacted)
        val payload = Json.encodeToString(message).toByteArray(Charsets.UTF_8)
        context.transport.send(fromPlayerId = context.players[0].playerId, toPlayerId = recipientPlayerId, payload = payload)
    }

    /** Replaces every hand except [keepPlayerId]'s with same-length face-down placeholder
     *  cards, so a device that stores this StateSync as its own `state.value` (see
     *  applyRemoteState) never holds another seat's real cards — only its own hand and
     *  everyone else's hand SIZE (still real, via List.size — every place the UI renders an
     *  opponent's hand, e.g. OpponentHandFan, already only reads the count) are visible. The
     *  placeholder's own color/rank are never displayed for a redacted seat, so their exact
     *  values don't matter beyond being a valid, clearly-sentinel UnoCard (instanceId -1). */
    private fun redactHandsExcept(s: UnoState, keepPlayerId: String): UnoState = unoRedactHandsExcept(s, keepPlayerId)

    private fun sendIntent(intent: UnoIntentPayload) {
        if (isSpectator) return // a watcher has no seat to act for: every action entry point ends here and does nothing
        sendToHost(UnoNetMessage.Intent(intent))
    }

    private fun sendToHost(message: UnoNetMessage) {
        val payload = Json.encodeToString(message).toByteArray(Charsets.UTF_8)
        val hostId = context.players[0].playerId
        // A spectator has no roster entry; the transport stamps its real id on delivery regardless.
        val localId = if (isSpectator) UNO_SPECTATOR_SENDER
        else context.players.getOrNull(context.localPlayerIndex)?.playerId ?: return
        context.transport.send(fromPlayerId = localId, toPlayerId = hostId, payload = payload)
    }

    private fun applyRemoteState(version: Int, newState: UnoState) {
        // Nearby's reliable path doesn't guarantee in-order delivery across all mediums —
        // drop anything older than what's already applied rather than rewinding the board.
        if (version <= lastAppliedRemoteVersion) return
        lastAppliedRemoteVersion = version
        state.value = newState
    }

    private fun handleNetworkMessage(fromPlayerId: String, payload: ByteArray) {
        val message = try {
            com.gamesuite.core.NetJson.decodeFromString<UnoNetMessage>(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            return // malformed or foreign payload — ignore rather than crash the match
        }
        when (message) {
            // Only the host is authoritative: a StateSync from any other seat is a forgery (or version-pinning freeze).
            is UnoNetMessage.StateSync -> if (fromPlayerId == context.players[0].playerId) applyRemoteState(message.version, message.state)
            is UnoNetMessage.RequestState -> {
                if (isHost) {
                    // Anyone not seated is a watcher: remember it so every later commit reaches it too.
                    if (context.players.none { it.playerId == fromPlayerId } &&
                        (fromPlayerId in spectatorIds || spectatorIds.size < UNO_MAX_SPECTATORS)
                    ) spectatorIds.add(fromPlayerId)
                    state.value?.let { broadcastState(it, toPlayerId = fromPlayerId) }
                }
            }
            is UnoNetMessage.Intent -> {
                if (isHost) applyIntent(fromPlayerId, message.intent)
            }
        }
    }

    private fun applyIntent(fromPlayerId: String, intent: UnoIntentPayload) {
        val s = state.value ?: return
        // A watcher (or any id outside the roster) can never move, whatever seat the intent names.
        if (context.players.none { it.playerId == fromPlayerId }) return
        // Which seat this intent claims to act for. ChooseColor/ResolveChallenge carry no
        // client-declared index at all — both always act on whichever seat the host's own
        // state says is currently awaiting that exact input, so there's nothing for a sender
        // to lie about there; validate against that seat instead.
        val actingIndex = when (intent) {
            is UnoIntentPayload.PlayCard -> intent.playerIndex
            is UnoIntentPayload.JumpIn -> intent.playerIndex
            is UnoIntentPayload.DrawCard -> intent.playerIndex
            is UnoIntentPayload.CallUno -> intent.playerIndex
            is UnoIntentPayload.KeepDrawnCard -> intent.playerIndex
            is UnoIntentPayload.CatchUnoFailure -> intent.accuserIndex
            is UnoIntentPayload.ChooseColor -> s.currentPlayerIndex
            is UnoIntentPayload.ResolveChallenge -> s.currentPlayerIndex
        }
        if (context.players.getOrNull(actingIndex)?.playerId != fromPlayerId) {
            // MultiplayerTransport's contract guarantees fromPlayerId is the real sender,
            // never derived from anything the sender claims (see its own KDoc) — a mismatch
            // here means a client is trying to act for a seat that isn't theirs. Silently
            // drop rather than trust a client-declared index. This is the fix for the audited
            // "any connected player can play/draw/challenge on behalf of any other seat"
            // finding — before this pass, applyIntent dispatched purely on the sender-supplied
            // fields with no cross-check against who actually sent the message.
            return
        }
        when (intent) {
            is UnoIntentPayload.PlayCard -> findCardInHand(intent.playerIndex, intent.cardInstanceId)?.let { playCard(intent.playerIndex, it) }
            is UnoIntentPayload.ChooseColor -> chooseColor(intent.color)
            is UnoIntentPayload.ResolveChallenge -> resolveChallenge(intent.accept)
            is UnoIntentPayload.JumpIn -> findCardInHand(intent.playerIndex, intent.cardInstanceId)?.let { jumpIn(intent.playerIndex, it) }
            is UnoIntentPayload.DrawCard -> drawCard(intent.playerIndex)
            is UnoIntentPayload.CallUno -> callUno(intent.playerIndex)
            is UnoIntentPayload.CatchUnoFailure -> catchUnoFailure(intent.accuserIndex, intent.targetIndex)
            is UnoIntentPayload.KeepDrawnCard -> keepDrawnCard(intent.playerIndex)
        }
    }

    private fun findCardInHand(playerIndex: Int, cardInstanceId: Int): UnoCard? {
        val s = state.value ?: return null
        return s.players.getOrNull(playerIndex)?.hand?.firstOrNull { it.instanceId == cardInstanceId }
    }

    // ---- Internals ----

    /** Whether [card] would be accepted as a play against the current table (top card, current
     *  color, and any pending +2/+4 stack) -- the same check [playCard] enforces, exposed so the UI
     *  can light up playable cards instead of re-deriving the rules and drifting from them. */
    fun canPlay(card: UnoCard): Boolean {
        val s = state.value ?: return false
        return isLegalPlay(card, s)
    }

    private fun isLegalPlay(card: UnoCard, s: UnoState): Boolean {
        if (s.pendingDraw > 0) {
            val top = s.topCard
            return when {
                top.rank == UnoRank.DRAW_TWO -> card.rank == UnoRank.DRAW_TWO ||
                    (rules.stackDrawFourOnDrawTwo && card.rank == UnoRank.WILD_DRAW_FOUR)
                top.rank == UnoRank.WILD_DRAW_FOUR -> card.rank == UnoRank.WILD_DRAW_FOUR
                else -> false
            }
        }
        return card.isWild || card.color == s.currentColor || card.rank == s.topCard.rank
    }

    /** Cumulative score that ends the match (official UNO: 500); 0 means the first round decides it.
     *  See startNextRound(). The screen reads this for its "First to N" text and the scoreboard. */
    val targetScore: Int get() = rules.targetScore
    private val matchTargetScore: Int get() = rules.targetScore

    /**
     * Going out on a draw card still makes the next player draw before the round is scored (official
     * rule). A plain Draw Two has already been dealt by [playCard]; a Wild Draw Four, or a stacked draw,
     * is still pending here. There is no colour or Challenge step for it: a Challenge asks whether the
     * player held the previous colour, and a player who just went out holds nothing, so it always fails.
     */
    private fun settleFinalDrawPenalty(playerIndex: Int) {
        val s = state.value ?: return
        if (s.pendingDraw <= 0) return
        val victimIndex = advanceIndex(playerIndex, s.direction, s.players.size)
        val drawn = drawFromPile(s.pendingDraw)
        val players = s.players.toMutableList()
        players[victimIndex] = players[victimIndex].copy(hand = players[victimIndex].hand + drawn, calledUno = false)
        commitState(
            s.copy(
                players = players,
                discardPile = currentDiscardPile(),
                pendingDraw = 0,
                colorBeforeWildDrawFour = null,
                drawPileSize = drawPile.size,
                lastAction = "${players[victimIndex].displayName} draws ${drawn.size}"
            )
        )
    }

    private fun checkWinAfterPlay(playerIndex: Int, newHand: List<UnoCard>) {
        if (newHand.isNotEmpty()) return
        settleFinalDrawPenalty(playerIndex)
        val s = state.value ?: return
        val winner = s.players[playerIndex]

        // Official team-UNO scoring awards a team only the OPPOSING team's remaining card
        // values, never a value inflated by the winner's own partner's leftover hand — so in
        // team play this must exclude the whole winning team (teamId match), not just the one
        // player who happened to empty their hand first. Excluding by playerId alone (the old
        // behavior) folded the winner's own teammate's hand into a score credited right back to
        // that same team. Non-team games are unaffected: every player's teamId is forced to -1
        // outside team play (see dealNewRound()), so filtering by teamId there would incorrectly
        // exclude everyone — playerId is still the right (and only) filter when rules.teamPlay
        // is false.
        val roundPoints = s.players
            .filter { if (rules.teamPlay) it.teamId != winner.teamId else it.playerId != winner.playerId }
            .sumOf { it.hand.sumOf { c -> c.scoreValue } }

        val newCumulative = s.cumulativeScores.toMutableMap()
        if (rules.teamPlay) {
            // Simplification: every teammate's cumulative total is credited the full round score
            // (rather than splitting it), so either can be read as "the team's score".
            s.players.filter { it.teamId == winner.teamId }.forEach {
                newCumulative[it.playerId] = (newCumulative[it.playerId] ?: 0) + roundPoints
            }
        } else {
            newCumulative[winner.playerId] = (newCumulative[winner.playerId] ?: 0) + roundPoints
        }

        val matchWon = matchTargetScore <= 0 || newCumulative.values.any { it >= matchTargetScore }

        commitState(
            s.copy(
                roundOver = true,
                matchOver = matchWon,
                winnerPlayerId = if (!rules.teamPlay) winner.playerId else null,
                winningTeamId = if (rules.teamPlay) winner.teamId else null,
                cumulativeScores = newCumulative,
                lastAction = "${winner.displayName} wins round ${s.roundNumber} (+$roundPoints)"
            )
        )

        if (matchWon) {
            val scores = s.players.map { p ->
                PlayerScore(
                    playerId = p.playerId,
                    score = newCumulative[p.playerId] ?: 0,
                    isWinner = if (matchTargetScore <= 0) {
                        // One-round match: the round's winner (or the winning team) takes it.
                        if (rules.teamPlay) p.teamId == winner.teamId else p.playerId == winner.playerId
                    } else (newCumulative[p.playerId] ?: 0) >= matchTargetScore
                )
            }
            endMatch(GameResult(scores = scores))
        }
    }

    private fun advanceIndex(from: Int, direction: Int, count: Int): Int {
        return ((from + direction) % count + count) % count
    }

    private fun rotateHands(players: MutableList<UnoPlayerState>, direction: Int): MutableList<UnoPlayerState> {
        val hands = players.map { it.hand }
        val n = players.size
        val result = players.toMutableList()
        for (i in 0 until n) {
            val sourceIndex = ((i - direction) % n + n) % n
            result[i] = if (hands[sourceIndex] == players[i].hand) players[i]
                else withNewHand(players[i], hands[sourceIndex])
        }
        return result
    }

    /** A seat that receives a different hand in a 7-0 swap/rotate starts fresh for UNO purposes:
     *  a stale [UnoPlayerState.calledUno] must not shield the new hand from a catch, and a stale
     *  [UnoPlayerState.catchWindowClosesAfterPlayerIndex] (possibly already expired for the OLD hand)
     *  must not stop a new one-card hand from being catchable. The next commit's
     *  [applyCatchWindowBookkeeping] re-stamps a window if the new hand is a single card. */
    private fun withNewHand(p: UnoPlayerState, hand: List<UnoCard>): UnoPlayerState =
        p.copy(hand = hand, calledUno = false, catchWindowClosesAfterPlayerIndex = null)

    private fun drawFromPile(count: Int): List<UnoCard> {
        ensureDrawPile(count)
        val taken = drawPile.take(count)
        drawPile = drawPile.drop(count).toMutableList()
        return taken
    }

    private fun ensureDrawPile(need: Int) {
        if (drawPile.size >= need) return
        // Reshuffle discard pile (minus current top card) back into the draw pile.
        val s = state.value ?: return
        if (s.discardPile.size <= 1) return
        val top = s.discardPile.last()
        val reshuffled = s.discardPile.dropLast(1).toMutableList()
        reshuffled.shuffle()
        drawPile.addAll(reshuffled)
        // This intermediate mutation happens mid-function inside every caller of
        // drawFromPile() -- each of them captured its own `val s = state.value` BEFORE
        // calling drawFromPile(), then finishes with commitState(s.copy(...)) built from
        // that now-stale snapshot. Since Kotlin's copy() falls back to the RECEIVER's own
        // field for anything not explicitly named, a caller whose final .copy(...) doesn't
        // explicitly set `discardPile` silently inherits the pre-reshuffle discardPile --
        // overwriting the collapse this function just performed and leaving specific card
        // instances listed in both the (never-actually-shrinking) discard pile AND back in
        // a player's hand. Every caller MUST read currentDiscardPile() (below), not its own
        // locally-captured pre-draw `s.discardPile`, when building that final commit.
        state.value = s.copy(discardPile = listOf(top))
    }

    /** The discard pile as of the most recent commit/reshuffle -- read this, never a
     *  pre-draw local `s.discardPile`, when building a commitState(...) call that happens
     *  after any drawFromPile() in the same function. See ensureDrawPile()'s own comment. */
    private fun currentDiscardPile(): List<UnoCard> = state.value?.discardPile.orEmpty()

    private fun flipInitialCard(): UnoCard {
        // Redraw if the flipped card is a Wild Draw Four (official rule); otherwise keep it, even Wild.
        var card = drawFromPile(1).first()
        while (card.rank == UnoRank.WILD_DRAW_FOUR) {
            drawPile.add(card)
            drawPile.shuffle()
            card = drawFromPile(1).first()
        }
        return card
    }

    private fun applyOpeningEffect(card: UnoCard) {
        val s = state.value ?: return
        when (card.rank) {
            UnoRank.SKIP -> commitState(s.copy(currentPlayerIndex = advanceIndex(0, 1, s.players.size)))
            UnoRank.REVERSE -> commitState(s.copy(direction = -1))
            UnoRank.DRAW_TWO -> {
                val updated = s.players.toMutableList()
                updated[0] = updated[0].copy(hand = updated[0].hand + drawFromPile(2))
                commitState(
                    s.copy(
                        players = updated,
                        // currentDiscardPile() for consistency with every other drawFromPile()
                        // call site -- a reshuffle is practically unreachable here (the draw
                        // pile was just freshly dealt from in dealNewRound()), but there's no
                        // reason for this one site to be the odd one out. See ensureDrawPile().
                        discardPile = currentDiscardPile(),
                        currentPlayerIndex = advanceIndex(0, 1, s.players.size),
                        drawPileSize = drawPile.size
                    )
                )
            }
            else -> {}
        }
    }
}

private val unoSnapshotJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
private data class UnoSnapshotSeat(val playerId: String, val isBot: Boolean)

/** Everything needed to put a local UNO match back exactly as it was. */
@Serializable
private data class UnoSnapshot(
    val roster: List<UnoSnapshotSeat>,
    val state: UnoState,
    val drawPile: List<UnoCard>,
    val rules: UnoRules,
    val difficulty: String
)
