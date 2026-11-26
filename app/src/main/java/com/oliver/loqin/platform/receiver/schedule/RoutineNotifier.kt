/*
 * Loq In
 * Copyright (C) 2026 Loq In Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.oliver.loqin.platform.receiver.schedule

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.ui.MainActivity

/** Posts user-configured notifications from routine "Show notification" steps. */
object RoutineNotifier {

    private const val CHANNEL_ID = "loqin_routine_alerts"
    private const val NOTIF_ID_BASE = 24000

    fun show(context: Context, schedule: ScheduleStore.Schedule, message: String) {
        val ctx = context.applicationContext
        val body = message.trim()
        if (body.isEmpty()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                AppLogStore.append(ctx, "Routine", "notify_skipped id=${schedule.id} reason=no_permission")
                return
            }
        }
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
            AppLogStore.append(ctx, "Routine", "notify_skipped id=${schedule.id} reason=notifications_disabled")
            return
        }

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.routine_notif_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = ctx.getString(R.string.routine_notif_channel_desc)
        }
        nm.createNotificationChannel(channel)

        val title = schedule.title.trim().ifBlank { ctx.getString(R.string.routine_type) }
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            ctx,
            NOTIF_ID_BASE + (schedule.id % 1000),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.notifications_24)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching {
            NotificationManagerCompat.from(ctx).notify(NOTIF_ID_BASE + (schedule.id % 1000), notif)
            AppLogStore.append(ctx, "Routine", "notify_sent id=${schedule.id}")
        }.onFailure {
            AppLogStore.append(ctx, "Routine", "notify_failed id=${schedule.id} error=${it.javaClass.simpleName}")
        }
    }
}
