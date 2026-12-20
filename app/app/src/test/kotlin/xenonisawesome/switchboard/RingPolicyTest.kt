package xenonisawesome.switchboard

import android.app.NotificationManager.*
import android.media.AudioManager.*
import org.junit.Assert.assertEquals
import org.junit.Test
import xenonisawesome.switchboard.call.RingMode
import xenonisawesome.switchboard.call.RingPolicy

class RingPolicyTest {
    @Test fun normalRingerRings() = assertEquals(RingMode.SOUND_AND_VIBRATE, RingPolicy.decide(RINGER_MODE_NORMAL, INTERRUPTION_FILTER_ALL, false))
    @Test fun vibrateModeOnlyVibrates() = assertEquals(RingMode.VIBRATE_ONLY, RingPolicy.decide(RINGER_MODE_VIBRATE, INTERRUPTION_FILTER_ALL, false))
    @Test fun silentModeIsSilent() = assertEquals(RingMode.SILENT, RingPolicy.decide(RINGER_MODE_SILENT, INTERRUPTION_FILTER_ALL, false))
    @Test fun totalSilenceAndAlarmsOnlyBlockCalls() {
        assertEquals(RingMode.SILENT, RingPolicy.decide(RINGER_MODE_NORMAL, INTERRUPTION_FILTER_NONE, true))
        assertEquals(RingMode.SILENT, RingPolicy.decide(RINGER_MODE_NORMAL, INTERRUPTION_FILTER_ALARMS, true))
    }
    @Test fun priorityOnlyDependsOnCallsBeingAllowed() {
        assertEquals(RingMode.SILENT, RingPolicy.decide(RINGER_MODE_NORMAL, INTERRUPTION_FILTER_PRIORITY, false))
        assertEquals(RingMode.SOUND_AND_VIBRATE, RingPolicy.decide(RINGER_MODE_NORMAL, INTERRUPTION_FILTER_PRIORITY, true))
    }
}
