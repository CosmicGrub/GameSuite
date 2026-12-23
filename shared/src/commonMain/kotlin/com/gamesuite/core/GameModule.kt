package com.gamesuite.core

import com.gamesuite.transport.MultiplayerTransport
import kotlinx.serialization.Serializable

/**
 * Contract every game in the suite implements to plug into the shell.
 * The shell (menu, lobby, multiplayer transport) never knows game-specific
 * rules — it only calls these lifecycle methods and reads this metadata.
 */
interface GameModule {
    /** Stable unique id, e.g. "tic-tac-toe". Used for save data, analytics, matchmaking. */
    val gameId: String

    /** Display name shown in the game library. */
    val displayName: String

    val category: GameCategory
    val minPlayers: Int
    val maxPlayers: Int

    /** Which play modes this game currently supports. */
    val supportedModes: List<PlayMode>

    /** Called once when the shell navigates to this game. Do setup here. */
    fun init(context: GameContext)

    /** Called when all players are ready and the match should begin. */
    fun startMatch()

    fun pause()
    fun resume()

    /** Called by the game itself when the match concludes, or by the shell to force-quit. */
    fun endMatch(result: GameResult)

    /**
     * The player left mid-match (back-confirm, corner menu). Ends the match with
     * `wasAborted = true` and no scores, which GameSessionManager.endActiveGame never records to
     * stats -- quitting is not a win or a loss. A default so every game gets one uniform abort
     * path instead of each engine growing its own `abortSession()`; override only if an engine's
     * [endMatch] needs different teardown for an abort.
     */
    fun abortMatch() = endMatch(GameResult(wasAborted = true))
}

/**
 * [UTILITY]: added for Party Toolkit (README Roadmap item 21) — a bundled set of
 * board-game-night utilities (dice, timers, scoreboards...) with no win condition
 * and no "match" in the [GameModule] sense at all. [OTHER] was the closest
 * pre-existing fit but doesn't communicate "utility tool, not a game" to a player
 * browsing the library — a real gap flagged in docs/NEW_GAMES_BRAINSTORM.md before
 * this was added. Not read anywhere in the shell today (the menu's own sections
 * are hand-built per docs/NEW_GAMES_BRAINSTORM.md, not derived from this field) —
 * purely descriptive metadata, same as every other value here.
 */
enum class GameCategory { BOARD, CARD, ARCADE, PUZZLE, WORD, UTILITY, OTHER }

enum class PlayMode {
    SINGLE_DEVICE_PASS_AND_PLAY,
    /**
     * Intentionally-abandoned design: true dual-screen play via a second,
     * independently-launched Activity (Android's `androidx.window.embedding`
     * / ActivityEmbedding). Zero real call sites — no [GameModule] declares
     * this in [GameModule.supportedModes] and nothing constructs a
     * [GameContext] with it. GameSuite's existing single-Activity
     * `FoldAwareLayout`/`FoldState` hinge split already covers the real
     * fold/dual-screen requirement (UNO/Word Tiles/Dominoes today); adopting
     * ActivityEmbedding on top would be a step backward to cross-Activity
     * state sync for no new capability. See
     * docs/DEVICE_SPECIFIC_PLAN.md §1 ("True dual-screen / activity-
     * embedding — Verdict: Do not build. Skip permanently for this
     * codebase, not just 'later.'") for the full reasoning. Left in the
     * enum rather than deleted so that verdict — and the name a future
     * reader would otherwise reach for — stays discoverable here.
     */
    DUAL_SCREEN,
    LOCAL_AD_HOC,
    ONLINE,
    SINGLE_PLAYER_VS_BOT
}

/**
 * Everything a game needs from the shell, handed to it at init time. A game
 * reads player info and sends/receives moves through the transport — it
 * never talks to networking, dual-screen, or navigation code directly.
 */
data class GameContext(
    val activeMode: PlayMode,
    val players: List<PlayerInfo>,
    /** Local player's index into players. -1 for a spectator. */
    val localPlayerIndex: Int,
    val transport: MultiplayerTransport
)

@Serializable
data class PlayerInfo(
    val playerId: String,
    val displayName: String,
    val isBot: Boolean = false,
    /** -1 = no team */
    val teamId: Int = -1
)

data class GameResult(
    val wasAborted: Boolean = false,
    val scores: List<PlayerScore> = emptyList(),
    /** True when the seats played TOGETHER (a co-op arcade mode): with nobody flagged a winner the team failed, it did not tie. */
    val sharedBoard: Boolean = false
)

data class PlayerScore(
    val playerId: String,
    val score: Int,
    val isWinner: Boolean
)

/** How the LOCAL device's own player fared in a finished match — null when that can't be
 *  attributed to a single outcome (a spectator, localPlayerIndex == -1, or an unscored
 *  result). Computed once by GameSessionManager (which already has both GameContext and
 *  GameResult at the moment a match ends) so a stats layer never needs game-specific rules
 *  or its own copy of "who am I in this match" logic. */
enum class LocalOutcome { WIN, LOSS, DRAW }

/** A finished match's result, already resolved to this device's own outcome — the shell's
 *  hand-off from [GameSessionManager] to a stats/history layer. Kept in `core` (not `stats`)
 *  so the stats package depends on core, never the other way around. */
data class MatchOutcome(
    val gameId: String,
    val gameDisplayName: String,
    val result: GameResult,
    val localOutcome: LocalOutcome?
)
