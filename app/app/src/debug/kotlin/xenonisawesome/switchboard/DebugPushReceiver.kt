package xenonisawesome.switchboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only: injects the push FCM would deliver, so the ringing screen, the call and the inbox can be tested
 * on an emulator without Firebase.
 *   adb shell am broadcast -a xenonisawesome.switchboard.DEBUG_PUSH --es type ring --es id <call_id> -n xenonisawesome.switchboard/.DebugPushReceiver
 */
class DebugPushReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        SwitchboardApp.get().coordinator.onPush(i.getStringExtra("type") ?: return, i.getStringExtra("id"))
    }
}
