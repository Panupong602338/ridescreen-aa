// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import java.util.Locale

/**
 * The rider's own money (refuel cost, cost per km). Thai phones (language th or region TH) get
 * baht, everyone else keeps the original euro. Fuel-station prices from the Spanish ministry feed
 * are not the rider's money and stay in euro (see FuelActivity).
 */
object Money {
    fun symbol(locale: Locale = Locale.getDefault()): String =
        if (locale.language.equals("th", true) || locale.country.equals("TH", true)) "฿" else "€"

    /** e.g. "120.00 ฿" / "12.30 €". */
    fun fmt(value: Double, decimals: Int = 2, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "%.${decimals}f %s", value, symbol(locale))

    /** e.g. "0.850 ฿/km". */
    fun perKm(value: Double, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "%.3f %s/km", value, symbol(locale))
}
