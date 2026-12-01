package me.kavishdevar.librepods.milink

internal object MiLinkBatteryPolicy {
    fun owns(live: Boolean, connected: Boolean, currentAddress: String, requestedAddress: String?): Boolean =
        live && connected && currentAddress.isNotBlank() && !requestedAddress.isNullOrBlank() &&
            currentAddress.equals(requestedAddress, ignoreCase = true)

    /** MiLink orders both levels and charging flags as case, left, right. */
    fun normalizeBatteries(raw: IntArray?, sixField: Boolean): List<Int>? {
        if (raw == null || (raw.size != 3 && raw.size != 6)) return null
        val levels = List(3) { i -> raw[i].takeIf { it in 0..100 } ?: -1 }
        if (!sixField) return levels
        return levels + List(3) { i ->
            if (raw.size == 6 && levels[i] >= 0 && raw[i + 3] == 1) 1 else 0
        }
    }
}
