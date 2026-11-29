/*
 * SPDX-FileCopyrightText: 2026 The ExpressiveOS Project
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.android.bluetooth.bthelper.R
import com.android.bluetooth.bthelper.utils.PodsStatusSnapshot
import com.android.settingslib.widget.GroupSectionDividerMixin
import com.android.settingslib.widget.theme.R as themeR

class PodStatusPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs), GroupSectionDividerMixin {

    private var snapshot: PodsStatusSnapshot = PodsStatusSnapshot()

    init {
        layoutResource = R.layout.preference_pod_status
        isSelectable = false
        isPersistent = false
        isVisible = true
    }

    fun updateSnapshot(newSnapshot: PodsStatusSnapshot) {
        snapshot = newSnapshot
        isVisible = true
        notifyChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.isDividerAllowedAbove = false
        holder.isDividerAllowedBelow = false

        val iconView = holder.findViewById(R.id.pod_model_icon) as? ImageView
        val titleView = holder.findViewById(R.id.pod_model_title) as? TextView
        val subtitleView = holder.findViewById(R.id.pod_model_subtitle) as? TextView
        val multiRow = holder.findViewById(R.id.pod_multi_battery_row) as? LinearLayout
        val singleRow = holder.findViewById(R.id.pod_single_battery_row)

        if (!snapshot.connected) {
            iconView?.setImageResource(R.drawable.ic_earbuds)
            iconView?.imageTintList = ColorStateList.valueOf(
                context.getColor(themeR.color.settingslib_materialColorOnSurfaceVariant)
            )
            titleView?.text = context.getString(R.string.pod_status_disconnected_title)
            subtitleView?.text = context.getString(R.string.pod_status_disconnected_subtitle)
            multiRow?.visibility = View.GONE
            singleRow?.visibility = View.GONE
            return
        }

        iconView?.setImageResource(snapshot.iconRes)
        iconView?.imageTintList = when (snapshot.iconRes) {
            R.drawable.ic_earbuds, R.drawable.ic_headphones, R.drawable.ic_pod ->
                ColorStateList.valueOf(context.getColor(themeR.color.settingslib_materialColorPrimary))
            else -> null
        }
        titleView?.text = snapshot.modelName.ifBlank { context.getString(R.string.app_name) }

        if (!snapshot.hasAnyValidBattery) {
            subtitleView?.text = context.getString(R.string.pod_status_connected_waiting_subtitle)
            multiRow?.visibility = View.GONE
            singleRow?.visibility = View.GONE
            return
        }

        subtitleView?.text = context.getString(R.string.pod_status_connected_subtitle)

        if (snapshot.isSingleDevice) {
            multiRow?.visibility = View.GONE
            singleRow?.visibility = View.VISIBLE
            bindBatteryPill(
                container = holder.findViewById(R.id.pill_headset_container),
                icon = holder.findViewById(R.id.pill_headset_icon) as? ImageView,
                valueView = holder.findViewById(R.id.pill_headset_value) as? TextView,
                level = snapshot.headsetBattery,
                charging = snapshot.headsetCharging,
                labelPrefix = context.getString(R.string.pod_battery_headset_label),
                a11yLabel = context.getString(R.string.pod_battery_headset_label),
            )
        } else {
            multiRow?.visibility = View.VISIBLE
            singleRow?.visibility = View.GONE
            applyMultiBatteryLayoutForFontScale(holder, multiRow)

            bindBatteryPill(
                container = holder.findViewById(R.id.pill_left_container),
                icon = holder.findViewById(R.id.pill_left_icon) as? ImageView,
                valueView = holder.findViewById(R.id.pill_left_value) as? TextView,
                level = snapshot.leftBattery,
                charging = snapshot.leftCharging,
                labelPrefix = context.getString(R.string.pod_battery_left_short),
                a11yLabel = context.getString(R.string.pod_battery_left_a11y),
            )
            bindBatteryPill(
                container = holder.findViewById(R.id.pill_right_container),
                icon = holder.findViewById(R.id.pill_right_icon) as? ImageView,
                valueView = holder.findViewById(R.id.pill_right_value) as? TextView,
                level = snapshot.rightBattery,
                charging = snapshot.rightCharging,
                labelPrefix = context.getString(R.string.pod_battery_right_short),
                a11yLabel = context.getString(R.string.pod_battery_right_a11y),
            )
            bindBatteryPill(
                container = holder.findViewById(R.id.pill_case_container),
                icon = holder.findViewById(R.id.pill_case_icon) as? ImageView,
                valueView = holder.findViewById(R.id.pill_case_value) as? TextView,
                level = snapshot.caseBattery,
                charging = snapshot.caseCharging,
                labelPrefix = context.getString(R.string.pod_battery_case_short),
                a11yLabel = context.getString(R.string.pod_battery_case_a11y),
            )
        }
    }

    private fun applyMultiBatteryLayoutForFontScale(
        holder: PreferenceViewHolder,
        multiRow: LinearLayout?,
    ) {
        if (multiRow == null) return
        val stacked = context.resources.configuration.fontScale >= LARGE_FONT_STACK_THRESHOLD
        val density = context.resources.displayMetrics.density
        val dp1 = (1f * density).toInt().coerceAtLeast(1)
        val dp4 = (4f * density).toInt()
        val dp8 = (8f * density).toInt()
        val dp16 = (16f * density).toInt()

        multiRow.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        val pills = listOf(
            (holder.findViewById(R.id.pill_left_container) as? LinearLayout) to
                (holder.findViewById(R.id.pill_left_value) as? TextView),
            (holder.findViewById(R.id.pill_right_container) as? LinearLayout) to
                (holder.findViewById(R.id.pill_right_value) as? TextView),
            (holder.findViewById(R.id.pill_case_container) as? LinearLayout) to
                (holder.findViewById(R.id.pill_case_value) as? TextView),
        )
        for ((pill, valueView) in pills) {
            if (pill != null) {
                val lp =
                    (pill.layoutParams as? LinearLayout.LayoutParams)
                        ?: LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                if (stacked) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.weight = 0f
                    pill.orientation = LinearLayout.HORIZONTAL
                    pill.gravity = Gravity.CENTER_VERTICAL
                    pill.setPadding(dp16, dp8, dp16, dp8)
                } else {
                    lp.width = 0
                    lp.weight = 1f
                    pill.orientation = LinearLayout.VERTICAL
                    pill.gravity = Gravity.CENTER
                    pill.setPadding(dp8, dp8, dp8, dp8)
                }
                pill.layoutParams = lp
            }
            if (valueView != null) {
                val vlp =
                    (valueView.layoutParams as? LinearLayout.LayoutParams)
                        ?: LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                if (stacked) {
                    vlp.topMargin = 0
                    vlp.setMarginStart(dp8)
                    valueView.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                } else {
                    vlp.topMargin = dp4
                    vlp.setMarginStart(0)
                    valueView.gravity = Gravity.CENTER
                }
                valueView.layoutParams = vlp
            }
        }

        val spacers = listOf(
            holder.findViewById(R.id.pill_spacer_1),
            holder.findViewById(R.id.pill_spacer_2),
        )
        for (spacer in spacers) {
            val slp = spacer?.layoutParams ?: continue
            if (stacked) {
                slp.width = dp1
                slp.height = dp8
            } else {
                slp.width = dp8
                slp.height = dp1
            }
            spacer.layoutParams = slp
        }
    }

    private fun bindBatteryPill(
        container: View?,
        icon: ImageView?,
        valueView: TextView?,
        level: Int,
        charging: Boolean,
        labelPrefix: String,
        a11yLabel: String,
    ) {
        val valid = level in 0..100
        val low = valid && level <= 20 && !charging

        val (bgRes, fgRes) = when {
            charging && valid ->
                themeR.color.settingslib_materialColorPrimaryContainer to
                    themeR.color.settingslib_materialColorOnPrimaryContainer
            low ->
                themeR.color.settingslib_materialColorErrorContainer to
                    themeR.color.settingslib_materialColorOnErrorContainer
            valid ->
                themeR.color.settingslib_materialColorSecondaryContainer to
                    themeR.color.settingslib_materialColorOnSecondaryContainer
            else ->
                themeR.color.settingslib_materialColorSurfaceContainerHigh to
                    themeR.color.settingslib_materialColorOnSurfaceVariant
        }

        val bgColor = context.getColor(bgRes)
        val fgColor = context.getColor(fgRes)

        (container?.background?.mutate() as? GradientDrawable)?.setColor(bgColor)
            ?: container?.setBackgroundTintList(ColorStateList.valueOf(bgColor))

        icon?.imageTintList = ColorStateList.valueOf(fgColor)
        valueView?.setTextColor(fgColor)
        valueView?.fontFeatureSettings = "tnum"
        valueView?.text = when {
            !valid -> context.getString(R.string.pod_battery_unavailable_format, labelPrefix)
            charging -> context.getString(R.string.pod_battery_charging_format, labelPrefix, level)
            else -> context.getString(R.string.pod_battery_percent_format, labelPrefix, level)
        }
        container?.contentDescription = when {
            !valid -> context.getString(R.string.pod_battery_a11y_unavailable, a11yLabel)
            charging -> context.getString(R.string.pod_battery_a11y_charging, a11yLabel, level)
            else -> context.getString(R.string.pod_battery_a11y_level, a11yLabel, level)
        }
        container?.alpha = 1f
    }

    companion object {
        private const val LARGE_FONT_STACK_THRESHOLD = 1.5f
    }
}
