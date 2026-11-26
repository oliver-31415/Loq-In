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

package com.oliver.loqin.feature.schedule

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.google.android.gms.location.LocationServices
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.PhoneMode
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.RoutineLogic.Condition
import com.oliver.loqin.data.prefs.ScheduleRuntimeStore
import com.oliver.loqin.data.prefs.SchedulePlanner
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.platform.phonemode.PhoneModeController
import com.oliver.loqin.platform.receiver.location.LocationTriggerMonitor
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import com.oliver.loqin.theme.AccentColor
import com.oliver.loqin.theme.CustomAccentApplier
import com.oliver.loqin.ui.EdgeToEdgeUtils
import com.oliver.loqin.ui.RuleTileStyle
import com.oliver.loqin.ui.SegmentedToggleUi
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.ui.dialog.styleLoqInDialogButtons
import com.oliver.loqin.ui.widgets.ListGroupLayout
import com.oliver.loqin.util.TimeFormatPrefs
import java.util.Locale

/**
 * Builds a routine: "If" a set of conditions (a time window, a place, a Wi-Fi network, a
 * Bluetooth device) all or any match, "Then" a profile is turned on (or protection off) until
 * they stop matching. Stored as a [ScheduleStore.Schedule] with `routine = true`, so priority,
 * the list and the schedule receiver treat it like any other schedule.
 */
class RoutineEditorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SCHEDULE_ID = "extra_routine_schedule_id"
        const val EXTRA_PROFILE = "extra_routine_profile"

        fun intent(context: Context, scheduleId: Int?, profile: String?): Intent =
            Intent(context, RoutineEditorActivity::class.java).apply {
                if (scheduleId != null) putExtra(EXTRA_SCHEDULE_ID, scheduleId)
                if (!profile.isNullOrBlank()) putExtra(EXTRA_PROFILE, profile)
            }

        private const val STATE = "routine_state"
    }

    private var existing: ScheduleStore.Schedule? = null

    // Draft. One of each condition at most (RoutineLogic.MAX_CONDITIONS).
    private var matchAny = false
    private var timeOn = false
    private var daysMask = RoutineLogic.ALL_DAYS_MASK
    private var startMinutes = 9 * 60
    private var endMinutes = 17 * 60
    private var placeOn = false
    private var placeLat = 0.0
    private var placeLng = 0.0
    private var placeLabel: String? = null
    private var placeRadius = 250
    private var placeAway = false
    private var wifiSsid: String? = null
    private var btName: String? = null
    private var btAddress: String? = null
    private var profile = ""
    private var turnOn = true
    private val phoneModes = LinkedHashSet<PhoneMode>()

    private lateinit var groupConditions: ListGroupLayout
    private lateinit var groupThen: ListGroupLayout
    private lateinit var cardGate: View
    private lateinit var gateSummary: TextView
    private lateinit var btnAll: MaterialButton
    private lateinit var btnAny: MaterialButton
    private lateinit var endsText: TextView
    private lateinit var editName: TextInputEditText

    private var onMapPicked: ((Double, Double, String?) -> Unit)? = null
    private val pickOnMap = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val lat = data.getDoubleExtra(LocationMapPickerActivity.EXTRA_LATITUDE, Double.NaN)
        val lng = data.getDoubleExtra(LocationMapPickerActivity.EXTRA_LONGITUDE, Double.NaN)
        if (lat.isNaN() || lng.isNaN()) return@registerForActivityResult
        onMapPicked?.invoke(lat, lng, data.getStringExtra(LocationMapPickerActivity.EXTRA_LABEL))
    }

    private var afterPermissions: (() -> Unit)? = null
    private val requestPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        afterPermissions?.invoke()
        afterPermissions = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeUtils.applyAccentTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_routine_editor)
        CustomAccentApplier.applyIfNeeded(this)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        EdgeToEdgeUtils.setupClassic(activity = this, toolbar = toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.setBackgroundColor(AccentColor.getToolbarBackgroundColor(this))

        groupConditions = findViewById(R.id.groupRoutineConditions)
        groupThen = findViewById(R.id.groupRoutineThen)
        cardGate = findViewById(R.id.cardRoutineGate)
        gateSummary = findViewById(R.id.tvRoutineGateSummary)
        btnAll = findViewById(R.id.btnRoutineAll)
        btnAny = findViewById(R.id.btnRoutineAny)
        endsText = findViewById(R.id.tvRoutineEnds)
        editName = findViewById(R.id.editRoutineName)

        val id = intent.getIntExtra(EXTRA_SCHEDULE_ID, -1)
        existing = ScheduleStore.getAll(this).firstOrNull { it.id == id && it.routine }
        supportActionBar?.setTitle(if (existing != null) R.string.routine_edit_title else R.string.routine_new_title)
        loadDraft(existing)
        savedInstanceState?.getBundle(STATE)?.let(::restoreDraft)

        findViewById<MaterialButtonToggleGroup>(R.id.toggleRoutineGate).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            matchAny = checkedId == R.id.btnRoutineAny
            renderGate()
        }
        findViewById<MaterialButton>(R.id.btnSaveRoutine).setOnClickListener { save() }
        render()
    }

    // ------------------------------------------------------------------ draft

    private fun loadDraft(s: ScheduleStore.Schedule?) {
        profile = intent.getStringExtra(EXTRA_PROFILE)?.takeIf { it.isNotBlank() }
            ?: s?.profile?.takeIf { it.isNotBlank() }
            ?: ProfileStore.getCurrent(this) ?: ""
        if (s == null) return
        editName.setText(s.title)
        matchAny = s.matchAny
        timeOn = s.routineTime
        if (s.routineTime) {
            daysMask = s.daysMask
            startMinutes = s.startMinutes
            endMinutes = s.endMinutes
        }
        if (s.isLocationSchedule()) {
            placeOn = true
            placeLat = s.locationLat ?: 0.0
            placeLng = s.locationLng ?: 0.0
            placeLabel = s.locationLabel
            placeRadius = s.locationRadiusMeters
            placeAway = s.placeAway
        }
        wifiSsid = s.wifiSsid?.takeIf { it.isNotBlank() }
        btName = s.btDeviceName?.takeIf { it.isNotBlank() }
        btAddress = s.btDeviceAddress?.takeIf { it.isNotBlank() }
        turnOn = s.action != ScheduleStore.Action.DISABLE_AND_ENABLE
        phoneModes += s.phoneModes
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle(STATE, Bundle().apply {
            putBoolean("matchAny", matchAny)
            putBoolean("timeOn", timeOn)
            putInt("daysMask", daysMask)
            putInt("start", startMinutes)
            putInt("end", endMinutes)
            putBoolean("placeOn", placeOn)
            putDouble("lat", placeLat)
            putDouble("lng", placeLng)
            putString("label", placeLabel)
            putInt("radius", placeRadius)
            putBoolean("away", placeAway)
            putString("ssid", wifiSsid)
            putString("btName", btName)
            putString("btAddress", btAddress)
            putString("profile", profile)
            putBoolean("turnOn", turnOn)
            putStringArrayList("modes", ArrayList(phoneModes.map { it.name }))
        })
    }

    private fun restoreDraft(b: Bundle) {
        matchAny = b.getBoolean("matchAny")
        timeOn = b.getBoolean("timeOn")
        daysMask = b.getInt("daysMask", daysMask)
        startMinutes = b.getInt("start", startMinutes)
        endMinutes = b.getInt("end", endMinutes)
        placeOn = b.getBoolean("placeOn")
        placeLat = b.getDouble("lat")
        placeLng = b.getDouble("lng")
        placeLabel = b.getString("label")
        placeRadius = b.getInt("radius", placeRadius)
        placeAway = b.getBoolean("away")
        wifiSsid = b.getString("ssid")
        btName = b.getString("btName")
        btAddress = b.getString("btAddress")
        profile = b.getString("profile") ?: profile
        turnOn = b.getBoolean("turnOn", true)
        phoneModes.clear()
        b.getStringArrayList("modes")?.mapNotNullTo(phoneModes) { runCatching { PhoneMode.valueOf(it) }.getOrNull() }
    }

    private fun conditions(): List<Condition> = buildList {
        if (timeOn) add(Condition.TIME)
        if (placeOn) add(Condition.PLACE)
        if (!wifiSsid.isNullOrBlank()) add(Condition.WIFI)
        if (!btName.isNullOrBlank() || !btAddress.isNullOrBlank()) add(Condition.BLUETOOTH)
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        renderGate()
        renderConditions()
        renderThen()
    }

    private fun renderGate() {
        // Time is a filter, not a gate input (RoutineLogic), so the gate needs two other conditions.
        val gated = conditions().count { it != Condition.TIME }
        cardGate.isVisible = gated >= 2
        SegmentedToggleUi.apply(this, listOf(btnAll, btnAny), if (matchAny) R.id.btnRoutineAny else R.id.btnRoutineAll)
        gateSummary.setText(
            when {
                timeOn && matchAny -> R.string.routine_gate_any_time_summary
                timeOn -> R.string.routine_gate_all_time_summary
                matchAny -> R.string.routine_gate_any_summary
                else -> R.string.routine_gate_all_summary
            }
        )
        endsText.setText(if (turnOn) R.string.routine_ends_on else R.string.routine_ends_off)
    }

    private fun renderConditions() {
        groupConditions.removeAllViews()
        for (c in conditions()) {
            groupConditions.addView(
                row(
                    iconRes = conditionIcon(c),
                    title = conditionValue(c),
                    subtitle = getString(conditionLabel(c)),
                    onClick = { editCondition(c) },
                    trailing = removeButton(c),
                )
            )
        }
        val missing = Condition.entries.filterNot { it in conditions() }
        if (missing.isNotEmpty()) {
            groupConditions.addView(
                row(
                    iconRes = R.drawable.add_24,
                    title = getString(R.string.routine_add_condition),
                    subtitle = null,
                    onClick = { addCondition(missing) },
                    accentTitle = true,
                )
            )
        }
    }

    private fun renderThen() {
        groupThen.removeAllViews()
        groupThen.addView(
            row(
                iconRes = if (turnOn) R.drawable.lock_24 else R.drawable.lock_open_24,
                title = getString(if (turnOn) R.string.routine_then_on else R.string.routine_then_off),
                subtitle = getString(R.string.routine_then_action_label),
                onClick = { pickAction() },
            )
        )
        groupThen.addView(
            row(
                iconRes = R.drawable.account_box_24,
                title = profile.ifBlank { getString(R.string.routine_profile_none) },
                subtitle = getString(R.string.routine_then_profile_label),
                onClick = { pickProfile() },
            )
        )
        if (turnOn && PhoneMode.supported().isNotEmpty()) groupThen.addView(phoneModesRow())
    }

    private fun phoneModesRow(): View {
        val res = resources
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(
                res.getDimensionPixelSize(R.dimen.row_padding_start),
                res.getDimensionPixelSize(R.dimen.row_padding_vertical),
                res.getDimensionPixelSize(R.dimen.row_padding_end),
                res.getDimensionPixelSize(R.dimen.row_padding_vertical),
            )
        }
        box.addView(TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowTitle)
            setText(R.string.phone_modes_title)
        })
        box.addView(TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowSummary)
            setText(R.string.routine_phone_modes_sub)
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) })
        val chips = ChipGroup(this).apply { chipSpacingHorizontal = dp(8) }
        val iconSize = 18 * res.displayMetrics.density
        for (mode in PhoneMode.supported()) {
            val chip = Chip(this).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(context, null, 0, R.style.LoqIn_DayChip))
                text = getString(phoneModeLabelRes(mode))
                isCheckable = true
                isCheckedIconVisible = false
                setTypeface(typeface, Typeface.BOLD)
                chipIcon = ContextCompat.getDrawable(context, phoneModeIconRes(mode))
                isChipIconVisible = true
                chipIconSize = iconSize
                iconStartPadding = 2 * res.displayMetrics.density
                textStartPadding = 6 * res.displayMetrics.density
                isChecked = mode in phoneModes
            }
            colorChip(chip)
            chip.chipIconTint = chip.textColors
            chip.setOnCheckedChangeListener { _, checked ->
                if (checked) phoneModes += mode else phoneModes -= mode
                if (phoneModes.isNotEmpty() && !PhoneModeController.hasPolicyAccess(this)) {
                    runCatching { startActivity(PhoneModeController.policyAccessIntent()) }
                }
            }
            chips.addView(chip)
        }
        box.addView(chips, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        return box
    }

    // ------------------------------------------------------------------ conditions

    private fun conditionIcon(c: Condition): Int = when (c) {
        Condition.TIME -> R.drawable.alarm_24
        Condition.PLACE -> R.drawable.location_on_24
        Condition.WIFI -> R.drawable.wifi_24
        Condition.BLUETOOTH -> R.drawable.bluetooth_24
    }

    private fun conditionLabel(c: Condition): Int = when (c) {
        Condition.TIME -> R.string.routine_cond_time
        Condition.PLACE -> if (placeAway) R.string.routine_cond_place_away else R.string.routine_cond_place_at
        Condition.WIFI -> R.string.routine_cond_wifi
        Condition.BLUETOOTH -> R.string.routine_cond_bt
    }

    private fun conditionValue(c: Condition): String = when (c) {
        Condition.TIME -> RoutineText.timeWindow(this, daysMask, startMinutes, endMinutes)
        Condition.PLACE -> getString(
            R.string.routine_place_value_fmt,
            placeLabel?.takeIf { it.isNotBlank() } ?: String.format(Locale.US, "%.4f, %.4f", placeLat, placeLng),
            placeRadius,
        )
        Condition.WIFI -> wifiSsid.orEmpty()
        Condition.BLUETOOTH -> btName ?: btAddress.orEmpty()
    }

    private fun removeButton(c: Condition): View =
        ImageButton(this).apply {
            setImageResource(R.drawable.close_24)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.foqos_on_surface_variant))
            val ripple = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            contentDescription = getString(R.string.routine_remove_condition_fmt, getString(conditionLabel(c)))
            setOnClickListener {
                when (c) {
                    Condition.TIME -> timeOn = false
                    Condition.PLACE -> placeOn = false
                    Condition.WIFI -> wifiSsid = null
                    Condition.BLUETOOTH -> {
                        btName = null
                        btAddress = null
                    }
                }
                render()
            }
        }

    private fun addCondition(missing: List<Condition>) {
        val labels = missing.map { c ->
            getString(
                when (c) {
                    Condition.TIME -> R.string.routine_cond_time
                    Condition.PLACE -> R.string.routine_cond_place
                    Condition.WIFI -> R.string.routine_cond_wifi
                    Condition.BLUETOOTH -> R.string.routine_cond_bt
                }
            )
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_add_condition)
            .setItems(labels) { _, which -> editCondition(missing[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun editCondition(c: Condition) {
        when (c) {
            Condition.TIME -> editTime()
            Condition.PLACE -> editPlace()
            Condition.WIFI -> editWifi()
            Condition.BLUETOOTH -> editBluetooth()
        }
    }

    private fun editTime() {
        var days = if (timeOn) daysMask else (1 or 2 or 4 or 8 or 16)
        var start = startMinutes
        var end = endMinutes
        val box = dialogBox()
        // One row of seven day pills, as in the schedule editor.
        val chips = layoutInflater.inflate(R.layout.view_routine_days, box, false)
        val accent = AccentColor.getAccentColorInt(this)
        val onAccent = if (AccentColor.prefersDarkText(accent)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        val surface = ContextCompat.getColor(this, R.color.foqos_surface)
        val onSurface = ContextCompat.getColor(this, R.color.foqos_on_surface)
        fun paint(btn: MaterialButton) {
            btn.backgroundTintList = ColorStateList.valueOf(if (btn.isChecked) accent else surface)
            btn.setTextColor(if (btn.isChecked) onAccent else onSurface)
        }
        for ((bit, id) in listOf(
            ScheduleStore.Days.MON to R.id.dayMon,
            ScheduleStore.Days.TUE to R.id.dayTue,
            ScheduleStore.Days.WED to R.id.dayWed,
            ScheduleStore.Days.THU to R.id.dayThu,
            ScheduleStore.Days.FRI to R.id.dayFri,
            ScheduleStore.Days.SAT to R.id.daySat,
            ScheduleStore.Days.SUN to R.id.daySun,
        )) {
            val btn = chips.findViewById<MaterialButton>(id)
            btn.isChecked = days and bit != 0
            paint(btn)
            // Checkable buttons toggle before onClick runs.
            btn.setOnClickListener {
                days = if (btn.isChecked) days or bit else days and bit.inv()
                paint(btn)
            }
        }
        box.addView(chips)
        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun timeButton(label: Int, get: () -> Int, set: (Int) -> Unit): MaterialButton =
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                isAllCaps = false
                fun refresh() { text = getString(label, TimeFormatPrefs.formatMinutesOfDay(context, get())) }
                refresh()
                setOnClickListener { pickTime(get()) { set(it); refresh() } }
            }
        times.addView(timeButton(R.string.routine_time_from_fmt, { start }, { start = it }), LinearLayout.LayoutParams(0, WRAP, 1f))
        times.addView(
            timeButton(R.string.routine_time_to_fmt, { end }, { end = it }),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) },
        )
        box.addView(times, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_time)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when {
                days == 0 -> toast(R.string.routine_time_pick_day)
                start == end -> toast(R.string.routine_time_same)
                else -> {
                    timeOn = true
                    daysMask = days
                    startMinutes = start
                    endMinutes = end
                    dialog.dismiss()
                    render()
                }
            }
        }
    }

    private fun pickTime(initial: Int, onPicked: (Int) -> Unit) {
        val picker = MaterialTimePicker.Builder()
            .setTheme(AccentColor.getTimePickerTheme(this))
            .setTimeFormat(if (TimeFormatPrefs.is24Hour(this)) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
            .setHour((initial / 60).coerceIn(0, 23))
            .setMinute((initial % 60).coerceIn(0, 59))
            .build()
        picker.addOnPositiveButtonClickListener { onPicked(picker.hour * 60 + picker.minute) }
        picker.show(supportFragmentManager, "routine_time_${SystemClock.uptimeMillis()}")
    }

    private fun editPlace() {
        var lat = placeLat
        var lng = placeLng
        var label = placeLabel
        var has = placeOn
        var radius = placeRadius
        var away = placeAway
        val box = dialogBox()

        val where = TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowTitle)
        }
        fun refreshWhere() {
            where.text = if (has) {
                label?.takeIf { it.isNotBlank() } ?: String.format(Locale.US, "%.4f, %.4f", lat, lng)
            } else {
                getString(R.string.routine_place_none)
            }
        }
        refreshWhere()
        box.addView(where)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnHere = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            setText(R.string.routine_place_here)
            setOnClickListener {
                withPermissions(listOf(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    currentLocation { l ->
                        if (l == null) {
                            toast(R.string.routine_place_unknown)
                        } else {
                            lat = l.first
                            lng = l.second
                            label = null
                            has = true
                            refreshWhere()
                            // A street name reads better than coordinates; look it up off the main thread.
                            val pLat = l.first
                            val pLng = l.second
                            Thread {
                                val name = streetName(pLat, pLng) ?: return@Thread
                                runOnUiThread {
                                    if (lat == pLat && lng == pLng) {
                                        label = name
                                        refreshWhere()
                                    }
                                }
                            }.start()
                        }
                    }
                }
            }
        }
        val btnMap = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            setText(R.string.routine_place_map)
            setOnClickListener {
                onMapPicked = { pLat, pLng, pLabel ->
                    lat = pLat
                    lng = pLng
                    label = pLabel
                    has = true
                    refreshWhere()
                }
                pickOnMap.launch(
                    LocationMapPickerActivity.createIntent(this@RoutineEditorActivity, lat.takeIf { has }, lng.takeIf { has }, label)
                )
            }
        }
        buttons.addView(btnHere, LinearLayout.LayoutParams(0, WRAP, 1f))
        buttons.addView(btnMap, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) })
        box.addView(buttons, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

        val radii = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = dp(6)
        }
        for ((meters, text) in listOf(
            100 to R.string.schedules_location_radius_100,
            250 to R.string.schedules_location_radius_250,
            500 to R.string.schedules_location_radius_500,
        )) {
            val chip = Chip(this).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(context, null, 0, R.style.LoqIn_DayChip))
                setText(text)
                isCheckable = true
                isCheckedIconVisible = false
                isChecked = radius == meters || (meters == 250 && radius !in setOf(100, 500))
                setOnCheckedChangeListener { _, checked -> if (checked) radius = meters }
            }
            colorChip(chip)
            radii.addView(chip)
        }
        box.addView(radii, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        val atAway = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = dp(6)
        }
        for ((isAway, text) in listOf(false to R.string.routine_cond_place_at, true to R.string.routine_cond_place_away)) {
            val chip = Chip(this).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(context, null, 0, R.style.LoqIn_DayChip))
                setText(text)
                isCheckable = true
                isCheckedIconVisible = false
                isChecked = away == isAway
                setOnCheckedChangeListener { _, checked -> if (checked) away = isAway }
            }
            colorChip(chip)
            atAway.addView(chip)
        }
        box.addView(atAway, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_place)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!has) {
                toast(R.string.routine_place_pick)
                return@setOnClickListener
            }
            placeOn = true
            placeLat = lat
            placeLng = lng
            placeLabel = label
            placeRadius = radius
            placeAway = away
            dialog.dismiss()
            render()
        }
    }

    @Suppress("DEPRECATION")
    private fun streetName(lat: Double, lng: Double): String? = runCatching {
        if (!android.location.Geocoder.isPresent()) return null
        val a = android.location.Geocoder(this, Locale.getDefault()).getFromLocation(lat, lng, 1)?.firstOrNull()
            ?: return null
        listOfNotNull(
            listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").takeIf { it.isNotBlank() },
            a.locality,
        ).joinToString(", ").takeIf { it.isNotBlank() }
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun currentLocation(onResult: (Pair<Double, Double>?) -> Unit) {
        runCatching {
            LocationServices.getFusedLocationProviderClient(this).lastLocation
                .addOnSuccessListener { l -> onResult(l?.let { it.latitude to it.longitude }) }
                .addOnFailureListener { onResult(null) }
        }.onFailure { onResult(null) }
    }

    private fun editWifi() {
        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_wifi_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(wifiSsid)
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        field.addView(edit)
        box.addView(field)
        box.addView(
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                isAllCaps = false
                setText(R.string.routine_wifi_current)
                setOnClickListener {
                    withPermissions(wifiPermissions()) {
                        val ssid = currentSsid()
                        if (ssid == null) toast(R.string.routine_wifi_unknown) else edit.setText(ssid)
                    }
                }
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) },
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_wifi)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ssid = edit.text?.toString()?.trim().orEmpty()
            if (ssid.isEmpty()) {
                field.error = getString(R.string.routine_wifi_hint)
                return@setOnClickListener
            }
            wifiSsid = ssid
            dialog.dismiss()
            render()
        }
    }

    private fun wifiPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    @Suppress("DEPRECATION")
    private fun currentSsid(): String? {
        fun clean(raw: String?): String? = raw?.trim()?.removePrefix("\"")?.removeSuffix("\"")
            ?.takeIf { it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true) }
        val live = runCatching {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid
        }.getOrNull()
        return clean(live)
            ?: clean(getSharedPreferences("loqin_wifi_cache", Context.MODE_PRIVATE).getString("last_ssid", null))
    }

    @SuppressLint("MissingPermission")
    private fun editBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            withPermissions(listOf(Manifest.permission.BLUETOOTH_CONNECT)) {
                if (granted(Manifest.permission.BLUETOOTH_CONNECT)) editBluetooth()
            }
            return
        }
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val devices = runCatching { adapter?.bondedDevices.orEmpty().toList() }.getOrDefault(emptyList())
            .sortedBy { runCatching { it.name }.getOrNull().orEmpty().lowercase() }
        if (devices.isEmpty()) {
            toast(R.string.routine_bt_none)
            return
        }
        val names = devices.map { d -> runCatching { d.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: d.address }
        val current = devices.indexOfFirst { it.address.equals(btAddress, ignoreCase = true) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_bt)
            .setSingleChoiceItems(names.toTypedArray(), current) { d, which ->
                btName = names[which]
                btAddress = devices[which].address
                d.dismiss()
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    // ------------------------------------------------------------------ then

    private fun pickAction() {
        val labels = arrayOf(getString(R.string.routine_then_on), getString(R.string.routine_then_off))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_then_action_label)
            .setSingleChoiceItems(labels, if (turnOn) 0 else 1) { d, which ->
                turnOn = which == 0
                d.dismiss()
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun pickProfile() {
        val profiles = ProfileStore.getProfiles(this).sortedBy { it.lowercase() }
        if (profiles.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_then_profile_label)
            .setSingleChoiceItems(profiles.toTypedArray(), profiles.indexOf(profile)) { d, which ->
                profile = profiles[which]
                d.dismiss()
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    // ------------------------------------------------------------------ save

    private fun save() {
        val conds = conditions()
        if (conds.isEmpty()) {
            toast(R.string.routine_need_condition)
            return
        }
        if (profile.isBlank()) {
            toast(R.string.routine_profile_none)
            return
        }
        val needed = buildList {
            if (Condition.PLACE in conds || Condition.WIFI in conds) add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Condition.WIFI in conds && Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (Condition.BLUETOOTH in conds && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        withPermissions(needed) {
            // A place and a Wi-Fi network are read while Loq In is closed, which needs location
            // "Allow all the time"; Android grants that only from the app's settings page.
            if ((Condition.PLACE in conds || Condition.WIFI in conds) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            ) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.routine_bg_location_title)
                    .setMessage(R.string.routine_bg_location_body)
                    .setNegativeButton(R.string.routine_bg_location_later) { _, _ -> persist() }
                    .setPositiveButton(R.string.routine_bg_location_allow) { _, _ ->
                        withPermissions(listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) { persist() }
                    }
                    .show()
                    .styleLoqInDialogButtons()
            } else {
                persist()
            }
        }
    }

    private fun persist() {
        val all = ScheduleStore.getAll(this)
        val old = existing
        val routineAction = if (turnOn) ScheduleStore.Action.ENABLE_AND_DISABLE else ScheduleStore.Action.DISABLE_AND_ENABLE
        val routine = ScheduleStore.Schedule(
            id = old?.id ?: ScheduleStore.nextId(all),
            enabled = old?.enabled ?: true,
            profile = profile,
            title = editName.text?.toString()?.trim().orEmpty(),
            note = old?.note.orEmpty(),
            type = ScheduleStore.Type.WEEKLY,
            daysMask = if (timeOn) daysMask else RoutineLogic.ALL_DAYS_MASK,
            startMinutes = if (timeOn) startMinutes else 0,
            endMinutes = if (timeOn) endMinutes else RoutineLogic.LAST_MINUTE,
            startDate = 0,
            endDate = 0,
            wifiSsid = wifiSsid?.takeIf { it.isNotBlank() },
            btDeviceName = btName?.takeIf { it.isNotBlank() },
            btDeviceAddress = btAddress?.takeIf { it.isNotBlank() },
            locationLabel = placeLabel.takeIf { placeOn },
            locationLat = placeLat.takeIf { placeOn },
            locationLng = placeLng.takeIf { placeOn },
            locationRadiusMeters = placeRadius,
            locationTrigger = ScheduleStore.LocationTrigger.ENTER_EXIT.takeIf { placeOn },
            locationCooldownMinutes = 0,
            action = routineAction,
            priority = old?.priority ?: ((all.maxOfOrNull { it.priority } ?: -1) + 1),
            phoneModes = if (turnOn) {
                // Modes this Android version cannot show are kept, e.g. from a backup made on a newer phone.
                old?.phoneModes.orEmpty().filterNot { it.isSupported() }.toSet() + phoneModes
            } else {
                emptySet()
            },
            routine = true,
            matchAny = matchAny && conditions().count { it != Condition.TIME } >= 2,
            routineTime = timeOn,
            placeAway = placeAway,
        )
        // A moved place starts unknown; the geofence's first check says where the phone is.
        if (old != null && (old.locationLat != routine.locationLat || old.locationLng != routine.locationLng ||
                old.locationRadiusMeters != routine.locationRadiusMeters)
        ) {
            ScheduleRuntimeStore.setPlaceInside(this, routine.id, false)
        }
        val list = if (old == null) all + routine else all.map { if (it.id == old.id) routine else it }
        ScheduleStore.saveAll(this, list)
        LocationTriggerMonitor.syncAsync(this)
        ScheduleRuntimeStore.onScheduleEdited(this, old?.id)
        sendBroadcast(
            Intent(this, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "schedule_edit")
            }
        )
        SchedulePlanner.updateNextAlarm(this)
        SchedulePlanner.notifyNextChanged(this)
        setResult(Activity.RESULT_OK)
        finish()
    }

    // ------------------------------------------------------------------ helpers

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun withPermissions(permissions: List<String>, then: () -> Unit) {
        val missing = permissions.filterNot(::granted)
        if (missing.isEmpty()) {
            then()
            return
        }
        afterPermissions = then
        requestPermissions.launch(missing.toTypedArray())
    }

    private fun toast(res: Int) {
        android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun dialogBox(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }

    private fun colorChip(chip: Chip) {
        val accent = RuleTileStyle.strongAccent(this)
        val surface = ContextCompat.getColor(this, R.color.foqos_surface_container)
        val onSurface = ContextCompat.getColor(this, R.color.foqos_on_surface)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        chip.chipBackgroundColor = ColorStateList(
            states,
            intArrayOf(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 0x40), surface),
        )
        chip.setTextColor(ColorStateList(states, intArrayOf(AccentColor.readableOn(accent, surface, onSurface, 4.5), onSurface)))
    }

    private fun row(
        iconRes: Int,
        title: String,
        subtitle: String?,
        onClick: () -> Unit,
        trailing: View? = null,
        accentTitle: Boolean = false,
    ): View {
        val res = resources
        val accent = RuleTileStyle.strongAccent(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = res.getDimensionPixelSize(
                if (subtitle == null) R.dimen.row_min_height_one_line else R.dimen.row_min_height
            )
            setPaddingRelative(
                res.getDimensionPixelSize(R.dimen.row_padding_start),
                res.getDimensionPixelSize(R.dimen.row_padding_vertical),
                res.getDimensionPixelSize(if (trailing != null) R.dimen.row_padding_vertical else R.dimen.row_padding_end),
                res.getDimensionPixelSize(R.dimen.row_padding_vertical),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val size = res.getDimensionPixelSize(R.dimen.row_icon_size)
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(size, size))
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowTitle)
                    text = title
                    if (accentTitle) setTextColor(accent)
                })
                if (subtitle != null) {
                    addView(TextView(context).apply {
                        TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowSummary)
                        text = subtitle
                    }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) })
                }
            }
            addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                marginStart = res.getDimensionPixelSize(R.dimen.row_icon_gap)
            })
            if (trailing != null) addView(trailing, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
}
