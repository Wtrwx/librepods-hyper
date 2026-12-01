package me.kavishdevar.librepods.milink

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import androidx.annotation.RequiresApi

internal object MiLinkAirPodsBridgeContract {
    const val MI_LINK_PACKAGE = "com.milink.service"
    const val XIAOMI_BLUETOOTH_PACKAGE = "com.xiaomi.bluetooth"
    const val LIBREPODS_PACKAGE = "me.kavishdevar.librepods"
    const val ACTION_REQUEST_STATE = "$LIBREPODS_PACKAGE.milink.REQUEST_STATE"
    const val ACTION_STATE_CHANGED = "$LIBREPODS_PACKAGE.milink.STATE_CHANGED"
    const val ACTION_SET_ANC = "$LIBREPODS_PACKAGE.milink.SET_ANC"
    const val ADDRESS = "address"
    const val ANC_MODE = "anc_mode"
    const val ANC_REPORT = "anc_report"
    const val ANC_SUPPORTED = "anc_supported"
    const val CONNECTED = "connected"
    const val BATTERIES = "batteries"

    @RequiresApi(34)
    fun send(context: Context, toPackage: String, intent: Intent) {
        intent.setPackage(toPackage)
        context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
    }
}
