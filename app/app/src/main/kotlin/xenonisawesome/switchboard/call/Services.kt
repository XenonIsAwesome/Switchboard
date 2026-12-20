package xenonisawesome.switchboard.call

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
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

/** B3: Persistent mode. One WebSocket per pairing, kept alive with a low-frequency keepalive, and a persistent notification. */
class PersistentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = mutableMapOf<String, WebSocket>()
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        startForeground(Notifications.ID_ONGOING + 1, Notifications.persistent(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        scope.launch { loop() }
        return START_STICKY
    }

    private suspend fun loop() {
        val app = SwitchboardApp.get()
        var delayMs = 1000L
        while (scope.isActive) {
            for (link in app.secrets.links.value) {
                if (sockets[link.deviceId] != null) continue
                sockets[link.deviceId] = app.api.openSocket(link, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = JSONObject(text)
                        if (m.optString("type") == "inbox.new") scope.launch { app.inboxSync.sync(m.optBoolean("silent")) }
                        else app.coordinator.onStandingMessage(link, webSocket, m)
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { sockets.remove(link.deviceId) }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { sockets.remove(link.deviceId) }
                })
            }
            delay(delayMs)
            delayMs = minOf(delayMs * 2, 30_000)
        }
    }

    override fun onDestroy() { scope.cancel(); sockets.values.forEach { it.close(1000, "stopped") }; sockets.clear() }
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
