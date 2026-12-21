package xenonisawesome.switchboard.call

import android.app.NotificationManager
import android.media.AudioManager

/** Decides how loudly an incoming call may announce itself, the way a normal call would (R2). */
enum class RingMode { SOUND_AND_VIBRATE, VIBRATE_ONLY, SILENT }

object RingPolicy {
    /**
     * @param ringerMode AudioManager.RINGER_MODE_*
     * @param interruptionFilter NotificationManager.INTERRUPTION_FILTER_* (Do Not Disturb)
     * @param callsAllowedInPriority whether Priority-only DND lets calls from anyone through
     */
    fun decide(ringerMode: Int, interruptionFilter: Int, callsAllowedInPriority: Boolean): RingMode {
        when (interruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE, NotificationManager.INTERRUPTION_FILTER_ALARMS -> return RingMode.SILENT
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> if (!callsAllowedInPriority) return RingMode.SILENT
        }
        return when (ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> RingMode.SILENT
            AudioManager.RINGER_MODE_VIBRATE -> RingMode.VIBRATE_ONLY
            else -> RingMode.SOUND_AND_VIBRATE
        }
    }
}
