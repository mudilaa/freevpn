package app.aura.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

class AuraVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    private val worker = Executors.newSingleThreadExecutor()
    private var commandServer: CommandServer? = null
    private var tunDescriptor: ParcelFileDescriptor? = null
    private var selectedProfileId: Long = -1
    private var setupCompleted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> worker.execute {
                stopTunnel()
                publishState(false, null)
            }
            ACTION_CONNECT -> {
                selectedProfileId = intent.getLongExtra(EXTRA_PROFILE_ID, -1)
                startForeground(NOTIFICATION_ID, notification())
                worker.execute { startTunnel() }
            }
            ACTION_PING -> {
                val profileId = intent.getLongExtra(EXTRA_PROFILE_ID, -1)
                val requestId = intent.getIntExtra(EXTRA_PING_REQUEST_ID, -1)
                if (!connected) startForeground(NOTIFICATION_ID, notification("Проверка сервера…"))
                worker.execute { checkPing(profileId, requestId) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        worker.execute { stopTunnel() }
        worker.shutdown()
        super.onDestroy()
    }

    override fun onRevoke() {
        worker.execute {
            stopTunnel()
            publishState(false, "VPN-разрешение отозвано")
        }
        super.onRevoke()
    }

    private fun startTunnel() {
        try {
            val profile = ProfileStore(this).get(selectedProfileId)
                ?: error("Выберите сервер перед подключением")
            if (!setupCompleted) {
                val options = SetupOptions().apply {
                    basePath = filesDir.absolutePath
                    workingPath = filesDir.absolutePath
                    tempPath = cacheDir.absolutePath
                    appVersion = BuildConfig.VERSION_CODE.toString()
                    appMarketingVersion = BuildConfig.VERSION_NAME
                    fixAndroidStack = true
                    logMaxLines = 300
                }
                Libbox.setup(options)
                setupCompleted = true
            }
            if (commandServer == null) {
                commandServer = CommandServer(this, this).also { it.start() }
            }
            val config = buildConfig(profile).toString()
            Libbox.checkConfig(config)
            commandServer!!.startOrReloadService(config, OverrideOptions())
            connected = true
            publishState(true, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN", e)
            stopTunnel()
            publishState(false, e.message ?: "Не удалось подключиться")
        }
    }

    private fun buildConfig(profile: ServerProfile): JSONObject {
        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126")))
            .put("mtu", 1500)
            .put("auto_route", true)
            .put("strict_route", true)
            .put("stack", "system")
        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "udp")
                    .put("tag", "remote-dns")
                    .put("server", "1.1.1.1")
                    .put("detour", "proxy")))
                .put("final", "remote-dns"))
            .put("inbounds", JSONArray().put(tun))
            .put("outbounds", JSONArray()
                .put(profile.outbound)
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
                .put(JSONObject().put("type", "block").put("tag", "block")))
            .put("route", JSONObject()
                .put("auto_detect_interface", true)
                .put("final", "proxy"))
    }

    private fun stopTunnel() {
        connected = false
        runCatching { commandServer?.closeService() }
        tunDescriptor?.close()
        tunDescriptor = null
        commandServer?.close()
        commandServer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun checkPing(profileId: Long, requestId: Int) {
        var latency = -1L
        var pingError = "Нет TCP-ответа"
        try {
            val profile = ProfileStore(this).get(profileId)
                ?: throw IllegalArgumentException("Профиль не найден")
            Socket().use { socket ->
                if (!protect(socket)) error("Не удалось исключить проверку из VPN-туннеля")
                val startedAt = SystemClock.elapsedRealtime()
                socket.connect(InetSocketAddress(profile.server, profile.port), PING_TIMEOUT_MS)
                latency = SystemClock.elapsedRealtime() - startedAt
                pingError = ""
            }
        } catch (e: SocketTimeoutException) {
            Log.i(TAG, "TCP ping timed out for profile $profileId")
        } catch (e: Exception) {
            Log.w(TAG, "TCP ping failed for profile $profileId", e)
            pingError = e.message ?: pingError
        }

        sendBroadcast(Intent(ACTION_PING_RESULT)
            .setPackage(packageName)
            .putExtra(EXTRA_PROFILE_ID, profileId)
            .putExtra(EXTRA_PING_REQUEST_ID, requestId)
            .putExtra(EXTRA_PING_MS, latency)
            .putExtra(EXTRA_PING_ERROR, pingError))

        if (connected) {
            startForeground(NOTIFICATION_ID, notification())
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun openTun(options: TunOptions): Int {
        val builder = Builder()
            .setSession("Aura VPN")
            .setMtu(options.mtu)
            .addAddress("172.19.0.1", 30)
            .addAddress("fdfe:dcba:9876::1", 126)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        if (options.dnsMode.value != Libbox.DNSModeDisabled) {
            val dns = options.dnsServerAddress
            while (dns.hasNext()) builder.addDnsServer(dns.next())
        }

        if (options.autoRoute) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                addRoutes(builder, options.inet4RouteAddress, "0.0.0.0")
                addRoutes(builder, options.inet6RouteAddress, "::")
                addExcludedRoutes(builder, options.inet4RouteExcludeAddress)
                addExcludedRoutes(builder, options.inet6RouteExcludeAddress)
            } else {
                addRoutes(builder, options.inet4RouteRange, "0.0.0.0")
                addRoutes(builder, options.inet6RouteRange, "::")
            }
        }

        val descriptor = builder.establish() ?: error("Android не разрешил создать VPN-туннель")
        tunDescriptor = descriptor
        return descriptor.fd
    }

    private fun addRoutes(builder: Builder, routes: io.nekohasekai.libbox.RoutePrefixIterator, fallback: String) {
        if (!routes.hasNext()) {
            builder.addRoute(fallback, 0)
            return
        }
        while (routes.hasNext()) {
            val route = routes.next()
            builder.addRoute(route.address(), route.prefix())
        }
    }

    private fun addExcludedRoutes(builder: Builder, routes: io.nekohasekai.libbox.RoutePrefixIterator) {
        while (routes.hasNext()) {
            val route = routes.next()
            builder.excludeRoute(
                android.net.IpPrefix(
                    java.net.InetAddress.getByName(route.address()),
                    route.prefix()
                )
            )
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) error("Не удалось защитить соединение от VPN-петли")
    }

    override fun usePlatformAutoDetectInterfaceControl() = true
    override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): ConnectionOwner =
        error("Per-application routing is not configured")
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        defaultInterface()?.let { listener.updateDefaultInterface(it.name, it.index, false, false) }
    }
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) = Unit
    override fun getInterfaces(): NetworkInterfaceIterator {
        val interfaces = try {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val activeNetwork = connectivity.activeNetwork
            val linkProperties = activeNetwork?.let(connectivity::getLinkProperties)
            val capabilities = activeNetwork?.let(connectivity::getNetworkCapabilities)
            JavaNetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") }
                .map { network ->
                    val isActive = network.name == linkProperties?.interfaceName
                    NetworkInterface().apply {
                        name = network.name
                        index = network.index
                        mtu = runCatching { network.mtu }.getOrDefault(1500)
                        type = if (!isActive) Libbox.InterfaceTypeOther else when {
                            capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> Libbox.InterfaceTypeWIFI
                            capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> Libbox.InterfaceTypeCellular
                            capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true -> Libbox.InterfaceTypeEthernet
                            else -> Libbox.InterfaceTypeOther
                        }
                        flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                        addresses = StringArray(network.interfaceAddresses.map {
                            "${it.address.hostAddress.substringBefore('%')}/${it.networkPrefixLength}"
                        }.iterator())
                        dnsServer = StringArray(
                            if (isActive) linkProperties?.dnsServers.orEmpty().mapNotNull { it.hostAddress }.iterator()
                            else emptyList<String>().iterator()
                        )
                        gateway = StringArray(
                            (if (isActive) linkProperties?.routes.orEmpty() else emptyList())
                                .filter { it.destination.prefixLength == 0 }
                                .mapNotNull { it.gateway?.hostAddress }
                                .iterator()
                        )
                        metered = isActive && capabilities?.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                        ) == false
                    }
                }
        } catch (_: Exception) {
            emptyList()
        }
        return InterfaceList(interfaces)
    }
    override fun underNetworkExtension() = false
    override fun underAppStore() = false
    override fun includeAllNetworks() = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() = Unit
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun sendNotification(notification: BoxNotification) = Unit
    override fun cancelNotification(identifier: String, typeID: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit
    override fun registerMyInterface(name: String?) = Unit
    override fun usePlatformShell() = false
    override fun checkPlatformShell() = Unit
    override fun openShellSession(user: PlatformUser?, command: String?, environ: StringIterator?, term: String?, rows: Int, cols: Int): ShellSession = error("Shell is not supported")
    override fun lookupUser(username: String?): PlatformUser = error("User lookup is not supported")
    override fun lookupSFTPServer() = ""
    override fun readSystemSSHHostKey() = ""
    override fun tailscaleHostname() = ""
    override fun usePlatformBridge() = false
    override fun createBridge(options: BridgeOptions?): BridgeSession = error("Bridge is not supported")

    override fun serviceStop() {
        connected = false
        tunDescriptor?.close()
        tunDescriptor = null
        publishState(false, null)
    }

    override fun serviceReload() {
        startTunnel()
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(isEnabled: Boolean) = Unit
    override fun triggerNativeCrash() = Unit
    override fun writeDebugMessage(message: String?) {
        Log.d(TAG, message.orEmpty())
    }
    override fun connectSSHAgent() = -1

    private fun notification(content: String = "VPN подключён"): Notification {
        val channelId = "aura-vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "VPN connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Aura VPN")
                .setContentText(content)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Aura VPN")
                .setContentText(content)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        }
    }

    private fun publishState(connected: Boolean, error: String?) {
        sendBroadcast(Intent(ACTION_STATE)
            .setPackage(packageName)
            .putExtra(EXTRA_CONNECTED, connected)
            .putExtra(EXTRA_ERROR, error))
    }

    private class InterfaceList(private val values: List<NetworkInterface>) : NetworkInterfaceIterator {
        private val iterator = values.iterator()
        override fun hasNext() = iterator.hasNext()
        override fun next() = iterator.next()
    }

    private class StringArray(private val iterator: Iterator<String>) : StringIterator {
        override fun len() = 0
        override fun hasNext() = iterator.hasNext()
        override fun next() = iterator.next()
    }

    private fun defaultInterface(): JavaNetworkInterface? = try {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val interfaceName = connectivity.activeNetwork?.let(connectivity::getLinkProperties)?.interfaceName
        JavaNetworkInterface.getNetworkInterfaces().toList()
            .firstOrNull { it.name == interfaceName && it.isUp }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "AuraVpnService"
        private const val CHANNEL_ID = "aura-vpn"
        private const val NOTIFICATION_ID = 24
        const val ACTION_CONNECT = "app.aura.vpn.CONNECT"
        const val ACTION_DISCONNECT = "app.aura.vpn.DISCONNECT"
        const val ACTION_STATE = "app.aura.vpn.STATE"
        const val ACTION_PING = "app.aura.vpn.PING"
        const val ACTION_PING_RESULT = "app.aura.vpn.PING_RESULT"
        const val EXTRA_PROFILE_ID = "profile-id"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_ERROR = "error"
        const val EXTRA_PING_REQUEST_ID = "ping-request-id"
        const val EXTRA_PING_MS = "ping-ms"
        const val EXTRA_PING_ERROR = "ping-error"
        private const val PING_TIMEOUT_MS = 5_000
        @Volatile
        var connected = false
            private set

        fun connect(context: Context, profileId: Long) {
            val intent = Intent(context, AuraVpnService::class.java)
                .setAction(ACTION_CONNECT)
                .putExtra(EXTRA_PROFILE_ID, profileId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun disconnect(context: Context) {
            context.startService(Intent(context, AuraVpnService::class.java).setAction(ACTION_DISCONNECT))
        }

        fun ping(context: Context, profileId: Long, requestId: Int) {
            val intent = Intent(context, AuraVpnService::class.java)
                .setAction(ACTION_PING)
                .putExtra(EXTRA_PROFILE_ID, profileId)
                .putExtra(EXTRA_PING_REQUEST_ID, requestId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}
