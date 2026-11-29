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

    /** What the next photo is for: the dash, a fuel receipt, or the manual's maintenance table. */
    private enum class PhotoMode { DASH, RECEIPT, PLAN }
    private var photoMode = PhotoMode.DASH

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
        withApiKey { if (camera) startCamera() else pickPhoto.launch("image/*") }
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
        // The camera app can push this screen out of memory: keep what the photo is for.
        savedInstanceState?.let { s ->
            s.getString("th_photo_mode")?.let { m -> runCatching { photoMode = PhotoMode.valueOf(m) } }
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
        pendingPhoto?.let { outState.putParcelable("th_pending_photo", it) }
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
        body.addView(button(getString(R.string.thplan_import)) { askPhotoSource(PhotoMode.PLAN) })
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
            // Today's Thai price for the chosen product (filled in off the main thread).
            val priceLine = text(getString(R.string.thprice_loading, ThaiFuelPrice.kind(this)), 12f, R.color.text_secondary)
            c.addView(priceLine)
            loadPrice { p -> priceLine.text = p?.let { getString(R.string.thprice_today, it.name, String.format(Locale.getDefault(), "%.2f", it.today)) }
                ?: getString(R.string.thprice_unavailable) }
            c.addView(row(
                button(getString(R.string.maint_refuel), filled = true) { askRefuel(null) },
                button(getString(R.string.threceipt_button)) { askPhotoSource(PhotoMode.RECEIPT) },
            ))
            c.addView(button(getString(R.string.thprice_kind)) { askFuelKind() })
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
        // Unit price: the receipt's own, else today's reference price.
        var unit: Double? = receipt?.pricePerLiter
        if (receipt != null) {
            hint.text = listOfNotNull(receipt.station, receipt.fuel,
                receipt.pricePerLiter?.let { String.format(Locale.getDefault(), "%.2f %s/L", it, Money.symbol()) }).joinToString(" · ")
        }
        if (unit == null) loadPrice { p ->
            if (p != null) {
                unit = p.today
                hint.text = getString(R.string.thprice_today, p.name, String.format(Locale.getDefault(), "%.2f", p.today)) +
                    "\n" + getString(R.string.thprice_autofill)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.maint_refuel)
            .setMessage(R.string.maint_refuel_dialog)
            .setView(padded(box))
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

    /** Rows read from the manual's table → confirm → they replace the plan (the rider's own tasks stay). */
    private fun showPlan(rows: List<DashReader.PlanRow>) {
        if (rows.isEmpty()) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.thplan_import).setMessage(R.string.thplan_empty)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val lines = rows.joinToString("\n") { r ->
            val parts = listOfNotNull(
                r.firstKm?.let { getString(R.string.maint_first_at, Maintenance.fmtKm(it.toDouble())) },
                r.everyKm?.let { getString(R.string.maint_every_km, Maintenance.fmtKm(it.toDouble())) },
                r.everyMonths?.let { getString(R.string.maint_every_months, it) },
            )
            "• ${r.name}: ${parts.joinToString(" · ")}"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.thplan_confirm_title)
            .setMessage(getString(R.string.thplan_confirm_msg) + "\n\n" + lines)
            .setPositiveButton(R.string.maint_plan_apply) { _, _ ->
                val plan = rows.mapIndexed { i, r ->
                    Maintenance.Task("manual_$i", r.name, r.everyKm, r.everyMonths, null, null, firstKm = r.firstKm)
                }
                Maintenance.applyPlan(this, plan)
                render()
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

    private fun handlePhoto(uri: Uri) {
        val key = DashReader.apiKey(this) ?: return askApiKey { handlePhoto(uri) }
        val mode = photoMode
        val bikeKey = Maintenance.load(this).bikeKey
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(when (mode) {
                PhotoMode.DASH -> R.string.thdash_reading
                PhotoMode.RECEIPT -> R.string.threceipt_reading
                PhotoMode.PLAN -> R.string.thplan_reading
            })
            .setView(padded(LinearProgressIndicator(this).apply { isIndeterminate = true }))
            .setCancelable(false)
            .show()
        thread(name = "dash-reader", isDaemon = true) {
            val result: Result<Any> = runCatching {
                val img = DashReader.encodeImage(this, uri)
                when (mode) {
                    PhotoMode.DASH -> DashReader.read(key, img)
                    PhotoMode.RECEIPT -> DashReader.readReceipt(key, img)
                    PhotoMode.PLAN -> DashReader.readPlan(key, img)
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
                            showReading(r)
                            render()
                        }
                        is DashReader.Receipt -> askRefuel(r)
                        is List<*> -> showPlan(r.filterIsInstance<DashReader.PlanRow>())
                    }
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
        const val EXTRA_ACTION = "th_action"
        const val ACTION_DASH_PHOTO = "dash_photo"
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, MaintenanceActivity::class.java))
    }
}
