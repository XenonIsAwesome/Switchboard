package xenonisawesome.switchboard.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import xenonisawesome.switchboard.SwitchboardApp

/** FCM wake-up. The data message carries only a type and an ID, never content (R3, D6). */
class PushService : FirebaseMessagingService() {
    override fun onMessageReceived(m: RemoteMessage) {
        val type = m.data["type"] ?: return
        SwitchboardApp.get().coordinator.onPush(type, m.data["call_id"] ?: m.data["msg_id"])
    }

    override fun onNewToken(token: String) { SwitchboardApp.get().onNewFcmToken(token) }
}
