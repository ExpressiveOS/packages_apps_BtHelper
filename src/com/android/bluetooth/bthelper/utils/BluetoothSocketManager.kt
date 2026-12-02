/*
 * SPDX-FileCopyrightText: LibrePods Contributors
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.utils

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import com.android.bluetooth.bthelper.Constants
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass

class BluetoothSocketManager(
    private val serviceScope: CoroutineScope,
    private val bluetoothAdapter: BluetoothAdapter?,
    private val onSocketOpened: (BluetoothDevice) -> Unit,
    private val onIncomingCall: () -> Unit,
    private val onCallReceived: () -> Unit,
    private val onDeviceConnected: () -> Unit,
    private val onSocketClosed: () -> Unit,
) {

    private val socketLock = Any()
    private val connecting = AtomicBoolean(false)
    private var currentSocket: BluetoothSocket? = null
    private var socketJob: Job? = null
    private var delayedInitJob: Job? = null

    init {
        HiddenApiBypass.addHiddenApiExemptions(
            Constants.HIDDEN_API_BLUETOOTH_SOCKET,
            HIDDEN_API_BLUETOOTH_DEVICE,
        )
    }

    fun connectToSocket(device: BluetoothDevice?) {
        if (device == null) return
        if (BluetoothConnectionManager.isConnected) return
        if (!connecting.compareAndSet(false, true)) return

        val job =
            serviceScope.launch(Dispatchers.IO) {
                var socketToClose: BluetoothSocket? = null
                try {
                    val activeSocket = createBluetoothSocket(device, Constants.PODS_UUID)
                    if (activeSocket == null) {
                        Log.e(TAG, "Unable to create L2CAP BluetoothSocket for ${device.address}")
                        return@launch
                    }
                    socketToClose = activeSocket

                    synchronized(socketLock) { currentSocket = activeSocket }

                    val connectTimeoutJob = launch {
                        delay(CONNECT_TIMEOUT_MS)
                        Log.w(TAG, "Socket connect timed out after ${CONNECT_TIMEOUT_MS}ms")
                        runCatching { activeSocket.close() }
                    }
                    try {
                        activeSocket.connect()
                    } finally {
                        connectTimeoutJob.cancel()
                    }

                    if (!isActive || !activeSocket.isConnected) {
                        return@launch
                    }

                    BluetoothConnectionManager.currentSocket = activeSocket
                    BluetoothConnectionManager.isConnected = true
                    connecting.set(false)
                    onSocketOpened(device)

                    sendInitialHandshake()
                    delay(200)
                    AACPManager.sendSetFeatureFlagsPacket()
                    delay(200)
                    AACPManager.sendNotificationRequest()
                    delay(200)
                    AACPManager.sendRequestProximityKeys(
                        (AACPManager.ProximityKeyType.IRK.value +
                                AACPManager.ProximityKeyType.ENC_KEY.value)
                            .toByte()
                    )
                    onIncomingCall()

                    val initFollowupJob = launch {
                        delay(DELAYED_HANDSHAKE_MS)
                        if (isActive && activeSocket.isConnected) {
                            AACPManager.sendPacket(AACPManager.createHandshakePacket())
                            AACPManager.sendSetFeatureFlagsPacket()
                            AACPManager.sendNotificationRequest()
                            AACPManager.sendRequestProximityKeys(
                                AACPManager.ProximityKeyType.IRK.value
                            )
                            onCallReceived()
                        }
                    }
                    synchronized(socketLock) {
                        delayedInitJob?.cancel()
                        delayedInitJob = initFollowupJob
                    }

                    onDeviceConnected()

                    val buffer = ByteArray(1024)
                    val inputStream = activeSocket.inputStream
                    while (isActive && activeSocket.isConnected) {
                        val bytesRead = inputStream.read(buffer)
                        if (bytesRead > 0) {
                            val data = buffer.copyOfRange(0, bytesRead)
                            AACPManager.receivePacket(data)
                        } else if (bytesRead == -1) {
                            break
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Error in Bluetooth socket lifecycle", e)
                } finally {
                    connecting.set(false)
                    val initToCancel: Job?
                    synchronized(socketLock) {
                        initToCancel = delayedInitJob
                        delayedInitJob = null
                        if (currentSocket === socketToClose) {
                            currentSocket = null
                        }
                    }
                    initToCancel?.cancel()
                    runCatching { socketToClose?.close() }
                        .onFailure { Log.e(TAG, "Error closing socket", it) }
                    if (BluetoothConnectionManager.currentSocket === socketToClose) {
                        BluetoothConnectionManager.currentSocket = null
                    }
                    BluetoothConnectionManager.isConnected = false
                    onSocketClosed()
                }
            }

        synchronized(socketLock) { socketJob = job }
    }

    private fun sendInitialHandshake() {
        AACPManager.sendPacket(AACPManager.createHandshakePacket())
        AACPManager.sendSetFeatureFlagsPacket()
        AACPManager.sendNotificationRequest()
        AACPManager.sendRequestProximityKeys(
            (AACPManager.ProximityKeyType.IRK.value +
                    AACPManager.ProximityKeyType.ENC_KEY.value)
                .toByte()
        )
    }

    private fun createBluetoothSocket(device: BluetoothDevice, uuid: ParcelUuid): BluetoothSocket? {
        @Suppress("DEPRECATION")
        val adapter = bluetoothAdapter ?: BluetoothAdapter.getDefaultAdapter()
        val type = BluetoothSocket.TYPE_L2CAP
        val constructorSpecs = buildList<Array<Any>> {
            if (adapter != null) {
                // Android 17 (API 37+) primary BluetoothSocket constructors
                add(arrayOf(adapter, device, type, true, true, AACP_PSM, uuid))
                add(arrayOf(adapter, device, type, true, true, AACP_PSM, uuid, false, false))
            }
            // Legacy pre-API 37 constructor signatures
            add(arrayOf(device, type, true, true, AACP_PSM, uuid))
            add(arrayOf(device, type, 1, true, true, AACP_PSM, uuid))
            add(arrayOf(type, 1, true, true, device, AACP_PSM, uuid))
            add(arrayOf(type, true, true, device, AACP_PSM, uuid))
        }

        for ((index, params) in constructorSpecs.withIndex()) {
            try {
                val socket =
                    HiddenApiBypass.newInstance(BluetoothSocket::class.java, *params)
                        as BluetoothSocket
                Log.d(TAG, "Created L2CAP BluetoothSocket with constructor spec $index")
                return socket
            } catch (e: Exception) {
                Log.w(TAG, "BluetoothSocket constructor spec $index failed: ${e.message}")
            }
        }

        try {
            val socket =
                HiddenApiBypass.invoke(
                    BluetoothDevice::class.java,
                    device,
                    "createL2capSocket",
                    AACP_PSM,
                ) as? BluetoothSocket
            if (socket != null) {
                Log.d(TAG, "Created L2CAP BluetoothSocket via BluetoothDevice.createL2capSocket")
                return socket
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback BluetoothDevice.createL2capSocket failed", e)
        }
        return null
    }

    fun disconnect() {
        val jobToCancel: Job?
        val initJobToCancel: Job?
        val socketToClose: BluetoothSocket?
        synchronized(socketLock) {
            jobToCancel = socketJob
            socketJob = null
            initJobToCancel = delayedInitJob
            delayedInitJob = null
            socketToClose = currentSocket
            currentSocket = null
        }
        connecting.set(false)
        initJobToCancel?.cancel()
        jobToCancel?.cancel()
        try {
            socketToClose?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing socket", e)
        }
        BluetoothConnectionManager.currentSocket = null
        BluetoothConnectionManager.isConnected = false
    }

    companion object {
        const val TAG: String = "BluetoothSocketManager"
        private const val AACP_PSM = 0x1001
        private const val CONNECT_TIMEOUT_MS = 5000L
        private const val DELAYED_HANDSHAKE_MS = 5000L
        private const val HIDDEN_API_BLUETOOTH_DEVICE = "Landroid/bluetooth/BluetoothDevice;"
    }
}
