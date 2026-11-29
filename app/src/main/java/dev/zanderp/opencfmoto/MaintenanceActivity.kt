// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA (fork of OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.app.DatePickerDialog
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import kotlin.concurrent.thread
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Maintenance logbook for the selected Garage bike (see [Maintenance]). Built in code: it's a list. */
class MaintenanceActivity : AppCompatActivity() {

    private lateinit var body: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var tabs: TabLayout
    private var tab = TAB_OVERVIEW

    // ---- Dash photo reader (RideScreen AA TH): camera or gallery → Claude reads the TFT.
    private var pendingPhoto: Uri? = null

    /** What the next photo is for: the dash, a fuel receipt, or the manual's maintenance table. */
    private enum class PhotoMode { DASH, RECEIPT, EXPIRY }
    private var photoMode = PhotoMode.DASH
    /** The task (tax / insurance) an EXPIRY photo is for. */
    private var expiryTaskId: String? = null

    /** Result of reading a tax disc / policy photo. */
    private class ExpiryRead(val date: java.time.LocalDate?)

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = pendingPhoto
        pendingPhoto = null
        if (ok && uri != null) handlePhoto(uri)
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) handlePhoto(uri)
    }

    private fun photo(mode: PhotoMode, camera: Boolean) {
        photoMode = mode
        if (camera) startCamera() else pickPhoto.launch("image/*")
    }

    /** Camera or gallery for [mode]. */
    private fun askPhotoSource(mode: PhotoMode) {
        MaterialAlertDialogBuilder(this)
            .setItems(arrayOf(getString(R.string.thdash_take_photo), getString(R.string.thdash_pick_photo))) { _, which ->
                photo(mode, camera = which == 0)
            }
            .show()
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera() else Toast.makeText(this, R.string.thdash_camera_denied, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Header (title + bike), tabs, then the scrolling tab content.
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.bg)) }
        header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        root.addView(header)
        tab = savedInstanceState?.getInt("th_tab", TAB_OVERVIEW) ?: intent.getIntExtra(EXTRA_TAB, TAB_OVERVIEW)
        tabs = TabLayout(this).apply {
            setBackgroundColor(color(R.color.bg))
            setTabTextColors(color(R.color.text_secondary), color(R.color.brand_gold))
            setSelectedTabIndicatorColor(color(R.color.brand_gold))
            tabMode = TabLayout.MODE_FIXED
            tabGravity = TabLayout.GRAVITY_FILL
            for (res in intArrayOf(R.string.thtab_overview, R.string.thtab_tasks, R.string.thtab_fuel)) addTab(newTab().setText(res))
        }
        root.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val scroll = ScrollView(this)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(28))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        tabs.getTabAt(tab)?.select()
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) {
                tab = t.position
                render()
                scroll.scrollTo(0, 0)
            }
            override fun onTabUnselected(t: TabLayout.Tab) {}
            override fun onTabReselected(t: TabLayout.Tab) {}
        })
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(SafeInsets.BARS)
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        // The camera app can push this screen out of memory: keep what the photo is for.
        savedInstanceState?.let { s ->
            s.getString("th_photo_mode")?.let { m -> runCatching { photoMode = PhotoMode.valueOf(m) } }
            expiryTaskId = s.getString("th_expiry_task")
            @Suppress("DEPRECATION")
            pendingPhoto = s.getParcelable("th_pending_photo")
        }
        // From the "take a dash photo" notification.
        if (savedInstanceState == null && intent?.getStringExtra(EXTRA_ACTION) == ACTION_DASH_PHOTO) {
            photo(PhotoMode.DASH, camera = true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("th_photo_mode", photoMode.name)
        outState.putInt("th_tab", tab)
        expiryTaskId?.let { outState.putString("th_expiry_task", it) }
        pendingPhoto?.let { outState.putParcelable("th_pending_photo", it) }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val book = Maintenance.load(this)
        FuelWidget.updateAll(this)   // keep the home-screen fuel widget in step with refuels / photos
        header.removeAllViews()
        header.addView(text(getString(R.string.maint_title), 24f, R.color.text_primary, font = R.font.archivo_black))
        BikeMemory.selected(this)?.let { header.addView(text(it.name, 13f, R.color.brand_gold)) }
        body.removeAllViews()
        when (tab) {
            TAB_TASKS -> renderTasks(book)
            TAB_FUEL -> renderFuel(book)
            else -> renderOverview(book)
        }
    }

    private fun selectTab(i: Int) {
        tabs.getTabAt(i)?.select()
    }

    // ---------------------------------------------------------------- tab: overview

    private fun renderOverview(book: Maintenance.Book) {
        // Odometer.
        card { c ->
            c.addView(label("🏍️  " + getString(R.string.maint_odometer)))
            val odo = book.odometer
            c.addView(text(odo?.let { Maintenance.fmtKm(it) } ?: getString(R.string.maint_odometer_unset), if (odo != null) 34f else 15f,
                R.color.text_primary, bold = odo != null, font = if (odo != null) R.font.archivo_black else null))
            c.addView(text(getString(R.string.maint_odometer_hint), 12f, R.color.text_secondary))
            c.addView(row(
                button(getString(R.string.maint_fix_km)) { askOdometer(book.odometer) },
                button(getString(R.string.thdash_take_photo), filled = true) { photo(PhotoMode.DASH, camera = true) },
            ))
        }

        // Fuel + next service, side by side.
        val loc = Locale.getDefault()
        val est = FuelTank.estimate(this, book)
        val pct = est?.percent
        val fuelSub = est?.liters?.let { l ->
            String.format(loc, "≈ %.1f L", l) + (est.rangeKm?.let { " · " + Maintenance.fmtKm(it) } ?: "")
        } ?: getString(R.string.thtank_tap_setup)
        val urgent = runCatching { Maintenance.mostUrgent(this) }.getOrNull()
        tileRow(
            tile("⛽  " + getString(R.string.thtank_title), pct?.let { String.format(loc, "%.0f%%", it) } ?: "—", 30f,
                fuelSub, pct, fuelColor(pct)) { selectTab(TAB_FUEL) },
            tile("🔧  " + getString(R.string.thnext_service), urgent?.task?.name ?: getString(R.string.thall_ok_short), 16f,
                urgent?.let { Maintenance.statusText(this, it) } ?: "", urgent?.let { it.fraction * 100.0 },
                levelColor(urgent?.level)) { selectTab(TAB_TASKS) },
        )

        // Dash photo → AI reading.
        card { c ->
            c.addView(label("📷  " + getString(R.string.thdash_title)))
            val last = DashReader.lastReading(this, book.bikeKey)
            if (last != null) {
                c.addView(text(readingSummary(last), 14f, R.color.text_primary))
                c.addView(text(getString(R.string.thdash_last_at,
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(last.at))),
                    12f, R.color.text_secondary))
            } else {
                c.addView(text(getString(R.string.thdash_hint), 12f, R.color.text_secondary))
            }
            c.addView(row(
                button(getString(R.string.thdash_take_photo), filled = true) { photo(PhotoMode.DASH, camera = true) },
                button(getString(R.string.thdash_pick_photo)) { photo(PhotoMode.DASH, camera = false) },
            ))
            c.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = getString(R.string.thalert_photo_switch)
                isChecked = FuelAlerts.photoNudgeOn(this@MaintenanceActivity)
                setTextColor(color(R.color.text_secondary))
                setOnCheckedChangeListener { _, on -> FuelAlerts.setPhotoNudge(this@MaintenanceActivity, on) }
                layoutParams = lp().apply { topMargin = dp(6) }
            })
        }

        // Tyre pressures over time.
        tyreCard(book)
    }

    // ---------------------------------------------------------------- tyres

    private fun tyreCard(book: Maintenance.Book) {
        val entries = TyreLog.list(this, book.bikeKey)
        val warn = TyreLog.check(entries)
        val loc = Locale.getDefault()
        fun p(v: Double?) = v?.let { String.format(loc, "%.1f", it) } ?: "—"
        val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        card { c ->
            c.addView(label("🛞  " + getString(R.string.thtyre_title)))
            val last = entries.maxByOrNull { it.at }
            if (last == null) {
                c.addView(text(getString(R.string.thtyre_empty), 13f, R.color.text_secondary))
            } else {
                c.addView(text(getString(R.string.thtyre_now, p(last.front), p(last.rear), last.unit), 20f,
                    if (warn != null) R.color.status_error else R.color.text_primary, bold = true))
                c.addView(text(df.format(Date(last.at)), 12f, R.color.text_secondary))
            }
            if (warn != null) c.addView(text(tyreWarningText(warn), 13f, R.color.status_error).apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(6)
            })
            val history = entries.sortedByDescending { it.at }.drop(1).take(4)
            if (history.isNotEmpty()) c.addView(text(history.joinToString("\n") {
                "${df.format(Date(it.at))}  ·  ${p(it.front)} / ${p(it.rear)} ${it.unit}"
            }, 12f, R.color.text_secondary).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(6) })
            c.addView(button(getString(R.string.thtyre_add)) { askTyres(book, last?.unit) })
        }
    }

    private fun tyreWarningText(w: TyreLog.Warning): String {
        val loc = Locale.getDefault()
        val parts = listOfNotNull(
            w.frontDrop?.let { getString(R.string.thtyre_front_low, String.format(loc, "%.0f", it * 100), String.format(loc, "%.1f", w.frontUsual)) },
            w.rearDrop?.let { getString(R.string.thtyre_rear_low, String.format(loc, "%.0f", it * 100), String.format(loc, "%.1f", w.rearUsual)) },
        )
        return "⚠️ " + parts.joinToString(" · ") + "\n" + getString(R.string.thtyre_check)
    }

    private fun askTyres(book: Maintenance.Book, lastUnit: String?) {
        val front = number(null, getString(R.string.thtyre_front), decimal = true)
        val rear = number(null, getString(R.string.thtyre_rear), decimal = true)
        val units = arrayOf("psi", "bar", "kPa")
        var unit = TyreLog.unit(lastUnit)
        val unitBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = unit
            setOnClickListener {
                unit = units[(units.indexOf(unit) + 1) % units.size]
                text = unit
            }
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(front); addView(rear); addView(unitBtn) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thtyre_add)
            .setView(padded(box))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val f = front.text.toString().replace(',', '.').toDoubleOrNull()
                val r = rear.text.toString().replace(',', '.').toDoubleOrNull()
                if (f != null || r != null) {
                    TyreLog.add(this, book.bikeKey, TyreLog.Entry(System.currentTimeMillis(), f, r, unit))
                    render()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- tax / insurance expiry

    /** Tax disc and compulsory insurance (and the insurance renewal task) can take a real expiry date. */
    private fun hasExpiry(t: Maintenance.Task) = t.id == "itv" || t.id == "insurance"

    /** The date a months-based task falls due: last done + its months. */
    private fun dueDate(t: Maintenance.Task): java.time.LocalDate? {
        val last = t.lastAt ?: return null
        val months = t.everyMonths ?: return null
        return java.time.Instant.ofEpochMilli(last).atZone(java.time.ZoneId.systemDefault()).toLocalDate().plusMonths(months.toLong())
    }

    /** Sets the task so it falls due on [date]: last done = date − its months (12 if none). */
    private fun setExpiry(t: Maintenance.Task, date: java.time.LocalDate) {
        val months = t.everyMonths ?: 12
        val lastAt = date.minusMonths(months.toLong()).atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        Maintenance.updateTask(this, t.copy(lastAt = lastAt, everyMonths = months))
        Toast.makeText(this, getString(R.string.thexpiry_saved,
            DateFormat.getDateInstance(DateFormat.LONG).format(Date(date.atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()))),
            Toast.LENGTH_LONG).show()
        render()
    }

    private fun pickExpiry(t: Maintenance.Task, preset: java.time.LocalDate?) {
        val d = preset ?: dueDate(t) ?: java.time.LocalDate.now().plusYears(1)
        DatePickerDialog(this, { _, y, m, day -> setExpiry(t, java.time.LocalDate.of(y, m + 1, day)) },
            d.year, d.monthValue - 1, d.dayOfMonth).apply {
            setTitle(if (preset != null) R.string.thexpiry_check else R.string.thexpiry_set)
        }.show()
    }

    private fun expiryPhoto(t: Maintenance.Task) {
        expiryTaskId = t.id
        askPhotoSource(PhotoMode.EXPIRY)
    }

    // ---------------------------------------------------------------- tab: tasks

    private fun renderTasks(book: Maintenance.Book) {
        val tasks = book.tasks.filter { it.enabled }.sortedByDescending { Maintenance.status(book, it).fraction }
        for (t in tasks) {
            val s = Maintenance.status(book, t)
            val col = levelColor(s.level)
            card { c ->
                val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                head.addView(text(t.name, 16f, R.color.text_primary, bold = true),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(pill(levelLabel(s.level), col))
                c.addView(head)
                c.addView(text(Maintenance.statusText(this, s), 13f, col))
                if (s.level != Maintenance.Level.UNKNOWN) c.addView(bar(s.fraction * 100.0, col, 6))
                if (hasExpiry(t)) dueDate(t)?.let { due ->
                    c.addView(text(getString(R.string.thexpiry_on,
                        DateFormat.getDateInstance(DateFormat.LONG).format(Date(due.atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()))),
                        14f, R.color.text_primary, bold = true))
                }
                c.addView(text(intervalText(t), 12f, R.color.text_secondary))
                c.addView(row(
                    button(getString(R.string.maint_done), filled = true) { askDone(t, book.odometer) },
                    button(getString(R.string.maint_edit)) { editTask(t, book) },
                ))
                if (hasExpiry(t)) c.addView(row(
                    button(getString(R.string.thexpiry_photo)) { expiryPhoto(t) },
                    button(getString(R.string.thexpiry_set)) { pickExpiry(t, null) },
                ))
            }
        }
        body.addView(section("🗂️  " + getString(R.string.thplan_manage)))
        card { c ->
            c.addView(button(getString(R.string.maint_add_task)) { editTask(null, book) })
        }
        history(book, fuel = false)
    }

    // ---------------------------------------------------------------- tab: fuel

    private fun renderFuel(book: Maintenance.Book) {
        val loc = Locale.getDefault()
        // Tank gauge.
        val est = FuelTank.estimate(this, book)
        card { c ->
            c.addView(label("⛽  " + getString(R.string.thtank_title)))
            val pct = est?.percent
            if (pct != null) {
                c.addView(text(String.format(loc, "%.0f%%", pct), 40f, fuelColor(pct), font = R.font.archivo_black))
                c.addView(bar(pct, fuelColor(pct), 12))
            }
            c.addView(text(tankText(book, est), if (pct != null) 15f else 13f, R.color.text_primary, bold = pct != null))
            est?.let { c.addView(text(tankBasis(it), 12f, R.color.text_secondary)) }
            c.addView(button(getString(R.string.thtank_settings)) { askTank(book) })
        }
        // Refuel actions.
        body.addView(row(
            button(getString(R.string.maint_refuel), filled = true) { askRefuel(null) },
            button(getString(R.string.threceipt_button)) { askPhotoSource(PhotoMode.RECEIPT) },
        ))
        // Today's Thai price for the chosen product (filled in off the main thread).
        card { c ->
            c.addView(label("🏷️  " + getString(R.string.thprice_title)))
            val priceLine = text(getString(R.string.thprice_loading, ThaiFuelPrice.kind(this)), 15f, R.color.text_primary, bold = true)
            c.addView(priceLine)
            loadPrice { p ->
                priceLine.text = p?.let { getString(R.string.thprice_today, it.name, String.format(loc, "%.2f", it.today)) }
                    ?: getString(R.string.thprice_unavailable)
            }
            c.addView(button(getString(R.string.thprice_kind)) { askFuelKind() })
        }
        // Real consumption.
        card { c ->
            c.addView(label("📈  " + getString(R.string.thcons_title)))
            val cons = Maintenance.consumption(book)
            c.addView(text(
                if (cons == null) getString(R.string.maint_fuel_need_two)
                else getString(R.string.maint_fuel_stats, String.format(loc, "%.2f", cons.first),
                    cons.second?.let { Money.perKm(it) } ?: "—", cons.third),
                15f, R.color.text_primary, bold = cons != null,
            ))
            c.addView(text(getString(R.string.maint_fuel_hint), 12f, R.color.text_secondary))
        }
        history(book, fuel = true)
    }

    // ---------------------------------------------------------------- shared pieces

    private fun history(book: Maintenance.Book, fuel: Boolean) {
        val log = book.log.filter { (it.kind == "fuel") == fuel }.sortedByDescending { it.at }.take(20)
        if (log.isEmpty()) return
        body.addView(section("🕘  " + getString(R.string.maint_history)))
        val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        card { c ->
            log.forEachIndexed { i, e ->
                val what = if (e.kind == "fuel") {
                    String.format(Locale.getDefault(), "%.2f L", e.liters ?: 0.0) + (e.euros?.let { " · " + Money.fmt(it) } ?: "")
                } else {
                    (book.tasks.firstOrNull { it.id == e.taskId }?.name ?: e.taskId.orEmpty()) + " · " + Maintenance.fmtKm(e.km)
                }
                val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                line.addView(text(what, 14f, R.color.text_primary), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                line.addView(text(df.format(Date(e.at)), 12f, R.color.text_secondary).apply { gravity = Gravity.END })
                line.setPadding(0, dp(6), 0, dp(6))
                c.addView(line)
                if (i < log.size - 1) c.addView(View(this).apply {
                    setBackgroundColor(color(R.color.outline))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                })
            }
        }
    }

    private fun levelColor(level: Maintenance.Level?) = when (level) {
        Maintenance.Level.DUE -> R.color.status_error
        Maintenance.Level.SOON -> R.color.status_busy
        Maintenance.Level.OK -> R.color.status_live
        else -> R.color.text_secondary
    }

    private fun levelLabel(level: Maintenance.Level) = getString(when (level) {
        Maintenance.Level.DUE -> R.string.thlevel_due
        Maintenance.Level.SOON -> R.string.thlevel_soon
        Maintenance.Level.OK -> R.string.thlevel_ok
        Maintenance.Level.UNKNOWN -> R.string.thlevel_unknown
    })

    private fun fuelColor(pct: Double?) = when {
        pct == null -> R.color.text_secondary
        pct < FuelAlerts.LOW_PERCENT -> R.color.status_error
        pct < 40 -> R.color.status_busy
        else -> R.color.status_live
    }

    /** Thick rounded progress bar, [pct] 0–100. */
    private fun bar(pct: Double, colorRes: Int, thicknessDp: Int) = LinearProgressIndicator(this).apply {
        max = 100
        progress = pct.coerceIn(0.0, 100.0).toInt()
        setIndicatorColor(color(colorRes))
        trackColor = color(R.color.surface_high)
        trackThickness = dp(thicknessDp)
        trackCornerRadius = dp(thicknessDp)
        layoutParams = lp().apply { topMargin = dp(8); bottomMargin = dp(4) }
    }

    /** Small rounded status label. */
    private fun pill(s: String, colorRes: Int) = TextView(this).apply {
        text = s
        textSize = 11f
        setTextColor(color(R.color.on_brand))
        setPadding(dp(10), dp(3), dp(10), dp(3))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(color(colorRes))
        }
    }

    /** Tappable summary tile for the overview row. */
    private fun tile(title: String, value: String, valueSize: Float, sub: String, pct: Double?, colorRes: Int, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_stat_tile)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            setOnClickListener { onClick() }
            addView(label(title))
            addView(text(value, valueSize, if (pct != null) colorRes else R.color.text_primary,
                bold = true, font = if (valueSize >= 24f) R.font.archivo_black else null).apply { maxLines = 2 })
            if (pct != null) addView(bar(pct, colorRes, 6))
            if (sub.isNotBlank()) addView(text(sub, 12f, R.color.text_secondary).apply { maxLines = 3 })
        }

    private fun tileRow(vararg tiles: View) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lp().apply { topMargin = dp(10) }
        }
        tiles.forEachIndexed { i, v ->
            r.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) marginStart = dp(10) })
        }
        body.addView(r)
    }

    private fun intervalText(t: Maintenance.Task): String {
        val parts = ArrayList<String>()
        t.firstKm?.let { parts += getString(R.string.maint_first_at, Maintenance.fmtKm(it.toDouble())) }
        t.everyKm?.let {
            parts += getString(if (t.firstKm != null) R.string.maint_then_every_km else R.string.maint_every_km,
                Maintenance.fmtKm(it.toDouble()))
        }
        t.everyMonths?.let { parts += getString(R.string.maint_every_months, it) }
        val last = ArrayList<String>()
        t.lastKm?.let { last += Maintenance.fmtKm(it) }
        t.lastAt?.let { last += DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
        return parts.joinToString(" · ") + if (last.isNotEmpty()) "\n" + getString(R.string.maint_last, last.joinToString(" · ")) else ""
    }

    // ---------------------------------------------------------------- dialogs

    private fun askOdometer(current: Double?) {
        val input = number(current?.let { String.format(Locale.ROOT, "%.0f", it) }, getString(R.string.maint_odometer_input))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maint_fix_km)
            .setMessage(R.string.maint_odometer_dialog)
            .setView(padded(input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().replace(',', '.').toDoubleOrNull()?.let { Maintenance.setOdometer(this, it); render() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askDone(t: Maintenance.Task, odo: Double?) {
        val input = number(odo?.let { String.format(Locale.ROOT, "%.0f", it) }, getString(R.string.maint_odometer_input))
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.maint_done_title, t.name))
            .setMessage(R.string.maint_done_dialog)
            .setView(padded(input))
            .setPositiveButton(R.string.maint_done) { _, _ ->
                Maintenance.markDone(this, t.id, input.text.toString().replace(',', '.').toDoubleOrNull())
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askPlan125() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maint_plan_125)
            .setMessage(R.string.maint_plan_125_msg)
            .setPositiveButton(R.string.maint_plan_apply) { _, _ ->
                Maintenance.applyPlan(this, Maintenance.zontes125Plan(this))
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Refuel dialog, optionally pre-filled from a receipt photo. With today's Thai price known, either
     * field fills the other: "เติม 100 บาท" → litres, or litres → baht.
     */
    private fun askRefuel(receipt: DashReader.Receipt?) {
        val loc = Locale.ROOT
        val liters = number(receipt?.liters?.let { String.format(loc, "%.2f", it) }, getString(R.string.maint_liters), decimal = true)
        val euros = number(receipt?.amount?.let { String.format(loc, "%.2f", it) }, getString(R.string.maint_euros), decimal = true)
        val hint = text("", 12f, R.color.text_secondary)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(liters); addView(euros); addView(hint) }
        // A receipt that didn't give both numbers: offer what the OCR read; a tap fills the focused
        // field (or the first empty one).
        if (receipt != null && (receipt.liters == null || receipt.amount == null)) {
            box.addView(text(getString(R.string.threceipt_pick), 12f, R.color.text_secondary).apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
            })
            val nums = DashReader.numbersIn(receipt.raw).filter { it > 0 && it < 10_000 }
            if (nums.isNotEmpty()) box.addView(numberChips(nums) { v ->
                val target = when {
                    euros.hasFocus() -> euros
                    liters.hasFocus() -> liters
                    liters.text.isNullOrBlank() -> liters
                    else -> euros
                }
                target.setText(String.format(Locale.ROOT, "%.2f", v))
            })
            rawText(receipt.raw)?.let { box.addView(it) }
        }
        // Unit price: the receipt's own, else today's reference price.
        var unit: Double? = receipt?.pricePerLiter
        val receiptLine = receipt?.let {
            listOfNotNull(it.station, it.fuel,
                it.pricePerLiter?.let { p -> String.format(Locale.getDefault(), "%.2f %s/L", p, Money.symbol()) }).joinToString(" · ")
        }.orEmpty()
        hint.text = receiptLine
        if (unit == null) loadPrice { p ->
            if (p != null) {
                unit = p.today
                hint.text = listOf(receiptLine, getString(R.string.thprice_today, p.name, String.format(Locale.getDefault(), "%.2f", p.today)),
                    getString(R.string.thprice_autofill)).filter { it.isNotBlank() }.joinToString("\n")
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maint_refuel)
            .setMessage(R.string.maint_refuel_dialog)
            .setView(scrollable(padded(box)))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                var l = liters.text.toString().replace(',', '.').toDoubleOrNull()
                var amount = euros.text.toString().replace(',', '.').toDoubleOrNull()
                val u = unit
                if (u != null && u > 0) {
                    if ((l == null || l <= 0) && amount != null && amount > 0) l = amount / u
                    else if (amount == null && l != null && l > 0) amount = l * u
                }
                if (l == null || l <= 0) {
                    Toast.makeText(this, R.string.maint_liters_needed, Toast.LENGTH_SHORT).show()
                } else {
                    Maintenance.addRefuel(this, l, amount)
                    render()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Today's price for the chosen product, delivered on the main thread (null when unavailable). */
    private fun loadPrice(onPrice: (ThaiFuelPrice.Price?) -> Unit) {
        thread(name = "th-fuel-price", isDaemon = true) {
            val p = runCatching { ThaiFuelPrice.board(this)?.let { ThaiFuelPrice.priceFor(it, ThaiFuelPrice.kind(this)) } }.getOrNull()
            runOnUiThread { if (!isFinishing && !isDestroyed) onPrice(p) }
        }
    }

    private fun askFuelKind() {
        thread(name = "th-fuel-kinds", isDaemon = true) {
            val board = runCatching { ThaiFuelPrice.board(this) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val prices = board?.prices.orEmpty()
                if (prices.isEmpty()) {
                    Toast.makeText(this, R.string.thprice_unavailable, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val current = ThaiFuelPrice.priceFor(board!!, ThaiFuelPrice.kind(this))
                val labels = prices.map { String.format(Locale.getDefault(), "%s · %.2f %s", it.name, it.today, Money.symbol()) }.toTypedArray()
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.thprice_kind)
                    .setSingleChoiceItems(labels, prices.indexOf(current)) { d, which ->
                        ThaiFuelPrice.setKind(this, prices[which].name)
                        d.dismiss()
                        render()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** Edit (or, with [t] null, create) a task: name, intervals, and when it was last done. */
    private fun editTask(t: Maintenance.Task?, book: Maintenance.Book) {
        val name = EditText(this).apply { setText(t?.name.orEmpty()); hint = getString(R.string.maint_task_name) }
        val first = number(t?.firstKm?.toString(), getString(R.string.maint_first_km))
        val km = number(t?.everyKm?.toString(), getString(R.string.maint_interval_km))
        val months = number(t?.everyMonths?.toString(), getString(R.string.maint_interval_months))
        val lastKm = number(t?.lastKm?.let { String.format(Locale.ROOT, "%.0f", it) }, getString(R.string.maint_last_km))
        var lastAt: Long? = t?.lastAt
        val lastDate = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        fun showDate() {
            lastDate.text = getString(R.string.maint_last_date) + ": " +
                (lastAt?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) } ?: "—")
        }
        showDate()
        lastDate.setOnClickListener {
            val c = Calendar.getInstance().apply { timeInMillis = lastAt ?: System.currentTimeMillis() }
            DatePickerDialog(this, { _, y, m, d ->
                lastAt = Calendar.getInstance().apply { set(y, m, d, 12, 0, 0) }.timeInMillis
                showDate()
            }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            listOf(name, first, km, months, lastKm, lastDate).forEach { addView(it) }
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(if (t == null) R.string.maint_add_task else R.string.maint_edit)
            .setMessage(R.string.maint_interval_hint)
            .setView(padded(box))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val n = name.text.toString().trim()
                val k = km.text.toString().toIntOrNull()?.takeIf { it > 0 }
                val mo = months.text.toString().toIntOrNull()?.takeIf { it > 0 }
                val lk = lastKm.text.toString().replace(',', '.').toDoubleOrNull()
                val fk = first.text.toString().toIntOrNull()?.takeIf { it > 0 }
                if (n.isBlank() || (k == null && mo == null && fk == null)) {
                    Toast.makeText(this, R.string.maint_task_invalid, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (t == null) Maintenance.addTask(this, n, k, mo, fk)
                else Maintenance.updateTask(this, t.copy(name = n, everyKm = k, everyMonths = mo, lastKm = lk, lastAt = lastAt, firstKm = fk))
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (t != null) dlg.setNeutralButton(R.string.maint_delete) { _, _ ->
            Maintenance.deleteTask(this, t.id)
            render()
        }
        dlg.show()
    }

    // ---------------------------------------------------------------- fuel tank

    private fun tankText(book: Maintenance.Book, est: FuelTank.Estimate?): String {
        val loc = Locale.getDefault()
        if (FuelTank.capacity(this, book.bikeKey) == null) return getString(R.string.thtank_need_capacity)
        if (est == null) return getString(R.string.thtank_need_anchor)
        if (est.liters == null || est.percent == null) return getString(R.string.thtank_need_consumption, String.format(loc, "%.0f", est.kmSince))
        val range = est.rangeKm?.let { getString(R.string.thtank_range, Maintenance.fmtKm(it)) }.orEmpty()
        return getString(R.string.thtank_now, String.format(loc, "%.1f", est.liters), String.format(loc, "%.0f", est.percent)) + range
    }

    private fun tankBasis(e: FuelTank.Estimate): String {
        val loc = Locale.getDefault()
        val since = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.anchorAt))
        val base = getString(if (e.fromDash) R.string.thtank_basis_dash else R.string.thtank_basis_fill, since, String.format(loc, "%.0f", e.kmSince))
        val cons = e.consumption?.let { " · " + getString(R.string.thtank_basis_cons, String.format(loc, "%.2f", it)) }.orEmpty()
        return base + cons + "\n" + getString(R.string.thtank_disclaimer)
    }

    private fun askTank(book: Maintenance.Book) {
        val cap = number(FuelTank.capacity(this, book.bikeKey)?.let { String.format(Locale.ROOT, "%.1f", it) }, getString(R.string.thtank_capacity), decimal = true)
        val cons = number(FuelTank.consumptionOverride(this, book.bikeKey)?.let { String.format(Locale.ROOT, "%.2f", it) }, getString(R.string.thtank_consumption), decimal = true)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(cap); addView(cons) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thtank_settings)
            .setMessage(R.string.thtank_settings_msg)
            .setView(padded(box))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                FuelTank.save(this, book.bikeKey,
                    cap.text.toString().replace(',', '.').toDoubleOrNull(),
                    cons.text.toString().replace(',', '.').toDoubleOrNull())
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- dash reader

    private fun startCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCamera()
        } else {
            // The app declares CAMERA (QR scanner), so Android refuses the camera intent until it is granted.
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchCamera() {
        val dir = File(cacheDir, "dash").apply { mkdirs() }
        val file = File(dir, "dash_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        pendingPhoto = uri
        runCatching { takePhoto.launch(uri) }.onFailure {
            pendingPhoto = null
            Toast.makeText(this, R.string.thdash_err_image, Toast.LENGTH_SHORT).show()
        }
    }

    private fun handlePhoto(uri: Uri) {

        val mode = photoMode
        val bikeKey = Maintenance.load(this).bikeKey
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(when (mode) {
                PhotoMode.DASH -> R.string.thdash_reading
                PhotoMode.RECEIPT -> R.string.threceipt_reading
                PhotoMode.EXPIRY -> R.string.thexpiry_reading
            })
            .setView(padded(LinearProgressIndicator(this).apply { isIndeterminate = true }))
            .setCancelable(false)
            .show()
        thread(name = "dash-reader", isDaemon = true) {
            val result: Result<Any> = runCatching {
                when (mode) {
                    PhotoMode.DASH -> DashReader.read(this, uri)
                    PhotoMode.RECEIPT -> DashReader.readReceipt(this, uri)
                    // Thai documents: OpenThai rows, plus ML Kit lines for numeric dates.
                    PhotoMode.EXPIRY -> {
                        val rows = runCatching { ThaiOcr.read(this, uri) }.getOrDefault(emptyList()) +
                            runCatching { DashReader.recognize(this, uri) }.getOrDefault(emptyList())
                        LogBus.log("[EXPIRY] ${rows.size} rows")
                        ExpiryRead(ThaiDates.expiry(rows))
                    }
                }
            }
            runOnUiThread {
                progress.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { r ->
                    // Photos taken here are only needed for the request.
                    File(cacheDir, "dash").listFiles()?.forEach { it.delete() }
                    when (r) {
                        is DashReader.Reading -> {
                            DashReader.saveReading(this, bikeKey, r.copy(appKm = Maintenance.load(this).appKm))
                            if (r.tyreFront != null || r.tyreRear != null) {
                                TyreLog.add(this, bikeKey, TyreLog.Entry(r.at, r.tyreFront, r.tyreRear, TyreLog.unit(r.tyreUnit)))
                            }
                            showReading(r)
                            render()
                        }
                        is DashReader.Receipt -> askRefuel(r)
                        is ExpiryRead -> {
                            val t = Maintenance.load(this).tasks.firstOrNull { it.id == expiryTaskId }
                            if (t != null) {
                                if (r.date == null) Toast.makeText(this, R.string.thexpiry_not_found, Toast.LENGTH_LONG).show()
                                pickExpiry(t, r.date)
                            }
                        }
                    }
                }.onFailure { e ->
                    val res = (e as? DashReader.ReadError)?.messageRes ?: R.string.thdash_err_ocr
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.thdash_title)
                        .setMessage(getString(res))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun readingSummary(r: DashReader.Reading): String {
        val loc = Locale.getDefault()
        val lines = ArrayList<String>()
        r.odometerKm?.let { lines += getString(R.string.thdash_odo, Maintenance.fmtKm(it)) }
        r.tripKm?.let { lines += getString(R.string.thdash_trip, String.format(loc, "%.1f km", it)) }
        val fuel = when {
            r.fuelBars != null && r.fuelBarsTotal != null -> "${r.fuelBars}/${r.fuelBarsTotal}" +
                (r.fuelPercent?.let { String.format(loc, " (~%.0f%%)", it) } ?: "")
            r.fuelPercent != null -> String.format(loc, "~%.0f%%", r.fuelPercent)
            else -> null
        }
        fuel?.let { lines += getString(R.string.thdash_fuel, it) }
        r.rangeKm?.let { lines += getString(R.string.thdash_range, Maintenance.fmtKm(it)) }
        if (r.tyreFront != null || r.tyreRear != null) {
            fun p(v: Double?) = v?.let { String.format(loc, "%.1f", it) } ?: "—"
            lines += getString(R.string.thdash_tyres, p(r.tyreFront), p(r.tyreRear), r.tyreUnit.orEmpty())
        }
        if (r.notes.isNotBlank()) lines += r.notes
        return if (lines.isEmpty()) getString(R.string.thdash_nothing) else lines.joinToString("\n")
    }

    /** Shows what was read; the odometer goes into the logbook only after the rider confirms it. */
    private fun showReading(r: DashReader.Reading) {
        val odo = number(r.odometerKm?.let { String.format(Locale.ROOT, "%.0f", it) }, getString(R.string.maint_odometer_input))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(readingSummary(r), 14f, R.color.text_primary))
            // Tyre pressure noticeably below the usual: say so right away.
            if (r.tyreFront != null || r.tyreRear != null) {
                TyreLog.check(TyreLog.list(this@MaintenanceActivity, Maintenance.load(this@MaintenanceActivity).bikeKey))?.let { w ->
                    addView(text(tyreWarningText(w), 13f, R.color.status_error).apply {
                        (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
                    })
                }
            }
            // The odometer is always editable; when it wasn't found, the numbers the OCR saw are offered.
            addView(text(getString(if (r.odometerKm != null) R.string.thdash_confirm_odo else R.string.thdash_pick_odo),
                12f, R.color.text_secondary).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
            addView(odo)
            if (r.odometerKm == null) {
                val candidates = DashReader.numbersIn(r.raw).filter { it >= 10 && it == Math.floor(it) }.sortedDescending()
                if (candidates.isNotEmpty()) addView(numberChips(candidates) { v -> odo.setText(String.format(Locale.ROOT, "%.0f", v)) })
            }
            rawText(r.raw)?.let { addView(it) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thdash_result_title)
            .setView(scrollable(padded(box)))
            .setNegativeButton(R.string.thdash_close, null)
            .setPositiveButton(R.string.thdash_use_odo) { _, _ ->
                odo.text.toString().replace(',', '.').toDoubleOrNull()?.let { Maintenance.setOdometer(this, it); render() }
            }
            .show()
    }

    /** A row of tappable numbers (what the OCR read), for the rider to pick the right one. */
    private fun numberChips(values: List<Double>, onPick: (Double) -> Unit): View {
        val loc = Locale.getDefault()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        values.take(12).forEach { v ->
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (v == Math.floor(v)) String.format(loc, "%.0f", v) else String.format(loc, "%.2f", v)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { onPick(v) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
            layoutParams = lp().apply { topMargin = dp(6) }
        }
    }

    /** "What the photo said" (first lines), so a miss can be understood or reported. */
    private fun rawText(raw: List<String>): View? {
        if (raw.isEmpty()) return null
        return text(getString(R.string.thocr_raw) + "\n" + raw.take(14).joinToString("\n"), 11f, R.color.text_secondary).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
            setTextIsSelectable(true)
        }
    }

    private fun scrollable(v: View) = ScrollView(this).apply { addView(v) }

    // ---------------------------------------------------------------- view helpers

    private fun card(fill: (LinearLayout) -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_stat_tile)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = lp().apply { topMargin = dp(10) }
        }
        fill(c)
        body.addView(c)
    }

    private fun section(s: String) = label(s).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(22) }

    private fun label(s: String) = text(s.uppercase(Locale.getDefault()), 12f, R.color.text_secondary).apply {
        letterSpacing = 0.08f
    }

    private fun text(s: String, size: Float, colorRes: Int, bold: Boolean = false, font: Int? = null) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color(colorRes))
        font?.let { typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MaintenanceActivity, it) }
        if (bold && font == null) setTypeface(typeface, Typeface.BOLD)
        layoutParams = lp().apply { topMargin = dp(2) }
    }

    private fun button(s: String, filled: Boolean = false, onClick: () -> Unit) =
        MaterialButton(
            this, null,
            if (filled) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = s
            setOnClickListener { onClick() }
            layoutParams = lp().apply { topMargin = dp(8) }
        }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        views.forEachIndexed { i, v ->
            v.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(8)
                topMargin = dp(8)
            }
            addView(v)
        }
    }

    private fun number(value: String?, hintText: String, decimal: Boolean = false) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
        hint = hintText
        value?.let { setText(it) }
    }

    private fun padded(v: View) = LinearLayout(this).apply {
        setPadding(dp(22), dp(4), dp(22), 0)
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    companion object {
        private const val TAB_OVERVIEW = 0
        private const val TAB_TASKS = 1
        const val TAB_FUEL = 2
        /** Which tab to open (the fuel widget opens the Fuel tab). */
        const val EXTRA_TAB = "th_tab"
        const val EXTRA_ACTION = "th_action"
        const val ACTION_DASH_PHOTO = "dash_photo"
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, MaintenanceActivity::class.java))
    }
}
