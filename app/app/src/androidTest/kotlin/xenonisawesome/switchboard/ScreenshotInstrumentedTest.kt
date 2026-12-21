package xenonisawesome.switchboard

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xenonisawesome.switchboard.call.CallUi
import xenonisawesome.switchboard.call.Line
import xenonisawesome.switchboard.core.*
import xenonisawesome.switchboard.ui.*
import java.io.File

/** Captures every canvas screen on a real Android runtime; CI uploads the pictures next to the design canvas. */
@RunWith(AndroidJUnit4::class)
class ScreenshotInstrumentedTest {
    @get:Rule val rule = createComposeRule()
    private val dir get() = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "screenshots").also { it.mkdirs() }
    private val d = CallerDetails("c1", "Claude Sonnet 5.5", "claude-code", "release-pipeline-cleanup", "Deploy finished. Want me to roll out to production?", 30, others = 1)

    private fun shot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { SbTheme { content() } }
        rule.waitForIdle()
        File(dir, "$name.png").outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun incomingCall() = shot("incoming-call") { IncomingScreen(d, {}, {}, {}) }
    @Test fun replyWithMessage() = shot("reply-with-message") { ReplyScreen(d, DEFAULT_REPLIES, {}, {}, {}) }
    @Test fun activeCall() = shot("active-call") { InCallScreen(CallUi.Active(d, System.currentTimeMillis(), speaker = true, agentSpeaking = true, deviceName = "Pixel 8", lines = listOf(Line("agent", "Want me to roll out to production?"), Line("user", "Yes, go ahead."))), true, {}, {}, {}, {}) }
    @Test fun settings() = shot("settings") { SettingsContent(SettingsState("https://switchboard.example.com", "Connected · keys verified", true, "Pixel 8", "", true, false, "push", "Sun–Thu 09:00–18:00", 5, 2), SettingsActions({}, {}, {}, {}, {}, {})) }
    @Test fun availability() = shot("availability") { AvailabilityContent(Availability(true, "Asia/Jerusalem", listOf(Window(listOf(7, 1, 2, 3, 4), "09:00", "18:00")), null), null, {}, {}, {}, {}) }
}
