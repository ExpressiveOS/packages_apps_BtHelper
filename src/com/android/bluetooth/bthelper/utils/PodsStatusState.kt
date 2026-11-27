/*
 * SPDX-FileCopyrightText: 2026 The ExpressiveOS Project
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.utils

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import com.android.bluetooth.bthelper.R
import java.util.concurrent.CopyOnWriteArraySet

data class PodsStatusSnapshot(
    val connected: Boolean = false,
    val modelName: String = "",
    val iconRes: Int = R.drawable.ic_pod,
    val isSingleDevice: Boolean = false,
    val leftBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
    val rightBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
    val caseBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
    val headsetBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
    val leftCharging: Boolean = false,
    val rightCharging: Boolean = false,
    val caseCharging: Boolean = false,
    val headsetCharging: Boolean = false,
) {
    val hasAnyValidBattery: Boolean
        get() =
            if (isSingleDevice) {
                headsetBattery in 0..100
            } else {
                leftBattery in 0..100 || rightBattery in 0..100 || caseBattery in 0..100
            }
}

object PodsStatusState {
    fun interface Listener {
        fun onSnapshotChanged(snapshot: PodsStatusSnapshot)
    }

    @Volatile
    var currentSnapshot: PodsStatusSnapshot = PodsStatusSnapshot()
        private set

    private val listeners = CopyOnWriteArraySet<Listener>()

    fun update(snapshot: PodsStatusSnapshot) {
        if (currentSnapshot == snapshot) return
        currentSnapshot = snapshot
        listeners.forEach { it.onSnapshotChanged(snapshot) }
    }

    fun clear() {
        update(PodsStatusSnapshot())
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun resolveSnapshot(context: Context): PodsStatusSnapshot {
        val live = currentSnapshot
        if (live.connected) {
            return live
        }

        val btManager = context.getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter = btManager?.adapter ?: return live
        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }

        val activePods = bonded.firstOrNull { device ->
            try {
                device.isConnected &&
                    device.getMetadataStringCompat(BluetoothDevice.METADATA_COMPANION_APP) ==
                        com.android.bluetooth.bthelper.Constants.AUTHORITY_BTHELPER
            } catch (_: SecurityException) {
                false
            }
        } ?: return live

        val model = activePods.getMetadataStringCompat(BluetoothDevice.METADATA_MODEL_NAME)
            ?: try {
                activePods.alias ?: activePods.name ?: context.getString(R.string.app_name)
            } catch (_: SecurityException) {
                context.getString(R.string.app_name)
            }

        val leftBatt = activePods.getMetadataIntCompat(BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY)
        val rightBatt = activePods.getMetadataIntCompat(BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY)
        val caseBatt = activePods.getMetadataIntCompat(BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY)
        val mainBatt = activePods.getMetadataIntCompat(BluetoothDevice.METADATA_MAIN_BATTERY)

        val single = leftBatt == BluetoothDevice.BATTERY_LEVEL_UNKNOWN &&
            rightBatt == BluetoothDevice.BATTERY_LEVEL_UNKNOWN &&
            caseBatt == BluetoothDevice.BATTERY_LEVEL_UNKNOWN &&
            mainBatt in 0..100

        return PodsStatusSnapshot(
            connected = true,
            modelName = model,
            iconRes = BluetoothConnectionManager.currentModel?.let { pods ->
                when (pods) {
                    is com.android.bluetooth.bthelper.utils.models.RegularPods -> pods.drawable
                    is com.android.bluetooth.bthelper.utils.models.SinglePods -> pods.drawable
                    else -> R.drawable.ic_pod
                }
            } ?: if (single) R.drawable.ic_headphones else R.drawable.ic_earbuds,
            isSingleDevice = single,
            leftBattery = leftBatt,
            rightBattery = rightBatt,
            caseBattery = caseBatt,
            headsetBattery = mainBatt,
            leftCharging = activePods.getMetadataBoolCompat(BluetoothDevice.METADATA_UNTETHERED_LEFT_CHARGING),
            rightCharging = activePods.getMetadataBoolCompat(BluetoothDevice.METADATA_UNTETHERED_RIGHT_CHARGING),
            caseCharging = activePods.getMetadataBoolCompat(BluetoothDevice.METADATA_UNTETHERED_CASE_CHARGING),
            headsetCharging = activePods.getMetadataBoolCompat(BluetoothDevice.METADATA_MAIN_CHARGING),
        )
    }

    private fun BluetoothDevice.getMetadataStringCompat(key: Int): String? {
        return try {
            getMetadata(key)?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun BluetoothDevice.getMetadataIntCompat(key: Int): Int {
        return getMetadataStringCompat(key)?.toIntOrNull() ?: BluetoothDevice.BATTERY_LEVEL_UNKNOWN
    }

    private fun BluetoothDevice.getMetadataBoolCompat(key: Int): Boolean {
        return getMetadataStringCompat(key)?.equals("TRUE", ignoreCase = true) == true
    }
}
