package me.kavishdevar.librepods.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import android.widget.ImageView
import androidx.core.net.toUri
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import me.kavishdevar.librepods.milink.MiLinkAirPodsBridgeContract
import me.kavishdevar.librepods.milink.MiLinkAirPodsHook
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Method
import java.util.function.Consumer

private const val TAG = "LibrePodsHook"
private const val XIAOMI_AIRPODS_AACP_PSM = 0x1001
private const val BLUETOOTH_SOCKET_TYPE_L2CAP_BREDR = 3
private const val ANDROID_BLUETOOTH_UID = 1002
private const val XIAOMI_BLUETOOTH_PACKAGE = "com.xiaomi.bluetooth"
private const val L2C_FCR_HOOK_SO = "libl2c_fcr_hook.so"
private const val DEXKIT_SO = "libdexkit.so"

@SuppressLint("DiscouragedApi", "PrivateApi")
class KotlinModule: XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "module initialized at :: ${param.processName}")
        log(Log.INFO, TAG, "framework: $frameworkName($frameworkVersionCode) API $apiVersion")
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    override fun onPackageLoaded(param: PackageLoadedParam) {
        log(Log.INFO, TAG, "onPackageLoaded :: ${param.packageName}")

        if (param.packageName == "com.google.android.bluetooth" || param.packageName == "com.android.bluetooth") {
            log(Log.INFO, TAG, "Bluetooth app detected, hooking l2c_fcr_chk_chan_modes")
            try {
                if (param.isFirstPackage) {
                    if (!loadModuleNativeLibrary(L2C_FCR_HOOK_SO)) {
                        log(Log.ERROR, TAG, "Could not load $L2C_FCR_HOOK_SO from base or splits")
                        return
                    }

                    val remotePrefValue = getRemotePreferences("me.kavishdevar.librepods").getBoolean("vendor_id_hook", false)
                    log(Log.INFO, TAG, "sdp hook enabled (remote pref): $remotePrefValue")
                    NativeBridge.setSdpHook(remotePrefValue)
                    log(Log.INFO, TAG, "Native library loaded successfully")
                }
            } catch (e: Exception) {
                log(Log.ERROR, TAG, "Failed to load native library: ${e.message}")
            }

            hookBluetoothSocketManagerBinder(param)
        }

        if (param.packageName == XIAOMI_BLUETOOTH_PACKAGE) {
            hookXiaomiBluetoothExtension(param)
            hookXiaomiBluetoothProvider(param)
        }

        if (param.packageName == MiLinkAirPodsBridgeContract.MI_LINK_PACKAGE &&
            param.isFirstPackage && Build.VERSION.SDK_INT >= 34 && loadModuleNativeLibrary(DEXKIT_SO)) {
            runCatching { MiLinkAirPodsHook.install(this, param) }.onFailure {
                log(Log.WARN, TAG, "MiLink AirPods panel hook unavailable", it)
            }
        }

        if (param.packageName == "com.google.android.settings") {
            hookSettingsController(param, "com.google.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }

        if (param.packageName == "com.android.settings") {
            hookSettingsController(param, "com.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }
    }

    private fun hookBluetoothSocketManagerBinder(param: PackageLoadedParam) {
        try {
            val socketManagerClass = Class.forName(
                "com.android.bluetooth.btservice.BluetoothSocketManagerBinder",
                false,
                param.defaultClassLoader
            )
            val connectSocketMethods = socketManagerClass.declaredMethods.filter { method ->
                method.name == "connectSocket" &&
                        method.parameterTypes.any { BluetoothDevice::class.java.isAssignableFrom(it) } &&
                        method.parameterTypes.count { it == Integer.TYPE } >= 2
            }

            if (connectSocketMethods.isEmpty()) {
                log(Log.WARN, TAG, "BluetoothSocketManagerBinder#connectSocket target not found")
                return
            }

            connectSocketMethods.forEach { connectSocketMethod ->
                connectSocketMethod.isAccessible = true
                hook(connectSocketMethod).intercept { chain ->
                    val args = parseConnectSocketArgs(chain.args)
                    val callingUid = Binder.getCallingUid()
                    val callingPid = Binder.getCallingPid()

                    if (shouldSuppressXiaomiBinderAacpConnect(args.device, args.socketType, args.uuid, args.port, callingUid)) {
                        log(
                            Log.INFO,
                            TAG,
                            "Suppressed Xiaomi binder AACP connect uid/pid=$callingUid/$callingPid " +
                                    "type=${args.socketType} port=${args.port} flag=${args.flag} uuid=${args.uuid} " +
                                    "device=${describeBluetoothDevice(args.device)} method=${connectSocketMethod.parameterTypes.joinToString { it.simpleName }}"
                        )
                        suppressedReturnValue(connectSocketMethod.returnType)
                    } else {
                        chain.proceed()
                    }
                }
                log(Log.INFO, TAG, "Hooked BluetoothSocketManagerBinder#connectSocket ${connectSocketMethod.parameterTypes.joinToString { it.simpleName }}")
            }
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook BluetoothSocketManagerBinder#connectSocket: ${e.message}")
        }
    }

    private data class ConnectSocketArgs(
        val device: BluetoothDevice?,
        val socketType: Int?,
        val uuid: ParcelUuid?,
        val port: Int?,
        val flag: Int?
    )

    private fun suppressedReturnValue(returnType: Class<*>): Any? {
        if (!returnType.isPrimitive) return null
        return when (returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> 0.toChar()
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Void.TYPE -> null
            else -> null
        }
    }

    private fun parseConnectSocketArgs(args: List<Any?>): ConnectSocketArgs {
        val intArgs = args.mapNotNull { it as? Int }
        return ConnectSocketArgs(
            device = args.firstOrNull { it is BluetoothDevice } as? BluetoothDevice,
            socketType = intArgs.getOrNull(0),
            uuid = args.firstOrNull { it is ParcelUuid } as? ParcelUuid,
            port = intArgs.getOrNull(1),
            flag = intArgs.getOrNull(2)
        )
    }

    private fun loadModuleNativeLibrary(soName: String): Boolean {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: return false
        val candidates = buildList {
            add("${moduleApplicationInfo.sourceDir}!/lib/$abi/$soName")
            moduleApplicationInfo.splitSourceDirs?.forEach { split ->
                add("$split!/lib/$abi/$soName")
            }
        }

        for (path in candidates) {
            try {
                log(Log.INFO, TAG, "Trying to load native lib from $path")
                System.load(path)
                log(Log.INFO, TAG, "Loaded native lib from $path")
                return true
            } catch (e: Throwable) {
                val alreadyLoaded = e.message?.contains("already loaded", ignoreCase = true) == true
                if (alreadyLoaded) {
                    log(Log.INFO, TAG, "$soName already loaded")
                    return true
                }
                log(Log.WARN, TAG, "Failed to load from $path: ${e.message}")
            }
        }

        return false
    }

    private fun hookXiaomiBluetoothExtension(param: PackageLoadedParam) {
        log(Log.INFO, TAG, "Xiaomi Bluetooth Extension detected, installing DexKit AirPods L2CAP compatibility hooks")

        var sendConnectHooked = false
        var handlerConnectHooked = false
        var connectorCreateSocketHooked = false
        val frameworkSocketHooked = hookXiaomiBluetoothDeviceL2capCreation()

        if (loadModuleNativeLibrary(DEXKIT_SO)) {
            try {
                DexKitBridge.create(param.defaultClassLoader, true).use { bridge ->
                    findXiaomiAirCoreSendConnectMethod(bridge)?.let { methodData ->
                        sendConnectHooked = hookXiaomiMethodData(
                            param,
                            methodData,
                            "Xiaomi AirCore sendConnectMsg"
                        ) { chain ->
                            val device = chain.args.getOrNull(0) as? BluetoothDevice
                            if (shouldSuppressXiaomiAirPodsL2cap(device, XIAOMI_AIRPODS_AACP_PSM)) {
                                log(Log.INFO, TAG, "Suppressed Xiaomi AirCore sendConnectMsg for ${describeBluetoothDevice(device)}")
                                null
                            } else {
                                chain.proceed()
                            }
                        }
                    }

                    findXiaomiDevicesTransportConnectMethod(bridge)?.let { methodData ->
                        handlerConnectHooked = hookXiaomiMethodData(
                            param,
                            methodData,
                            "Xiaomi DevicesTransportHandler L2CAP connect"
                        ) { chain ->
                            val device = chain.args.getOrNull(0) as? BluetoothDevice
                            val psm = chain.args.getOrNull(1) as? Int
                            if (shouldSuppressXiaomiAirPodsL2cap(device, psm)) {
                                log(Log.INFO, TAG, "Suppressed Xiaomi DevicesTransportHandler L2CAP connect psm=$psm device=${describeBluetoothDevice(device)}")
                                null
                            } else {
                                chain.proceed()
                            }
                        }
                    }

                    findXiaomiConnectorCreateL2capSocketMethod(bridge)?.let { methodData ->
                        connectorCreateSocketHooked = hookXiaomiMethodData(
                            param,
                            methodData,
                            "Xiaomi Connector createL2capSocket"
                        ) { chain ->
                            val device = chain.args.getOrNull(0) as? BluetoothDevice
                            val psm = chain.args.getOrNull(1) as? Int
                            if (shouldSuppressXiaomiAirPodsL2cap(device, psm)) {
                                log(Log.INFO, TAG, "Suppressed Xiaomi Connector createL2capSocket psm=$psm device=${describeBluetoothDevice(device)}")
                                null
                            } else {
                                chain.proceed()
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                log(Log.WARN, TAG, "DexKit Xiaomi hook lookup failed: ${e.message}")
            }
        } else {
            log(Log.WARN, TAG, "DexKit native library unavailable; falling back to known Xiaomi class names")
        }

        if (!sendConnectHooked) {
            sendConnectHooked = hookXiaomiMethodByKnownNames(
                param,
                listOf("l1.b", "l1.C1554b"),
                "q",
                BluetoothDevice::class.java,
            ) { chain ->
                val device = chain.args.getOrNull(0) as? BluetoothDevice
                if (shouldSuppressXiaomiAirPodsL2cap(device, XIAOMI_AIRPODS_AACP_PSM)) {
                    log(Log.INFO, TAG, "Suppressed Xiaomi AirCore sendConnectMsg for ${describeBluetoothDevice(device)}")
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        if (!handlerConnectHooked) {
            handlerConnectHooked = hookXiaomiMethodByKnownNames(
                param,
                listOf("l1.e", "l1.HandlerC1557e"),
                "b",
                BluetoothDevice::class.java,
                Integer.TYPE,
            ) { chain ->
                val device = chain.args.getOrNull(0) as? BluetoothDevice
                val psm = chain.args.getOrNull(1) as? Int
                if (shouldSuppressXiaomiAirPodsL2cap(device, psm)) {
                    log(Log.INFO, TAG, "Suppressed Xiaomi DevicesTransportHandler L2CAP connect psm=$psm device=${describeBluetoothDevice(device)}")
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        if (!connectorCreateSocketHooked) {
            connectorCreateSocketHooked = hookXiaomiMethodByKnownNames(
                param,
                listOf("l1.i"),
                "g",
                BluetoothDevice::class.java,
                Integer.TYPE,
            ) { chain ->
                val device = chain.args.getOrNull(0) as? BluetoothDevice
                val psm = chain.args.getOrNull(1) as? Int
                if (shouldSuppressXiaomiAirPodsL2cap(device, psm)) {
                    log(Log.INFO, TAG, "Suppressed Xiaomi Connector createL2capSocket psm=$psm device=${describeBluetoothDevice(device)}")
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        log(
            Log.INFO,
            TAG,
            "Xiaomi compatibility hook result: sendConnect=$sendConnectHooked " +
                    "handlerConnect=$handlerConnectHooked connectorCreateSocket=$connectorCreateSocketHooked " +
                    "frameworkSocket=$frameworkSocketHooked"
        )
    }

    private fun hookXiaomiBluetoothDeviceL2capCreation(): Boolean {
        var hooked = false
        listOf("createL2capSocket", "createInsecureL2capSocket").forEach { methodName ->
            try {
                val method = BluetoothDevice::class.java.getDeclaredMethod(methodName, Integer.TYPE)
                method.isAccessible = true
                hook(method).intercept { chain ->
                    val device = chain.thisObject as? BluetoothDevice
                    val psm = chain.args.getOrNull(0) as? Int

                    if (shouldSuppressXiaomiAirPodsL2cap(device, psm)) {
                        log(
                            Log.INFO,
                            TAG,
                            "Suppressed Xiaomi BluetoothDevice#$methodName psm=$psm device=${describeBluetoothDevice(device)}"
                        )
                        null
                    } else {
                        chain.proceed()
                    }
                }
                log(Log.INFO, TAG, "Hooked Xiaomi BluetoothDevice#$methodName guard")
                hooked = true
            } catch (e: NoSuchMethodException) {
                log(Log.WARN, TAG, "BluetoothDevice#$methodName is not available")
            } catch (e: Throwable) {
                log(Log.WARN, TAG, "Failed to hook BluetoothDevice#$methodName: ${e.message}")
            }
        }
        return hooked
    }

    private fun findXiaomiAirCoreSendConnectMethod(bridge: DexKitBridge): MethodData? {
        val matches = listOf("sendConnectMsg", "sendConnectMsg ").flatMap { sendConnectString ->
            bridge.findMethod {
                matcher {
                    returnType("void")
                    paramTypes("android.bluetooth.BluetoothDevice")
                    usingStrings("AirCoreManager", sendConnectString)
                    usingNumbers(XIAOMI_AIRPODS_AACP_PSM)
                }
            }
        }.distinctBy { it.methodSign }

        return selectBestMethod(matches, "Xiaomi AirCore sendConnectMsg")
    }

    private fun findXiaomiDevicesTransportConnectMethod(bridge: DexKitBridge): MethodData? {
        val matches = listOf("handleConnectL2capMsg", "handleConnectL2capMsg ").flatMap { connectString ->
            bridge.findMethod {
                matcher {
                    returnType("void")
                    paramTypes("android.bluetooth.BluetoothDevice", "int")
                    usingStrings(
                        "DevicesTransportHandler",
                        connectString,
                        "Utils.addToWhitelist"
                    )
                }
            }
        }.distinctBy { it.methodSign }

        return selectBestMethod(matches, "Xiaomi DevicesTransportHandler L2CAP connect")
    }

    private fun findXiaomiConnectorCreateL2capSocketMethod(bridge: DexKitBridge): MethodData? {
        val matches = bridge.findMethod {
            matcher {
                returnType("android.bluetooth.BluetoothSocket")
                paramTypes("android.bluetooth.BluetoothDevice", "int")
                usingStrings("Connector", "createL2capSocket e:")
            }
        }

        return selectBestMethod(matches, "Xiaomi Connector createL2capSocket")
    }

    private fun selectBestMethod(matches: List<MethodData>, label: String): MethodData? {
        if (matches.isEmpty()) {
            log(Log.WARN, TAG, "DexKit target not found: $label")
            return null
        }

        val selected = matches.first()
        if (matches.size > 1) {
            log(
                Log.WARN,
                TAG,
                "DexKit target not unique for $label; using ${selected.methodSign}, all=${matches.joinToString { it.methodSign }}"
            )
        } else {
            log(Log.INFO, TAG, "DexKit resolved $label -> ${selected.methodSign}")
        }
        return selected
    }

    private fun hookXiaomiMethodData(
        param: PackageLoadedParam,
        methodData: MethodData,
        label: String,
        callback: (XposedInterface.Chain) -> Any?
    ): Boolean {
        return try {
            val method = methodData.getMethodInstance(param.defaultClassLoader)
            hookXiaomiMethod(method, label, callback)
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to materialize DexKit method for $label (${methodData.methodSign}): ${e.message}")
            false
        }
    }

    private fun hookXiaomiMethodByKnownNames(
        param: PackageLoadedParam,
        classNames: List<String>,
        methodName: String,
        vararg parameterTypes: Class<*>,
        callback: (XposedInterface.Chain) -> Any?
    ): Boolean {
        var hooked = false

        classNames.forEach { className ->
            val targetClass = try {
                Class.forName(className, false, param.defaultClassLoader)
            } catch (_: Throwable) {
                null
            } ?: return@forEach

            try {
                val method = targetClass.getDeclaredMethod(methodName, *parameterTypes)
                hooked = hookXiaomiMethod(method, "${targetClass.name}#$methodName", callback) || hooked
            } catch (_: NoSuchMethodException) {
                log(Log.WARN, TAG, "Xiaomi class ${targetClass.name} has no method $methodName with expected signature")
            } catch (e: Throwable) {
                log(Log.WARN, TAG, "Failed to hook Xiaomi method ${targetClass.name}#$methodName: ${e.message}")
            }
        }

        if (!hooked) {
            log(Log.WARN, TAG, "Xiaomi hook target not found: ${classNames.joinToString("/")}")
        }
        return hooked
    }

    private fun hookXiaomiMethod(
        method: Method,
        label: String,
        callback: (XposedInterface.Chain) -> Any?
    ): Boolean {
        return try {
            method.isAccessible = true
            hook(method).intercept { chain -> callback(chain) }
            log(Log.INFO, TAG, "Hooked $label -> ${method.declaringClass.name}#${method.name}")
            true
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook $label: ${e.message}")
            false
        }
    }

    private fun shouldSuppressXiaomiAirPodsL2cap(device: BluetoothDevice?, psm: Int?): Boolean {
        if (psm != XIAOMI_AIRPODS_AACP_PSM) return false
        if (!isVendorIdHookEnabled()) return false
        return looksLikeAirPods(device)
    }

    private fun shouldSuppressXiaomiBinderAacpConnect(
        device: BluetoothDevice?,
        socketType: Int?,
        uuid: ParcelUuid?,
        port: Int?,
        callingUid: Int
    ): Boolean {
        if (!isXiaomiDevice()) return false
        if (!isXiaomiBluetoothCaller(callingUid)) return false
        if (socketType != BLUETOOTH_SOCKET_TYPE_L2CAP_BREDR) return false
        if (port != XIAOMI_AIRPODS_AACP_PSM) return false
        if (!isNullOrZeroUuid(uuid)) return false
        if (!isVendorIdHookEnabled()) return false
        return looksLikeAirPods(device)
    }

    private fun isXiaomiBluetoothCaller(callingUid: Int): Boolean {
        val packages = getPackagesForUid(callingUid)
        if (packages != null) {
            return packages.any { it == XIAOMI_BLUETOOTH_PACKAGE || it.startsWith("$XIAOMI_BLUETOOTH_PACKAGE.") }
        }

        return callingUid == ANDROID_BLUETOOTH_UID
    }

    private fun getPackagesForUid(uid: Int): Array<String>? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentApplication = activityThreadClass
                .getDeclaredMethod("currentApplication")
                .invoke(null) as? Context
            currentApplication?.packageManager?.getPackagesForUid(uid)
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Could not resolve packages for uid=$uid: ${e.message}")
            null
        }
    }

    private fun isVendorIdHookEnabled(): Boolean {
        return try {
            getRemotePreferences("me.kavishdevar.librepods").getBoolean("vendor_id_hook", false)
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Could not read vendor_id_hook pref for Xiaomi compatibility hook: ${e.message}")
            false
        }
    }

    private fun looksLikeAirPods(device: BluetoothDevice?): Boolean {
        if (device == null) return false

        val address = try {
            device.address
        } catch (_: Throwable) {
            null
        }

        if (address != null) {
            if (address.equals(xiaomiBattery?.address, ignoreCase = true)) {
                return true
            }
        }

        val savedAddress = try {
            getRemotePreferences("me.kavishdevar.librepods").getString("mac_address", "")
        } catch (_: Throwable) {
            ""
        }

        if (!savedAddress.isNullOrBlank() && address.equals(savedAddress, ignoreCase = true)) {
            return true
        }

        val name = try {
            device.name
        } catch (_: Throwable) {
            null
        }

        val alias = try {
            device.alias
        } catch (_: Throwable) {
            null
        }

        return name?.contains("AirPods", ignoreCase = true) == true ||
                alias?.contains("AirPods", ignoreCase = true) == true
    }

    private fun isNullOrZeroUuid(uuid: ParcelUuid?): Boolean {
        val value = uuid?.uuid ?: return true
        return value.mostSignificantBits == 0L && value.leastSignificantBits == 0L
    }

    private fun isXiaomiDevice(): Boolean {
        return android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
                android.os.Build.BRAND.equals("Xiaomi", ignoreCase = true)
    }

    private fun describeBluetoothDevice(device: BluetoothDevice?): String {
        if (device == null) return "null"

        val address = try {
            device.address
        } catch (_: Throwable) {
            "unknown"
        }

        val name = try {
            device.name
        } catch (_: Throwable) {
            null
        }

        return "${name ?: "unknown"}@$address"
    }

    private fun hookSettingsController(param: PackageLoadedParam, className: String) {
        val controller = runCatching { Class.forName(className, false, param.defaultClassLoader) }
            .onFailure { log(Log.WARN, TAG, "Bluetooth icon controller unavailable: ${it.message}") }
            .getOrNull() ?: return
        val main = Handler(Looper.getMainLooper())
        val imageViewHooked = installSettingsIconHook(controller, "updateIcon", ImageView::class.java, String::class.java) { method ->
            hook(method).intercept { chain ->
                val view = chain.args[0] as? ImageView ?: return@intercept chain.proceed()
                val drawable = loadLibrePodsIcon(view.context, chain.args[1] as? String)
                    ?: return@intercept chain.proceed()
                if (!main.post {
                        view.setImageDrawable(drawable)
                        view.alpha = 1.0f
                    }) return@intercept chain.proceed()
                null
            }
        }
        val consumerHooked = installSettingsIconHook(controller, "loadIcon", Int::class.javaPrimitiveType!!,
            String::class.java, Consumer::class.java) { method ->
            val contextField = generateSequence(controller) { it.superclass }.firstNotNullOfOrNull { owner ->
                runCatching { owner.getDeclaredField("mContext") }.getOrNull()?.takeIf {
                    Context::class.java.isAssignableFrom(it.type)
                }
            }?.apply { isAccessible = true }
            hook(method).intercept { chain ->
                val context = runCatching { contextField?.get(chain.thisObject) as? Context }.getOrNull()
                    ?: return@intercept chain.proceed()
                @Suppress("UNCHECKED_CAST")
                val consumer = chain.args[2] as? Consumer<Drawable> ?: return@intercept chain.proceed()
                val drawable = loadLibrePodsIcon(context, chain.args[1] as? String)
                    ?: return@intercept chain.proceed()
                if (!main.post {
                        consumer.accept(drawable)
                        log(Log.DEBUG, TAG, "Delivered LibrePods Settings icon to loadIcon callback")
                    }) return@intercept chain.proceed()
                null
            }
        }
        if (!imageViewHooked && !consumerHooked) log(Log.WARN, TAG, "No supported Bluetooth icon handler in $className")
    }

    private fun installSettingsIconHook(
        owner: Class<*>, name: String, vararg params: Class<*>, install: (Method) -> Unit,
    ): Boolean = try {
        val method = owner.getDeclaredMethod(name, *params)
        if (method.returnType != Void.TYPE) false else {
            install(method)
            log(Log.INFO, TAG, "Hooked Settings Bluetooth icon handler $name(${params.joinToString { it.simpleName }})")
            true
        }
    } catch (_: NoSuchMethodException) {
        false
    } catch (e: Exception) {
        log(Log.WARN, TAG, "Settings icon hook $name unavailable: ${e.message}")
        false
    }

    private fun loadLibrePodsIcon(context: Context, iconUri: String?): Drawable? {
        val uri = iconUri?.toUri() ?: return null
        val packageName = MiLinkAirPodsBridgeContract.LIBREPODS_PACKAGE
        val path = uri.pathSegments
        if (uri.scheme != "android.resource" || uri.authority != packageName || uri.query != null ||
            uri.fragment != null || path.size != 2 || path[0] != "drawable" ||
            !path[1].matches(Regex("[a-z0-9_]+"))) return null
        return runCatching {
            val resourcesContext = context.createPackageContext(packageName, 0)
            val id = resourcesContext.resources.getIdentifier(path[1], "drawable", packageName)
            if (id == 0) null else resourcesContext.getDrawable(id)
        }.getOrNull()
    }

    // One immutable snapshot prevents mixing addresses and battery values across broadcasts.
    @Volatile
    private var xiaomiBattery: XiaomiExactBattery? = null
    private var xiaomiReceiverRegistered = false

    @Synchronized
    private fun registerXiaomiBluetoothStateReceiver(context: Context) {
        if (xiaomiReceiverRegistered) return
        val appContext = context.applicationContext ?: context
        val contract = MiLinkAirPodsBridgeContract
        val action = "${contract.LIBREPODS_PACKAGE}.AIRPODS_STATE_UPDATE"
        val authority = "com.android.bluetooth.ble.app.headsetdata.provider"
        val batteryUri = Uri.parse("content://$authority/airpodsstate")
        try {
            val receiver = object : BroadcastReceiver() {
                private var lastNotifiedAnc: Pair<String, String>? = null

                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != action) return
                    val authenticate = Build.VERSION.SDK_INT >= 34
                    if (authenticate && sentFromPackage != contract.LIBREPODS_PACKAGE) return
                    val mac = intent.getStringExtra("mac")?.takeIf { it.isNotBlank() } ?: return
                    val snapshot = XiaomiExactBattery(
                        address = mac,
                        connected = intent.getBooleanExtra("connected", false),
                        left = intent.getIntExtra("leftBattery", -1),
                        right = intent.getIntExtra("rightBattery", -1),
                        case = intent.getIntExtra("boxBattery", -1),
                        leftCharging = authenticate && intent.getBooleanExtra("isLeftCharging", false),
                        rightCharging = authenticate && intent.getBooleanExtra("isRightCharging", false),
                        caseCharging = authenticate && intent.getBooleanExtra("isBoxCharging", false),
                        leftWearing = authenticate && intent.getBooleanExtra("isLeftWearing", false),
                        rightWearing = authenticate && intent.getBooleanExtra("isRightWearing", false),
                        wearRaw = if (authenticate) XiaomiExactBattery.validRawWear(intent.getStringExtra("wearRaw")) else null,
                        reportedAnc = intent.getIntExtra("rawAnc", -1).takeIf {
                            authenticate && intent.getBooleanExtra("ancReported", false) && it in 1..4
                        },
                    )
                    if (authenticate && snapshot.connected && xiaomiBattery?.matches(mac) != true) {
                        log(Log.INFO, TAG, "Received authenticated live Xiaomi display state")
                    }
                    xiaomiBattery = snapshot
                    // Refresh authorized readers without changing OEM preferences.
                    notifyXiaomiState(appContext, batteryUri)
                    val key = mac.uppercase()
                    if (!snapshot.connected || lastNotifiedAnc?.first != key) lastNotifiedAnc = null
                    val anc = snapshot.airRepositoryAncValue()
                    if (snapshot.connected && anc != null && lastNotifiedAnc != (key to anc)) {
                        if (notifyXiaomiState(appContext, Uri.Builder().scheme("content").authority(authority)
                                .appendPath("airpodsRepository").appendQueryParameter("air_anc", anc)
                                .appendQueryParameter("address", mac).build())) {
                            lastNotifiedAnc = key to anc
                        }
                    }
                }
            }
            appContext.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_EXPORTED)
            xiaomiReceiverRegistered = true
            log(Log.INFO, TAG, "Registered Xiaomi display state receiver")
            if (Build.VERSION.SDK_INT >= 34) {
                contract.send(appContext, contract.LIBREPODS_PACKAGE, Intent(contract.ACTION_REQUEST_STATE))
            }
        } catch (e: Exception) {
            log(Log.WARN, TAG, "Xiaomi display state receiver setup: ${e.message}")
        }
    }

    private fun notifyXiaomiState(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.notifyChange(uri, null, false)
    }.onFailure { log(Log.WARN, TAG, "Xiaomi state observer notification failed: ${it.message}") }.isSuccess

    private fun hookXiaomiBluetoothProvider(param: PackageLoadedParam) {
        try {
            val providerClass = Class.forName(
                "com.android.bluetooth.ble.app.headset.miuibluetoothprovider.MiuiBluetoothContentProvider",
                false, param.defaultClassLoader
            )
            providerClass.declaredMethods.firstOrNull {
                it.name == "onCreate" && it.parameterTypes.isEmpty()
            }?.let { method ->
                hook(method).intercept { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? ContentProvider)?.context?.let {
                        registerXiaomiBluetoothStateReceiver(it)
                    }
                    result
                }
            }
            providerClass.declaredMethods.filter {
                it.name == "call" && it.returnType == Bundle::class.java &&
                    it.parameterTypes.size in 3..4
            }.forEach { method ->
                hook(method).intercept { chain ->
                    // Preserve native permission checks, device selection and every metadata field.
                    val original = chain.proceed()
                    if (original !is Bundle) return@intercept original
                    val offset = if (chain.args.size == 4) 1 else 0
                    val battery = xiaomiBattery ?: return@intercept original
                    val arg = chain.args[offset + 1] as? String
                    when (chain.args[offset]) {
                        "getAirpodsState" -> {
                            val returnedAddress = original.getString("device")
                            if (!battery.matches(arg ?: returnedAddress) ||
                                (!returnedAddress.isNullOrBlank() && !battery.matches(returnedAddress))) {
                                return@intercept original
                            }
                            Bundle(original).apply {
                                battery.fields().forEach { (key, value) ->
                                    if (containsKey(key)) putString(key, value)
                                }
                            }
                        }
                        "airpodsRepository" -> {
                            if (Build.VERSION.SDK_INT < 34 || arg != "get_state" || !original.containsKey("extra_value")) {
                                return@intercept original
                            }
                            val extras = chain.args.getOrNull(offset + 2) as? Bundle ?: return@intercept original
                            val device = original.getParcelable(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            if (!battery.matches(device?.address)) return@intercept original
                            // Wear reads also feed OEM control checks; only project ANC for display.
                            if (extras.getString("extra_key") != "air_anc" || original.getString("extra_key") != "air_anc") {
                                return@intercept original
                            }
                            val value = battery.airRepositoryAncValue() ?: return@intercept original
                            Bundle(original).apply { putString("extra_value", value) }
                        }
                        else -> original
                    }
                }
            }
            log(Log.INFO, TAG, "Installed Xiaomi provider read overlays (native authorization and metadata preserved)")
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook Xiaomi battery provider: ${e.message}")
        }

        try {
            val (method, knownOs4Schema) = resolveXiaomiBatteryGetter(param) ?: return
            val offlineFindDepth = ThreadLocal<Int>()
            if (knownOs4Schema) {
                // This getter is shared with offline-find. Leave that use entirely native.
                val offlineFind = method.declaringClass.getDeclaredMethod(
                    "getAirpodsStatus", Context::class.java, Bundle::class.java,
                )
                hook(offlineFind).intercept { chain ->
                    val depth = offlineFindDepth.get() ?: 0
                    offlineFindDepth.set(depth + 1)
                    try {
                        chain.proceed()
                    } finally {
                        if (depth == 0) offlineFindDepth.remove() else offlineFindDepth.set(depth)
                    }
                }
            }
            hook(method).intercept { chain ->
                if ((offlineFindDepth.get() ?: 0) != 0) return@intercept chain.proceed()
                val original = chain.proceed()
                val context = chain.args.getOrNull(1) as? Context
                context?.let { registerXiaomiBluetoothStateReceiver(it) }
                val mac = chain.args.firstOrNull() as? String ?: return@intercept original
                val battery = xiaomiBattery?.takeIf { it.matches(mac) } ?: return@intercept original
                if (original is Array<*>) {
                    @Suppress("UNCHECKED_CAST")
                    return@intercept battery.overlay(original as Array<String?>)
                }
                if (original != null || !knownOs4Schema || Build.VERSION.SDK_INT < 34 || context == null) {
                    return@intercept original
                }
                battery.synthesizeOs4State(readXiaomiProductTypeForMissingState(context, mac))
            }
            log(Log.INFO, TAG, "Installed Xiaomi battery getter ${method.declaringClass.name}#${method.name} (OS4=$knownOs4Schema)")
        } catch (e: Throwable) {
            log(Log.WARN, TAG, "Failed to hook Xiaomi battery array: ${e.message}")
        }
    }

    private fun resolveXiaomiBatteryGetter(param: PackageLoadedParam): Pair<Method, Boolean>? {
        val loader = param.defaultClassLoader
        fun find(owner: String, name: String): Method? = runCatching {
            Class.forName(owner, false, loader).getDeclaredMethod(name, String::class.java, Context::class.java)
                .takeIf { it.returnType == Array<String>::class.java }
        }.getOrNull()
        find("com.android.bluetooth.ble.app.offlinefind.OfflineFindProvider", "getAirPodsState")?.let {
            return it to true
        }
        for (owner in listOf("y0.j", "y0.C1714j")) find(owner, "h")?.let { return it to false }
        if (!loadModuleNativeLibrary(DEXKIT_SO)) return null
        return DexKitBridge.create(loader, true).use { bridge ->
            val matches = bridge.findMethod {
                matcher {
                    returnType("java.lang.String[]")
                    paramTypes("java.lang.String", "android.content.Context")
                    usingStrings("AirpodsModel", "getAirPodsState: state = ")
                }
            }
            log(Log.INFO, TAG, "Xiaomi battery getter anchor candidates=${matches.size}")
            matches.singleOrNull()?.getMethodInstance(loader)?.let { it to true }
        }
    }

    private fun readXiaomiProductTypeForMissingState(context: Context, mac: String): String? {
        if (context.packageName != XIAOMI_BLUETOOTH_PACKAGE) return null
        fun read(source: Context) = runCatching {
            source.getSharedPreferences("AirpodsModel", Context.MODE_PRIVATE)
        }.getOrNull()
        return runCatching {
            val normal = read(context)
            // A missing record is distinct from a present but malformed/unknown schema.
            if (!normal?.getString("$mac-state", null).isNullOrEmpty()) return null
            normal?.getString("$mac-type", null)?.takeIf { it.isNotBlank() }?.let { return it }
            val protected = read(context.createDeviceProtectedStorageContext()) ?: return null
            if (!protected.getString("$mac-state", null).isNullOrEmpty()) return null
            protected.getString("$mac-type", null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}


object NativeBridge {
    external fun setSdpHook(enabled: Boolean)
}
