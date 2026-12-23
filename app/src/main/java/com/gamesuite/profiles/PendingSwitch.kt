package com.gamesuite.profiles

/**
 * The profile switch the store has not caught up with yet. Switches show at once and are written one after another, so
 * during A -> B -> C the store still reports B after the player is already on C; following it would point the data scope
 * back at B until C is written. Main thread only.
 */
internal class PendingSwitch {
    private var target: String? = null
    private var writes = 0
    private var storedActive: String? = null

    /** A switch to [id] is shown now and about to be written. */
    fun begin(id: String) {
        target = id
        writes++
    }

    /** The write of the switch to [id] ended; a failed newest switch no longer holds back what the store says. */
    fun finished(id: String, ok: Boolean) {
        writes--
        if (writes == 0 && (target == storedActive || (!ok && target == id))) target = null
    }

    /** What to show for a [stored] list: the list itself, but on the profile of a switch that is still being written. */
    fun resolve(stored: ProfilesState): ProfilesState {
        storedActive = stored.activeId
        val id = target ?: return stored
        if (stored.byId(id) == null || (writes == 0 && stored.activeId == id)) {
            target = null
            return stored
        }
        return ProfilesLogic.switch(stored, id)
    }
}
