/* LibrePods contributors, GPL-3.0-or-later. */
package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.bluetooth.AACPManager.Companion.ConnectedDevice
import me.kavishdevar.librepods.bluetooth.normalizeSmartRoutingAddress

/** Correlates a newly arriving TiPi peer with a subsequent local Bluetooth link loss. */
internal class TiPiHandoffRecovery(private val now: () -> Long) {
    companion object {
        const val RECONNECT_DELAY_MS = 2_500L
        private const val HANDOFF_WINDOW_MS = 2_000L
        private const val RECOVERY_WINDOW_MS = 8_000L
        private const val ATTEMPT_COOLDOWN_MS = 15_000L
    }

    private data class Handoff(
        val session: Long,
        val accessory: String,
        val peer: String,
        val seenAt: Long,
        var classicLostAt: Long? = null,
        var remoteLossConfirmed: Boolean = false,
    )

    private var handoff: Handoff? = null
    private var lastAttempt: Pair<String, Long>? = null

    @Synchronized
    fun observe(
        session: Long,
        accessory: String,
        localMac: String,
        before: List<ConnectedDevice>,
        current: List<ConnectedDevice>,
    ) {
        val local = normalizeSmartRoutingAddress(localMac) ?: return cancel()
        val self = current.singleOrNull { it.mac.equals(local, ignoreCase = true) }
        val peer = current.filter {
            !it.mac.equals(local, ignoreCase = true) && it.isConnectingOrConnected
        }.singleOrNull() ?: return cancel()
        val peerMac = normalizeSmartRoutingAddress(peer.mac) ?: return cancel()
        val time = now()
        val pending = matching(session, accessory)
        if (pending?.peer == peerMac && time - pending.seenAt <= HANDOFF_WINDOW_MS) {
            if (self?.isDisconnected == true) pending.remoteLossConfirmed = true
            return
        }

        handoff = null
        if (self?.isConnected != true || !peer.isConnecting) return
        // Arm on the transition from a sole local connection, including when
        // the newly arriving host is first seen in this table.
        if (before.none { it.mac.equals(local, ignoreCase = true) && it.isConnected } ||
            before.any { !it.mac.equals(local, ignoreCase = true) && it.isConnectingOrConnected }
        ) return
        handoff = Handoff(session, accessory, peerMac, time)
    }

    @Synchronized
    fun onClassicLinkLost(session: Long, accessory: String): Boolean {
        val pending = matching(session, accessory) ?: return false
        val time = now()
        if (pending.classicLostAt != null || time - pending.seenAt > HANDOFF_WINDOW_MS) return false
        pending.classicLostAt = time
        return true
    }

    @Synchronized
    fun onProfileDisconnecting(session: Long, accessory: String) {
        val pending = matching(session, accessory) ?: return
        // Some stacks tear down A2DP through DISCONNECTING after the classic
        // link has already gone. A profile disconnect before ACL loss cancels.
        if (pending.classicLostAt == null) handoff = null
    }

    @Synchronized
    fun onProfileLost(session: Long, accessory: String, wasDisconnecting: Boolean = false) {
        val pending = matching(session, accessory) ?: return
        if (wasDisconnecting && pending.classicLostAt == null) {
            handoff = null
            return
        }
        if (now() - (pending.classicLostAt ?: pending.seenAt) <= HANDOFF_WINDOW_MS) {
            pending.remoteLossConfirmed = true
        }
    }

    @Synchronized
    fun claimReconnect(session: Long, accessory: String): Boolean {
        val pending = matching(session, accessory) ?: return false
        handoff = null
        val lostAt = pending.classicLostAt ?: return false
        val time = now()
        if (!pending.remoteLossConfirmed || time - lostAt > RECOVERY_WINDOW_MS) return false
        val previous = lastAttempt
        if (previous != null && previous.first.equals(accessory, ignoreCase = true) &&
            time - previous.second < ATTEMPT_COOLDOWN_MS
        ) return false
        lastAttempt = accessory to time
        return true
    }

    @Synchronized
    fun cancel() {
        handoff = null
    }

    private fun matching(session: Long, accessory: String): Handoff? =
        handoff?.takeIf { it.session == session && it.accessory.equals(accessory, ignoreCase = true) }
}
