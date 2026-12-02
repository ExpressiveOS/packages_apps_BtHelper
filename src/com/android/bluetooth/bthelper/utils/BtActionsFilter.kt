/*
 * SPDX-FileCopyrightText: Federico Dossena
 * SPDX-FileCopyrightText: The MoKee Open Source Project
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

package com.android.bluetooth.bthelper.utils

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset

object BtActionsFilter {
    private val btActions: MutableSet<String> = mutableSetOf()
    @Volatile private var isRegistered: Boolean = false

    @Synchronized
    fun shouldHandleAction(action: String): Boolean {
        return btActions.contains(action)
    }

    @Synchronized
    fun onCreate() {
        if (isRegistered) return
        btActions.add(BluetoothDevice.ACTION_ACL_CONNECTED)
        btActions.add(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        btActions.add(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        btActions.add(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        btActions.add(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        isRegistered = true
    }
}
