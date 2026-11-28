package me.kavishdevar.librepods.services

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.bluetooth.AACPManager
import me.kavishdevar.librepods.bluetooth.AirPodsHeartRateSample
import me.kavishdevar.librepods.bluetooth.HeartRateServiceResolution

internal data class HeartRateState(
    val enabled: Boolean = false,
    val bpm: Int? = null,
    val unavailable: Boolean = false,
    val needsLocalRoute: Boolean = false,
)

/** Main-thread state for a measurement on one AACP socket. */
internal class AirPodsHeartRateMonitor(
    private val aacp: AACPManager,
    private val scope: CoroutineScope,
    private val canMeasure: (BluetoothSocket) -> Boolean,
) {
    private val _state = MutableStateFlow(HeartRateState())
    val state = _state.asStateFlow()
    private val protocol get() = aacp.heartRateProtocol

    private class Measurement(val socket: BluetoothSocket) {
        var job: Job? = null
        var lastSampleAt: Long? = null
        var warmupSamples = 3
        var sampling = false
    }

    private var measurement: Measurement? = null

    fun start(socket: BluetoothSocket) {
        if (measurement?.socket === socket) return
        stop()
        if (!canMeasure(socket)) {
            _state.value = HeartRateState(needsLocalRoute = true)
            return
        }
        val current = Measurement(socket)
        measurement = current
        _state.value = HeartRateState(enabled = true)
        current.job = scope.launch(start = CoroutineStart.LAZY) { measure(current) }
        current.job?.start()
    }

    fun stop(socket: BluetoothSocket? = null) {
        val current = measurement
        if (socket != null && current?.socket !== socket) return
        measurement = null
        _state.value = HeartRateState()
        if (current != null) {
            current.job?.cancel()
            stopSampling(current)
        }
    }

    fun onSample(sample: AirPodsHeartRateSample) {
        val current = measurement ?: return
        if (!current.sampling || !canMeasure(current.socket)) return
        current.lastSampleAt = SystemClock.elapsedRealtime()
        if (current.warmupSamples > 0) {
            current.warmupSamples--
            return
        }
        _state.value = HeartRateState(enabled = true, bpm = sample.bpm)
    }

    private suspend fun measure(current: Measurement) {
        try {
            for (attempt in 0..2) {
                current.lastSampleAt = null
                current.warmupSamples = 3
                _state.value = HeartRateState(enabled = true)
                if (!startSampling(current)) break

                val startedAt = SystemClock.elapsedRealtime()
                while (canMeasure(current.socket)) {
                    delay(250L)
                    val lastSample = current.lastSampleAt
                    val timeout = if (lastSample == null) 10_000L else 6_000L
                    if (SystemClock.elapsedRealtime() - (lastSample ?: startedAt) >= timeout) break
                }
                stopSampling(current)
                if (!canMeasure(current.socket)) return
                if (current.lastSampleAt == null) protocol.advanceFallbackAfterFirstSampleTimeout()
                if (attempt < 2) delay(500L shl attempt)
            }
        } finally {
            if (measurement === current) {
                measurement = null
                stopSampling(current)
                _state.value = HeartRateState(unavailable = canMeasure(current.socket))
            }
        }
    }

    private suspend fun startSampling(current: Measurement): Boolean {
        val resolution = protocol.prepareSamplingSession()
        if (resolution.serviceId == null) return false
        if (resolution.serviceId == LEGACY_HEART_RATE_SERVICE) {
            for ((packet, wait) in LEGACY_DISCOVERY) {
                if (!send(current, packet)) return false
                delay(wait)
            }
            withTimeoutOrNull(1_500L) {
                while (protocol.refreshPreparedServiceResolution().source != HeartRateServiceResolution.Source.METADATA) {
                    delay(50L)
                }
            }
            if (protocol.currentServiceResolution().serviceId == LEGACY_HEART_RATE_SERVICE) {
                val enableLegacy = aacp.createControlCommandPacket(
                    AACPManager.Companion.ControlCommandIdentifiers.HRM_STATE.value, byteArrayOf(0x01)
                )
                if (!send(current, aacp.createDataPacket(enableLegacy))) return false
                delay(120L)
            }
        }

        val packets = protocol.createStartPackets()
        if (packets.isEmpty()) return false
        val delays = longArrayOf(165L, 45L, 105L)
        for ((index, packet) in packets.withIndex()) {
            if (!send(current, packet)) return false
            current.sampling = true
            if (index < delays.size) delay(delays[index])
        }
        return true
    }

    private fun send(current: Measurement, packet: ByteArray): Boolean =
        measurement === current && canMeasure(current.socket) && aacp.sendPacket(packet, current.socket)

    private fun stopSampling(current: Measurement) {
        if (!current.sampling) return
        current.sampling = false
        // Stop HRM on this session and leave the separately used motion stream alone.
        val packet = runCatching { protocol.createSamplingPacket(0) }.getOrNull() ?: return
        aacp.sendPacket(packet, current.socket)
    }

    private companion object {
        const val LEGACY_HEART_RATE_SERVICE = 19
        val LEGACY_DISCOVERY = listOf(
            byteArrayOf(0, 0, 0, 0, 1, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0) to 180L,
            byteArrayOf(4, 0, 0, 0, 1, 0, 0) to 220L,
            byteArrayOf(0, 0, 4, 0, 1, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0) to 180L,
            byteArrayOf(4, 0, 4, 0, 1, 0, 0) to 220L,
        )
    }
}
