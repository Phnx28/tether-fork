package app.tether.link

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tether.R
import app.tether.TetherApp
import app.tether.ui.MainActivity

/**
 * The 15-minute inexact alarm that is the only trigger left when the LinkService process is gone.
 *
 * It checks only that LinkService is alive. Helper probing stays in [HelperBridge] and its
 * supervisor. The alarm is cleared by a reboot and by force-stop; every process start, boot
 * and successful pairing re-arms it, so it is a best-effort path rather than a 30 s guarantee.
 */
object LinkWatchdog {
    private const val INTERVAL_MS = 15 * 60 * 1000L
    private const val REQUEST_CODE = 9002
    private const val NOTIF_WATCHDOG = 32

    fun schedule(context: Context) {
        val app = context.applicationContext as? TetherApp ?: return
        if (!app.prefs.getBoolean("adb_paired", false)) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, LinkWatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + INTERVAL_MS, pi)
        } catch (t: Throwable) {
            Log.w("Tether", "watchdog alarm not armed", t)
        }
    }

    fun refused(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val pi = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, TetherApp.CH_SETUP)
            .setSmallIcon(R.drawable.ic_tether)
            .setContentTitle(context.getString(R.string.notif_watchdog_title))
            .setContentText(context.getString(R.string.notif_watchdog_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIF_WATCHDOG, n) }
    }

    fun clear(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_WATCHDOG) }
    }
}

/** Explicit PendingIntent receiver: no intent filter, not exported. */
class LinkWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (LinkService.running == null) {
            if (!LinkService.start(context)) {
                LinkWatchdog.refused(context)
            } else {
                LinkWatchdog.clear(context)
            }
        } else {
            LinkWatchdog.clear(context)
        }
        LinkWatchdog.schedule(context)
    }
}
