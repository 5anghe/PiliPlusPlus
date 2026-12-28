package com.example.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3NetworkObserverTest {
    private val timers = mutableListOf<String?>()
    private val state = Media3NetworkState("wifi1") { timers.add(it) }

    @Test
    fun initialValidatedDefaultIsOnlyABaseline() {
        state.available("wifi1", true)
        state.capabilities("wifi1", false)
        state.capabilities("wifi1", true)
        assertTrue(timers.isEmpty())
        assertFalse(state.confirm("wifi1"))
    }

    @Test
    fun offlineStartWaitsForValidation() {
        val offline = Media3NetworkState<String>(null) { timers.add(it) }
        offline.available("wifi1", false)
        assertTrue(timers.isEmpty())
        offline.capabilities("wifi1", true)
        assertEquals(listOf("wifi1"), timers)
        assertTrue(offline.confirm("wifi1"))
        assertFalse(offline.confirm("wifi1"))
    }

    @Test
    fun lossAllowsSameNetworkToReconnectButIgnoresLateCapabilities() {
        state.lost("wifi1")
        state.capabilities("wifi1", true)
        assertTrue(timers.isEmpty())
        state.available("wifi1", true)
        assertTrue(state.confirm("wifi1"))
    }

    @Test
    fun newNetworkIdentityStartsOneTimerDespiteRepeatedCallbacks() {
        state.available("wifi2", true)
        state.capabilities("wifi2", true)
        state.available("wifi2", true)
        state.lost("wifi1")
        state.capabilities("wifi1", true)
        assertEquals(listOf("wifi2"), timers)
        assertTrue(state.confirm("wifi2"))
        state.capabilities("wifi2", true)
        assertFalse(state.confirm("wifi2"))
    }

    @Test
    fun losingValidationOrNetworkCancelsDebounce() {
        state.available("cell", true)
        state.capabilities("cell", false)
        assertFalse(state.confirm("cell"))
        state.capabilities("cell", true)
        state.lost("cell")
        assertEquals(listOf("cell", null, "cell", null), timers)
        assertFalse(state.confirm("cell"))
    }

    @Test
    fun rapidReversalToBaselineCancelsHandover() {
        state.available("cell", true)
        state.available("wifi1", true)
        assertEquals(listOf("cell", null), timers)
        assertFalse(state.confirm("wifi1"))
    }

    @Test
    fun differentCandidateRestartsDebounceAndMustStillBeValidatedDefault() {
        state.available("cell", true)
        state.available("vpn", true)
        assertEquals(listOf("cell", "vpn"), timers)
        assertFalse(state.confirm("cell"))
        state.available("vpn", true)
        assertFalse(state.confirm(null))
        state.capabilities("vpn", true)
        assertTrue(state.confirm("vpn"))
    }
}
