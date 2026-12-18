package vpn.qartz.client

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.NameNotFoundException
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.Proxy
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import java.net.NetworkInterface as JavaNetworkInterface
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface

class QartzVpnService :
    VpnService(),
    PlatformInterface,
    CommandServerHandler {

    companion object {
        private const val TAG = "QartzVpnService"
        const val ACTION_STOP = "vpn.qartz.client.STOP"
        const val ACTION_RELOAD = "vpn.qartz.client.RELOAD"
        private const val NOTIF_CHANNEL = "qartz-vpn"
        private const val NOTIF_ID = 1

        private const val PROBE_MIN_BYTES = 65536
        private const val PROBE_URL_PRIMARY = "https://speed.cloudflare.com/__down?bytes=65536"
        private const val PROBE_URL_FALLBACK = "https://dl.google.com/chrome/install/ChromeStandaloneSetup64.exe"

        fun logFile(context: android.content.Context): java.io.File =
            java.io.File(context.filesDir, "box.log")
    }

    private fun isWantConnected(): Boolean =
        getSharedPreferences("qartz_vpn_state", MODE_PRIVATE)
            .getBoolean("want_connected", false)

    private fun setWantConnected(v: Boolean) {
        getSharedPreferences("qartz_vpn_state", MODE_PRIVATE)
            .edit()
            .putBoolean("want_connected", v)
            .apply()
    }

    private fun isVpnPermissionFailure(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            val message = cause.message?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (
                message.contains("vpn permission") ||
                message.contains("not prepared") ||
                message.contains("revoked") ||
                message.contains("user did not grant")
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    private fun isNetworkStartFailure(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (
                cause is java.net.SocketException ||
                cause is java.net.SocketTimeoutException ||
                cause is UnknownHostException
            ) {
                return true
            }
            val message = cause.message?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (
                message.contains("no available network interface") ||
                message.contains("network is unreachable") ||
                message.contains("network unreachable") ||
                message.contains("network is down") ||
                message.contains("no route to host") ||
                message.contains("connection refused") ||
                message.contains("connection reset") ||
                message.contains("timed out") ||
                message.contains("timeout") ||
                message.contains("temporary failure in name resolution") ||
                message.contains("name or service not known") ||
                message.contains("no such host") ||
                message.contains("unable to resolve host")
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    // Force verbose logging into a file we can show in-app, whatever the pasted config says.
    private fun instrumentedConfig(raw: String): String = try {
        val obj = org.json.JSONObject(raw)
        val log = obj.optJSONObject("log") ?: org.json.JSONObject()
        // Инженерная сборка — trace (видно всё, включая соединения). Клиентская — warn: перечисление
        // соединений с адресами шлюзов идёт на info/debug/trace, на warn их в логе НЕТ. Так адреса
        // в клиентский лог не попадают вовсе; наружу лог уходит только зашифрованным (LogCrypto).
        log.put("level", if (BuildConfig.DEV_TOOLS) "trace" else "warn")
        log.put("timestamp", true)
        log.put("output", logFile(this).absolutePath)
        obj.put("log", log)
        obj.toString()
    } catch (e: Exception) {
        raw
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var boxService: BoxService? = null
    private var commandServer: CommandServer? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var monitorJob: Job? = null

    // «Пинок» монитору: экран включился / сменилась сеть — проверить туннель сразу, не дожидаясь
    // следующего тика (после сна на vless телефон иначе висит «подключённым» без трафика).
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var screenReceiver: android.content.BroadcastReceiver? = null

    private fun registerWakeKick() {
        if (screenReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: Intent?) {
                if (i?.action == Intent.ACTION_SCREEN_ON || i?.action == Intent.ACTION_USER_PRESENT) kick.trySend(Unit)
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, r, f, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiver = r
        }
    }

    private fun unregisterWakeKick() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
    }

    /** Самовосстановление после сна/смены сети. xray (vless) — отдельный процесс: Android может его
     *  убить (phantom process killer) или его HTTP/2-соединения к шлюзу протухают за время сна, а
     *  sing-box продолжает слать трафик в мёртвый vless. Лестница: перезапуск xray → пересборка
     *  sing-box (свежий проход urltest, выбор живого маршрута) → повтор раз в ~40с. */
    private fun heal(fails: Int) {
        val xrayOn = XrayConfigStore.exists(this)
        val periodicReload = fails == 4 || (fails > 4 && fails % 5 == 4)
        val serviceMissing = boxService == null

        if (xrayOn && (fails == 2 || periodicReload)) {
            sbLog("[qartz] heal: перезапускаю xray (fails=$fails)")
            runCatching { XrayProcess.start(this) }
                .onFailure { sbLog("[qartz] heal: xray restart failed: ${it.message}") }
        }
        if (fails == 2) {
            sbLog("[qartz] heal: туннель молчит — сбрасываю старые соединения")
            runCatching { GatewayStatus.closeConnections() }
                .onFailure { sbLog("[qartz] heal: closeConnections failed: ${it.message}") }
        }
        if (serviceMissing || periodicReload) {
            sbLog("[qartz] heal: перезапускаю sing-box (fails=$fails, serviceMissing=$serviceMissing)")
            runCatching { reloadService() }
                .onFailure { sbLog("[qartz] heal: reload failed: ${it.message}") }
        }
    }

    @Volatile
    private var running = false

    @Volatile
    private var underlyingNetwork: Network? = null

    @Volatile
    private var lastNetworkHandle: Long = -1L

    @Volatile
    private var lastSubRefreshOkAt = 0L

    @Volatile
    private var lastSubAttemptAt = 0L

    @Volatile
    private var subRefreshing = false

    // ---------------- lifecycle ----------------

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setWantConnected(false)
            stopVpn()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RELOAD) {
            if (running) {
                scope.launch {
                    runCatching {
                        if (ConfigAssembler.assemble(this@QartzVpnService) is ConfigAssembler.Result.Ok) {
                            if (XrayConfigStore.exists(this@QartzVpnService)) {
                                XrayProcess.start(this@QartzVpnService)
                                delay(300)
                            }
                            reloadService()
                        }
                    }.onFailure { sbLog("[qartz] reload failed: ${it.message}") }
                }
            }
            return if (isWantConnected()) START_STICKY else START_NOT_STICKY
        }
        if (intent == null && !isWantConnected()) {
            stopSelfCompat()
            return START_NOT_STICKY
        }
        setWantConnected(true)
        startForegroundCompat()
        if (running) return START_STICKY
        running = true
        VpnState.set(VpnState.Stage.Connecting, "")
        scope.launch {
            try {
                App.app.setupLibbox()
                val config = ConfigStore.load(this@QartzVpnService)
                if (config.isBlank()) {
                    fail("Конфиг пуст — вставьте sing-box конфиг и сохраните")
                    return@launch
                }
                // Hybrid engine: bring up xray (XHTTP) first so its local SOCKS is ready before
                // sing-box routes into it.
                val xrayOn = XrayConfigStore.exists(this@QartzVpnService)
                if (xrayOn) {
                    runCatching { XrayProcess.start(this@QartzVpnService) }
                        .onFailure { sbLog("[qartz] xray start failed: ${it.message ?: it.javaClass.simpleName}") }
                    delay(500)
                }
                runCatching { logFile(this@QartzVpnService).writeText("") }
                sbLog("[qartz] starting sing-box (xray=$xrayOn, alive=${XrayProcess.isAlive()})")
                try {
                    startService(instrumentedConfig(config))
                    sbLog("[qartz] sing-box service started")
                } catch (e: Exception) {
                    Log.e(TAG, "sing-box start failed", e)
                    if (isVpnPermissionFailure(e) || !isNetworkStartFailure(e)) {
                        sbLog("[qartz] start FAILED: ${e.message ?: e}")
                        fail(e.message ?: e.toString())
                        return@launch
                    }
                    sbLog("[qartz] сеть недоступна на старте — откладываю запуск sing-box: ${e.message ?: e.javaClass.simpleName}")
                }
                // Tunnel is up (or waiting for network); only report "Connected" once traffic actually flows through it.
                VpnState.set(VpnState.Stage.Connecting, if (boxService == null) "ожидание сети…" else "")
                startConnectivityMonitor()
                runCatching { GatewayStatus.start() }
                    .onFailure { sbLog("[qartz] GatewayStatus start failed: ${it.message}") }
                RouteSteer.log = { sbLog(it) }
                RouteSteer.start(this@QartzVpnService) // выбор маршрута по пингу и нагрузке шлюзов
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                sbLog("[qartz] start FAILED: ${e.message ?: e}")
                fail(e.message ?: e.toString())
            }
        }
        return START_STICKY
    }

    /** amnezia-box libbox service model: NewService(config, platform) → Start; a CommandServer with
     *  SetService exposes the status/command API. (Upstream's startOrReloadService + OverrideOptions
     *  do not exist here — per-app routing lives in the config.) */
    private fun startService(config: String) {
        val bs = Libbox.newService(config, this)
        val cs = Libbox.newCommandServer(this, 300)
        try {
            cs.start()
            bs.start()
            cs.setService(bs)
        } catch (e: Exception) {
            runCatching { bs.close() }
            runCatching { cs.close() }
            throw e
        }
        boxService = bs
        commandServer = cs
    }

    /** Rebuild the running service from the current ConfigStore (used after sub-over-tunnel swaps the
     *  active routes, and on a reload command). TUN stays owned by us across the swap. */
    private fun reloadService() {
        val cfg = instrumentedConfig(ConfigStore.load(this))
        runCatching { boxService?.close() }
        boxService = null
        val bs = Libbox.newService(cfg, this)
        try {
            bs.start()
            val cs = commandServer ?: Libbox.newCommandServer(this, 300).also {
                it.start()
                commandServer = it
            }
            cs.setService(bs)
            boxService = bs
        } catch (e: Exception) {
            runCatching { bs.close() }
            boxService = null
            sbLog("[qartz] service reload failed: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
        sbLog("[qartz] service reloaded onto current config")
        // новый sing-box — selector снова на первом члене: RouteSteer выбирает заново
        if (running) RouteSteer.start(this)
    }

    private fun fail(message: String) {
        VpnState.set(VpnState.Stage.Disconnected, message)
        stopVpn()
    }

    /** Append a line to the sing-box log file so it shows up in the in-app Logs view. */
    private fun sbLog(line: String) {
        runCatching { logFile(this).appendText(line + "\n") }
    }

    // Report "Connected" only when a real 64KB probe passes through the tunnel; keep TUN alive (kill switch) on loss.
    private fun startConnectivityMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var connected = false
            lastSubRefreshOkAt = 0L
            lastSubAttemptAt = 0L
            val subRefreshMs = 6L * 60 * 60 * 1000  // периодический ре-пулл /sub раз в ~6ч, пока подключён
            val subRetryMs = 60L * 1000              // ретрай при сбое /sub через 60с (не ждать 6ч)
            var resubSeen = 0L  // последняя обработанная эпоха push-подписки (resub_at из /hb)
            var fails = 0
            var hbTick = 0
            registerWakeKick()
            while (isActive && running) {
                // xray убит системой (часто после сна) — поднимаем сразу, не дожидаясь провала пробы
                if (XrayConfigStore.exists(this@QartzVpnService) && !XrayProcess.isAlive()) {
                    sbLog("[qartz] xray не запущен — поднимаю")
                    runCatching { XrayProcess.start(this@QartzVpnService) }
                        .onFailure { sbLog("[qartz] xray restart failed: ${it.message}") }
                    delay(500)
                }
                val probeOk = probeTunnel()
                RouteSteer.tunnelAlive = probeOk
                if (probeOk) {
                    fails = 0
                    if (!connected || VpnState.stage.value != VpnState.Stage.Connected) {
                        connected = true
                        VpnState.set(VpnState.Stage.Connected, "")
                    }
                    // Периодически перечитываем /sub ЧЕРЕЗ туннель: сразу при коннекте (с ретраем раз
                    // в 60с при ошибке) и далее раз в ~6ч.
                    val now = System.currentTimeMillis()
                    val needSub = (lastSubRefreshOkAt == 0L || now - lastSubRefreshOkAt >= subRefreshMs) &&
                        (now - lastSubAttemptAt >= subRetryMs)
                    if (needSub && !subRefreshing) {
                        lastSubAttemptAt = now
                        refreshSubOverTunnel()
                    }
                    if (hbTick % 4 == 0) {  // ~every 60s
                        val resubAt = sendHeartbeat()
                        // Push-подписка: оператор нажал «раздать всем» (эпоха выросла) ⇒ перечитать /sub.
                        // Первое ненулевое значение после запуска просто запоминаем (на свежем коннекте
                        // подписка уже перечитана). refreshSubOverTunnel переподключит только если изменилась.
                        if (resubAt > 0L) {
                            if (resubSeen == 0L) resubSeen = resubAt
                            else if (resubAt > resubSeen) {
                                resubSeen = resubAt
                                sbLog("[qartz] push resub_at=$resubAt — перечитываю /sub")
                                lastSubAttemptAt = System.currentTimeMillis()
                                refreshSubOverTunnel()
                            }
                        }
                    }
                    hbTick++
                } else {
                    fails++
                    // Kill switch: не выключаем VPN при потере сети — держим TUN и постоянно восстанавливаемся.
                    if (fails >= 2 || boxService == null) heal(fails)
                    val waitMsg = if (currentUnderlyingNetwork() == null) "ожидание сети…" else "нет ответа через туннель…"
                    if (connected) {
                        if (fails >= 2) {
                            connected = false
                            VpnState.set(VpnState.Stage.Connecting, waitMsg)
                        }
                    } else {
                        VpnState.set(VpnState.Stage.Connecting, waitMsg)
                    }
                }
                withTimeoutOrNull(if (connected) 15000L else 4000L) { kick.receive() }
            }
        }
    }

    // Report this client's online status to the control plane (derived from the saved sub URL).
    // Returns the server's re-pull epoch (resub_at) from the /hb response, or 0 if none/unavailable.
    private fun sendHeartbeat(): Long {
        val sub = ProfileStore.subUrl(this)
        if (sub.isBlank()) return 0L
        try {
            val u = URL(sub)
            val token = android.net.Uri.parse(sub).getQueryParameter("token") ?: return 0L
            val base = "${u.protocol}://${u.authority}"
            val conn = (URL("$base/hb").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val gateway = GatewayMap.name(this, GatewayStatus.selectedTag)
            val routesArr = org.json.JSONArray()
            for (r in GatewayStatus.routes) {
                val nm = GatewayMap.name(this, r.tag).ifBlank { r.tag }
                routesArr.put(org.json.JSONObject().put("name", nm).put("up", r.up))
            }
            val body = org.json.JSONObject()
                .put("token", token)
                .put("device_id", ProfileStore.deviceId(this))
                .put("device_name", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
                .put("version", BuildConfig.VERSION_NAME)
                .put("gateway", gateway)
                .put("platform", "android")
                .put("routes", routesArr)
                .toString()
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
            conn.disconnect()
            if (text.isNotBlank()) {
                return runCatching {
                    val o = org.json.JSONObject(text)
                    o.optJSONObject("load")?.let { l ->
                        RouteSteer.setLoad(l.keys().asSequence().associateWith { l.optInt(it) })
                    }
                    val subBase = o.optString("sub_base", "")
                    if (subBase.isNotBlank() && ProfileStore.migrateSubBase(this, subBase)) {
                        sbLog("[qartz] sub_base migrated -> $subBase")
                    }
                    o.optLong("resub_at", 0L)
                }.getOrDefault(0L)
            }
        } catch (e: Exception) {
            // best-effort
        }
        return 0L
    }

    // Pull the latest server list THROUGH the tunnel, once a route is confirmed up.
    private fun refreshSubOverTunnel() {
        val sub = ProfileStore.subUrl(this)
        if (sub.isBlank() || subRefreshing) return // manual-config user or refresh already in flight
        subRefreshing = true
        scope.launch {
            try {
                runCatching {
                    val conn = (URL(sub).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 30000 // панель собирает /sub опросом всех шлюзов — дать ей время
                        requestMethod = "GET"
                    }
                    val code = conn.responseCode
                    val text = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
                    conn.disconnect()
                    if (code !in 200..299) {
                        sbLog("[qartz] sub refresh failed: HTTP $code")
                    } else if (!ProfileStore.hasValidServer(text)) {
                        sbLog("[qartz] sub refresh ignored: empty/non-server body (${text.length} bytes)")
                    } else {
                        lastSubRefreshOkAt = System.currentTimeMillis()
                        val before = ProfileStore.loadLinks(this@QartzVpnService)
                        if (ProfileStore.normalizeLinks(text) != ProfileStore.normalizeLinks(before)) {
                            ProfileStore.saveLinks(this@QartzVpnService, text)
                            sbLog("[qartz] sub refreshed over tunnel (${text.length} bytes) — applying updated routes")
                            runCatching {
                                if (ConfigAssembler.assemble(this@QartzVpnService) is ConfigAssembler.Result.Ok) {
                                    if (XrayConfigStore.exists(this@QartzVpnService)) {
                                        XrayProcess.start(this@QartzVpnService)
                                        delay(300)
                                    }
                                    reloadService()
                                } else {
                                    sbLog("[qartz] updated config assemble failed; keeping current routes")
                                }
                            }.onFailure { sbLog("[qartz] sub reload error: ${it.message}") }
                        } else {
                            sbLog("[qartz] sub refreshed over tunnel — unchanged, staying put")
                        }
                    }
                }.onFailure {
                    sbLog("[qartz] sub refresh over tunnel error: ${it.message ?: it}")
                }
                // Also self-update the shared activation / test profile (bootstrap routes) over the tunnel.
                runCatching {
                    val u = URL(sub)
                    val base = "${u.protocol}://${u.authority}"
                    val ac = (URL("$base/activation").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                        requestMethod = "GET"
                    }
                    val acode = ac.responseCode
                    val atext = if (acode in 200..299) ac.inputStream.bufferedReader().use { it.readText() } else ""
                    ac.disconnect()
                    if (acode in 200..299 && ProfileStore.hasValidServer(atext)) {
                        ProfileStore.saveActivationLinks(this@QartzVpnService, atext)
                        sbLog("[qartz] activation profile refreshed over tunnel (${atext.length} bytes)")
                    }
                }
            } finally {
                subRefreshing = false
            }
        }
    }

    private fun probePayload(url: String, useRange: Boolean): Pair<Boolean, String> {
        var total = 0
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 6000
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                if (useRange) setRequestProperty("Range", "bytes=0-${PROBE_MIN_BYTES - 1}")
            }
            val code = connection.responseCode
            if (code !in 200..299) return false to "HTTP $code"
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (total < PROBE_MIN_BYTES) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                }
            }
            if (total >= PROBE_MIN_BYTES) true to "$total/$PROBE_MIN_BYTES Б"
            else false to "оборвано на $total/$PROBE_MIN_BYTES Б"
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            if (total > 0) false to "оборвано на $total/$PROBE_MIN_BYTES Б: $reason"
            else false to reason
        } finally {
            connection?.disconnect()
        }
    }

    private fun probeTunnel(): Boolean {
        val r1 = probePayload(PROBE_URL_PRIMARY, useRange = false)
        if (r1.first) return true
        val r2 = probePayload(PROBE_URL_FALLBACK, useRange = true)
        if (r2.first) return true
        sbLog("[qartz] probeTunnel не прошла: cf=${r1.second}; google=${r2.second}")
        return false
    }

    private fun stopVpn() {
        if (!running && boxService == null && commandServer == null) {
            stopSelfCompat()
            return
        }
        running = false
        monitorJob?.cancel()
        monitorJob = null
        unregisterWakeKick()
        scope.launch {
            runCatching { RouteSteer.stop() }
            runCatching { GatewayStatus.stop() }
            runCatching { boxService?.close() }
            boxService = null
            runCatching { commandServer?.close() }
            commandServer = null
            runCatching { XrayProcess.stop() }
            runCatching { fileDescriptor?.close() }
            fileDescriptor = null
            VpnState.set(VpnState.Stage.Disconnected, "")
            stopSelfCompat()
        }
    }

    private fun stopSelfCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    override fun onRevoke() {
        setWantConnected(false)
        stopVpn()
    }

    override fun onDestroy() {
        unregisterWakeKick()
        runCatching { RouteSteer.stop() }
        runCatching { GatewayStatus.stop() }
        runCatching { boxService?.close() }
        runCatching { commandServer?.close() }
        runCatching { XrayProcess.stop() }
        runCatching { fileDescriptor?.close() }
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    NOTIF_CHANNEL,
                    getString(R.string.notif_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_connected))
            .setSmallIcon(R.drawable.ic_crystal)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // ---------------- PlatformInterface: TUN ----------------

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")

        val builder = Builder()
            .setSession("QartzVPN")
            .setMtu(options.getMTU())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val inet4Address = options.getInet4Address()
        while (inet4Address.hasNext()) {
            val address = inet4Address.next()
            builder.addAddress(address.address(), address.prefix())
        }
        val inet6Address = options.getInet6Address()
        while (inet6Address.hasNext()) {
            val address = inet6Address.next()
            builder.addAddress(address.address(), address.prefix())
        }

        if (options.getAutoRoute()) {
            runCatching {
                val dns = options.getDNSServerAddress()
                if (dns != null && dns.value.isNotEmpty()) builder.addDnsServer(dns.value)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val inet4Route = options.getInet4RouteAddress()
                if (inet4Route.hasNext()) {
                    while (inet4Route.hasNext()) builder.addRoute(inet4Route.next().toIpPrefix())
                } else {
                    builder.addRoute("0.0.0.0", 0)
                }
                val inet6Route = options.getInet6RouteAddress()
                if (inet6Route.hasNext()) {
                    while (inet6Route.hasNext()) builder.addRoute(inet6Route.next().toIpPrefix())
                } else {
                    builder.addRoute("::", 0)
                }
                val inet4Exclude = options.getInet4RouteExcludeAddress()
                while (inet4Exclude.hasNext()) builder.excludeRoute(inet4Exclude.next().toIpPrefix())
                val inet6Exclude = options.getInet6RouteExcludeAddress()
                while (inet6Exclude.hasNext()) builder.excludeRoute(inet6Exclude.next().toIpPrefix())
            } else {
                builder.addRoute("0.0.0.0", 0)
                builder.addRoute("::", 0)
            }

            val includePackage = options.getIncludePackage()
            while (includePackage.hasNext()) {
                try {
                    builder.addAllowedApplication(includePackage.next())
                } catch (e: NameNotFoundException) {
                    Log.e(TAG, "addAllowedApplication", e)
                }
            }
            val excludePackage = options.getExcludePackage()
            while (excludePackage.hasNext()) {
                try {
                    builder.addDisallowedApplication(excludePackage.next())
                } catch (e: NameNotFoundException) {
                    Log.e(TAG, "addDisallowedApplication", e)
                }
            }
        }

        val pfd = builder.establish() ?: error("android: the application is not prepared or is revoked")
        fileDescriptor = pfd
        return pfd.fd
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun io.nekohasekai.libbox.RoutePrefix.toIpPrefix(): IpPrefix =
        IpPrefix(InetAddress.getByName(address()), prefix())

    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun localDNSTransport(): LocalDNSTransport = object : LocalDNSTransport {
        private val RCODE_NXDOMAIN = 3

        override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        @RequiresApi(Build.VERSION_CODES.Q)
        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            val net = currentUnderlyingNetwork() ?: error("missing underlying network")
            runBlocking {
                suspendCoroutine<Unit> { cont ->
                    val done = AtomicBoolean(false)
                    val signal = CancellationSignal()
                    ctx.onCancel {
                        signal.cancel()
                        if (done.compareAndSet(false, true)) {
                            cont.resumeWithException(CancellationException())
                        }
                    }
                    val callback = object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) {
                            if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                            if (done.compareAndSet(false, true)) cont.resume(Unit)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            val cause = error.cause
                            if (cause is ErrnoException) {
                                ctx.errnoCode(cause.errno)
                                if (done.compareAndSet(false, true)) cont.resume(Unit)
                                return
                            }
                            if (done.compareAndSet(false, true)) cont.resumeWithException(error)
                        }
                    }
                    DnsResolver.getInstance().rawQuery(
                        net,
                        message,
                        DnsResolver.FLAG_NO_RETRY,
                        Dispatchers.IO.asExecutor(),
                        signal,
                        callback,
                    )
                }
            }
        }

        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            val net = currentUnderlyingNetwork() ?: error("missing underlying network")
            runBlocking {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    suspendCoroutine<Unit> { cont ->
                        val done = AtomicBoolean(false)
                        val signal = CancellationSignal()
                        ctx.onCancel {
                            signal.cancel()
                            if (done.compareAndSet(false, true)) {
                                cont.resumeWithException(CancellationException())
                            }
                        }
                        val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                            override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                                if (rcode == 0) {
                                    ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                                } else {
                                    ctx.errorCode(rcode)
                                }
                                if (done.compareAndSet(false, true)) cont.resume(Unit)
                            }

                            override fun onError(error: DnsResolver.DnsException) {
                                val cause = error.cause
                                if (cause is ErrnoException) {
                                    ctx.errnoCode(cause.errno)
                                    if (done.compareAndSet(false, true)) cont.resume(Unit)
                                    return
                                }
                                if (done.compareAndSet(false, true)) cont.resumeWithException(error)
                            }
                        }
                        val type = when {
                            network.endsWith("4") -> DnsResolver.TYPE_A
                            network.endsWith("6") -> DnsResolver.TYPE_AAAA
                            else -> null
                        }
                        if (type != null) {
                            DnsResolver.getInstance().query(
                                net, domain, type, DnsResolver.FLAG_NO_RETRY,
                                Dispatchers.IO.asExecutor(), signal, callback,
                            )
                        } else {
                            DnsResolver.getInstance().query(
                                net, domain, DnsResolver.FLAG_NO_RETRY,
                                Dispatchers.IO.asExecutor(), signal, callback,
                            )
                        }
                    }
                } else {
                    val answer = try {
                        net.getAllByName(domain)
                    } catch (_: UnknownHostException) {
                        ctx.errorCode(RCODE_NXDOMAIN)
                        return@runBlocking
                    }
                    ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                }
            }
        }
    }

    private fun currentUnderlyingNetwork(): Network? {
        underlyingNetwork?.let { return it }
        val cm = App.connectivity
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
            return active
        }
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } == true
        }
    }

    override fun writeLog(message: String?) {
        if (!message.isNullOrBlank()) sbLog("[core] $message")
    }

    override fun useProcFS(): Boolean = false

    // ---------------- PlatformInterface: connection owner ----------------

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String?,
        sourcePort: Int,
        destinationAddress: String?,
        destinationPort: Int,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("android: unsupported below API 29")
        val uid = App.connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("android: connection owner not found")
        return uid
    }

    override fun packageNameByUid(uid: Int): String {
        val packages = packageManager.getPackagesForUid(uid)
        return packages?.firstOrNull() ?: error("android: package not found for uid $uid")
    }

    override fun uidByPackageName(packageName: String?): Int {
        val name = packageName ?: error("android: empty package name")
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageUid(name, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageUid(name, 0)
            }
        } catch (e: Exception) {
            error("android: package not found: $name")
        }
    }

    // ---------------- PlatformInterface: network info ----------------

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val cm = App.connectivity
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val handle = network.networkHandle
                val changed = lastNetworkHandle != -1L && lastNetworkHandle != handle
                lastNetworkHandle = handle
                pushDefaultInterface(listener, network)
                if (changed && running) {
                    sbLog("[qartz] сеть изменилась ($handle) — сбрасываю сокеты и перезапускаю xray")
                    scope.launch {
                        runCatching { GatewayStatus.closeConnections() }
                            .onFailure { sbLog("[qartz] network change: closeConnections failed: ${it.message}") }
                        if (XrayConfigStore.exists(this@QartzVpnService)) {
                            runCatching { XrayProcess.start(this@QartzVpnService) }
                                .onFailure { sbLog("[qartz] network change: xray restart failed: ${it.message}") }
                        }
                        kick.trySend(Unit)
                    }
                } else {
                    kick.trySend(Unit) // новая сеть — сразу проверить, живы ли соединения туннеля
                }
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                pushDefaultInterface(listener, network)

            override fun onLost(network: Network) {
                val wasUnderlying = (underlyingNetwork == network)
                if (wasUnderlying) {
                    underlyingNetwork = null
                    listener.updateDefaultInterface("", -1, false, false)
                }
                if (running && wasUnderlying && currentUnderlyingNetwork() == null) {
                    sbLog("[qartz] сеть потеряна — держу TUN (kill switch) и жду возврата сети")
                    RouteSteer.tunnelAlive = false
                    VpnState.set(VpnState.Stage.Connecting, "ожидание сети…")
                }
            }
        }
        networkCallback = callback
        cm.registerNetworkCallback(request, callback)
        // onAvailable is delivered asynchronously, but an AWG endpoint binds its socket to the
        // auto-detected default interface eagerly during start — if the default isn't known yet the
        // bind fails with "no available network interface" and the whole start aborts (vless/hysteria
        // dial lazily, after the monitor has warmed, so they're unaffected). So push the current
        // underlying (non-VPN) default synchronously here. getLinkProperties/getByName are often
        // transiently null this early, so retry (mirrors upstream DefaultNetworkMonitor) — a single
        // attempt silently bails and leaves the core with no interface.
        runCatching {
            val underlying = currentUnderlyingNetwork()
            if (underlying != null) {
                underlyingNetwork = underlying
                for (i in 0 until 10) {
                    val name = cm.getLinkProperties(underlying)?.interfaceName
                    val index = name?.let { runCatching { JavaNetworkInterface.getByName(it)?.index }.getOrNull() }
                    if (name != null && index != null) {
                        listener.updateDefaultInterface(name, index, false, false)
                        sbLog("[qartz] seeded default interface: $name/$index")
                        break
                    }
                    Thread.sleep(100)
                }
            }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        networkCallback?.let { runCatching { App.connectivity.unregisterNetworkCallback(it) } }
        networkCallback = null
        underlyingNetwork = null
        lastNetworkHandle = -1L
    }

    private fun pushDefaultInterface(listener: InterfaceUpdateListener, network: Network) {
        underlyingNetwork = network
        val linkProperties = App.connectivity.getLinkProperties(network) ?: return
        val name = linkProperties.interfaceName ?: return
        val index = try {
            JavaNetworkInterface.getByName(name)?.index ?: return
        } catch (e: Exception) {
            return
        }
        listener.updateDefaultInterface(name, index, false, false)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = App.connectivity
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        for (network in cm.allNetworks) {
            try {
                val linkProperties = cm.getLinkProperties(network) ?: continue
                val caps = cm.getNetworkCapabilities(network) ?: continue
                val name = linkProperties.interfaceName ?: continue
                val jni = JavaNetworkInterface.getByName(name) ?: continue
                val boxInterface = LibboxNetworkInterface()
                boxInterface.name = name
                boxInterface.index = jni.index
                runCatching { boxInterface.mtu = jni.mtu }
                boxInterface.type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                // Addresses MUST be clean CIDR — the core parses each with netip.MustParsePrefix
                // (panics on a scope zone like fe80::1%wlan0), so strip the zone and skip bad ones.
                boxInterface.dnsServer =
                    StringArray(linkProperties.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') })
                boxInterface.addresses =
                    StringArray(jni.interfaceAddresses.mapNotNull { it.toPrefix() })
                var dumpFlags = 0
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    dumpFlags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                }
                if (jni.isLoopback) dumpFlags = dumpFlags or OsConstants.IFF_LOOPBACK
                if (jni.isPointToPoint) dumpFlags = dumpFlags or OsConstants.IFF_POINTOPOINT
                if (jni.supportsMulticast()) dumpFlags = dumpFlags or OsConstants.IFF_MULTICAST
                boxInterface.flags = dumpFlags
                boxInterface.metered =
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                interfaces.add(boxInterface)
            } catch (e: Exception) {
                sbLog("[qartz] getInterfaces: skip a network: ${e.message ?: e}")
            }
        }
        sbLog("[qartz] getInterfaces -> ${interfaces.size}: ${interfaces.joinToString { it.name ?: "?" }}")
        return InterfaceArray(interfaces.iterator())
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState? = null

    override fun systemCertificates(): StringIterator = StringArray(emptyList())

    override fun clearDNSCache() {}

    override fun sendNotification(notification: Notification?) {}

    // ---------------- CommandServerHandler (amnezia-box) ----------------

    override fun serviceReload() {
        scope.launch { runCatching { reloadService() } }
    }

    override fun postServiceClose() {}

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {}

    // ---------------- iterator helpers (gomobile <-> Java) ----------------

    // len() MUST return the real count: the core reads addresses.Len() when enumerating interfaces,
    // and a 0 there means "this interface has no addresses" → it's dropped → "no available network
    // interface" even though getInterfaces returned it. So back it with a List, not a bare Iterator.
    private class StringArray(private val items: List<String>) : StringIterator {
        private val iterator = items.iterator()
        override fun len(): Int = items.size
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): String = iterator.next()
    }

    private class InterfaceArray(private val iterator: Iterator<LibboxNetworkInterface>) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): LibboxNetworkInterface = iterator.next()
    }

    @SuppressLint("DefaultLocale")
    private fun InterfaceAddress.toPrefix(): String? {
        val host = (address?.hostAddress ?: return null).substringBefore('%') // strip IPv6 zone
        val len = networkPrefixLength.toInt()
        if (host.isEmpty() || len < 0) return null
        return "$host/$len"
    }
}
