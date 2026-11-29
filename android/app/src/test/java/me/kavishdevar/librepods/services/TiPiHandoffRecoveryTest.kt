package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.ConnectedDevice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TiPiHandoffRecoveryTest {
    private val accessory = "12:34:56:78:9A:BC"
    private val local = "A2:01:02:03:04:05"
    private val incoming = "B2:01:02:03:04:05"
    private val session = 10L
    private var time = 1_000L
    private val recovery = TiPiHandoffRecovery { time }

    private fun device(mac: String, state: Int) = ConnectedDevice(mac, state.toByte(), 0, null)
    private val alone get() = listOf(device(local, 2), device(incoming, 0))
    private val handoff get() = listOf(device(local, 2), device(incoming, 1))

    private fun observeHandoff() = recovery.observe(session, accessory, local, alone, handoff)

    @Test
    fun reconnectsOnceAfterEarbudsReportOurLinkWasRemoved() {
        observeHandoff()
        time += 110
        recovery.observe(session, accessory, local, handoff, listOf(device(local, 0), device(incoming, 1)))
        time += 160
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        assertFalse(recovery.onClassicLinkLost(session, accessory))
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertTrue(recovery.claimReconnect(session, accessory))
        assertFalse(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun acceptsConfirmedRemoteProfileLossOnEitherSideOfTheAclEvent() {
        observeHandoff()
        recovery.onProfileLost(session, accessory)
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertTrue(recovery.claimReconnect(session, accessory))

        time += 20_000
        observeHandoff()
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += 180
        recovery.onProfileLost(session, accessory)
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertTrue(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun acceptsXiaomiProfileTeardownAfterAclWasLost() {
        observeHandoff()
        time += 808
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += 5
        recovery.onProfileDisconnecting(session, accessory)
        time += 2
        recovery.onProfileLost(session, accessory, wasDisconnecting = true)
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertTrue(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun disconnectingProfileBeforeAclLossCancelsRecovery() {
        observeHandoff()
        recovery.onProfileDisconnecting(session, accessory)
        assertFalse(recovery.onClassicLinkLost(session, accessory))
        recovery.onProfileLost(session, accessory, wasDisconnecting = true)
        assertFalse(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun ordinaryAclLossOrAnUnconfirmedDropDoesNotReconnect() {
        assertFalse(recovery.onClassicLinkLost(session, accessory))
        observeHandoff()
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertFalse(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun doesNotCompeteForSlotsWhenAnotherPeerIsAlreadyActive() {
        val other = device("C2:01:02:03:04:05", 2)
        recovery.observe(session, accessory, local, alone + other, handoff + other)
        recovery.onProfileLost(session, accessory)
        assertFalse(recovery.onClassicLinkLost(session, accessory))
    }

    @Test
    fun repeatedReportsOfAnOldIncomingPeerDoNotRefreshTheWindow() {
        observeHandoff()
        time += 1_500
        recovery.observe(session, accessory, local, handoff, handoff)
        time += 600
        recovery.onProfileLost(session, accessory)
        assertFalse(recovery.onClassicLinkLost(session, accessory))
    }

    @Test
    fun aCancelledOrSupersededHandoffCannotReconnect() {
        observeHandoff()
        recovery.onProfileLost(session, accessory)
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        assertFalse(recovery.claimReconnect(session + 1, accessory))
        assertFalse(recovery.claimReconnect(session, "22:34:56:78:9A:BC"))
        recovery.cancel()
        assertFalse(recovery.claimReconnect(session, accessory))
    }

    @Test
    fun lateProfileCallbackExpiresAndImmediateNewAttemptsAreRateLimited() {
        observeHandoff()
        recovery.onProfileLost(session, accessory)
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += 9_000
        assertFalse(recovery.claimReconnect(session, accessory))

        observeHandoff()
        recovery.onProfileLost(session, accessory)
        assertTrue(recovery.onClassicLinkLost(session, accessory))
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertTrue(recovery.claimReconnect(session, accessory))

        time += 200
        recovery.observe(session + 1, accessory, local, alone, handoff)
        recovery.onProfileLost(session + 1, accessory)
        assertTrue(recovery.onClassicLinkLost(session + 1, accessory))
        time += TiPiHandoffRecovery.RECONNECT_DELAY_MS
        assertFalse(recovery.claimReconnect(session + 1, accessory))
    }
}
