package xenonisawesome.switchboard

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xenonisawesome.switchboard.call.CallUi
import xenonisawesome.switchboard.core.CallerDetails
import xenonisawesome.switchboard.ui.*

/**
 * Emulator tests (CI job "Android emulator tests"). FCM is bypassed: the debug build's push injector and the coordinator's
 * debug hook stand in for the server, so the ringing screen and the call controls are exercised on a real Android runtime.
 */
@RunWith(AndroidJUnit4::class)
class RingingScreenTest {
    // CallActivity closes itself when there is no call, so the state must be set before it is launched
    @get:Rule val rule = androidx.compose.ui.test.junit4.createEmptyComposeRule()
    private var scenario: androidx.test.core.app.ActivityScenario<CallActivity>? = null
    private fun ring() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { app.coordinator.debugSetUi(CallUi.Ringing(d)) }
        scenario = androidx.test.core.app.ActivityScenario.launch(CallActivity::class.java)
    }
    @org.junit.After fun close() { scenario?.close() }
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SwitchboardApp
    private val d = CallerDetails("it-1", "Claude Sonnet 5.5", "claude-code", "release-pipeline-cleanup", "Deploy finished. Want me to roll out to production?", 30, others = 1)

    @Test fun ringingScreenShowsTheCallerAndOffersDeclineMessageAnswer() {
        ring()
        rule.onNodeWithTag("caller_name").assertIsDisplayed()
        rule.onNodeWithText("Claude Sonnet 5.5").assertIsDisplayed()
        rule.onNodeWithText("release-pipeline-cleanup").assertIsDisplayed()          // R4: session as small text
        rule.onNodeWithText("Deploy finished. Want me to roll out to production?").assertIsDisplayed()
        rule.onNodeWithTag("others").assertIsDisplayed()                              // "Also ringing on 1 other device"
        rule.onNodeWithTag("decline").assertIsDisplayed(); rule.onNodeWithTag("message").assertIsDisplayed(); rule.onNodeWithTag("answer").assertIsDisplayed()
    }

    @Test fun messageOpensTheSavedRepliesAndBackReturns() {
        ring()
        rule.onNodeWithTag("message").performClick()
        rule.onNodeWithText("Tap a quick reply to send it").assertIsDisplayed()
        rule.onNodeWithText(app.settings.replies.first()).assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
class CallControlsTest {
    @get:Rule val rule = androidx.compose.ui.test.junit4.createComposeRule()
    private val d = CallerDetails("it-2", "Claude Sonnet 5.5", "claude-code", "release-pipeline-cleanup", "", 30)

    @Test fun callControlsAreExactlyMuteHoldSpeakerAndEnd() {
        val seen = mutableListOf<String>()
        val active = CallUi.Active(d, System.currentTimeMillis(), lines = listOf(xenonisawesome.switchboard.call.Line("agent", "Hello")))
        rule.setContent { SbTheme { InCallScreen(active, true, { seen += "mute" }, { seen += "hold" }, { seen += "speaker" }, { seen += "end" }) } }
        rule.onNodeWithTag("mute").performClick(); rule.onNodeWithTag("hold").performClick(); rule.onNodeWithTag("speaker").performClick(); rule.onNodeWithTag("end_call").performClick()
        assertEquals(listOf("mute", "hold", "speaker", "end"), seen)       // C2: exactly these controls
        rule.onNodeWithTag("timer").assertIsDisplayed()
        rule.onNodeWithText("Agent speaking. Talk to interrupt.").assertDoesNotExist()   // only while the agent speaks
    }
}
