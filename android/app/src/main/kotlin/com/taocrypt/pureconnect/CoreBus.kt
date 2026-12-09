package com.taocrypt.pureconnect

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel
import org.json.JSONObject

/**
 * Fan-out of core protocol lines (JSON, one per event) from [CoreService] to
 * the Flutter UI. Remembers the last hello/state/session/flows/traffic so a
 * UI that attaches later (activity recreated, app reopened after lightweight
 * mode closed it) can catch up, plus the log lines no UI has seen. A
 * pending automatic reconnect ("reconnect" line) outlives the core's exit,
 * so a UI opened while CoreService waits to reconnect shows it.
 */
object CoreBus {
    private const val BACKLOG_MAX = 500
    private val main = Handler(Looper.getMainLooper())
    private var sink: EventChannel.EventSink? = null
    private val sticky = LinkedHashMap<String, String>()
    // Main thread only.
    private val backlog = ArrayDeque<String>()

    /** True while a Flutter UI listens (read from any thread). */
    @Volatile
    var uiAttached = false
        private set

    fun attach(s: EventChannel.EventSink?) {
        uiAttached = s != null
        main.post { sink = s }
    }

    fun emit(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull()
        val type = json?.optString("type") ?: ""
        val reconnectPending: Boolean
        synchronized(sticky) {
            when (type) {
                "hello", "session", "flows", "traffic" -> sticky[type] = line
                "state" -> {
                    sticky[type] = line
                    if (json?.optString("state") == "connected") sticky.remove("reconnect")
                }
                "reconnect" -> when (json?.optString("state")) {
                    "waiting_network", "scheduled" -> sticky[type] = line
                    else -> sticky.remove(type)
                }
                "exit" -> {
                    val r = sticky["reconnect"]
                    sticky.clear()
                    if (r != null) sticky["reconnect"] = r
                }
            }
            reconnectPending = sticky.containsKey("reconnect")
        }
        main.post {
            val s = sink
            if (s != null) {
                s.success(line)
            } else if (type == "log" || type == "raw") {
                backlog.addLast(line)
                while (backlog.size > BACKLOG_MAX) backlog.removeFirst()
            } else if (type == "exit" && !reconnectPending) {
                // Keep the drop's log lines for a UI opened during a reconnect.
                backlog.clear()
            }
        }
    }

    fun raw(message: String, level: String = "info") =
        emit(JSONObject().put("type", "raw").put("level", level).put("message", message).toString())

    fun replay() {
        val lines = synchronized(sticky) { sticky.toMap() }
        main.post {
            val s = sink ?: return@post
            for (k in listOf("hello", "state", "session", "reconnect")) lines[k]?.let { s.success(it) }
            while (backlog.isNotEmpty()) s.success(backlog.removeFirst())
            for (k in listOf("flows", "traffic")) lines[k]?.let { s.success(it) }
        }
    }
}
