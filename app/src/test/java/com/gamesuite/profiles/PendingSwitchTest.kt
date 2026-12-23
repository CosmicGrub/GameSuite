package com.gamesuite.profiles

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingSwitchTest {
    private fun stored(active: String, vararg ids: String = arrayOf("a", "b", "c")) =
        ProfilesState(ids.map { Profile(it, it) }, activeId = active)

    private val pending = PendingSwitch()
    private fun shown(st: ProfilesState) = pending.resolve(st).activeId

    @Test fun `a slower earlier switch does not pull the player back`() {
        pending.begin("b"); pending.begin("c")
        assertEquals("c", shown(stored("b")))
        pending.finished("b", ok = true)
        assertEquals("c", shown(stored("b")))
        assertEquals("c", shown(stored("c")))
        pending.finished("c", ok = true)
        assertEquals("the store leads again", "a", shown(stored("a")))
    }

    @Test fun `switching away and straight back stays on the first profile`() {
        pending.begin("b"); pending.begin("a")
        assertEquals("a", shown(stored("a"))) // the store has written neither switch yet
        assertEquals("a", shown(stored("b")))
        pending.finished("b", ok = true)
        pending.finished("a", ok = true)
        assertEquals("the last value can arrive after its write returned", "a", shown(stored("b")))
        assertEquals("a", shown(stored("a")))
        assertEquals("b", shown(stored("b")))
    }

    @Test fun `other changes still come through while a switch is pending`() {
        pending.begin("b"); pending.begin("c")
        val renamed = stored("b").let { st -> st.copy(profiles = st.profiles.map { if (it.id == "a") it.copy(name = "Ana") else it }) }
        assertEquals("Ana", pending.resolve(renamed).byId("a")!!.name)
    }

    @Test fun `a failed or impossible switch gives way to the store`() {
        pending.begin("c")
        pending.finished("c", ok = false)
        assertEquals("b", shown(stored("b")))
        pending.begin("c")
        assertEquals("a", shown(stored("a", "a", "b")))
    }
}
