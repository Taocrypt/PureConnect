package com.taocrypt.pureconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LocalSocket
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Foreground service that owns the zjuconnect-core process.
 *
 * The core binary ships as `jniLibs/<abi>/libzjuconnect_core.so` and is
 * exec()'d from nativeLibraryDir. Its stdout (JSON lines) is forwarded to the
 * UI through [CoreBus]; in VPN mode the service answers the core's
 * `tun_request` by building the TUN interface and passing its fd over an
 * abstract unix socket (SCM_RIGHTS).
 */
class CoreService : VpnService() {

    companion object {
        const val ACTION_START = "com.taocrypt.pureconnect.START"
        const val ACTION_STOP = "com.taocrypt.pureconnect.STOP"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_VPN = "vpn"
        const val EXTRA_WORK_DIR = "workDir"
        private const val CHANNEL = "core"
        private const val NOTIFY_ID = 1
        /** Drop / kicked alerts that vibrate. A channel's sound and vibration
         *  cannot change once created, so this is a new id next to the
         *  silent "alerts" channel (MainActivity.ALERT_CHANNEL). */
        const val ALERT_VIBRATE_CHANNEL = "alerts_vibrate"
        /** Session error when another VPN took the slot (errors.dart: vpn_revoked). */
        const val REVOKED_ERROR = "VPN permission revoked: another VPN app took over"
        private val VIBRATE_PATTERN = longArrayOf(0, 300, 200, 300)
        /** A network without "validated" (captive portal, campus intranet
         *  only) is used after this long anyway. */
        private const val UNVALIDATED_GRACE_MS = 15_000L

        @Volatile
        var instance: CoreService? = null
            private set

        fun start(ctx: Context, config: String, vpn: Boolean, workDir: String) {
            val i = Intent(ctx, CoreService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CONFIG, config)
                .putExtra(EXTRA_VPN, vpn)
                .putExtra(EXTRA_WORK_DIR, workDir)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            instance?.stopCore() ?: CoreBus.emit("""{"type":"state","state":"stopped"}""")
        }

        /** The UI's auto reconnect / alert settings (JSON, see [ReconnectPolicy]). */
        fun setPolicy(ctx: Context, json: String) = ReconnectPolicy.save(ctx, json)

        const val ACTION_PROBE = "com.taocrypt.pureconnect.PROBE"
        private val probes = java.util.concurrent.ConcurrentHashMap<Long, (Map<String, Any?>) -> Unit>()
        private val probeIds = java.util.concurrent.atomic.AtomicLong()

        /** See [probeOwner]; [cb] runs on a background thread. */
        fun probeProxyOwner(ctx: Context, port: Int, cb: (Map<String, Any?>) -> Unit) {
            val id = probeIds.incrementAndGet()
            probes[id] = cb
            ctx.startService(Intent(ctx, CoreService::class.java)
                .setAction(ACTION_PROBE).putExtra("port", port).putExtra("id", id))
        }

        fun coreBinary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libzjuconnect_core.so")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var tun: ParcelFileDescriptor? = null
    private var fdServer: LocalServerSocket? = null
    private var job: Job? = null
    /** A start requested while the previous session was still shutting down. */
    private var pendingStart: Triple<String, Boolean, String>? = null
    private var bypassApps: List<String> = emptyList()
    // Notification contents while connected.
    private var profileLabel = ""
    private var serverLabel = ""
    private var virtualIp = ""
    @Volatile private var connected = false

    // --- Native auto reconnect (works while no Flutter UI is around) ---
    /** The last session request, started again on reconnect. */
    private var lastStart: Triple<String, Boolean, String>? = null
    /** The user (or another VPN taking over) ended the session: no reconnect, no alert. */
    @Volatile private var userStop = false
    /** This run of the core reached "connected". */
    @Volatile private var sessionConnected = false
    @Volatile private var lastError: String? = null
    /** The end of this run was already judged (at its error, or at exit). */
    @Volatile private var dropAnnounced = false
    @Volatile private var willRetry = false
    private var retryError: String? = null
    /** Reconnect attempts in the current chain (reset once connected). */
    @Volatile private var attempts = 0
    /** Waiting for the network or the delay before the next attempt. */
    @Volatile private var reconnecting = false
    private var reconnectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundCompat(getString(R.string.notify_connecting))
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: "{}"
                val vpn = intent.getBooleanExtra(EXTRA_VPN, false)
                val workDir = intent.getStringExtra(EXTRA_WORK_DIR) ?: filesDir.absolutePath
                // A start from the UI replaces any pending automatic reconnect.
                if (reconnecting) cancelReconnect(emitStopped = false)
                userStop = false
                attempts = 0
                lastStart = Triple(config, vpn, workDir)
                if (job?.isActive == true) {
                    pendingStart = Triple(config, vpn, workDir)
                    if (process != null) stopCore()
                } else {
                    job = scope.launch { runCore(config, vpn, workDir) }
                }
            }
            ACTION_STOP -> { pendingStart = null; stopCore() }
            ACTION_PROBE -> {
                val port = intent.getIntExtra("port", 0)
                val id = intent.getLongExtra("id", 0)
                scope.launch {
                    val r = probeOwner(port)
                    probes.remove(id)?.invoke(r)
                    // Started only for the probe: go away again.
                    if (process == null && job?.isActive != true && !reconnecting) stopSelf()
                }
            }
            else -> stopSelf() // restarted by the system without a request
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over or the user revoked the permission: the
        // user's choice, so neither reconnect nor alert.
        // Another VPN took over or the user revoked the permission: never
        // reconnect (that would fight the other VPN), but tell the user.
        CoreBus.raw("VPN permission revoked (another VPN took over?); not reconnecting", "warning")
        val wasActive = isRunning()
        stopCore()
        if (wasActive) {
            CoreBus.emit(JSONObject().put("type", "state").put("state", "error")
                .put("error", REVOKED_ERROR).toString())
            val p = ReconnectPolicy.load(this)
            if (p.notifications) {
                showAlert(getString(R.string.notify_revoked_title), humanize(REVOKED_ERROR), vibrate = p.vibrate)
            }
            if (p.vibrate && !quietMode() && !(p.notifications && alertWillVibrate())) vibrateNow()
        }
    }

    override fun onDestroy() {
        stopCore()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------

    /** DNS of the underlying (non-VPN) network: another VPN's DNS dies once we take over. */
    private fun systemDns(): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val nets = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
        val net = nets.firstOrNull { n ->
            val c = cm.getNetworkCapabilities(n)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } ?: cm.activeNetwork ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        return lp.dnsServers.firstOrNull { it is Inet4Address }?.hostAddress
            ?: lp.dnsServers.firstOrNull()?.hostAddress
    }

    private fun otherVpnActive(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@any false
            c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                // Our own interface kept up across a reconnect is not "another" VPN.
                !(tun != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c.ownerUid == android.os.Process.myUid())
        }
    }

    /**
     * Android allows one VPN at a time. If another VPN is up, the core would
     * log in through it and then lose those sockets the moment our TUN
     * replaces it, so the first connect fails. Take over first with a
     * throw-away interface (this revokes the other VPN), close it, and wait
     * until traffic flows over the physical network again.
     */
    private fun takeOverOtherVpn() {
        // Reconnecting with our interface still up (Android < 10 cannot tell
        // whose VPN it is): taking over would only replace our own.
        if (tun != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!otherVpnActive()) return
        CoreBus.raw("Another VPN is active; taking over before login", "warn")
        try {
            Builder().setSession("PureConnect (takeover)")
                .addAddress("10.255.255.254", 32)
                .setBlocking(false)
                .establish()?.close()
        } catch (e: Exception) {
            CoreBus.raw("VPN takeover failed: $e", "warn")
            return
        }
        val deadline = System.currentTimeMillis() + 4000
        while (otherVpnActive() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        Thread.sleep(300) // let the default network and DNS settle
    }

    /**
     * Which app listens on 127.0.0.1:[port] (the external proxy)? Its own
     * outbound traffic must stay outside our VPN, or every connection loops
     * proxy -> VPN -> proxy. Android only tells the active VPN owner who owns
     * a socket (getConnectionOwnerUid, API 29+), so when our tunnel is not up
     * bring up a throw-away interface, connect, and look up the accepting side.
     * Result: status = found | not_found | other_vpn | no_permission |
     * unsupported | unreachable | error, plus package/label/message.
     */
    private fun probeOwner(port: Int): Map<String, Any?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return mapOf("status" to "unsupported")
        val cm = getSystemService(ConnectivityManager::class.java) ?: return mapOf("status" to "error", "message" to "no ConnectivityManager")
        // Our real tunnel excludes this app, and Android answers only callers
        // the VPN applies to, so the lookup needs the throw-away interface.
        if (tun != null) return mapOf("status" to "vpn_running")
        // Bringing up any VPN would stop another app's VPN (and a Clash in
        // VPN mode with it), so refuse instead of breaking it.
        if (otherVpnActive()) return mapOf("status" to "other_vpn")
        if (prepare(this) != null) return mapOf("status" to "no_permission")
        var probe: ParcelFileDescriptor? = null
        val diag = StringBuilder()
        return try {
            probe = Builder().setSession("PureConnect (probe)")
                .addAddress("10.255.255.253", 32)
                .addRoute("10.255.255.254", 32)
                .setBlocking(false)
                .establish() ?: return mapOf("status" to "no_permission")
            // establish() returns before ConnectivityService registers the
            // network; until then the owner lookup always says INVALID_UID.
            val registered = waitForOwnVpn(cm, 3000)
            diag.append("vpn=").append(if (registered) "up" else "timeout")
            Socket().use { sock ->
                try {
                    sock.connect(InetSocketAddress("127.0.0.1", port), 1500)
                } catch (e: Exception) {
                    return mapOf("status" to "unreachable", "message" to e.message)
                }
                val ours = sock.localSocketAddress as InetSocketAddress
                val theirs = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
                val mapped = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1))
                val ours6 = InetSocketAddress(mapped, ours.port)
                val theirs6 = InetSocketAddress(mapped, port)
                val tuples = listOf(theirs to ours, ours to theirs, theirs6 to ours6, ours6 to theirs6)
                val ipproto = android.system.OsConstants.IPPROTO_TCP
                var uid = android.os.Process.INVALID_UID
                attempts@ for (attempt in 0 until 6) {
                    for ((l, r) in tuples) {
                        val u = try {
                            cm.getConnectionOwnerUid(ipproto, l, r)
                        } catch (e: Exception) {
                            if (attempt == 0) diag.append(" ex=").append(e.javaClass.simpleName).append(':').append(e.message)
                            android.os.Process.INVALID_UID
                        }
                        if (u != android.os.Process.INVALID_UID && u != android.os.Process.myUid()) { uid = u; break@attempts }
                        if (u == android.os.Process.myUid() && attempt == 0) diag.append(" self")
                    }
                    Thread.sleep(250)
                }
                diag.append(" sdk=").append(Build.VERSION.SDK_INT)
                if (uid == android.os.Process.INVALID_UID) return mapOf("status" to "not_found", "message" to diag.toString())
                val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull()
                    ?: return mapOf("status" to "not_found", "message" to "uid $uid (no package visible) $diag")
                val label = runCatching {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                mapOf("status" to "found", "package" to pkg, "label" to label)
            }
        } catch (e: Exception) {
            mapOf("status" to "error", "message" to e.toString())
        } finally {
            runCatching { probe?.close() }
        }
    }

    /** Waits until our own VPN network is registered with ConnectivityService. */
    private fun waitForOwnVpn(cm: ConnectivityManager, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            @Suppress("DEPRECATION")
            val up = cm.allNetworks.any { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@any false
                c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || c.ownerUid == android.os.Process.myUid())
            }
            if (up) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun runCore(configJson: String, vpn: Boolean, workDir: String) {
        val bin = coreBinary(this)
        if (!bin.exists()) {
            CoreBus.emit(JSONObject().put("type", "state").put("state", "error")
                .put("error", "core binary missing: ${bin.absolutePath} (ABI not bundled?)").toString())
            CoreBus.emit("""{"type":"exit","code":127}""")
            finish()
            return
        }
        sessionConnected = false
        lastError = null
        dropAnnounced = false
        willRetry = false
        // Proxy-only session: an interface kept from a VPN session must go.
        if (!vpn) closeTun()
        if (vpn) takeOverOtherVpn()
        val config = JSONObject(configJson)
        // App-only key: packages kept out of the VPN (the front proxy app, so
        // its own outbound traffic does not loop back into our tunnel).
        bypassApps = config.optJSONArray("android_bypass_apps")?.let { a ->
            (0 until a.length()).map { a.getString(it) }.filter { it.isNotBlank() }
        } ?: emptyList()
        config.remove("android_bypass_apps")
        profileLabel = config.optString("android_profile_label")
        config.remove("android_profile_label")
        serverLabel = config.optString("server_address").let { h ->
            val port = config.optInt("server_port", 0)
            if (h.isNotEmpty() && port > 0 && port != 443) "$h:$port" else h
        }
        virtualIp = ""
        connected = false
        // The core is a static Go binary without Android's resolver; give its
        // underlay dialer the current network's DNS server explicitly.
        if (config.optString("local_dns_server").isEmpty()) {
            systemDns()?.let { config.put("local_dns_server", it) }
        }

        // Disconnect pressed while this run was still getting ready (taking
        // over another VPN, or an automatic reconnect about to start).
        if (userStop) {
            CoreBus.emit("""{"type":"state","state":"stopped"}""")
            finish()
            return
        }
        val socketName = "zjuconnect-tun-${android.os.Process.myPid()}-${System.nanoTime()}"
        if (vpn) fdServer = LocalServerSocket(socketName)

        val proc = try {
            ProcessBuilder(bin.absolutePath).directory(File(workDir)).start()
        } catch (e: Exception) {
            CoreBus.emit(JSONObject().put("type", "state").put("state", "error").put("error", e.toString()).toString())
            CoreBus.emit("""{"type":"exit","code":126}""")
            finish()
            return
        }
        process = proc
        writer = proc.outputStream.bufferedWriter()

        scope.launch {
            proc.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) CoreBus.raw(it, if ("panic" in it) "error" else "info") }
        }

        send(JSONObject()
            .put("cmd", "start")
            .put("config", config)
            .put("tun", if (vpn) "android_fd" else "none")
            .put("tun_fd_socket", socketName)
            .put("work_dir", workDir)
            .toString())

        proc.inputStream.bufferedReader().forEachLine { line ->
            CoreBus.emit(line)
            val ev = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
            when (ev.optString("type")) {
                "tun_request" -> scope.launch { establishTun(ev.optJSONObject("session")) }
                "state" -> when (ev.optString("state")) {
                    "connected" -> {
                        connected = true
                        sessionConnected = true
                        if (attempts > 0) CoreBus.raw("Auto reconnect: connected again after $attempts attempt(s)")
                        attempts = 0
                        releaseWakeLock()
                        showConnected(0, 0, 0, 0)
                    }
                    "error" -> {
                        connected = false
                        // The core stops itself after an error: judge the
                        // drop now, so the UI hears "reconnecting" before
                        // it sees the session stop.
                        lastError = ev.optString("error").ifEmpty { null }
                        announceDrop(lastError)
                    }
                    "stopping", "stopped" -> connected = false
                }
                "session" -> ev.optJSONObject("session")?.optString("ip")?.let {
                    if (it.isNotEmpty()) {
                        virtualIp = it
                        if (connected) showConnected(0, 0, 0, 0)
                    }
                }
                "traffic" -> if (connected) ev.optJSONObject("traffic")?.let { t ->
                    showConnected(t.optLong("tx"), t.optLong("rx"), t.optLong("tx_rate"), t.optLong("rx_rate"))
                }
            }
        }
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        if (!dropAnnounced) announceDrop(lastError ?: if (code != 0) "core exited with code $code" else null)
        CoreBus.emit("""{"type":"exit","code":$code}""")
        finish()
    }

    /**
     * Keeps the phone's own LAN (e.g. a campus Wi-Fi on 10.x) out of the
     * tunnel even when a route such as 10.0.0.0/8 covers it: sending gateway
     * or LAN DNS traffic to the VPN server gets the session SHUTDOWN.
     * excludeRoute needs Android 13+; older versions keep the routes as is.
     */
    private fun excludeLocalNetworks(b: Builder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        for (n in networks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val addr = la.address
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                runCatching { b.excludeRoute(android.net.IpPrefix(addr, la.prefixLength)) }
                    .onSuccess { CoreBus.raw("keep local network ${addr.hostAddress}/${la.prefixLength} outside VPN", "info") }
            }
        }
    }

    private fun establishTun(session: JSONObject?) {
        if (session == null) return
        try {
            val b = Builder()
                .setSession("PureConnect")
                .setMtu(session.optInt("mtu", 1400).takeIf { it > 0 } ?: 1400)
                .addAddress(session.getString("ip"), 32)
            val routes = session.optJSONArray("routes")
            if (routes != null) for (i in 0 until routes.length()) {
                val (addr, prefix) = routes.getString(i).split("/").let { it[0] to (it.getOrNull(1)?.toInt() ?: 32) }
                runCatching { b.addRoute(addr, prefix) }
                    .onFailure { CoreBus.raw("skip route ${routes.getString(i)}: ${it.message}", "warning") }
            }
            excludeLocalNetworks(b)
            for (key in listOf("dns_server", "secondary_dns")) {
                val dns = session.optString(key)
                if (dns.isNotEmpty() && isIpLiteral(dns)) runCatching { b.addDnsServer(dns) }
            }
            // The core's own sockets (to the VPN server) must not loop back
            // into the tunnel: exclude this app's UID from the VPN.
            b.addDisallowedApplication(packageName)
            for (pkg in bypassApps) {
                runCatching { b.addDisallowedApplication(pkg) }
                    .onSuccess { CoreBus.raw("bypass VPN: $pkg", "info") }
            }
            if (session.optBoolean("full_takeover")) {
                // Let the system know traffic still flows through the VPN.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
            }
            val pfd = b.establish() ?: error("VpnService.establish() returned null (permission revoked?)")
            // Reconnect: the interface kept from the last session stayed up
            // (traffic waited instead of leaking); the new one replaces it.
            val old = tun
            tun = pfd
            if (old != null) runCatching { old.close() }

            val server = fdServer ?: error("fd socket not ready")
            // accept() is blocking and not cancellable: close the server socket
            // if the core never shows up.
            val watchdog = scope.launch {
                delay(30_000)
                runCatching { server.close() }
            }
            val client: LocalSocket = try {
                server.accept()
            } catch (e: Exception) {
                error("core did not connect to the fd socket")
            } finally {
                watchdog.cancel()
            }
            client.use {
                it.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
                it.outputStream.write(1)
                it.outputStream.flush()
            }
            CoreBus.raw("TUN established (${session.optString("ip")}, ${routes?.length() ?: 0} routes)")
        } catch (e: Exception) {
            CoreBus.emit(JSONObject().put("type", "state").put("state", "error").put("error", "TUN: ${e.message}").toString())
            lastError = "TUN: ${e.message}"
            announceDrop(lastError)
            stopCore(user = false)
        }
    }

    private fun isIpLiteral(s: String) =
        s.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || (s.contains(':') && runCatching { InetAddress.getByName(s) }.isSuccess)

    fun send(line: String) {
        val w = writer ?: return
        try {
            synchronized(w) {
                w.write(line)
                w.newLine()
                w.flush()
            }
        } catch (_: Exception) {
        }
    }

    /** A session is running, starting, or about to reconnect (the UI may have been closed meanwhile). */
    fun isRunning() = process != null || job?.isActive == true || reconnecting

    /** [user]: the user (or the system revoking the VPN) ends the session,
     *  which also cancels a pending automatic reconnect. */
    fun stopCore(user: Boolean = true) {
        if (user) userStop = true
        val proc = process
        if (proc == null) {
            if (user && (reconnecting || reconnectJob?.isActive == true)) {
                cancelReconnect(emitStopped = true)
                CoreBus.raw("Auto reconnect cancelled")
            }
            finish()
            return
        }
        scope.launch {
            send("""{"cmd":"stop"}""")
            if (!proc.waitFor(6, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
    }

    private fun closeTun() {
        runCatching { tun?.close() }
        tun = null
    }

    private fun finish() {
        runCatching { fdServer?.close() }
        fdServer = null
        process = null
        writer = null
        val next = pendingStart
        if (next != null) {
            pendingStart = null
            userStop = false
            willRetry = false
            val prev = job
            job = scope.launch {
                prev?.join()
                runCore(next.first, next.second, next.third)
            }
            return
        }
        if (willRetry && !userStop && lastStart != null) {
            willRetry = false
            // Keep the service, its notification and the VPN interface.
            scheduleReconnect(retryError)
            return
        }
        if (willRetry) emitReconnect("stopped")
        willRetry = false
        if (reconnecting) return // a reconnect is already waiting (finish ran twice)
        releaseWakeLock()
        closeTun()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------------------------------------------------------------
    // Auto reconnect

    /**
     * Judges how this run ended (once per run): alert and vibrate when a
     * connected session dropped, and decide whether to reconnect. Mirrors
     * Dart `decideAfterDrop` (lib/core/reconnect.dart).
     */
    @Synchronized
    private fun announceDrop(error: String?) {
        if (dropAnnounced) return
        dropAnnounced = true
        willRetry = false
        if (userStop) return
        val p = ReconnectPolicy.load(this)
        val wasConnected = sessionConnected
        val retrying = attempts > 0
        val kicked = error != null && ErrorRules.key(error) == "kicked"
        val canRetry = (wasConnected || retrying) && p.autoReconnect &&
            ErrorRules.isReconnectable(error) && attempts < p.maxAttempts
        // Once per drop: never for a failed retry.
        if (wasConnected || kicked) alertDrop(error, kicked, canRetry, p)
        if (!wasConnected && !retrying) return
        if (!canRetry) {
            if (retrying) {
                val why = error?.let { humanize(it) } ?: ""
                CoreBus.raw("Auto reconnect gave up after $attempts attempt(s)", "warning")
                if (p.notifications) showAlert(getString(R.string.notify_reconnect_gave_up), why, vibrate = false)
                emitReconnect("stopped", error = error, gaveUp = true)
            }
            attempts = 0
            return
        }
        willRetry = true
        retryError = error
        val next = attempts + 1
        // Tell the UI right away (it is about to see the session stop).
        if (networkState() == 0) {
            emitReconnect("waiting_network", attempt = next, max = p.maxAttempts, error = error)
        } else {
            val d = ReconnectPolicy.backoffDelay(p.delaySec, next)
            emitReconnect("scheduled", at = System.currentTimeMillis() + d * 1000L, attempt = next, max = p.maxAttempts, error = error)
        }
    }

    private fun scheduleReconnect(error: String?) {
        val start = lastStart ?: return
        reconnecting = true
        val prev = job
        val j = scope.launch {
            prev?.join()
            val p = ReconnectPolicy.load(this@CoreService)
            val attempt = attempts + 1
            if (networkState() == 0) {
                emitReconnect("waiting_network", attempt = attempt, max = p.maxAttempts, error = error)
                CoreBus.raw("Auto reconnect: waiting for the network", "warning")
                updateNotification(getString(R.string.notify_waiting_network), getString(R.string.notify_reconnect_title))
                awaitNetwork()
                if (!reconnecting || userStop) return@launch
                CoreBus.raw("Network is back")
            }
            val delaySec = ReconnectPolicy.backoffDelay(p.delaySec, attempt)
            val at = System.currentTimeMillis() + delaySec * 1000L
            attempts = attempt
            // Keep the CPU awake for the countdown and the attempt: with the
            // screen off the timer would otherwise wait for the next wake-up.
            acquireWakeLock(delaySec * 1000L + 120_000L)
            emitReconnect("scheduled", at = at, attempt = attempt, max = p.maxAttempts, error = error)
            CoreBus.raw(getString(R.string.notify_reconnect_in, delaySec, attempt, p.maxAttempts), "warning")
            updateNotification(getString(R.string.notify_reconnect_in, delaySec, attempt, p.maxAttempts),
                getString(R.string.notify_reconnect_title), countdownTo = at)
            delay(delaySec * 1000L)
            if (!reconnecting || userStop) return@launch
            reconnecting = false
            emitReconnect("attempting", attempt = attempt, max = p.maxAttempts)
            CoreBus.raw("Auto reconnect: attempt $attempt/${p.maxAttempts}, connecting to $serverLabel")
            updateNotification(getString(R.string.notify_connecting))
            runCore(start.first, start.second, start.third)
        }
        reconnectJob = j
        job = j
    }

    /** Drops a pending reconnect (the user disconnected or started anew). */
    private fun cancelReconnect(emitStopped: Boolean) {
        reconnecting = false
        willRetry = false
        attempts = 0
        val j = reconnectJob
        reconnectJob = null
        // Not while it runs a core: that one is stopped the usual way.
        if (process == null) j?.cancel()
        releaseWakeLock()
        emitReconnect("stopped")
        if (emitStopped) CoreBus.emit("""{"type":"state","state":"stopped"}""")
    }

    private fun emitReconnect(state: String, at: Long = 0, attempt: Int = 0, max: Int = 0, error: String? = null, gaveUp: Boolean = false) {
        CoreBus.emit(JSONObject().put("type", "reconnect").put("state", state).put("at", at)
            .put("attempt", attempt).put("max", max).put("error", error ?: "").put("gave_up", gaveUp).toString())
    }

    /** 0 = no usable network, 1 = one without "validated", 2 = validated. */
    private fun networkState(): Int {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return 2
        var best = 0
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return 2
            best = 1
        }
        return best
    }

    /**
     * Suspends until a non-VPN network with internet is up and validated
     * (or has been up without validation for [UNVALIDATED_GRACE_MS]: a
     * campus intranet may never validate). Woken by a NetworkCallback, with
     * a slow poll as a fallback, so offline time does not use up attempts.
     */
    private suspend fun awaitNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val signal = Channel<Unit>(Channel.CONFLATED)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { signal.trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { signal.trySend(Unit) }
            override fun onLost(network: Network) { signal.trySend(Unit) }
        }
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val registered = runCatching { cm.registerNetworkCallback(req, cb) }.isSuccess
        try {
            var unvalidatedSince = 0L
            while (reconnecting && !userStop) {
                when (networkState()) {
                    2 -> return
                    1 -> {
                        val now = System.currentTimeMillis()
                        if (unvalidatedSince == 0L) unvalidatedSince = now
                        if (now - unvalidatedSince >= UNVALIDATED_GRACE_MS) return
                    }
                    else -> unvalidatedSince = 0L
                }
                withTimeoutOrNull(if (unvalidatedSince != 0L) 3_000L else 30_000L) { signal.receive() }
            }
        } finally {
            if (registered) runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        runCatching {
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PureConnect:reconnect")
                .also { it.setReferenceCounted(false); wakeLock = it }
            wl.acquire(timeoutMs)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    /** Readable message for a core error, in the system language. */
    private fun humanize(error: String): String {
        val res = ErrorRules.key(error)?.let { ErrorRules.messages[it] }
        if (res != null) return getString(res)
        val root = error.substringAfterLast(": ").ifEmpty { error }
        return if (root.length > 160) root.take(157) + "…" else root
    }

    /** One alert per unexpected drop (or kick), with vibration when on. */
    private fun alertDrop(error: String?, kicked: Boolean, retrying: Boolean, p: ReconnectPolicy) {
        val reason = when {
            kicked -> getString(R.string.notify_kicked)
            error != null -> humanize(error)
            else -> ""
        }
        val next = when {
            !retrying -> ""
            networkState() == 0 -> getString(R.string.notify_waiting_network)
            else -> getString(R.string.notify_reconnecting_short,
                ReconnectPolicy.backoffDelay(p.delaySec, attempts + 1))
        }
        val body = listOf(reason, next).filter { it.isNotEmpty() }.joinToString("\n")
        CoreBus.raw("Disconnected unexpectedly${if (retrying) "; reconnecting" else ""}", "warning")
        if (p.notifications) {
            showAlert(getString(if (kicked) R.string.notify_kicked_title else R.string.notify_dropped), body, vibrate = p.vibrate)
        }
        // Do Not Disturb and silent mode are respected (user, 2026-12-09).
        // Otherwise, when the channel will not vibrate (notifications off or
        // blocked, channel turned down), vibrate directly.
        if (p.vibrate && !quietMode() && !(p.notifications && alertWillVibrate())) vibrateNow()
    }

    /** Whether a notification on [ALERT_VIBRATE_CHANNEL] would vibrate now. */
    private fun alertWillVibrate(): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = nm.getNotificationChannel(ALERT_VIBRATE_CHANNEL) ?: return false
            if (ch.importance < NotificationManager.IMPORTANCE_DEFAULT || !ch.shouldVibrate()) return false
        }
        return true
    }

    /** Do Not Disturb is on or the phone is in silent mode: no vibration. */
    private fun quietMode(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return true
        val am = getSystemService(AudioManager::class.java)
        return am != null && am.ringerMode == AudioManager.RINGER_MODE_SILENT
    }

    /** One-shot pattern as a notification-class vibration (callers check
     *  [quietMode] first, and the system also honours DND for this usage). */
    @Suppress("DEPRECATION")
    private fun vibrateNow() {
        runCatching {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (v == null || !v.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(VibrationEffect.createWaveform(VIBRATE_PATTERN, -1),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(VIBRATE_PATTERN, -1),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
            } else {
                v.vibrate(VIBRATE_PATTERN, -1)
            }
        }
    }

    // ---------------------------------------------------------------------

    private fun notification(text: String, title: String = "PureConnect", sub: String? = null, countdownTo: Long? = null): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "PureConnect", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, CoreService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(sub)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notify_stop), stop)
        if (countdownTo != null) {
            // Live countdown to the next reconnect attempt.
            b.setWhen(countdownTo).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        return b.build()
    }

    private fun showAlert(title: String, text: String, vibrate: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = if (vibrate) ALERT_VIBRATE_CHANNEL else MainActivity.ALERT_CHANNEL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(channel) == null) {
            nm.createNotificationChannel(if (vibrate) {
                NotificationChannel(ALERT_VIBRATE_CHANNEL, getString(R.string.notify_alerts_vibrate), NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = VIBRATE_PATTERN
                }
            } else {
                NotificationChannel(MainActivity.ALERT_CHANNEL, getString(R.string.notify_alerts), NotificationManager.IMPORTANCE_DEFAULT)
            })
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(open)
        if (vibrate) b.setVibrate(VIBRATE_PATTERN).setPriority(NotificationCompat.PRIORITY_HIGH) // before Android 8
        nm.notify(MainActivity.ALERT_ID, b.build())
    }

    private fun startForegroundCompat(text: String) {
        ServiceCompat.startForeground(this, NOTIFY_ID, notification(text),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }

    private fun updateNotification(text: String, title: String = "PureConnect", sub: String? = null, countdownTo: Long? = null) {
        getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, notification(text, title, sub, countdownTo))
    }

    /** Connected: profile + server as the title, live rates and totals below. */
    private fun showConnected(tx: Long, rx: Long, txRate: Long, rxRate: Long) {
        val name = profileLabel.ifEmpty { serverLabel }
        val title = getString(R.string.notify_connected, name)
        val text = "↑ ${fmtBytes(txRate)}/s  ↓ ${fmtBytes(rxRate)}/s · " +
            getString(R.string.notify_total, fmtBytes(tx), fmtBytes(rx))
        val sub = listOf(serverLabel.takeIf { it != name }, virtualIp)
            .filter { !it.isNullOrEmpty() }.joinToString(" · ").ifEmpty { null }
        updateNotification(text, title, sub)
    }

    private fun fmtBytes(b: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = b.toDouble()
        var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return if (i == 0) "${v.toLong()} B" else String.format(java.util.Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i])
    }
}
