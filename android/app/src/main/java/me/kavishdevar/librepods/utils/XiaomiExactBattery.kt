package me.kavishdevar.librepods.utils

/** Battery values are overlays, never replacements for Xiaomi's device metadata. */
internal data class XiaomiExactBattery(
    val address: String,
    val connected: Boolean,
    val left: Int,
    val right: Int,
    val case: Int,
    val leftCharging: Boolean = false,
    val rightCharging: Boolean = false,
    val caseCharging: Boolean = false,
    val leftWearing: Boolean = false,
    val rightWearing: Boolean = false,
    val wearRaw: String? = null,
    val reportedAnc: Int? = null,
) {
    fun matches(address: String?): Boolean = connected && !address.isNullOrBlank() &&
        this.address.equals(address, ignoreCase = true)

    fun fields(): Map<String, String> = buildMap {
        if (left in 0..100) put("leftBattery", left.toString())
        if (right in 0..100) put("rightBattery", right.toString())
        if (case in 0..100) put("boxBattery", case.toString())
    }

    fun overlay(original: Array<String?>): Array<String?> {
        // Both known getters have 10 fields. Preserve unknown versions rather than guessing offsets.
        if (original.size != 10) return original
        return original.copyOf().apply {
            if (left in 0..100) this[1] = left.toString()
            if (right in 0..100) this[3] = right.toString()
            if (case in 0..100) this[4] = case.toString()
        }
    }

    /** Display data only, and only for a device already identified by the OEM. */
    fun synthesizeOs4State(productType: String?): Array<String?>? {
        if (!connected || productType.isNullOrBlank() || fields().isEmpty()) return null
        fun displayLevel(level: Int) = level.takeIf { it in 0..100 }?.toString() ?: "-"
        return arrayOf(
            leftWearing.toString(), displayLevel(left),
            rightWearing.toString(), displayLevel(right), displayLevel(case),
            (left in 0..100 && leftCharging).toString(),
            (right in 0..100 && rightCharging).toString(),
            (case in 0..100 && caseCharging).toString(),
            productType, "true",
        )
    }

    fun validRawWear(): String? = validRawWear(wearRaw)

    fun formattedWear(): String? = validRawWear()?.let { raw ->
        when {
            raw == "0000" -> "02"
            raw.startsWith("00") || raw.endsWith("00") -> "01"
            else -> "00"
        }
    }

    // A display projection for the stock three-state UI, not a command or acknowledgement.
    fun airRepositoryAncValue(): String? = when (reportedAnc) {
        1 -> "01"
        2, 4 -> "02"
        3 -> "03"
        else -> null
    }

    companion object {
        fun validRawWear(raw: String?): String? = raw?.takeIf {
            it.length == 4 && it[0] == '0' && it[2] == '0' &&
                it[1] in '0'..'2' && it[3] in '0'..'2'
        }
    }
}
