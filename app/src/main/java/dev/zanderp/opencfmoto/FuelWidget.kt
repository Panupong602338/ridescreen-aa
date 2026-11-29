// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Home-screen widget: estimated fuel in the tank ([FuelTank]): %, a gauge, litres and range.
 * Refreshed after every saved ride ([FuelAlerts.onTripSaved]) and whenever Maintenance is shown
 * (refuels, dash photos, tank settings), plus Android's own 30-minute update.
 * Tap → Maintenance, Fuel tab.
 */
class FuelWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        render(ctx.applicationContext, mgr, ids)
    }

    companion object {
        fun updateAll(ctx: Context) {
            val app = ctx.applicationContext
            val mgr = AppWidgetManager.getInstance(app) ?: return
            val ids = runCatching { mgr.getAppWidgetIds(ComponentName(app, FuelWidget::class.java)) }.getOrNull() ?: return
            if (ids.isNotEmpty()) render(app, mgr, ids)
        }

        private fun render(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val e = runCatching { FuelTank.estimate(ctx, Maintenance.load(ctx)) }.getOrNull()
            val loc = Locale.getDefault()
            val pct = e?.percent
            val colorRes = when {
                pct == null -> R.color.text_secondary
                pct < FuelAlerts.LOW_PERCENT -> R.color.status_error
                pct < 40 -> R.color.status_busy
                else -> R.color.status_live
            }
            val open = PendingIntent.getActivity(
                ctx, 75,
                Intent(ctx, MaintenanceActivity::class.java)
                    .putExtra(MaintenanceActivity.EXTRA_TAB, MaintenanceActivity.TAB_FUEL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            for (id in ids) {
                val v = RemoteViews(ctx.packageName, R.layout.widget_fuel)
                v.setTextViewText(R.id.fw_title, ctx.getString(R.string.thwidget_title))
                v.setTextViewText(R.id.fw_pct, pct?.let { String.format(loc, "%.0f%%", it) } ?: "—")
                v.setTextColor(R.id.fw_pct, ContextCompat.getColor(ctx, colorRes))
                v.setProgressBar(R.id.fw_bar, 100, (pct ?: 0.0).toInt().coerceIn(0, 100), false)
                v.setTextViewText(R.id.fw_sub, when {
                    e?.liters != null -> String.format(loc, "≈ %.1f L", e.liters) +
                        (e.rangeKm?.let { " · " + Maintenance.fmtKm(it) } ?: "")
                    FuelTank.capacity(ctx, Maintenance.load(ctx).bikeKey) == null -> ctx.getString(R.string.thtank_tap_setup)
                    else -> ctx.getString(R.string.thwidget_need_fill)
                })
                v.setOnClickPendingIntent(R.id.fw_root, open)
                mgr.updateAppWidget(id, v)
            }
        }
    }
}
