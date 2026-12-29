package com.kongeskog.still.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallsStateTest {
    @Test
    fun idleWithNoHandlesIsNotStale() {
        assertFalse(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = false,
                hasMultiParty = false,
                idlePeerAgeMs = null,
            ),
        )
    }

    @Test
    fun activePhasesAreNeverTreatedAsStale() {
        val activePhases = listOf(
            CallPhase.Incoming,
            CallPhase.Calling,
            CallPhase.Ringing,
            CallPhase.Connecting,
            CallPhase.WaitingApproval,
            CallPhase.Active,
        )
        for (phase in activePhases) {
            assertFalse(
                isStaleIdleCallState(
                    phase = phase,
                    hasPeer = true,
                    hasMultiParty = true,
                    idlePeerAgeMs = INCOMING_SETUP_GRACE_MS + 60_000L,
                ),
            )
        }
    }

    @Test
    fun incomingPeerWithinGraceWindowIsNotStale() {
        assertFalse(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = true,
                hasMultiParty = false,
                idlePeerAgeMs = 1_500L,
            ),
        )
        assertFalse(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = true,
                hasMultiParty = false,
                idlePeerAgeMs = INCOMING_SETUP_GRACE_MS - 1L,
            ),
        )
    }

    @Test
    fun leakedPeerPastGraceOrWithoutTimestampIsStale() {
        assertTrue(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = true,
                hasMultiParty = false,
                idlePeerAgeMs = null,
            ),
        )
        assertTrue(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = true,
                hasMultiParty = false,
                idlePeerAgeMs = INCOMING_SETUP_GRACE_MS,
            ),
        )
    }

    @Test
    fun leakedMultiPartyHandleWhileIdleIsImmediatelyStale() {
        assertTrue(
            isStaleIdleCallState(
                phase = CallPhase.Idle,
                hasPeer = false,
                hasMultiParty = true,
                idlePeerAgeMs = 0L,
            ),
        )
    }
}
