// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import java.util.Locale

/**
 * RideScreen AA TH notifications built on [FuelTank] / [DashReader]:
 *  - low fuel: the estimate dropped under [LOW_PERCENT] → one alert per tank (per anchor), with
 *    "navigate to a station" (Google Maps turn-by-turn, which Android Auto shows on the dash);
 *  - dash photo nudge after a ride, at most once a day, so the odometer and fuel stay accurate.
 */
object FuelAlerts {
    private const val PREFS = "fuel_tank"
    private const val CHANNEL = "fuel_th"
    private const val ID_LOW = 4471
    private const val ID_PHOTO = 4472
    const val LOW_PERCENT = 20.0
    private const val PHOTO_MIN_TRIP_KM = 5.0
    private const val DAY_MS = 24 * 3600_000L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun photoNudgeOn(ctx: Context) = prefs(ctx).getBoolean("photo_nudge", true)
    fun setPhotoNudge(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("photo_nudge", on).apply()

    fun onTripSaved(ctx: Context, trip: Trip) {
        val app = ctx.applicationContext
        checkLowFuel(app)
        maybeNudgePhoto(app, trip.distanceKm)
    }

    /** Also called when connecting to the bike. */
    fun checkLowFuel(ctx: Context) {
        val app = ctx.applicationContext
        val book = Maintenance.load(app)
        val e = FuelTank.estimate(app, book) ?: return
        val pct = e.percent ?: return
        val key = "low_notified_${book.bikeKey}"
        if (pct >= LOW_PERCENT) return
        if (prefs(app).getLong(key, 0L) == e.anchorAt) return   // already told for this tank
        prefs(app).edit().putLong(key, e.anchorAt).apply()
        val loc = Locale.getDefault()
        val text = app.getString(
            R.string.thalert_low_text,
            String.format(loc, "%.1f", e.liters ?: 0.0),
            e.rangeKm?.let { Maintenance.fmtKm(it) } ?: "—",
        )
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(app.getString(R.string.thalert_nav_query))))
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val list = Intent(app, FuelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val n = NotificationCompat.Builder(app, channel(app))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(app.getString(R.string.thalert_low_title, String.format(loc, "%.0f", pct)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 71, list, PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, app.getString(R.string.thalert_nav), PendingIntent.getActivity(app, 72, nav, PendingIntent.FLAG_IMMUTABLE))
            .build()
        notify(app, ID_LOW, n)
        LogBus.log("[FUEL-TH] low fuel alert: ${"%.0f".format(pct)}%")
    }

    private fun maybeNudgePhoto(app: Context, tripKm: Double) {
        if (!photoNudgeOn(app) || tripKm < PHOTO_MIN_TRIP_KM) return
        if (DashReader.apiKey(app) == null) return
        val book = Maintenance.load(app)
        val now = System.currentTimeMillis()
        val lastRead = DashReader.lastReading(app, book.bikeKey)?.at ?: 0L
        if (now - lastRead < DAY_MS) return
        if (now - prefs(app).getLong("photo_nudged_at", 0L) < DAY_MS) return
        prefs(app).edit().putLong("photo_nudged_at", now).apply()
        val open = Intent(app, MaintenanceActivity::class.java)
            .putExtra(MaintenanceActivity.EXTRA_ACTION, MaintenanceActivity.ACTION_DASH_PHOTO)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val n = NotificationCompat.Builder(app, channel(app))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(app.getString(R.string.thalert_photo_title))
            .setContentText(app.getString(R.string.thalert_photo_text))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 73, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        notify(app, ID_PHOTO, n)
    }

    private fun channel(app: Context): String {
        app.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.thalert_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        return CHANNEL
    }

    private fun notify(app: Context, id: Int, n: android.app.Notification) {
        try {
            app.getSystemService(NotificationManager::class.java)?.notify(id, n)
        } catch (_: SecurityException) {
        }
    }
}
