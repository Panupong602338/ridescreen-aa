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
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Maintenance logbook for the selected Garage bike (see [Maintenance]). Built in code: it's a list. */
class MaintenanceActivity : AppCompatActivity() {

    private lateinit var body: LinearLayout

    // ---- Dash photo reader (RideScreen AA TH): camera or gallery → Claude reads the TFT.
    private var pendingPhoto: Uri? = null

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = pendingPhoto
        pendingPhoto = null
        if (ok && uri != null) readDash(uri)
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) readDash(uri)
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera() else Toast.makeText(this, R.string.thdash_camera_denied, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val scroll = ScrollView(this).apply { setBackgroundColor(color(R.color.bg)) }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(28))
        }
        scroll.addView(body)
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val b = insets.getInsets(SafeInsets.BARS)
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        body.removeAllViews()
        val book = Maintenance.load(this)
        val bike = BikeMemory.selected(this)

        body.addView(text(getString(R.string.maint_title), 22f, R.color.text_primary, bold = true))
        bike?.let { body.addView(text(it.name, 13f, R.color.brand_orange)) }

        // Odometer.
        card { c ->
            c.addView(label(getString(R.string.maint_odometer)))
            val odo = book.odometer
            c.addView(text(odo?.let { Maintenance.fmtKm(it) } ?: getString(R.string.maint_odometer_unset), if (odo != null) 30f else 15f,
                R.color.text_primary, bold = odo != null, font = if (odo != null) R.font.archivo_black else null))
            c.addView(text(getString(R.string.maint_odometer_hint), 12f, R.color.text_secondary))
            c.addView(button(getString(R.string.maint_fix_km)) { askOdometer(book.odometer) })
        }

        // Dash photo → AI reading.
        card { c ->
            c.addView(label(getString(R.string.thdash_title)))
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
                button(getString(R.string.thdash_take_photo), filled = true) { withApiKey { startCamera() } },
                button(getString(R.string.thdash_pick_photo)) { withApiKey { pickPhoto.launch("image/*") } },
            ))
            c.addView(button(getString(R.string.thdash_api_key)) { askApiKey(null) })
        }

        // Tasks.
        body.addView(section(getString(R.string.maint_tasks)))
        for (t in book.tasks.filter { it.enabled }.sortedByDescending { Maintenance.status(book, it).fraction }) {
            val s = Maintenance.status(book, t)
            card { c ->
                c.addView(text(t.name, 16f, R.color.text_primary, bold = true))
                val col = when (s.level) {
                    Maintenance.Level.DUE -> R.color.status_error
                    Maintenance.Level.SOON -> R.color.status_busy
                    Maintenance.Level.OK -> R.color.status_live
                    Maintenance.Level.UNKNOWN -> R.color.text_secondary
                }
                c.addView(text(Maintenance.statusText(this, s), 13f, col))
                if (s.level != Maintenance.Level.UNKNOWN) {
                    c.addView(LinearProgressIndicator(this).apply {
                        max = 100
                        progress = (s.fraction * 100).toInt()
                        setIndicatorColor(color(col))
                        trackColor = color(R.color.surface_high)
                        layoutParams = lp().apply { topMargin = dp(6) }
                    })
                }
                c.addView(text(intervalText(t), 12f, R.color.text_secondary))
                c.addView(row(
                    button(getString(R.string.maint_done), filled = true) { askDone(t, book.odometer) },
                    button(getString(R.string.maint_edit)) { editTask(t, book) },
                ))
            }
        }
        body.addView(button(getString(R.string.maint_add_task)) { editTask(null, book) })
        body.addView(button(getString(R.string.maint_plan_125)) { askPlan125() })

        // Fuel.
        body.addView(section(getString(R.string.maint_fuel)))
        card { c ->
            // Fuel in the tank (estimate, RideScreen AA TH).
            val est = FuelTank.estimate(this, book)
            c.addView(text(tankText(book, est), if (est?.liters != null) 18f else 13f,
                if (est?.percent != null && est.percent < 20) R.color.status_error else R.color.text_primary,
                bold = est?.liters != null))
            est?.let { c.addView(text(tankBasis(it), 12f, R.color.text_secondary)) }
            c.addView(button(getString(R.string.thtank_settings)) { askTank(book) })
            val cons = Maintenance.consumption(book)
            c.addView(text(
                if (cons == null) getString(R.string.maint_fuel_need_two)
                else getString(R.string.maint_fuel_stats, String.format(Locale.getDefault(), "%.2f", cons.first),
                    cons.second?.let { Money.perKm(it) } ?: "—", cons.third),
                14f, R.color.text_primary,
            ))
            c.addView(text(getString(R.string.maint_fuel_hint), 12f, R.color.text_secondary))
            c.addView(button(getString(R.string.maint_refuel), filled = true) { askRefuel() })
        }

        // History.
        val log = book.log.sortedByDescending { it.at }.take(20)
        if (log.isNotEmpty()) {
            body.addView(section(getString(R.string.maint_history)))
            val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
            for (e in log) {
                val what = when (e.kind) {
                    "fuel" -> "⛽ " + String.format(Locale.getDefault(), "%.2f L", e.liters ?: 0.0) +
                        (e.euros?.let { " · " + Money.fmt(it) } ?: "")
                    else -> "🔧 " + (book.tasks.firstOrNull { it.id == e.taskId }?.name ?: e.taskId.orEmpty()) +
                        " · " + Maintenance.fmtKm(e.km)
                }
                body.addView(text("${df.format(Date(e.at))} — $what", 13f, R.color.text_secondary))
            }
        }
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

    private fun askRefuel() {
        val liters = number(null, getString(R.string.maint_liters), decimal = true)
        val euros = number(null, getString(R.string.maint_euros), decimal = true)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(liters); addView(euros) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maint_refuel)
            .setMessage(R.string.maint_refuel_dialog)
            .setView(padded(box))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val l = liters.text.toString().replace(',', '.').toDoubleOrNull()
                if (l == null || l <= 0) {
                    Toast.makeText(this, R.string.maint_liters_needed, Toast.LENGTH_SHORT).show()
                } else {
                    Maintenance.addRefuel(this, l, euros.text.toString().replace(',', '.').toDoubleOrNull())
                    render()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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

    private fun withApiKey(then: () -> Unit) {
        if (DashReader.apiKey(this) != null) then() else askApiKey(then)
    }

    private fun askApiKey(then: (() -> Unit)?) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "sk-ant-…"
            setText(DashReader.apiKey(this@MaintenanceActivity).orEmpty())
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thdash_api_key)
            .setMessage(R.string.thdash_api_key_msg)
            .setView(padded(input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                DashReader.setApiKey(this, input.text.toString())
                if (DashReader.apiKey(this) != null) then?.invoke()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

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

    private fun readDash(uri: Uri) {
        val key = DashReader.apiKey(this) ?: return askApiKey { readDash(uri) }
        val bikeKey = Maintenance.load(this).bikeKey
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thdash_reading)
            .setView(padded(LinearProgressIndicator(this).apply { isIndeterminate = true }))
            .setCancelable(false)
            .show()
        thread(name = "dash-reader", isDaemon = true) {
            val result = runCatching { DashReader.read(key, DashReader.encodeImage(this, uri)) }
            runOnUiThread {
                progress.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { r ->
                    DashReader.saveReading(this, bikeKey, r.copy(appKm = Maintenance.load(this).appKm))
                    // Photos taken here are only needed for the request.
                    File(cacheDir, "dash").listFiles()?.forEach { it.delete() }
                    showReading(r)
                    render()
                }.onFailure { e ->
                    val res = (e as? DashReader.ReadError)?.messageRes ?: R.string.thdash_err_service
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
            if (r.odometerKm != null) {
                addView(text(getString(R.string.thdash_confirm_odo), 12f, R.color.text_secondary).apply {
                    (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
                })
                addView(odo)
            }
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thdash_result_title)
            .setView(padded(box))
            .setNegativeButton(R.string.thdash_close, null)
        if (r.odometerKm != null) dlg.setPositiveButton(R.string.thdash_use_odo) { _, _ ->
            odo.text.toString().replace(',', '.').toDoubleOrNull()?.let { Maintenance.setOdometer(this, it); render() }
        }
        dlg.show()
    }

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
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, MaintenanceActivity::class.java))
    }
}
