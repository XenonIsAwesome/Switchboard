package xenonisawesome.switchboard.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.app.Person
import androidx.core.content.ContextCompat
import xenonisawesome.switchboard.CallActivity
import xenonisawesome.switchboard.MainActivity
import xenonisawesome.switchboard.R
import xenonisawesome.switchboard.core.AgentMessage
import xenonisawesome.switchboard.core.CallerDetails

object Harness {
    /** One bundled logo per known harness ID; an unknown ID shows the generic agent icon. */
    fun logo(harness: String): Int = when (harness.lowercase()) {
        "claude-code", "claude" -> R.drawable.harness_claude_code
        "opencode" -> R.drawable.harness_opencode
        "codex" -> R.drawable.harness_codex
        "antigravity" -> R.drawable.harness_antigravity
        else -> R.drawable.harness_generic
    }

    fun bitmap(ctx: Context, harness: String, size: Int = 128): Bitmap {
        val d = ContextCompat.getDrawable(ctx, logo(harness))!!
        if (d is BitmapDrawable) return Bitmap.createScaledBitmap(d.bitmap, size, size, true)
        val bg = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bg)
        c.drawColor(0xFF1F2B31.toInt())
        val inset = size / 5
        val ratio = d.intrinsicWidth.toFloat() / d.intrinsicHeight
        val w = if (ratio >= 1) size - 2 * inset else ((size - 2 * inset) * ratio).toInt()
        val h = if (ratio >= 1) ((size - 2 * inset) / ratio).toInt() else size - 2 * inset
        d.setBounds((size - w) / 2, (size - h) / 2, (size + w) / 2, (size + h) / 2)
        d.draw(c)
        return bg
    }
}

object Notifications {
    const val CH_CALLS = "calls"             // incoming calls: the app plays the ringtone itself
    const val CH_ONGOING = "ongoing"         // active call and Persistent mode
    const val CH_MESSAGES = "agent_messages" // popups for messages agents leave (D7): its own channel, no ringtone
    const val CH_MESSAGES_QUIET = "agent_messages_quiet"
    const val ID_CALL = 41
    const val ID_ONGOING = 42
    const val ACTION_ANSWER = "xenonisawesome.switchboard.ANSWER"
    const val ACTION_DECLINE = "xenonisawesome.switchboard.DECLINE"
    const val ACTION_HANGUP = "xenonisawesome.switchboard.HANGUP"

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null); enableVibration(false); lockscreenVisibility = Notification.VISIBILITY_PUBLIC; setBypassDnd(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_ONGOING, "Active call and connection", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_MESSAGES, "Agent messages", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Messages agents leave after a declined call"
        })
        nm.createNotificationChannel(NotificationChannel(CH_MESSAGES_QUIET, "Agent messages (outside your available hours)", NotificationManager.IMPORTANCE_LOW))
    }

    private fun activity(ctx: Context, code: Int, action: String?): PendingIntent {
        val i = Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (action != null) i.action = action
        return PendingIntent.getActivity(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun broadcast(ctx: Context, code: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(ctx, code, Intent(ctx, CallActionReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** R7: a call-style notification a connected wearable can recognise as a real call. */
    fun incomingCall(ctx: Context, d: CallerDetails): Notification {
        val title = d.model.ifBlank { "Agent" }
        val text = d.topic.ifBlank { "Incoming agent call" }
        val full = activity(ctx, 1, null)
        val answer = activity(ctx, 2, ACTION_ANSWER)
        val decline = broadcast(ctx, 3, ACTION_DECLINE)
        val icon = Harness.bitmap(ctx, d.harness)
        return if (Build.VERSION.SDK_INT >= 31) {
            val person = Person.Builder().setName(title).setIcon(android.graphics.drawable.Icon.createWithBitmap(icon)).setImportant(true).build()
            Notification.Builder(ctx, CH_CALLS).setSmallIcon(R.drawable.ic_stat_call).setContentTitle(title).setContentText(text).setSubText(d.session)
                .setStyle(Notification.CallStyle.forIncomingCall(person, decline, answer)).setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(full, true).setOngoing(true).setLargeIcon(icon).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(full).setTimeoutAfter(d.ringTimeout * 1000L + 2000).build()
        } else {
            Notification.Builder(ctx, CH_CALLS).setSmallIcon(R.drawable.ic_stat_call).setContentTitle(title).setContentText(text).setSubText(d.session)
                .setCategory(Notification.CATEGORY_CALL).setFullScreenIntent(full, true).setOngoing(true).setLargeIcon(icon)
                .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(full)
                .addAction(Notification.Action.Builder(null, "Decline", decline).build())
                .addAction(Notification.Action.Builder(null, "Answer", answer).build()).build()
        }
    }

    fun ongoingCall(ctx: Context, d: CallerDetails): Notification {
        val title = d.model.ifBlank { "Agent" }
        val open = activity(ctx, 4, null)
        val hang = broadcast(ctx, 5, ACTION_HANGUP)
        return if (Build.VERSION.SDK_INT >= 31) {
            val person = Person.Builder().setName(title).build()
            Notification.Builder(ctx, CH_ONGOING).setSmallIcon(R.drawable.ic_stat_call).setContentTitle(title).setSubText(d.session)
                .setStyle(Notification.CallStyle.forOngoingCall(person, hang)).setCategory(Notification.CATEGORY_CALL).setOngoing(true)
                .setContentIntent(open).setUsesChronometer(true).build()
        } else {
            Notification.Builder(ctx, CH_ONGOING).setSmallIcon(R.drawable.ic_stat_call).setContentTitle(title).setContentText("Call in progress").setSubText(d.session)
                .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Hang up", hang).build()).build()
        }
    }

    fun persistent(ctx: Context): Notification =
        Notification.Builder(ctx, CH_ONGOING).setSmallIcon(R.drawable.ic_stat_call).setContentTitle("Switchboard is listening for calls")
            .setContentText("Persistent connection mode").setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(ctx, 6, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()

    /** D7: heads-up popup: title is the model, subtext the session, large icon the harness logo, expanded body the full text. */
    fun message(ctx: Context, m: AgentMessage, quiet: Boolean) {
        val open = PendingIntent.getActivity(ctx, m.id.hashCode(), Intent(ctx, MainActivity::class.java).setAction("open_message").putExtra("messageId", m.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, if (quiet) CH_MESSAGES_QUIET else CH_MESSAGES).setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(m.model.ifBlank { "Agent" }).setContentText(m.text).setSubText(m.session).setLargeIcon(Harness.bitmap(ctx, m.harness))
            .setStyle(Notification.BigTextStyle().bigText(m.text)).setContentIntent(open).setAutoCancel(true).setCategory(Notification.CATEGORY_MESSAGE).build()
        ctx.getSystemService(NotificationManager::class.java).notify(m.id.hashCode(), n)
    }

    fun cancel(ctx: Context, id: Int) = ctx.getSystemService(NotificationManager::class.java).cancel(id)
}
