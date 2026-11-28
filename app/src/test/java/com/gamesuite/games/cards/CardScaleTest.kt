package com.gamesuite.games.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CardScaleTest {
    private val eps = 1e-4f

    @Test fun narrowWindowsUseTheFloorCeiling() {
        assertEquals(1.15f, maxCardScaleMultiplier(320), eps)
        assertEquals(1.15f, maxCardScaleMultiplier(0), eps)
    }

    @Test fun ceilingScalesWithWidth() {
        assertEquals(1.25f, maxCardScaleMultiplier(500), eps)
        assertEquals(1.5f, maxCardScaleMultiplier(600), eps)
    }

    @Test fun ceilingIsCappedAt840dp() {
        assertEquals(1.75f, maxCardScaleMultiplier(840), eps)
        assertEquals(1.75f, maxCardScaleMultiplier(2000), eps)
    }

    @Test fun ceilingIsMonotonicAndAlwaysAboveTheFloor() {
        var prev = 0f
        for (w in 0..1200 step 20) {
            val m = maxCardScaleMultiplier(w)
            assertTrue(m >= prev)
            assertTrue(m > MIN_CARD_SCALE)
            prev = m
        }
    }

    @Test fun preferenceMapsToTheScaleBounds() {
        assertEquals(0f, cardSizePreferenceFor(MIN_CARD_SCALE, 600), eps)
        assertEquals(1f, cardSizePreferenceFor(maxCardScaleMultiplier(600), 600), eps)
    }

    @Test fun preferenceIsClampedOutsideTheRange() {
        assertEquals(0f, cardSizePreferenceFor(0.1f, 600), eps)
        assertEquals(1f, cardSizePreferenceFor(5f, 600), eps)
    }

    @Test fun preferenceIsTheInverseOfTheSliderCurve() {
        for (w in listOf(360, 411, 600, 840, 1000)) {
            for (pref in listOf(0f, 0.25f, 0.5f, 0.8f, 1f)) {
                val scale = MIN_CARD_SCALE + (maxCardScaleMultiplier(w) - MIN_CARD_SCALE) * pref
                assertEquals(pref, cardSizePreferenceFor(scale, w), eps)
            }
        }
    }
}
