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
import android.graphics.Color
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.ActiveSessionControlStore
import com.oliver.loqin.data.prefs.ActiveSessionControls
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.PhoneMode
import com.oliver.loqin.data.prefs.PhoneModeStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.RoutineCondition
import com.oliver.loqin.data.prefs.RoutineEndMode
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.RoutineSpec
import com.oliver.loqin.data.prefs.RoutineSpecJson
import com.oliver.loqin.data.prefs.RoutineStep
import com.oliver.loqin.data.prefs.RoutineStepRunner
import com.oliver.loqin.data.prefs.SchedulePlanner
import com.oliver.loqin.data.prefs.ScheduleRuntimeStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.platform.phonemode.PhoneModeController
import com.oliver.loqin.platform.receiver.location.LocationTriggerMonitor
import com.oliver.loqin.platform.receiver.schedule.RoutineStepExecutor
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor
import com.oliver.loqin.theme.AccentColor
import com.oliver.loqin.theme.CustomAccentApplier
import com.oliver.loqin.ui.EdgeToEdgeUtils
import com.oliver.loqin.ui.RuleTileStyle
import com.oliver.loqin.ui.SegmentedToggleUi
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.ui.dialog.styleLoqInDialogButtons
import com.oliver.loqin.ui.widgets.ListGroupLayout
import com.oliver.loqin.util.EditingLockGuard
import com.oliver.loqin.util.ProtectionChangeGate
import com.oliver.loqin.util.ProtectionChangePolicy
import com.oliver.loqin.util.TimeFormatPrefs
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Full-featured Routine editor:
 * - Name
 * - If: All/Any gate (for 2+ conditions, time included), multiple conditions per type, per-condition negation
 * - Then: ordered start steps (protection, profile, phone mode, wait, do nothing, notification) with reorder
 * - When it ends: Undo / Run steps / Do nothing
 * - Options: Enabled switch, Cooldown, Run now / Test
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

        private const val STATE = "routine_v2_state"
    }

    private var existing: ScheduleStore.Schedule? = null

    private var enabled = true
    private var matchAny = false
    private val conditions = mutableListOf<RoutineCondition>()
    private val startSteps = mutableListOf<RoutineStep>()
    private var endMode = RoutineEndMode.UNDO
    private val endSteps = mutableListOf<RoutineStep>()
    private var cooldownMinutes = 0
    private var defaultProfile = ""

    private lateinit var editName: TextInputEditText
    private lateinit var cardGate: View
    private lateinit var gateSummary: TextView
    private lateinit var toggleGate: MaterialButtonToggleGroup
    private lateinit var btnAll: MaterialButton
    private lateinit var btnAny: MaterialButton
    private lateinit var groupConditions: ListGroupLayout
    private lateinit var groupSteps: ListGroupLayout
    private lateinit var toggleEndMode: MaterialButtonToggleGroup
    private lateinit var btnEndUndo: MaterialButton
    private lateinit var btnEndSteps: MaterialButton
    private lateinit var btnEndNothing: MaterialButton
    private lateinit var endSummary: TextView
    private lateinit var groupEndSteps: ListGroupLayout
    private lateinit var groupOptions: ListGroupLayout
    private var rendering = false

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

        editName = findViewById(R.id.editRoutineName)
        cardGate = findViewById(R.id.cardRoutineGate)
        gateSummary = findViewById(R.id.tvRoutineGateSummary)
        toggleGate = findViewById(R.id.toggleRoutineGate)
        btnAll = findViewById(R.id.btnRoutineAll)
        btnAny = findViewById(R.id.btnRoutineAny)
        groupConditions = findViewById(R.id.groupRoutineConditions)
        groupSteps = findViewById(R.id.groupRoutineSteps)
        toggleEndMode = findViewById(R.id.toggleRoutineEndMode)
        btnEndUndo = findViewById(R.id.btnEndUndo)
        btnEndSteps = findViewById(R.id.btnEndSteps)
        btnEndNothing = findViewById(R.id.btnEndNothing)
        endSummary = findViewById(R.id.tvRoutineEndSummary)
        groupEndSteps = findViewById(R.id.groupRoutineEndSteps)
        groupOptions = findViewById(R.id.groupRoutineOptions)

        val id = intent.getIntExtra(EXTRA_SCHEDULE_ID, -1)
        existing = ScheduleStore.getAll(this).firstOrNull { it.id == id && it.routine }
        supportActionBar?.setTitle(if (existing != null) R.string.routine_edit_title else R.string.routine_new_title)
        loadDraft(existing)
        savedInstanceState?.getBundle(STATE)?.let(::restoreDraft)

        toggleGate.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || rendering) return@addOnButtonCheckedListener
            matchAny = checkedId == R.id.btnRoutineAny
            renderGate()
        }
        toggleEndMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || rendering) return@addOnButtonCheckedListener
            endMode = when (checkedId) {
                R.id.btnEndSteps -> RoutineEndMode.RUN_STEPS
                R.id.btnEndNothing -> RoutineEndMode.DO_NOTHING
                else -> RoutineEndMode.UNDO
            }
            renderEndSection()
        }
        findViewById<MaterialButton>(R.id.btnSaveRoutine).setOnClickListener { save() }
        render()
    }

    // ------------------------------------------------------------------ draft & state

    private fun loadDraft(s: ScheduleStore.Schedule?) {
        defaultProfile = intent.getStringExtra(EXTRA_PROFILE)?.takeIf { it.isNotBlank() }
            ?: s?.profile?.takeIf { it.isNotBlank() }
            ?: ProfileStore.getCurrent(this)
            ?: ProfileStore.getProfiles(this).firstOrNull().orEmpty()

        conditions.clear()
        startSteps.clear()
        endSteps.clear()

        if (s == null) {
            enabled = true
            matchAny = false
            endMode = RoutineEndMode.UNDO
            cooldownMinutes = 0
            startSteps += RoutineStep.SetProtection(
                turnOn = true,
                profile = defaultProfile.takeIf { it.isNotBlank() },
            )
            return
        }

        editName.setText(s.title)
        enabled = s.enabled
        val spec = RoutineLogic.effectiveSpec(s)
        matchAny = spec.matchAny
        conditions += spec.conditions
        startSteps += spec.startSteps
        endMode = spec.endMode
        endSteps += spec.endSteps
        cooldownMinutes = spec.cooldownMinutes
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle(STATE, Bundle().apply {
            putString("spec", RoutineSpecJson.toJson(buildSpec()).toString())
            putBoolean("enabled", enabled)
            putString("defaultProfile", defaultProfile)
        })
    }

    private fun restoreDraft(b: Bundle) {
        enabled = b.getBoolean("enabled", enabled)
        defaultProfile = b.getString("defaultProfile") ?: defaultProfile
        val raw = b.getString("spec") ?: return
        val spec = runCatching { RoutineSpecJson.fromJson(JSONObject(raw)) }.getOrNull() ?: return
        matchAny = spec.matchAny
        conditions.clear()
        conditions += spec.conditions
        startSteps.clear()
        startSteps += spec.startSteps
        endMode = spec.endMode
        endSteps.clear()
        endSteps += spec.endSteps
        cooldownMinutes = spec.cooldownMinutes
    }

    private fun buildSpec(): RoutineSpec = RoutineSpec(
        version = RoutineSpec.CURRENT_VERSION,
        matchAny = matchAny && conditions.size >= 2,
        legacyTimeFilter = false,
        conditions = conditions.toList(),
        startSteps = startSteps.toList(),
        endMode = endMode,
        endSteps = if (endMode == RoutineEndMode.RUN_STEPS) endSteps.toList() else emptyList(),
        cooldownMinutes = cooldownMinutes.coerceAtLeast(0),
    )

    private fun nextCondId(prefix: String): String =
        "${prefix}_${UUID.randomUUID().toString().take(8)}"

    // ------------------------------------------------------------------ render

    private fun render() {
        renderGate()
        renderConditions()
        renderStepsList(groupSteps, startSteps)
        renderEndSection()
        renderOptions()
    }

    private fun renderGate() {
        cardGate.isVisible = conditions.size >= 2
        val selectedId = if (matchAny) R.id.btnRoutineAny else R.id.btnRoutineAll
        rendering = true
        toggleGate.check(selectedId)
        rendering = false
        SegmentedToggleUi.apply(
            this,
            listOf(btnAll, btnAny),
            selectedId,
        )
        gateSummary.setText(
            if (matchAny) R.string.routine_gate_any_summary else R.string.routine_gate_all_summary
        )
    }

    private fun renderConditions() {
        groupConditions.removeAllViews()
        conditions.forEachIndexed { idx, cond ->
            groupConditions.addView(
                row(
                    iconRes = conditionIcon(cond),
                    title = RoutineText.conditionTitle(this, cond),
                    subtitle = RoutineText.conditionSubtitle(this, cond),
                    onClick = { editCondition(idx, cond) },
                    trailing = iconActionButton(
                        iconRes = R.drawable.close_24,
                        desc = getString(R.string.routine_remove_condition_fmt, RoutineText.conditionSubtitle(this, cond)),
                        sizeDp = 44,
                    ) {
                        conditions.removeAt(idx)
                        render()
                    },
                )
            )
        }
        if (conditions.size < RoutineLogic.MAX_V2_CONDITIONS) {
            groupConditions.addView(
                row(
                    iconRes = R.drawable.add_24,
                    title = getString(R.string.routine_add_condition),
                    subtitle = null,
                    onClick = { showAddConditionPicker() },
                    accentTitle = true,
                )
            )
        }
    }

    private fun renderStepsList(group: ListGroupLayout, list: MutableList<RoutineStep>) {
        group.removeAllViews()
        val multi = list.size > 1
        list.forEachIndexed { idx, step ->
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (multi) {
                val upBtn = iconActionButton(
                    iconRes = R.drawable.keyboard_arrow_up_24,
                    desc = getString(R.string.routine_step_move_up),
                    sizeDp = 34,
                ) {
                    if (idx > 0) {
                        val moved = list.removeAt(idx)
                        list.add(idx - 1, moved)
                        render()
                    }
                }.apply {
                    isEnabled = idx > 0
                    alpha = if (idx > 0) 1f else 0.28f
                }
                val downBtn = iconActionButton(
                    iconRes = R.drawable.keyboard_arrow_down_24,
                    desc = getString(R.string.routine_step_move_down),
                    sizeDp = 34,
                ) {
                    if (idx < list.lastIndex) {
                        val moved = list.removeAt(idx)
                        list.add(idx + 1, moved)
                        render()
                    }
                }.apply {
                    isEnabled = idx < list.lastIndex
                    alpha = if (idx < list.lastIndex) 1f else 0.28f
                }
                controls.addView(upBtn, LinearLayout.LayoutParams(dp(34), dp(44)))
                controls.addView(downBtn, LinearLayout.LayoutParams(dp(34), dp(44)))
            }
            val delBtn = iconActionButton(
                iconRes = R.drawable.close_24,
                desc = getString(R.string.routine_step_remove),
                sizeDp = if (multi) 34 else 44,
            ) {
                list.removeAt(idx)
                render()
            }
            controls.addView(delBtn, LinearLayout.LayoutParams(dp(if (multi) 34 else 44), dp(44)))

            group.addView(
                row(
                    iconRes = stepIcon(step),
                    title = RoutineText.stepTitle(this, step),
                    subtitle = getString(R.string.routine_step_label_fmt, idx + 1),
                    onClick = { editStep(list, idx, step) },
                    trailing = controls,
                    customTrailingLayout = true,
                )
            )
        }
        if (list.size < RoutineLogic.MAX_V2_STEPS) {
            group.addView(
                row(
                    iconRes = R.drawable.add_24,
                    title = getString(R.string.routine_add_step),
                    subtitle = null,
                    onClick = { showAddStepPicker(list) },
                    accentTitle = true,
                )
            )
        }
    }

    private fun renderEndSection() {
        val selectedId = when (endMode) {
            RoutineEndMode.UNDO -> R.id.btnEndUndo
            RoutineEndMode.RUN_STEPS -> R.id.btnEndSteps
            RoutineEndMode.DO_NOTHING -> R.id.btnEndNothing
        }
        rendering = true
        toggleEndMode.check(selectedId)
        rendering = false
        SegmentedToggleUi.apply(this, listOf(btnEndUndo, btnEndSteps, btnEndNothing), selectedId)
        endSummary.setText(
            when (endMode) {
                RoutineEndMode.UNDO -> R.string.routine_end_undo_summary
                RoutineEndMode.RUN_STEPS -> R.string.routine_end_steps_summary
                RoutineEndMode.DO_NOTHING -> R.string.routine_end_nothing_summary
            }
        )
        groupEndSteps.isVisible = endMode == RoutineEndMode.RUN_STEPS
        if (endMode == RoutineEndMode.RUN_STEPS) {
            renderStepsList(groupEndSteps, endSteps)
        } else {
            groupEndSteps.removeAllViews()
        }
    }

    private fun renderOptions() {
        groupOptions.removeAllViews()

        var enabledIcon: ImageView? = null
        val enabledSwitch = buildLoqInSwitch(
            checked = enabled,
            desc = getString(R.string.routine_option_enabled),
        ) { isChecked ->
            enabled = isChecked
            enabledIcon?.setImageResource(if (isChecked) R.drawable.toggle_on_24 else R.drawable.toggle_off_24)
        }
        val enabledRow = row(
            iconRes = if (enabled) R.drawable.toggle_on_24 else R.drawable.toggle_off_24,
            title = getString(R.string.routine_option_enabled),
            subtitle = null,
            onClick = { enabledSwitch.toggle() },
            trailing = enabledSwitch,
        )
        enabledIcon = (enabledRow as? ViewGroup)?.getChildAt(0) as? ImageView
        groupOptions.addView(enabledRow)

        groupOptions.addView(
            row(
                iconRes = R.drawable.timer_24,
                title = RoutineText.cooldownLabel(this, cooldownMinutes),
                subtitle = getString(R.string.routine_option_cooldown),
                onClick = { showCooldownPicker() },
            )
        )

        groupOptions.addView(
            row(
                iconRes = R.drawable.play_arrow_24,
                title = getString(R.string.routine_option_run_now),
                subtitle = getString(R.string.routine_option_run_now_summary),
                onClick = { runNow() },
            )
        )
    }

    // ------------------------------------------------------------------ conditions

    private enum class ConditionKind { TIME, PLACE, WIFI, BLUETOOTH, CHARGING, BATTERY }

    private fun conditionIcon(c: RoutineCondition): Int = when (c) {
        is RoutineCondition.Time -> R.drawable.alarm_24
        is RoutineCondition.Place -> R.drawable.location_on_24
        is RoutineCondition.Wifi -> R.drawable.wifi_24
        is RoutineCondition.Bluetooth -> R.drawable.bluetooth_24
        is RoutineCondition.Charging -> R.drawable.battery_24
        is RoutineCondition.BatteryBelow -> R.drawable.battery_24
    }

    private fun showAddConditionPicker() {
        if (conditions.size >= RoutineLogic.MAX_V2_CONDITIONS) {
            toastText(getString(R.string.routine_max_conditions, RoutineLogic.MAX_V2_CONDITIONS))
            return
        }
        val kinds = ConditionKind.entries
        val labels = kinds.map { k ->
            getString(
                when (k) {
                    ConditionKind.TIME -> R.string.routine_cond_time
                    ConditionKind.PLACE -> R.string.routine_cond_place
                    ConditionKind.WIFI -> R.string.routine_cond_wifi
                    ConditionKind.BLUETOOTH -> R.string.routine_cond_bt
                    ConditionKind.CHARGING -> R.string.routine_cond_charging
                    ConditionKind.BATTERY -> R.string.routine_cond_battery
                }
            )
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_add_condition)
            .setItems(labels) { _, which ->
                when (kinds[which]) {
                    ConditionKind.TIME -> editTimeCondition(null, null)
                    ConditionKind.PLACE -> editPlaceCondition(null, null)
                    ConditionKind.WIFI -> editWifiCondition(null, null)
                    ConditionKind.BLUETOOTH -> editBluetoothCondition(null, null)
                    ConditionKind.CHARGING -> editChargingCondition(null, null)
                    ConditionKind.BATTERY -> editBatteryCondition(null, null)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun editCondition(index: Int, cond: RoutineCondition) {
        when (cond) {
            is RoutineCondition.Time -> editTimeCondition(index, cond)
            is RoutineCondition.Place -> editPlaceCondition(index, cond)
            is RoutineCondition.Wifi -> editWifiCondition(index, cond)
            is RoutineCondition.Bluetooth -> editBluetoothCondition(index, cond)
            is RoutineCondition.Charging -> editChargingCondition(index, cond)
            is RoutineCondition.BatteryBelow -> editBatteryCondition(index, cond)
        }
    }

    private fun upsertCondition(index: Int?, cond: RoutineCondition) {
        if (index != null && index in conditions.indices) {
            conditions[index] = cond
        } else {
            conditions += cond
        }
        render()
    }

    private fun editTimeCondition(index: Int?, existingCond: RoutineCondition.Time?) {
        var days = existingCond?.daysMask ?: (1 or 2 or 4 or 8 or 16)
        var start = existingCond?.startMinutes ?: (9 * 60)
        var end = existingCond?.endMinutes ?: (17 * 60)
        var negated = existingCond?.negated ?: false

        val box = dialogBox()
        val chips = layoutInflater.inflate(R.layout.view_routine_days, box, false)
        val accent = AccentColor.getAccentColorInt(this)
        val onAccent = if (AccentColor.prefersDarkText(accent)) Color.BLACK else Color.WHITE
        val surface = ContextCompat.getColor(this, R.color.foqos_surface)
        val onSurface = ContextCompat.getColor(this, R.color.foqos_on_surface)

        val preview = TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowSummary)
        }
        fun refreshPreview() {
            preview.text = if (start == end) {
                getString(R.string.routine_time_same)
            } else {
                RoutineText.timeRange(this, start, end, showLongDuration = true)
            }
        }

        fun paintDay(btn: MaterialButton) {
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
            paintDay(btn)
            btn.setOnClickListener {
                days = if (btn.isChecked) days or bit else days and bit.inv()
                paintDay(btn)
            }
        }
        box.addView(chips)

        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun timeButton(label: Int, get: () -> Int, set: (Int) -> Unit): MaterialButton =
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                isAllCaps = false
                fun refresh() {
                    text = getString(label, TimeFormatPrefs.formatMinutesOfDay(context, get()))
                    refreshPreview()
                }
                refresh()
                setOnClickListener { pickTime(get()) { set(it); refresh() } }
            }
        times.addView(timeButton(R.string.routine_time_from_fmt, { start }, { start = it }), LinearLayout.LayoutParams(0, WRAP, 1f))
        times.addView(
            timeButton(R.string.routine_time_to_fmt, { end }, { end = it }),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) },
        )
        box.addView(times, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        box.addView(preview, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        box.addView(
            dialogSwitchRow(getString(R.string.routine_cond_negate_time), negated) { negated = it },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) },
        )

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
                    upsertCondition(
                        index,
                        RoutineCondition.Time(
                            id = existingCond?.id ?: nextCondId("time"),
                            daysMask = days,
                            startMinutes = start,
                            endMinutes = end,
                            negated = negated,
                        )
                    )
                    dialog.dismiss()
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

    private fun editPlaceCondition(index: Int?, existingCond: RoutineCondition.Place?) {
        var lat = existingCond?.lat ?: 0.0
        var lng = existingCond?.lng ?: 0.0
        var label = existingCond?.label
        var has = existingCond != null
        var radius = existingCond?.radiusMeters ?: 250
        var away = existingCond?.negated ?: false

        val box = dialogBox()
        val where = TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowTitle)
        }
        fun refreshWhere() {
            where.text = if (has) {
                RoutineText.placeName(label, lat, lng)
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
                    LocationMapPickerActivity.createIntent(
                        this@RoutineEditorActivity,
                        lat.takeIf { has },
                        lng.takeIf { has },
                        label,
                    )
                )
            }
        }
        buttons.addView(btnHere, LinearLayout.LayoutParams(0, WRAP, 1f))
        buttons.addView(btnMap, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) })
        box.addView(buttons, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

        val radiusLabel = TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowSummary)
            setText(R.string.routine_place_radius_label)
        }
        box.addView(radiusLabel, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        val radiusValues = listOf(100, 250, 500)
        val radiusLabels = listOf(
            getString(R.string.schedules_location_radius_100),
            getString(R.string.schedules_location_radius_250),
            getString(R.string.schedules_location_radius_500),
        )
        val initRadIdx = radiusValues.indexOf(radius).takeIf { it >= 0 } ?: 1
        box.addView(
            segmentedRow(radiusLabels, initRadIdx) { selectedIdx -> radius = radiusValues[selectedIdx] },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) },
        )

        box.addView(
            segmentedRow(
                listOf(getString(R.string.routine_cond_place_at), getString(R.string.routine_cond_place_away)),
                if (away) 1 else 0,
            ) { selectedIdx -> away = selectedIdx == 1 },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) },
        )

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
            upsertCondition(
                index,
                RoutineCondition.Place(
                    id = existingCond?.id ?: nextCondId("place"),
                    label = label,
                    lat = lat,
                    lng = lng,
                    radiusMeters = radius,
                    negated = away,
                )
            )
            dialog.dismiss()
        }
    }

    private fun editWifiCondition(index: Int?, existingCond: RoutineCondition.Wifi?) {
        var negated = existingCond?.negated ?: false
        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_wifi_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(existingCond?.ssid)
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
        box.addView(
            dialogSwitchRow(getString(R.string.routine_cond_negate_wifi), negated) { negated = it },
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
            upsertCondition(
                index,
                RoutineCondition.Wifi(
                    id = existingCond?.id ?: nextCondId("wifi"),
                    ssid = ssid,
                    negated = negated,
                )
            )
            dialog.dismiss()
        }
    }

    @SuppressLint("MissingPermission")
    private fun editBluetoothCondition(index: Int?, existingCond: RoutineCondition.Bluetooth?) {
        var chosenAddress = existingCond?.deviceAddress
        var negated = existingCond?.negated ?: false

        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_bt_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(existingCond?.deviceName ?: existingCond?.deviceAddress)
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        field.addView(edit)
        box.addView(field)

        box.addView(
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                isAllCaps = false
                setText(R.string.routine_bt_pick_paired)
                setOnClickListener {
                    val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        listOf(Manifest.permission.BLUETOOTH_CONNECT)
                    } else {
                        emptyList()
                    }
                    withPermissions(perms) {
                        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                        val devices = runCatching { adapter?.bondedDevices.orEmpty().toList() }.getOrDefault(emptyList())
                            .sortedBy { runCatching { it.name }.getOrNull().orEmpty().lowercase() }
                        if (devices.isEmpty()) {
                            toast(R.string.routine_bt_none)
                            return@withPermissions
                        }
                        val names = devices.map { d -> runCatching { d.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: d.address }
                        val current = devices.indexOfFirst { it.address.equals(chosenAddress, ignoreCase = true) }
                        MaterialAlertDialogBuilder(this@RoutineEditorActivity)
                            .setTitle(R.string.routine_cond_bt)
                            .setSingleChoiceItems(names.toTypedArray(), current) { d, which ->
                                edit.setText(names[which])
                                chosenAddress = devices[which].address
                                d.dismiss()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                            .styleLoqInDialogButtons()
                    }
                }
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) },
        )

        box.addView(
            dialogSwitchRow(getString(R.string.routine_cond_negate_bt), negated) { negated = it },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) },
        )

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_bt)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val entered = edit.text?.toString()?.trim().orEmpty()
            if (entered.isEmpty()) {
                field.error = getString(R.string.routine_bt_hint)
                return@setOnClickListener
            }
            val addr = if (entered.equals(existingCond?.deviceName, ignoreCase = true) || chosenAddress != null) {
                chosenAddress
            } else {
                null
            }
            upsertCondition(
                index,
                RoutineCondition.Bluetooth(
                    id = existingCond?.id ?: nextCondId("bt"),
                    deviceName = entered,
                    deviceAddress = addr,
                    negated = negated,
                )
            )
            dialog.dismiss()
        }
    }

    private fun editChargingCondition(index: Int?, existingCond: RoutineCondition.Charging?) {
        var negated = existingCond?.negated ?: false
        val box = dialogBox()
        box.addView(
            segmentedRow(
                listOf(getString(R.string.routine_cond_charging_yes), getString(R.string.routine_cond_charging_no)),
                if (negated) 1 else 0,
            ) { selectedIdx -> negated = selectedIdx == 1 },
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_charging)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                upsertCondition(
                    index,
                    RoutineCondition.Charging(
                        id = existingCond?.id ?: nextCondId("chg"),
                        negated = negated,
                    )
                )
            }
            .show()
        dialog.styleLoqInDialogButtons()
    }

    private fun editBatteryCondition(index: Int?, existingCond: RoutineCondition.BatteryBelow?) {
        var percent = existingCond?.percent ?: 20
        var negated = existingCond?.negated ?: false

        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_cond_battery_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(percent.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            maxLines = 1
        }
        field.addView(edit)
        box.addView(field)

        val presets = listOf(15, 20, 30, 50)
        val initIdx = presets.indexOf(percent).takeIf { it >= 0 } ?: -1
        box.addView(
            segmentedRow(presets.map { "$it%" }, initIdx) { idx ->
                percent = presets[idx]
                edit.setText(percent.toString())
                field.error = null
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) },
        )

        box.addView(
            dialogSwitchRow(getString(R.string.routine_cond_battery_negate), negated) { negated = it },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) },
        )

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_cond_battery)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val parsed = edit.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 5..95) {
                field.error = getString(R.string.routine_cond_battery_invalid)
                return@setOnClickListener
            }
            upsertCondition(
                index,
                RoutineCondition.BatteryBelow(
                    id = existingCond?.id ?: nextCondId("bat"),
                    percent = parsed,
                    negated = negated,
                )
            )
            dialog.dismiss()
        }
    }

    // ------------------------------------------------------------------ steps

    private enum class StepKind { PROTECTION, SWITCH_PROFILE, PHONE_MODE, WAIT, DO_NOTHING, NOTIFY }

    private fun stepIcon(step: RoutineStep): Int = when (step) {
        is RoutineStep.SetProtection -> if (step.turnOn) R.drawable.lock_24 else R.drawable.lock_open_24
        is RoutineStep.SwitchProfile -> R.drawable.switch_account_24
        is RoutineStep.SetPhoneMode -> phoneModeIconRes(step.mode)
        is RoutineStep.Wait -> R.drawable.hourglass_24
        RoutineStep.DoNothing -> R.drawable.remove_24
        is RoutineStep.Notify -> R.drawable.notifications_24
    }

    private fun showAddStepPicker(targetList: MutableList<RoutineStep>) {
        if (targetList.size >= RoutineLogic.MAX_V2_STEPS) {
            toastText(getString(R.string.routine_max_steps, RoutineLogic.MAX_V2_STEPS))
            return
        }
        val supportedModes = PhoneMode.supported()
        val kinds = buildList {
            add(StepKind.PROTECTION)
            add(StepKind.SWITCH_PROFILE)
            if (supportedModes.isNotEmpty()) add(StepKind.PHONE_MODE)
            add(StepKind.WAIT)
            add(StepKind.DO_NOTHING)
            add(StepKind.NOTIFY)
        }
        val labels = kinds.map { k ->
            getString(
                when (k) {
                    StepKind.PROTECTION -> R.string.routine_then_action_label
                    StepKind.SWITCH_PROFILE -> R.string.routine_step_switch_profile
                    StepKind.PHONE_MODE -> R.string.routine_step_phone_mode
                    StepKind.WAIT -> R.string.routine_step_wait
                    StepKind.DO_NOTHING -> R.string.routine_step_do_nothing
                    StepKind.NOTIFY -> R.string.routine_step_notify
                }
            )
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_add_step)
            .setItems(labels) { _, which ->
                when (kinds[which]) {
                    StepKind.PROTECTION -> editProtectionStep(targetList, null, null)
                    StepKind.SWITCH_PROFILE -> editSwitchProfileStep(targetList, null, null)
                    StepKind.PHONE_MODE -> editPhoneModeStep(targetList, null, null)
                    StepKind.WAIT -> editWaitStep(targetList, null, null)
                    StepKind.DO_NOTHING -> upsertStep(targetList, null, RoutineStep.DoNothing)
                    StepKind.NOTIFY -> editNotifyStep(targetList, null, null)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun editStep(targetList: MutableList<RoutineStep>, index: Int, step: RoutineStep) {
        when (step) {
            is RoutineStep.SetProtection -> editProtectionStep(targetList, index, step)
            is RoutineStep.SwitchProfile -> editSwitchProfileStep(targetList, index, step)
            is RoutineStep.SetPhoneMode -> editPhoneModeStep(targetList, index, step)
            is RoutineStep.Wait -> editWaitStep(targetList, index, step)
            RoutineStep.DoNothing -> showReplaceStepDialog(targetList, index)
            is RoutineStep.Notify -> editNotifyStep(targetList, index, step)
        }
    }

    private fun showReplaceStepDialog(targetList: MutableList<RoutineStep>, index: Int) {
        val supportedModes = PhoneMode.supported()
        val kinds = buildList {
            add(StepKind.PROTECTION)
            add(StepKind.SWITCH_PROFILE)
            if (supportedModes.isNotEmpty()) add(StepKind.PHONE_MODE)
            add(StepKind.WAIT)
            add(StepKind.NOTIFY)
        }
        val labels = kinds.map { k ->
            getString(
                when (k) {
                    StepKind.PROTECTION -> R.string.routine_then_action_label
                    StepKind.SWITCH_PROFILE -> R.string.routine_step_switch_profile
                    StepKind.PHONE_MODE -> R.string.routine_step_phone_mode
                    StepKind.WAIT -> R.string.routine_step_wait
                    StepKind.NOTIFY -> R.string.routine_step_notify
                    StepKind.DO_NOTHING -> R.string.routine_step_do_nothing
                }
            )
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_step_do_nothing)
            .setItems(labels) { _, which ->
                when (kinds[which]) {
                    StepKind.PROTECTION -> editProtectionStep(targetList, index, null)
                    StepKind.SWITCH_PROFILE -> editSwitchProfileStep(targetList, index, null)
                    StepKind.PHONE_MODE -> editPhoneModeStep(targetList, index, null)
                    StepKind.WAIT -> editWaitStep(targetList, index, null)
                    StepKind.NOTIFY -> editNotifyStep(targetList, index, null)
                    StepKind.DO_NOTHING -> Unit
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun upsertStep(targetList: MutableList<RoutineStep>, index: Int?, step: RoutineStep) {
        if (index != null && index in targetList.indices) {
            targetList[index] = step
        } else {
            targetList += step
        }
        render()
    }

    private fun editProtectionStep(
        targetList: MutableList<RoutineStep>,
        index: Int?,
        existingStep: RoutineStep.SetProtection?,
    ) {
        var turnOn = existingStep?.turnOn ?: true
        val profiles = ProfileStore.getProfiles(this).sortedBy { it.lowercase() }
        var chosenProfile: String? = existingStep?.profile?.takeIf { it.isNotBlank() }
            ?: if (existingStep == null) defaultProfile.takeIf { it.isNotBlank() } else null

        val box = dialogBox()
        val profileSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val profileTitle = TextView(this).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowSummary)
            setText(R.string.routine_then_profile_label)
        }
        val profileButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            fun refresh() {
                text = chosenProfile ?: getString(R.string.routine_profile_keep)
            }
            refresh()
            setOnClickListener {
                val options = listOf(getString(R.string.routine_profile_keep)) + profiles
                val currentIdx = if (chosenProfile == null) 0 else (profiles.indexOf(chosenProfile) + 1).coerceAtLeast(0)
                MaterialAlertDialogBuilder(this@RoutineEditorActivity)
                    .setTitle(R.string.routine_then_profile_label)
                    .setSingleChoiceItems(options.toTypedArray(), currentIdx) { d, which ->
                        chosenProfile = if (which == 0) null else profiles[which - 1]
                        refresh()
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                    .styleLoqInDialogButtons()
            }
        }
        profileSection.addView(profileTitle)
        profileSection.addView(profileButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        profileSection.isVisible = turnOn && profiles.isNotEmpty()

        box.addView(
            segmentedRow(
                listOf(getString(R.string.routine_then_on), getString(R.string.routine_then_off)),
                if (turnOn) 0 else 1,
            ) { selectedIdx ->
                turnOn = selectedIdx == 0
                profileSection.isVisible = turnOn && profiles.isNotEmpty()
            },
        )
        box.addView(profileSection, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_then_action_label)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                upsertStep(
                    targetList,
                    index,
                    RoutineStep.SetProtection(
                        turnOn = turnOn,
                        profile = if (turnOn) chosenProfile else null,
                    )
                )
            }
            .show()
        dialog.styleLoqInDialogButtons()
    }

    private fun editSwitchProfileStep(
        targetList: MutableList<RoutineStep>,
        index: Int?,
        existingStep: RoutineStep.SwitchProfile?,
    ) {
        val profiles = ProfileStore.getProfiles(this).sortedBy { it.lowercase() }
        if (profiles.isEmpty()) {
            toast(R.string.routine_profile_none)
            return
        }
        val currentIdx = profiles.indexOf(existingStep?.profile ?: defaultProfile)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_step_switch_profile)
            .setSingleChoiceItems(profiles.toTypedArray(), currentIdx) { d, which ->
                upsertStep(targetList, index, RoutineStep.SwitchProfile(profiles[which]))
                d.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun editPhoneModeStep(
        targetList: MutableList<RoutineStep>,
        index: Int?,
        existingStep: RoutineStep.SetPhoneMode?,
    ) {
        val modes = PhoneMode.supported()
        if (modes.isEmpty()) return
        var chosenMode = existingStep?.mode?.takeIf { it in modes } ?: modes.first()
        var turnOn = existingStep?.turnOn ?: true

        val box = dialogBox()
        box.addView(
            segmentedRow(
                listOf(getString(R.string.routine_step_turn_on), getString(R.string.routine_step_turn_off)),
                if (turnOn) 0 else 1,
            ) { selectedIdx -> turnOn = selectedIdx == 0 },
        )

        val modeButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            fun refresh() { text = getString(phoneModeLabelRes(chosenMode)) }
            refresh()
            setOnClickListener {
                val labels = modes.map { getString(phoneModeLabelRes(it)) }.toTypedArray()
                MaterialAlertDialogBuilder(this@RoutineEditorActivity)
                    .setTitle(R.string.routine_step_phone_mode)
                    .setSingleChoiceItems(labels, modes.indexOf(chosenMode)) { d, which ->
                        chosenMode = modes[which]
                        refresh()
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                    .styleLoqInDialogButtons()
            }
        }
        box.addView(modeButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_step_phone_mode)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                upsertStep(targetList, index, RoutineStep.SetPhoneMode(chosenMode, turnOn))
                if (turnOn && !PhoneModeController.hasPolicyAccess(this)) {
                    runCatching { startActivity(PhoneModeController.policyAccessIntent()) }
                }
            }
            .show()
        dialog.styleLoqInDialogButtons()
    }

    private fun editWaitStep(
        targetList: MutableList<RoutineStep>,
        index: Int?,
        existingStep: RoutineStep.Wait?,
    ) {
        val initial = existingStep?.minutes ?: 5
        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_step_wait_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(initial.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            maxLines = 1
        }
        field.addView(edit)
        box.addView(field)

        val presets = listOf(1, 5, 15, 30, 60)
        val presetLabels = listOf("1m", "5m", "15m", "30m", "1h")
        val initIdx = presets.indexOf(initial).takeIf { it >= 0 } ?: -1
        box.addView(
            segmentedRow(presetLabels, initIdx) { idx ->
                edit.setText(presets[idx].toString())
                field.error = null
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) },
        )

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_step_wait)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val mins = edit.text?.toString()?.trim()?.toIntOrNull()
            if (mins == null || mins !in 1..1440) {
                field.error = getString(R.string.routine_step_wait_invalid)
                return@setOnClickListener
            }
            upsertStep(targetList, index, RoutineStep.Wait(mins))
            dialog.dismiss()
        }
    }

    private fun editNotifyStep(
        targetList: MutableList<RoutineStep>,
        index: Int?,
        existingStep: RoutineStep.Notify?,
    ) {
        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_step_notify_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(existingStep?.message)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 3
        }
        field.addView(edit)
        box.addView(field)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_step_notify)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val msg = edit.text?.toString()?.trim().orEmpty()
            if (msg.isEmpty()) {
                field.error = getString(R.string.routine_step_notify_empty)
                return@setOnClickListener
            }
            upsertStep(targetList, index, RoutineStep.Notify(msg))
            dialog.dismiss()
        }
    }

    // ------------------------------------------------------------------ cooldown & run now

    private fun showCooldownPicker() {
        val presets = listOf(0, 5, 15, 30, 60, 120)
        val labels = presets.map { RoutineText.cooldownLabel(this, it) } +
            getString(R.string.routine_option_cooldown_custom)
        val currentIdx = presets.indexOf(cooldownMinutes).let { if (it >= 0) it else presets.size }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_option_cooldown)
            .setSingleChoiceItems(labels.toTypedArray(), currentIdx) { d, which ->
                d.dismiss()
                if (which < presets.size) {
                    cooldownMinutes = presets[which]
                    renderOptions()
                } else {
                    showCustomCooldownDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .styleLoqInDialogButtons()
    }

    private fun showCustomCooldownDialog() {
        val box = dialogBox()
        val field = TextInputLayout(this).apply { hint = getString(R.string.routine_option_cooldown_hint) }
        val edit = TextInputEditText(field.context).apply {
            setText(if (cooldownMinutes > 0) cooldownMinutes.toString() else "10")
            inputType = InputType.TYPE_CLASS_NUMBER
            maxLines = 1
        }
        field.addView(edit)
        box.addView(field)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.routine_option_cooldown)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .show()
        dialog.styleLoqInDialogButtons()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val mins = edit.text?.toString()?.trim()?.toIntOrNull()
            if (mins == null || mins !in 0..1440) {
                field.error = getString(R.string.routine_option_cooldown_hint)
                return@setOnClickListener
            }
            cooldownMinutes = mins
            renderOptions()
            dialog.dismiss()
        }
    }

    private fun runNow() {
        val previewTargets = ActiveSessionControls.routineTargetProfiles("", buildSpec())
        val scheduleAllowed = ActiveSessionControls.isAnyScheduleOrRoutineAllowed(
            protectionActive = ActiveSessionControlStore.isSessionActive(this),
            activeSessionScheduleAllowed = AutomationModeStore.isScheduleAllowed(this),
            candidateTargetProfiles = previewTargets,
            profileScheduleAllowed = { profile -> AutomationModeStore.isScheduleAllowed(this, profile) },
        )
        if (!scheduleAllowed) {
            toast(R.string.routine_run_now_schedules_off)
            return
        }
        if (startSteps.isEmpty()) {
            toast(R.string.routine_need_step)
            return
        }
        val weakens = ActiveSessionControls.startStepsWeakenProtection(
            startSteps = startSteps,
            baseProtectionEnabled = SwitchModeStore.isBaseEnabled(this),
        )
        if (weakens &&
            ProtectionChangeGate.decision(this, ProtectionChangePolicy.Direction.WEAKER) !=
            ProtectionChangePolicy.Decision.APPLY_NOW
        ) {
            toast(R.string.routine_run_now_locked)
            return
        }

        val needed = buildList {
            if (startSteps.any { it is RoutineStep.Notify } && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        withPermissions(needed) {
            val hasWait = startSteps.any { it is RoutineStep.Wait }
            val spec = buildSpec()
            if (hasWait) {
                // To resume a Wait via AlarmManager after process death, the routine must be saved in ScheduleStore.
                if (conditions.isEmpty()) {
                    toast(R.string.routine_need_condition)
                    return@withPermissions
                }
                if (EditingLockGuard.isLocked(this)) {
                    EditingLockGuard.showLockedDialog(this, R.string.edit_locked_manage_schedules)
                    return@withPermissions
                }
                val saved = persistInternal(finishActivity = false, triggerNormalTick = false)
                existing = saved
                sendBroadcast(
                    Intent(this, ScheduleReceiver::class.java).apply {
                        action = ScheduleReceiver.ACTION_TICK
                        putExtra(ScheduleReceiver.EXTRA_RUN_ROUTINE_ID, saved.id)
                        putExtra("alarm_reason", "routine_run_now")
                    }
                )
                toast(R.string.routine_run_now_started)
            } else {
                val targetSchedule = existing ?: buildSchedule(ScheduleStore.getAll(this), spec)
                val state = if (existing != null) {
                    ScheduleRuntimeStore.getRoutineExecState(this, targetSchedule.id)
                } else {
                    com.oliver.loqin.data.prefs.RoutineExecutionState()
                }
                val executor = RoutineStepExecutor(applicationContext, targetSchedule, manualTest = true)
                val res = RoutineStepRunner.runNow(spec, state, System.currentTimeMillis(), executor)
                if (existing != null) {
                    ScheduleRuntimeStore.setRoutineExecState(this, targetSchedule.id, res.state)
                }
                runCatching { PhoneModeController.sync(applicationContext) }
                if (executor.anyBlocked && !executor.anyApplied) {
                    toast(R.string.routine_run_now_locked)
                } else {
                    toast(R.string.routine_run_now_started)
                }
            }
        }
    }

    // ------------------------------------------------------------------ save

    private fun save() {
        if (EditingLockGuard.isLocked(this)) {
            EditingLockGuard.showLockedDialog(this, R.string.edit_locked_manage_schedules)
            return
        }
        if (conditions.isEmpty()) {
            toast(R.string.routine_need_condition)
            return
        }
        if (startSteps.isEmpty()) {
            toast(R.string.routine_need_step)
            return
        }
        if (endMode == RoutineEndMode.RUN_STEPS && endSteps.isEmpty()) {
            toast(R.string.routine_need_step)
            return
        }

        val spec = buildSpec()
        val hasPlace = RoutineLogic.hasPlaceCondition(spec)
        val hasWifi = RoutineLogic.hasWifiCondition(spec)
        val hasBt = RoutineLogic.hasBluetoothCondition(spec)
        val hasNotify = RoutineLogic.hasNotifyStep(spec)

        val needed = buildList {
            if (hasPlace || hasWifi) add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (hasWifi && Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (hasBt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (hasNotify && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        withPermissions(needed) {
            if ((hasPlace || hasWifi) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            ) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.routine_bg_location_title)
                    .setMessage(R.string.routine_bg_location_body)
                    .setNegativeButton(R.string.routine_bg_location_later) { _, _ -> persistInternal(true, true) }
                    .setPositiveButton(R.string.routine_bg_location_allow) { _, _ ->
                        withPermissions(listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                            persistInternal(true, true)
                        }
                    }
                    .show()
                    .styleLoqInDialogButtons()
            } else {
                persistInternal(true, true)
            }
        }
    }

    private fun buildSchedule(all: List<ScheduleStore.Schedule>, spec: RoutineSpec): ScheduleStore.Schedule {
        val old = existing
        val firstTime = spec.conditions.filterIsInstance<RoutineCondition.Time>().firstOrNull()
        val firstPlace = spec.conditions.filterIsInstance<RoutineCondition.Place>().firstOrNull()
        val firstWifi = spec.conditions.filterIsInstance<RoutineCondition.Wifi>().firstOrNull()
        val firstBt = spec.conditions.filterIsInstance<RoutineCondition.Bluetooth>().firstOrNull()
        val firstProt = spec.startSteps.filterIsInstance<RoutineStep.SetProtection>().firstOrNull()
        val firstSwitch = spec.startSteps.filterIsInstance<RoutineStep.SwitchProfile>().firstOrNull()

        val legacyAction = if (firstProt != null && !firstProt.turnOn) {
            ScheduleStore.Action.DISABLE_AND_ENABLE
        } else {
            ScheduleStore.Action.ENABLE_AND_DISABLE
        }
        val legacyProfile = firstProt?.profile
            ?: firstSwitch?.profile
            ?: defaultProfile
        val legacyModes = spec.startSteps
            .filterIsInstance<RoutineStep.SetPhoneMode>()
            .filter { it.turnOn }
            .map { it.mode }
            .toSet()

        return ScheduleStore.Schedule(
            id = old?.id ?: ScheduleStore.nextId(all),
            enabled = enabled,
            profile = legacyProfile,
            title = editName.text?.toString()?.trim().orEmpty(),
            note = old?.note.orEmpty(),
            type = ScheduleStore.Type.WEEKLY,
            daysMask = firstTime?.daysMask ?: RoutineLogic.ALL_DAYS_MASK,
            startMinutes = firstTime?.startMinutes ?: 0,
            endMinutes = firstTime?.endMinutes ?: RoutineLogic.LAST_MINUTE,
            startDate = 0,
            endDate = 0,
            wifiSsid = firstWifi?.ssid,
            btDeviceName = firstBt?.deviceName,
            btDeviceAddress = firstBt?.deviceAddress,
            locationLabel = firstPlace?.label,
            locationLat = firstPlace?.lat,
            locationLng = firstPlace?.lng,
            locationRadiusMeters = firstPlace?.radiusMeters ?: 250,
            locationTrigger = if (firstPlace != null) ScheduleStore.LocationTrigger.ENTER_EXIT else null,
            locationCooldownMinutes = 0,
            action = legacyAction,
            priority = old?.priority ?: ((all.maxOfOrNull { it.priority } ?: -1) + 1),
            phoneModes = legacyModes,
            routine = true,
            matchAny = spec.matchAny,
            routineTime = firstTime != null,
            placeAway = firstPlace?.negated == true,
            routineSpec = spec,
        )
    }

    private fun persistInternal(finishActivity: Boolean, triggerNormalTick: Boolean): ScheduleStore.Schedule {
        val all = ScheduleStore.getAll(this)
        val old = existing
        val spec = buildSpec()
        val routine = buildSchedule(all, spec)

        // If places changed, reset cached inside-place state so geofences re-report cleanly.
        if (old != null) {
            val oldPlaces = RoutineLogic.effectiveSpec(old).conditions.filterIsInstance<RoutineCondition.Place>()
            val newPlaces = spec.conditions.filterIsInstance<RoutineCondition.Place>()
            if (oldPlaces != newPlaces) {
                ScheduleRuntimeStore.clearAllPlaceStates(this, routine.id)
            }
            if (!routine.enabled) {
                ScheduleRuntimeStore.clearRoutineExecState(this, routine.id)
                PhoneModeStore.clearRoutineModes(this, routine.id)
                runCatching { PhoneModeController.sync(applicationContext) }
            }
        }

        val list = if (old == null) all + routine else all.map { if (it.id == old.id) routine else it }
        ScheduleStore.saveAll(this, list)
        LocationTriggerMonitor.syncAsync(this)
        PowerBatteryMonitor.syncAsync(this)
        ScheduleRuntimeStore.onScheduleEdited(this, old?.id)
        if (triggerNormalTick) {
            sendBroadcast(
                Intent(this, ScheduleReceiver::class.java).apply {
                    action = ScheduleReceiver.ACTION_TICK
                    putExtra("alarm_reason", "schedule_edit")
                }
            )
        }
        SchedulePlanner.updateNextAlarm(this)
        SchedulePlanner.notifyNextChanged(this)
        setResult(Activity.RESULT_OK)
        if (finishActivity) {
            finish()
        }
        return routine
    }

    // ------------------------------------------------------------------ device helpers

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

    // ------------------------------------------------------------------ UI builders

    private fun toast(res: Int) {
        android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun toastText(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun dialogBox(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }

    private fun buildLoqInSwitch(
        checked: Boolean,
        desc: String,
        onChanged: (Boolean) -> Unit,
    ): MaterialSwitch = MaterialSwitch(this).apply {
        isChecked = checked
        thumbIconDrawable = ContextCompat.getDrawable(context, R.drawable.loqin_switch_thumb_icon)
        CustomAccentApplier.tintSwitch(this)
        contentDescription = desc
        setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
    }

    private fun dialogSwitchRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit): View {
        val sw = buildLoqInSwitch(checked, label, onChanged)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setOnClickListener { sw.toggle() }
            addView(
                TextView(context).apply {
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_LoqIn_RowTitle)
                    text = label
                },
                LinearLayout.LayoutParams(0, WRAP, 1f),
            )
            addView(sw, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(12) })
        }
    }

    /** Clean pill-segmented row using the app's [SegmentedToggleUi], replacing chip clouds. */
    private fun segmentedRow(
        labels: List<String>,
        initialIndex: Int,
        onSelected: (Int) -> Unit,
    ): MaterialButtonToggleGroup {
        val group = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = initialIndex >= 0
        }
        val buttons = labels.mapIndexed { idx, label ->
            val btnId = View.generateViewId()
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = btnId
                text = label
                isAllCaps = false
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            }.also { group.addView(it) }
        }
        val selectedId = if (initialIndex in buttons.indices) buttons[initialIndex].id else View.NO_ID
        if (selectedId != View.NO_ID) {
            group.check(selectedId)
        }
        SegmentedToggleUi.apply(this, buttons, selectedId)
        group.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val idx = buttons.indexOfFirst { it.id == checkedId }
            if (idx >= 0) {
                SegmentedToggleUi.apply(this, buttons, checkedId)
                onSelected(idx)
            }
        }
        return group
    }

    private fun iconActionButton(
        iconRes: Int,
        desc: String,
        sizeDp: Int,
        onClick: () -> Unit,
    ): ImageButton = ImageButton(this).apply {
        setImageResource(iconRes)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.foqos_on_surface_variant))
        val ripple = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId)
        contentDescription = desc
        minimumWidth = dp(sizeDp)
        minimumHeight = dp(44)
        setOnClickListener { onClick() }
    }

    private fun row(
        iconRes: Int,
        title: String,
        subtitle: String?,
        onClick: () -> Unit,
        trailing: View? = null,
        accentTitle: Boolean = false,
        customTrailingLayout: Boolean = false,
    ): View {
        val res = resources
        val accent = RuleTileStyle.strongAccent(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = res.getDimensionPixelSize(
                if (subtitle == null) R.dimen.row_min_height_one_line else R.dimen.row_min_height
            )
            val vertical = if (trailing is MaterialSwitch) dp(4) else res.getDimensionPixelSize(R.dimen.row_padding_vertical)
            setPaddingRelative(
                res.getDimensionPixelSize(R.dimen.row_padding_start),
                vertical,
                res.getDimensionPixelSize(
                    if (trailing != null && trailing !is MaterialSwitch) R.dimen.row_padding_vertical else R.dimen.row_padding_end
                ),
                vertical,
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
            when {
                trailing == null -> Unit
                trailing is MaterialSwitch -> addView(trailing, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(12) })
                customTrailingLayout -> addView(trailing, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(4) })
                else -> addView(trailing, LinearLayout.LayoutParams(dp(44), dp(44)))
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
}
