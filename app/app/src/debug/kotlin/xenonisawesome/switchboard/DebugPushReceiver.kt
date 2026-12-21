package xenonisawesome.switchboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only. Plays the part of FCM and of a finger, so the ringing screen, the call and the inbox can be exercised on an
 * emulator without Firebase (where a UI test run is very slow, driving the controls by broadcast keeps a session short):
 *   adb shell am broadcast -n xenonisawesome.switchboard/.DebugPushReceiver -a xenonisawesome.switchboard.DEBUG_PUSH --es type ring --es id <call_id>
 *   adb shell am broadcast -n ... -a xenonisawesome.switchboard.DEBUG_PUSH --es action answer|decline|reply|hold|resume|mute|speaker|hangup [--es text "..."]
 */
class DebugPushReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val c = SwitchboardApp.get().coordinator
        i.getStringExtra("type")?.let { c.onPush(it, i.getStringExtra("id")) }
        when (i.getStringExtra("action")) {
            "answer" -> c.answer()
            "decline" -> c.decline()
            "reply" -> c.replyWith(i.getStringExtra("text") ?: SwitchboardApp.get().settings.replies.first())
            "hold" -> c.setHold(true)
            "resume" -> c.setHold(false)
            "mute" -> c.toggleMute()
            "speaker" -> c.toggleSpeaker()
            "hangup" -> c.hangup()
            "show_replies" -> c.showReplies(true)
            "relax" -> c.relaxedTimers = true
            "auto" -> c.autoAction = i.getStringExtra("text")      // e.g. --es text answer, or reply:Busy
        }
    }
}
