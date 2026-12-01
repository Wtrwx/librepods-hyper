package me.kavishdevar.librepods.bluetooth

import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class AACPManagerSmartRoutingTest {
    private val mac = "01:02:03:04:05:06"
    private fun incoming(fields: Map<String, Any?>): ByteArray = AACPManager().createDataPacket(
        SmartRoutingMessage.createPacket(mac, fields).also { it[0] = 0x11 })
    private fun state(fields: Map<String, Any?>) = parseSmartRoutingPlaybackState(SmartRoutingMessage.decode(incoming(fields)))

    private fun addressBytes(address: String) = address.split(":").map { it.toInt(16).toByte() }.toByteArray()

    private fun tipiTable(manager: AACPManager, vararg entries: Pair<String, Int>): ByteArray {
        val body = entries.flatMap { (address, status) ->
            (addressBytes(address) + byteArrayOf(status.toByte(), 0)).asList()
        }.toByteArray()
        return manager.createDataPacket(byteArrayOf(0x2e, 0, 1, 0, entries.size.toByte()) + body)
    }

    @Test fun fullIntegerCategoriesAreDecodedRatherThanTheirTypeTags() {
        for (category in listOf(0, 100, 301, 501, 12345)) {
            assertEquals(category, state(mapOf("otherDeviceAudioCategory" to category)).otherDeviceAudioCategory)
        }
        assertEquals(true, state(mapOf("otherDeviceAudioCategory" to 301, "hostStreamingState" to "NO")).hasRemotePlaybackIntent)
        assertEquals(false, state(mapOf("otherDeviceAudioCategory" to 100, "hostStreamingState" to "NO")).hasRemotePlaybackIntent)
        assertNull(state(mapOf("otherDeviceAudioCategory" to 12345)).hasRemotePlaybackIntent)
    }

    @Test fun idleAnnouncementsDoNotYieldAndExplicitStreamingWins() {
        assertEquals(false, state(mapOf("playingApp" to "NA", "hostStreamingState" to "NO", "otherDeviceAudioCategory" to 100)).hasRemotePlaybackIntent)
        assertEquals(false, state(mapOf("playingApp" to "com.example.music", "otherDeviceAudioCategory" to 0)).hasRemotePlaybackIntent)
        assertEquals(true, state(mapOf("hostStreamingState" to "YES", "otherDeviceAudioCategory" to 0)).hasRemotePlaybackIntent)
    }

    @Test fun dictionaryOrderAndUnrelatedYesStringsDoNotChangePlaybackState() {
        val fields = linkedMapOf<String, Any?>("btName" to "YES iPhone", "hostStreamingState" to "NO", "playingApp" to "NA")
        assertEquals(false, state(fields).hasRemotePlaybackIntent)
        assertEquals(state(fields), state(fields.entries.reversed().associate { it.toPair() }))
        assertEquals(true, state(mapOf("PlayingApp" to "com.example.music", "HostStreamingState" to "YES")).hasRemotePlaybackIntent)
    }

    @Test fun bothStreamingLengthsAndAllRelayBuildersAreValid() {
        val manager = AACPManager()
        val packets = listOf(
            manager.createMediaInformationPacket(mac, mac, true),
            manager.createMediaInformationPacket(mac, mac, false),
            manager.createMediaInformationNewDevicePacket(mac, mac),
            manager.createHijackRequestPacket(mac, 0xffffffffL),
            manager.createSmartRoutingShowUIPacket(mac),
            manager.createHijackReversedPacket(mac),
            manager.createAddTiPiDevicePacket(mac, mac))
        val decoded = packets.map { SmartRoutingMessage.decode(manager.createDataPacket(it.copyOf().also { it[0] = 0x11 })) }
        assertTrue(decoded.all { it.sender == mac && it.fields.isNotEmpty() })
        assertEquals("YES", decoded[0].string("hostStreamingState"))
        assertEquals("NO", decoded[1].string("hostStreamingState"))
        assertTrue(decoded[4].flag("SmartRoutingKeyShowNearbyUI"))
        assertFalse(decoded[4].flag("audioRoutingSetOwnershipToFalse"))
    }

    @Test fun negotiationsAndStringValuesDoNotTriggerLegacyRelinquish() {
        val events = mutableListOf<String>()
        val manager = AACPManager()
        manager.setPacketCallback(Proxy.newProxyInstance(
            AACPManager.PacketCallback::class.java.classLoader, arrayOf(AACPManager.PacketCallback::class.java)
        ) { _, method, args ->
            events += method.name
            if (method.name == "onHijackRequest") assertEquals(4294967295L, (args!![1] as SmartRoutingHijackRequest).requestId)
            null
        } as AACPManager.PacketCallback)
        manager.receivePacket(incoming(mapOf("audioRoutingHijackRequest" to true, "audioRoutingScore" to 301, "audioRoutingRequestID" to 4294967295L)))
        manager.receivePacket(incoming(mapOf("audioRoutingHijackAnswer" to 1, "audioRoutingRequestID" to 4294967295L)))
        manager.receivePacket(incoming(mapOf("btName" to "audioRoutingSetOwnershipToFalse ShowNearbyUI")))
        manager.receivePacket(incoming(mapOf("audioRoutingSetOwnershipToFalse" to false)))
        manager.receivePacket(incoming(mapOf("audioRoutingHijackRequest" to true, "hostStreamingState" to "YES")))
        manager.receivePacket(incoming(mapOf("audioRoutingHijackAnswer" to 99, "audioRoutingRequestID" to 1, "hostStreamingState" to "YES")))
        assertEquals(listOf("onHijackRequest", "onHijackResponse"), events)
    }

    @Test fun truncatedAndMismatchedEnvelopesNeverInvokeRoutingCallbacks() {
        val manager = AACPManager()
        var callbacks = 0
        manager.setPacketCallback(Proxy.newProxyInstance(
            AACPManager.PacketCallback::class.java.classLoader, arrayOf(AACPManager.PacketCallback::class.java)
        ) { _, _, _ -> callbacks++; null } as AACPManager.PacketCallback)
        val valid = incoming(mapOf("hostStreamingState" to "YES"))
        for (size in 6 until valid.size) manager.receivePacket(valid.copyOf(size))
        manager.receivePacket(valid + byteArrayOf(0))
        manager.receivePacket(valid.copyOf().also { it[14] = 2 })
        assertEquals(0, callbacks)
        manager.receivePacket(valid)
        assertEquals(1, callbacks)
    }

    @Test fun sourceTypeAnnouncementMatchesIPhoneDeviceInfo() {
        val manager = AACPManager()
        assertArrayEquals(
            byteArrayOf(0x04, 0, 0x04, 0, 0x24, 0, 2, 0, 1, 0, 1),
            manager.createDataPacket(manager.createPhoneSourceTypePacket())
        )
    }

    @Test fun connectionPriorityListPacketFormatMatchesAppleHardwareContract() {
        val manager = AACPManager()
        val selfMac = "02:11:22:33:44:55"
        val peerMac = "06:77:88:99:AA:BB"
        val p1 = manager.createConnectionPriorityListPacket(selfMac, peerMac)
        assertNotNull(p1)
        assertEquals(15, p1!!.size)
        // Opcode 0x14, 0x00, count 0x02
        assertEquals(0x14.toByte(), p1[0])
        assertEquals(0x00.toByte(), p1[1])
        assertEquals(0x02.toByte(), p1[2])
        val expectedSelfRev = byteArrayOf(0x55, 0x44, 0x33, 0x22, 0x11, 0x02)
        assertArrayEquals(expectedSelfRev, p1.copyOfRange(3, 9))
        val expectedPeerRev = byteArrayOf(0xBB.toByte(), 0xAA.toByte(), 0x99.toByte(), 0x88.toByte(), 0x77, 0x06)
        assertArrayEquals(expectedPeerRev, p1.copyOfRange(9, 15))

        assertNull(manager.createConnectionPriorityListPacket(selfMac, "FF:FF:FF:FF:FF:FF"))
        assertNull(manager.createConnectionPriorityListPacket(selfMac, selfMac.lowercase()))
    }

    @Test fun priorityUsesLivePeerBeforeItBecomesConnected() {
        val manager = AACPManager()
        val connecting = "06:77:88:99:AA:BB"
        val old = "0A:20:30:40:50:60"
        manager.receivePacket(tipiTable(manager, mac to 2, old to 0))
        assertNull(manager.connectionPriorityOrder(mac))

        manager.receivePacket(tipiTable(manager, mac to 2, old to 0, connecting to 1))
        assertEquals(connecting to mac, manager.connectionPriorityOrder(mac))

        val localMedia = byteArrayOf(0x0e, 0) + addressBytes(mac).reversedArray() + byteArrayOf(2)
        manager.receivePacket(manager.createDataPacket(localMedia))
        assertEquals(mac to connecting, manager.connectionPriorityOrder(mac))

        manager.receivePacket(tipiTable(manager, mac to 0, connecting to 1))
        assertNull(manager.connectionPriorityOrder(mac))
    }

    @Test fun priorityWaitsUntilLocalHostIsConnected() {
        val manager = AACPManager()
        val peer = "06:77:88:99:AA:BB"
        val joining = tipiTable(manager, peer to 2, mac to 1)
        val connected = tipiTable(manager, peer to 2, mac to 2)
        val localMedia = manager.createDataPacket(
            byteArrayOf(0x0e, 0) + addressBytes(mac).reversedArray() + byteArrayOf(2)
        )
        manager.receivePacket(joining)
        assertNull(manager.connectionPriorityOrder(mac))

        manager.receivePacket(connected)
        assertEquals(peer to mac, manager.connectionPriorityOrder(mac))
        manager.receivePacket(localMedia)
        assertEquals(mac to peer, manager.connectionPriorityOrder(mac))

        manager.receivePacket(joining)
        assertNull(manager.connectionPriorityOrder(mac))
    }

    @Test fun rejectedPriorityResponseClearsCachedOrder() {
        val manager = AACPManager()
        val peer = "06:77:88:99:AA:BB"
        val sent = mutableListOf<ByteArray>()
        val unknown = mutableListOf<ByteArray>()
        manager.setPacketCallback(Proxy.newProxyInstance(
            AACPManager.PacketCallback::class.java.classLoader, arrayOf(AACPManager.PacketCallback::class.java)
        ) { _, method, args ->
            if (method.name == "onUnknownPacketReceived") unknown += args!![0] as ByteArray
            null
        } as AACPManager.PacketCallback)
        fun update() = manager.updateConnectionPriorityList(mac) { sent += it; true }

        manager.receivePacket(tipiTable(manager, peer to 2, mac to 2))
        assertTrue(update())
        assertFalse(update())

        manager.receivePacket(manager.createDataPacket(byteArrayOf(0x40, 0, 0x14, 0, 0, 0, 0, 0)))
        assertFalse(update())
        manager.receivePacket(manager.createDataPacket(byteArrayOf(0x40, 0, 0x24, 0, 0x72, 0, 0x65, 0)))
        assertFalse(update())

        val rejection = manager.createDataPacket(byteArrayOf(0x40, 0, 0x14, 0, 0x72, 0, 0x65, 0))
        manager.receivePacket(rejection)
        assertArrayEquals(rejection, unknown.last())
        assertEquals(1, sent.size)
        assertTrue(update())
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
    }
}
