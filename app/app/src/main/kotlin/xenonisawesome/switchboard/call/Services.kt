package xenonisawesome.switchboard.call

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import xenonisawesome.switchboard.SwitchboardApp
import xenonisawesome.switchboard.core.CallerDetails

/** Foreground service for the duration of a call, so the microphone keeps working with the screen off. */
class CallService : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val d = CallerDetails("", i?.getStringExtra("model").orEmpty(), i?.getStringExtra("harness").orEmpty(), i?.getStringExtra("session").orEmpty(), "", 30)
        val n = Notifications.ongoingCall(this, d)
        try {
            startForeground(Notifications.ID_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            startForeground(Notifications.ID_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        }
        return START_NOT_STICKY
    }
}

/**
 * B3: Persistent mode. One WebSocket per pairing, kept alive with a low-frequency keepalive, and a persistent notification.
 * One loop job only, however often the service is started; a socket that closes is dropped at once and reconnected, with a
 * backoff that starts again from one second after every successful connection.
 */
class PersistentService : Service() {
    companion object {
        /** Device IDs that currently have a standing socket (the coordinator does not open a second one for a push). */
        val connected: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private var loopJob: Job? = null
    @Volatile private var backoff = 1000L
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        startForeground(Notifications.ID_ONGOING + 1, Notifications.persistent(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        synchronized(this) { if (loopJob?.isActive != true) loopJob = scope.launch { loop() } }
        return START_STICKY
    }

    private fun drop(link: xenonisawesome.switchboard.core.GatewayLink, ws: WebSocket) {
        if (sockets.remove(link.deviceId, ws)) connected.remove(link.deviceId)
        SwitchboardApp.get().coordinator.onSocketClosed(ws)
    }

    private suspend fun loop() {
        val app = SwitchboardApp.get()
        while (scope.isActive) {
            val links = app.secrets.links.value
            sockets.keys.filter { id -> links.none { it.deviceId == id } }.forEach { id -> sockets.remove(id)?.close(1000, "unpaired"); connected.remove(id) }
            var allUp = true
            for (link in links) {
                if (sockets.containsKey(link.deviceId)) continue
                allUp = false
                val ws = app.api.openSocket(link, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { backoff = 1000L; connected.add(link.deviceId) }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = JSONObject(text)
                        if (m.optString("type") == "inbox.new") scope.launch { app.inboxSync.sync(m.optBoolean("silent")) }
                        else app.coordinator.onStandingMessage(link, webSocket, m)
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, "closing"); drop(link, webSocket) }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { drop(link, webSocket) }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { drop(link, webSocket) }
                })
                if (sockets.putIfAbsent(link.deviceId, ws) != null) ws.close(1000, "duplicate")
            }
            delay(if (allUp) 5_000L else backoff)
            if (!allUp) backoff = minOf(backoff * 2, 30_000L)
        }
    }

    override fun onDestroy() { scope.cancel(); sockets.values.forEach { it.close(1000, "stopped") }; sockets.clear(); connected.clear() }
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val c = SwitchboardApp.get().coordinator
        when (i.action) {
            Notifications.ACTION_DECLINE -> c.decline()
            Notifications.ACTION_HANGUP -> c.hangup()
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) { SwitchboardApp.get().applyConnectionMode() }
}
