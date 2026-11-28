/*
 * LibrePods - AirPods liberated from Apple's ecosystem
 * Copyright (C) 2025 LibrePods contributors
 * Distributed under the GNU General Public License, version 3 or later.
 */

package me.kavishdevar.librepods.milink

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.StateListDrawable
import android.util.Log
import android.widget.ImageView
import androidx.annotation.RequiresApi
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Modifier

@RequiresApi(34)
internal object MiLinkAirPodsHook {
    private const val TAG = "LibrePodsMiLink"
    private const val FALLBACK_DEVICE_ID = "01010607"

    private data class AirPodsState(
        val address: String,
        val connected: Boolean,
        val ancMode: Int,
        val batteries: List<Int>,
    ) {
        fun matches(requestedAddress: String?): Boolean =
            MiLinkBatteryPolicy.owns(true, connected, address, requestedAddress)
    }

    @Volatile private var state: AirPodsState? = null
    @Volatile private var context: Context? = null
    private var legacyPanel: MiLinkLegacyAncHook? = null

    fun install(module: XposedModule, param: PackageLoadedParam) {
        val loader = param.defaultClassLoader
        MiLinkHookResolver(loader) { module.log(Log.INFO, TAG, it) }.use { resolver ->
            val update = resolver.anchored("com.miui.circulateplus.world.headset", "updateMode: ", "void", "int")
            legacyPanel = MiLinkLegacyAncHook.resolve(loader, update)
            hookBatteryRefresh(module, resolver)
        }
        hookPanelDiscovery(module, loader)
        legacyPanel?.install(
            module,
            initialize = { registerReceiver(module, it) },
            isTarget = ::matchesDetail,
            reportedMode = { state?.ancMode ?: MiLinkAncModeMapper.LIBREPODS_OFF },
            sendCommand = ::sendAncCommand,
            setIcon = ::setModeIcon,
            log = { module.log(Log.DEBUG, TAG, it) },
        )
    }

    private fun hookPanelDiscovery(module: XposedModule, loader: ClassLoader) {
        val packages = listOf(
            "com.xiaomi.mxbluetoothsdk.manager.MxBluetoothManager",
            "com.xiaomi.mxbluetoothsdk.service.MxBluetoothService",
        )
        for (className in packages) {
            val owner = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: continue
            owner.declaredMethods.firstOrNull {
                it.name == "getInstanceForIsMiTWS" && it.parameterTypes.contentEquals(arrayOf(Context::class.java))
            }?.let { method ->
                module.hook(method).intercept { chain ->
                    (chain.args.firstOrNull() as? Context)?.let { registerReceiver(module, it) }
                    chain.proceed()
                }
            }

            // The legacy panel categorizes the selected headset using these two values.
            val results = mapOf("checkIsMiTWS" to 1, "getDeviceId" to FALLBACK_DEVICE_ID)
            for ((name, result) in results) {
                val resultType = if (result is Int) Int::class.javaPrimitiveType else String::class.java
                val method = owner.declaredMethods.firstOrNull {
                    it.name == name && it.returnType == resultType &&
                        it.parameterTypes.contentEquals(arrayOf(BluetoothDevice::class.java))
                } ?: continue
                module.hook(method).intercept { chain ->
                    val address = runCatching { (chain.args.firstOrNull() as? BluetoothDevice)?.address }.getOrNull()
                    if (state?.matches(address) == true) result else chain.proceed()
                }
            }
        }
    }

    private fun hookBatteryRefresh(module: XposedModule, resolver: MiLinkHookResolver) {
        val battery = resolver.anchored(
            "com.miui.circulate.api.protocol.headset", "get bluetooth device battery:",
            "java.util.List", "com.miui.circulate.api.service.CirculateServiceInfo",
        ) ?: return
        val serviceId = runCatching { battery.parameterTypes[0].getField("deviceId") }.getOrNull() ?: return
        module.hook(battery).intercept { chain ->
            val snapshot = state
            val address = runCatching { serviceId.get(chain.args[0]) as? String }.getOrNull()
            if (snapshot?.matches(address) == true) snapshot.batteries else chain.proceed()
        }

        val query = battery.declaringClass.declaredMethods.singleOrNull {
            !Modifier.isStatic(it.modifiers) && it.returnType == Int::class.javaPrimitiveType &&
                it.parameterTypes.map { type -> type.name } == listOf(
                    "com.miui.circulate.api.service.CirculateDeviceInfo",
                    "com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo",
                )
        } ?: return
        val model = query.parameterTypes[1]
        val fields = runCatching {
            listOf(model.getField("mac"), model.getField("power"), model.getField("mode")).also {
                check(it.map { field -> field.type } == listOf(String::class.java, List::class.java, Int::class.javaPrimitiveType))
            }
        }.getOrNull() ?: return
        module.hook(query).intercept { chain ->
            val snapshot = state
            val info = chain.args[1]
            val address = runCatching { fields[0].get(info) as? String }.getOrNull()
            if (snapshot?.matches(address) != true) return@intercept chain.proceed()
            val filled = runCatching {
                fields[1].set(info, snapshot.batteries)
                fields[2].setInt(info, MiLinkAncModeMapper.toDetailPresenterMode(snapshot.ancMode))
            }.isSuccess
            if (filled) 100 else chain.proceed()
        }
    }

    @Synchronized
    private fun registerReceiver(module: XposedModule, sourceContext: Context) {
        if (context != null) return
        val appContext = sourceContext.applicationContext ?: sourceContext
        val contract = MiLinkAirPodsBridgeContract
        try {
            appContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (sentFromPackage != contract.LIBREPODS_PACKAGE || intent?.action != contract.ACTION_STATE_CHANGED) return
                    val address = intent.getStringExtra(contract.ADDRESS)?.takeIf { it.isNotBlank() } ?: return
                    val batteries = intent.getIntArrayExtra(contract.BATTERIES)?.takeIf { it.size == 3 } ?: return
                    val snapshot = AirPodsState(
                        address,
                        intent.getBooleanExtra(contract.CONNECTED, false),
                        intent.getIntExtra(contract.ANC_MODE, MiLinkAncModeMapper.LIBREPODS_OFF),
                        batteries.map { it.takeIf { level -> level in 0..100 } ?: -1 },
                    )
                    state = snapshot
                    legacyPanel?.onStateChanged(snapshot.ancMode, intent.getBooleanExtra(contract.ANC_REPORT, false))
                }
            }, IntentFilter(contract.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            context = appContext
            contract.send(appContext, contract.LIBREPODS_PACKAGE, Intent(contract.ACTION_REQUEST_STATE))
        } catch (e: Exception) {
            module.log(Log.WARN, TAG, "MiLink state receiver unavailable", e)
        }
    }

    private fun sendAncCommand(mode: Int): Boolean {
        val appContext = context ?: return false
        val snapshot = state?.takeIf { it.connected } ?: return false
        if (!MiLinkAncModeMapper.isSelectableLibrePodsMode(mode)) return false
        val contract = MiLinkAirPodsBridgeContract
        return runCatching {
            contract.send(appContext, contract.LIBREPODS_PACKAGE, Intent(contract.ACTION_SET_ANC).apply {
                putExtra(contract.ADDRESS, snapshot.address)
                putExtra(contract.ANC_MODE, mode)
            })
        }.isSuccess
    }

    private fun matchesDetail(detail: Any?): Boolean {
        val address = runCatching {
            val info = detail?.javaClass?.getMethod("getHeadsetInfo")?.invoke(detail) ?: return false
            info.javaClass.getField("deviceId").get(info) as? String
        }.getOrNull()
        return state?.matches(address) == true
    }

    private fun setModeIcon(icon: ImageView?, resourcesContext: Context?, drawable: Int) {
        if (icon == null || resourcesContext == null) return
        runCatching {
            val state = resourcesContext.getDrawable(drawable)?.constantState ?: return
            icon.setImageDrawable(StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected), state.newDrawable().mutate().apply {
                    setTint(Color.rgb(52, 130, 255))
                })
                addState(intArrayOf(), state.newDrawable().mutate().apply { setTint(Color.WHITE) })
            })
        }
    }
}
