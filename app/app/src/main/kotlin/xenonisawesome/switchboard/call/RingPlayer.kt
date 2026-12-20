package xenonisawesome.switchboard.call

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Plays the chosen ringtone (default: the phone's own) with vibration, as far as [RingMode] allows (R2). */
class RingPlayer(private val ctx: Context, private val uri: String) {
    private var ringtone: Ringtone? = null

    private fun vibrator(): Vibrator = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    fun start(mode: RingMode) {
        if (mode == RingMode.SILENT) return
        if (mode == RingMode.SOUND_AND_VIBRATE) {
            val u = if (uri.isBlank()) RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) else Uri.parse(uri)
            ringtone = RingtoneManager.getRingtone(ctx, u)?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                isLooping = true
                play()
            }
        }
        runCatching { vibrator().vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 800), 0)) }
    }

    fun stop() {
        runCatching { ringtone?.stop() }
        runCatching { vibrator().cancel() }
        ringtone = null
    }
}
