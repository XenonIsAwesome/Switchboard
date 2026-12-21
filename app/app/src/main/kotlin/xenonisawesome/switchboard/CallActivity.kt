package xenonisawesome.switchboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import xenonisawesome.switchboard.call.CallUi
import xenonisawesome.switchboard.call.Notifications
import xenonisawesome.switchboard.ui.*

/** The call screen: shows over the lock screen (R2) and renders the call's state, from ringing to the brief "Call ended". */
class CallActivity : ComponentActivity() {
    private val app get() = SwitchboardApp.get()
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) app.coordinator.answer() else app.coordinator.decline() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setShowWhenLocked(true); setTurnScreenOn(true)
        handle(intent)
        setContent {
            SbTheme {
                val ui by app.coordinator.ui.collectAsState()
                val replies = app.settings.replies
                LaunchedEffectFinish(ui)
                when (val s = ui) {
                    is CallUi.Ringing -> if (s.showReplies) ReplyScreen(s.d, replies, { app.coordinator.showReplies(false) }, { app.coordinator.replyWith(it) },
                        { startActivity(Intent(this, MainActivity::class.java).setAction("open_replies").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
                    else IncomingScreen(s.d, { app.coordinator.decline() }, { app.coordinator.showReplies(true) }, { answer() })
                    is CallUi.Connecting -> ConnectingScreen(s.d)
                    is CallUi.Active -> InCallScreen(s, app.settings.bargeIn, { app.coordinator.toggleMute() }, { app.coordinator.toggleHold() }, { app.coordinator.toggleSpeaker() }, { app.coordinator.hangup() })
                    is CallUi.Ended -> EndedScreen(s.d, s.message)
                    CallUi.Idle -> Unit
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun LaunchedEffectFinish(ui: CallUi) {
        androidx.compose.runtime.LaunchedEffect(ui is CallUi.Idle) { if (ui is CallUi.Idle) finishAndRemoveTask() }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: Intent?) {
        if (i?.action == Notifications.ACTION_ANSWER) answer()
    }

    private fun answer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) app.coordinator.answer()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }
}
