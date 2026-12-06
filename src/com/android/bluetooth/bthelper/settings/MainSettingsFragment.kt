/*
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-FileCopyrightText: 2026 The ExpressiveOS Project
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.preference.Preference
import androidx.preference.Preference.OnPreferenceChangeListener
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.RecyclerView
import com.android.bluetooth.bthelper.Constants
import com.android.bluetooth.bthelper.R
import com.android.bluetooth.bthelper.isLowLatencySupported
import com.android.bluetooth.bthelper.utils.PodsStatusSnapshot
import com.android.bluetooth.bthelper.utils.PodsStatusState
import com.android.settingslib.widget.SettingsBasePreferenceFragment

class MainSettingsFragment : SettingsBasePreferenceFragment(), OnPreferenceChangeListener {

    private var podStatusPref: PodStatusPreference? = null

    private val idleHideScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            when (newState) {
                RecyclerView.SCROLL_STATE_DRAGGING -> recyclerView.isVerticalScrollBarEnabled = true
                RecyclerView.SCROLL_STATE_IDLE -> recyclerView.isVerticalScrollBarEnabled = false
            }
        }
    }

    private val podsStatusListener = PodsStatusState.Listener { snapshot ->
        view?.post { refreshPodStatus(snapshot) }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = context ?: return
            refreshPodStatus(PodsStatusState.resolveSnapshot(ctx))
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.setStorageDeviceProtected()
        setPreferencesFromResource(R.xml.main_settings, rootKey)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView?.apply {
            isVerticalScrollBarEnabled = false
            addOnScrollListener(idleHideScrollListener)
        }

        podStatusPref = findPreference(KEY_POD_STATUS_HEADER)

        val switchKeys = listOf(
            Constants.KEY_AUTOMATIC_EAR_DETECTION,
            Constants.KEY_DISCONNECT_WHEN_NOT_WEARING,
            Constants.KEY_PERSONALIZED_VOLUME,
            Constants.KEY_CONVERSATIONAL_AWARENESS,
            Constants.KEY_RELATIVE_CONVERSATIONAL_AWARENESS_VOLUME,
            Constants.KEY_CONVERSATIONAL_AWARENESS_PAUSE_MUSIC,
            Constants.KEY_HEAD_GESTURES,
            Constants.KEY_USE_ALTERNATE_HEAD_TRACKING_PACKETS,
        )

        switchKeys.forEach { key ->
            findPreference<SwitchPreferenceCompat>(key)?.onPreferenceChangeListener =
                this@MainSettingsFragment
        }

        val audioCategory = findPreference<PreferenceCategory>(KEY_CATEGORY_AUDIO)
        val lowLatencyPref = findPreference<SwitchPreferenceCompat>(Constants.KEY_LOW_LATENCY_AUDIO)
        if (!requireContext().isLowLatencySupported()) {
            if (audioCategory != null) {
                preferenceScreen.removePreference(audioCategory)
            } else if (lowLatencyPref != null) {
                preferenceScreen.removePreference(lowLatencyPref)
            }
        } else {
            lowLatencyPref?.apply {
                isEnabled = true
                onPreferenceChangeListener = this@MainSettingsFragment
            }
        }

        refreshPodStatus(PodsStatusState.resolveSnapshot(requireContext()))
    }

    override fun onDestroyView() {
        listView?.removeOnScrollListener(idleHideScrollListener)
        super.onDestroyView()
    }

    override fun onStart() {
        super.onStart()
        PodsStatusState.addListener(podsStatusListener)
        val filter = IntentFilter().apply {
            addAction(Constants.ACTION_BATTERY_LEVEL_CHANGED)
            addAction(Constants.ACTION_CONNECTED)
            addAction(Constants.ACTION_DISCONNECTED)
            addAction(Constants.ACTION_NAME_CHANGED)
        }
        requireContext().registerReceiver(
            bluetoothReceiver,
            filter,
            Context.RECEIVER_EXPORTED,
        )
        refreshPodStatus(PodsStatusState.resolveSnapshot(requireContext()))
    }

    override fun onStop() {
        PodsStatusState.removeListener(podsStatusListener)
        try {
            requireContext().unregisterReceiver(bluetoothReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onStop()
    }

    private fun refreshPodStatus(snapshot: PodsStatusSnapshot) {
        podStatusPref?.updateSnapshot(snapshot)
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any): Boolean {
        val checked = newValue as? Boolean
        if (checked != null) {
            listView?.performHapticFeedback(
                if (checked) {
                    HapticFeedbackConstants.TOGGLE_ON
                } else {
                    HapticFeedbackConstants.TOGGLE_OFF
                }
            )
        }
        return true
    }

    companion object {
        const val TAG: String = "MainSettingsFragment"
        private const val KEY_POD_STATUS_HEADER = "pod_status_header"
        private const val KEY_CATEGORY_AUDIO = "category_audio"
    }
}
