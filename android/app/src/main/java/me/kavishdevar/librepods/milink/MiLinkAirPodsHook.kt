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
    private const val MX_BLUETOOTH_MANAGER = "com.xiaomi.mxbluetoothsdk.manager.MxBluetoothManager"
    private const val MX_BLUETOOTH_SERVICE = "com.xiaomi.mxbluetoothsdk.service.MxBluetoothService"

    private data class AirPodsState(
        val address: String,
        val connected: Boolean,
        val ancSupported: Boolean,
        val ancMode: Int,
        val batteries: List<Int>,
    ) {
        fun matches(requestedAddress: String?): Boolean =
            MiLinkBatteryPolicy.owns(true, connected, address, requestedAddress)
    }

    @Volatile private var state: AirPodsState? = null
    @Volatile private var context: Context? = null
    private var legacyPanel: MiLinkLegacyAncHook? = null
    private var sixFieldBattery = false

    fun install(module: XposedModule, param: PackageLoadedParam) {
        val loader = param.defaultClassLoader
        sixFieldBattery = runCatching {
            val view = Class.forName("com.miui.circulate.world.view.MLHeadsetBatteryView", false, loader)
            val boxedInt = Int::class.javaObjectType
            val bool = Boolean::class.javaPrimitiveType!!
            view.getDeclaredMethod("setHeadsetBattery", boxedInt, boxedInt, boxedInt, bool, bool, bool)
                .returnType == Void.TYPE
        }.getOrDefault(false)
        val hasNativeAirPodsAdapter = runCatching {
            Class.forName("com.miui.headset.runtime.model.AirPodsHeadsetStrategy", false, loader)
        }.isSuccess || runCatching {
            Class.forName(MX_BLUETOOTH_MANAGER, false, loader)
                .getDeclaredMethod("getInstanceForAirpods", Context::class.java)
        }.isSuccess
        // Never fall back to legacy classification on a recognized six-field host.
        val useNative = hasNativeAirPodsAdapter || sixFieldBattery
        module.log(Log.INFO, TAG, "MiLink schema: sixFieldBattery=$sixFieldBattery, hasNativeAirPodsAdapter=$hasNativeAirPodsAdapter")
        MiLinkHookResolver(loader) { module.log(Log.INFO, TAG, it) }.use { resolver ->
            hookBatteryRefresh(module, resolver, useNative)
            if (!useNative) {
                val update = resolver.anchored("com.miui.circulateplus.world.headset", "updateMode: ", "void", "int")
                legacyPanel = MiLinkLegacyAncHook.resolve(loader, update)
            }
        }
        hookPanelDiscovery(module, loader, useNative)
        legacyPanel?.install(
            module,
            initialize = { registerReceiver(module, it) },
            isTarget = ::matchesDetail,
            reportedMode = { state?.ancMode ?: -1 },
            sendCommand = ::sendAncCommand,
            setIcon = ::setModeIcon,
            log = { module.log(Log.DEBUG, TAG, it) },
        )
    }

    private fun hookPanelDiscovery(module: XposedModule, loader: ClassLoader, useNative: Boolean) {
        val factories = setOf("getInstance", "getInstanceForAirpods", "getInstanceForIsMiTWS")
        for (className in listOf(MX_BLUETOOTH_MANAGER, MX_BLUETOOTH_SERVICE)) {
            val owner = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: continue
            for (method in owner.declaredMethods.filter { it.name in factories && Modifier.isStatic(it.modifiers) }) {
                val contextIndex = method.parameterTypes.indexOfFirst { Context::class.java.isAssignableFrom(it) }
                if (contextIndex < 0) continue
                module.hook(method).intercept { chain ->
                    (chain.args.getOrNull(contextIndex) as? Context)?.let { registerReceiver(module, it) }
                    chain.proceed()
                }
            }
            if (useNative) continue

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

    private fun hookBatteryRefresh(module: XposedModule, resolver: MiLinkHookResolver, useNative: Boolean) {
        val battery = resolver.anchored(
            "com.miui.circulate.api.protocol.headset", "get bluetooth device battery:",
            "java.util.List", "com.miui.circulate.api.service.CirculateServiceInfo",
        ) ?: return
        val controller = battery.declaringClass
        val contextField = generateSequence(controller) { it.superclass }.firstNotNullOfOrNull { owner ->
            runCatching { owner.getDeclaredField("mContext") }.getOrNull()?.takeIf {
                !Modifier.isStatic(it.modifiers) && Context::class.java.isAssignableFrom(it.type)
            }
        }?.apply { isAccessible = true }
        if (contextField != null) for (constructor in controller.declaredConstructors) {
            module.hook(constructor).intercept { chain ->
                val result = chain.proceed()
                runCatching { contextField.get(chain.thisObject) as? Context }.getOrNull()?.let {
                    registerReceiver(module, it)
                }
                result
            }
        }

        val serviceInfo = battery.parameterTypes[0]
        val serviceId = runCatching { serviceInfo.getField("deviceId") }.getOrNull() ?: return
        val modelLookup = if (useNative) runCatching {
            val method = controller.getDeclaredMethod("getBluetoothDeviceInfo", serviceInfo).apply { isAccessible = true }
            method to method.returnType.getField("type").also { check(it.type == Int::class.javaPrimitiveType) }
        }.getOrNull() else null
        module.hook(battery).intercept { chain ->
            val snapshot = state
            val info = chain.args[0]
            val address = runCatching { serviceId.get(info) as? String }.getOrNull()
            if (!useNative) {
                return@intercept if (snapshot?.matches(address) == true) snapshot.batteries else chain.proceed()
            }
            val native = chain.proceed()
            if (native !is List<*> || snapshot?.matches(address) != true || modelLookup == null) return@intercept native
            val airPods = runCatching {
                val (lookup, type) = modelLookup
                val model = lookup.invoke(chain.thisObject, info) ?: return@runCatching false
                type.getInt(model) in 5..6
            }.getOrDefault(false)
            if (airPods) snapshot.batteries else native
        }

        val query = controller.declaredMethods.singleOrNull {
            !Modifier.isStatic(it.modifiers) && (!useNative || it.name == "clientGetHeadsetProperty") &&
                it.returnType == Int::class.javaPrimitiveType && it.parameterTypes.map { type -> type.name } == listOf(
                    "com.miui.circulate.api.service.CirculateDeviceInfo",
                    "com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo",
                )
        } ?: return
        val model = query.parameterTypes[1]
        val mac = runCatching { model.getField("mac") }.getOrNull() ?: return
        val power = runCatching { model.getField("power") }.getOrNull() ?: return
        if (mac.type != String::class.java || power.type != List::class.java) return
        val deviceId = runCatching { model.getField("deviceId") }.getOrNull()
        val mode = if (!useNative) runCatching { model.getField("mode") }.getOrNull() else null
        if (!useNative && mode?.type != Int::class.javaPrimitiveType) return
        module.hook(query).intercept { chain ->
            val nativeStatus = if (useNative) chain.proceed() else null
            if (useNative && nativeStatus != 100) return@intercept nativeStatus
            val snapshot = state
            val info = chain.args[1]
            val address = runCatching {
                (mac.get(info) as? String)?.takeIf { it.isNotBlank() } ?: deviceId?.get(info) as? String
            }.getOrNull()
            if (snapshot?.matches(address) == true) {
                val filled = runCatching {
                    power.set(info, snapshot.batteries)
                    if (snapshot.ancSupported && snapshot.ancMode in 1..4) {
                        mode?.setInt(info, MiLinkAncModeMapper.toDetailPresenterMode(snapshot.ancMode))
                    }
                }.isSuccess
                if (!useNative && filled) return@intercept 100
            }
            if (useNative) nativeStatus else chain.proceed()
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
                    val batteries = MiLinkBatteryPolicy.normalizeBatteries(
                        intent.getIntArrayExtra(contract.BATTERIES), sixFieldBattery,
                    ) ?: return
                    val snapshot = AirPodsState(
                        address = address,
                        connected = intent.getBooleanExtra(contract.CONNECTED, false),
                        ancSupported = intent.getBooleanExtra(contract.ANC_SUPPORTED, true),
                        ancMode = intent.getIntExtra(contract.ANC_MODE, -1),
                        batteries = batteries,
                    )
                    state = snapshot
                    legacyPanel?.onStateChanged(snapshot.ancMode, intent.getBooleanExtra(contract.ANC_REPORT, false))
                }
            }, IntentFilter(contract.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            context = appContext
            module.log(Log.INFO, TAG, "Registered MiLink state receiver (sixFieldBattery=$sixFieldBattery)")
            contract.send(appContext, contract.LIBREPODS_PACKAGE, Intent(contract.ACTION_REQUEST_STATE))
        } catch (e: Exception) {
            module.log(Log.WARN, TAG, "MiLink state receiver unavailable", e)
        }
    }

    private fun sendAncCommand(mode: Int): Boolean {
        val appContext = context ?: return false
        val snapshot = state?.takeIf { it.connected && it.ancSupported } ?: return false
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
        return state?.let { it.ancSupported && it.matches(address) } == true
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
