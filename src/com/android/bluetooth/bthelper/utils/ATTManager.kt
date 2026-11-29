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
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass

/* This is a very basic ATT (Attribute Protocol) implementation. I have only implemented
 * what is necessary for LibrePods to function, i.e. reading and writing characteristics,
 * and receiving notifications. It is not a complete implementation of the ATT protocol.
 */

enum class ATTHandles(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A),
}

enum class ATTCCCDHandles(val value: Int) {
    TRANSPARENCY(ATTHandles.TRANSPARENCY.value + 1),
    LOUD_SOUND_REDUCTION(ATTHandles.LOUD_SOUND_REDUCTION.value + 1),
    HEARING_AID(ATTHandles.HEARING_AID.value + 1),
}

class ATTManager(
    private val serviceScope: CoroutineScope,
    private val bluetoothAdapter: BluetoothAdapter? = null,
) {
    companion object {
        private const val TAG = "ATTManager"
        private const val ATT_PSM = 0x1001
        private const val CONNECT_TIMEOUT_MS = 5000L
        private const val HIDDEN_API_BLUETOOTH_DEVICE = "Landroid/bluetooth/BluetoothDevice;"

        private const val OPCODE_READ_REQUEST: Byte = 0x0A
        private const val OPCODE_WRITE_REQUEST: Byte = 0x12
        private const val OPCODE_HANDLE_VALUE_NTF: Byte = 0x1B
    }

    private val socketLock = Any()
    private val writeLock = Any()
    private val connecting = AtomicBoolean(false)

    @Volatile private var currentSocket: BluetoothSocket? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var output: OutputStream? = null
    private val listeners = ConcurrentHashMap<Int, CopyOnWriteArrayList<(ByteArray) -> Unit>>()
    private var notificationJob: Job? = null

    // queue for non-notification PDUs (responses to requests)
    private val responses = LinkedBlockingQueue<ByteArray>(64)

    init {
        HiddenApiBypass.addHiddenApiExemptions(
            Constants.HIDDEN_API_BLUETOOTH_SOCKET,
            HIDDEN_API_BLUETOOTH_DEVICE,
        )
    }

    fun connectToSocket(device: BluetoothDevice?) {
        if (device == null) return
        if (BluetoothConnectionManager.isAttConnected) return
        if (!connecting.compareAndSet(false, true)) return

        val uuid = ParcelUuid.fromString("00000000-0000-0000-0000-000000000000")

        val job =
            serviceScope.launch(Dispatchers.IO) {
                var socketToClose: BluetoothSocket? = null
                try {
                    val activeSocket = createBluetoothSocket(device, uuid)
                    if (activeSocket == null) {
                        Log.e(TAG, "Unable to create ATT BluetoothSocket for ${device.address}")
                        return@launch
                    }
                    socketToClose = activeSocket

                    synchronized(socketLock) { currentSocket = activeSocket }

                    val connectTimeoutJob = launch {
                        delay(CONNECT_TIMEOUT_MS)
                        Log.w(TAG, "ATT socket connect timed out after ${CONNECT_TIMEOUT_MS}ms")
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

                    input = activeSocket.inputStream
                    output = activeSocket.outputStream
                    BluetoothConnectionManager.currentAttSocket = activeSocket
                    BluetoothConnectionManager.isAttConnected = true
                    connecting.set(false)

                    while (isActive && activeSocket.isConnected) {
                        val pdu = readPDU() ?: break
                        if (pdu.isEmpty()) continue
                        if (pdu[0] == OPCODE_HANDLE_VALUE_NTF) {
                            if (pdu.size < 3) {
                                Log.w(TAG, "Ignoring truncated ATT notification (size=${pdu.size})")
                                continue
                            }
                            // notification -> dispatch to listeners
                            val handle =
                                (pdu[1].toInt() and 0xFF) or ((pdu[2].toInt() and 0xFF) shl 8)
                            val value = pdu.copyOfRange(3, pdu.size)
                            listeners[handle]?.forEach { listener ->
                                try {
                                    listener(value)
                                } catch (e: Exception) {
                                    Log.w(TAG, "ATT listener threw exception", e)
                                }
                            }
                        } else {
                            // not a notification -> treat as a response for pending request(s)
                            if (!responses.offer(pdu)) {
                                responses.poll()
                                responses.offer(pdu)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Error in ATT socket lifecycle", e)
                } finally {
                    connecting.set(false)
                    input = null
                    output = null
                    responses.clear()
                    synchronized(socketLock) {
                        if (currentSocket === socketToClose) {
                            currentSocket = null
                        }
                    }
                    runCatching { socketToClose?.close() }
                    if (BluetoothConnectionManager.currentAttSocket === socketToClose) {
                        BluetoothConnectionManager.currentAttSocket = null
                    }
                    BluetoothConnectionManager.isAttConnected = false
                }
            }

        synchronized(socketLock) { notificationJob = job }
    }

    fun disconnect() {
        val jobToCancel: Job?
        val socketToClose: BluetoothSocket?
        synchronized(socketLock) {
            jobToCancel = notificationJob
            notificationJob = null
            socketToClose = currentSocket
            currentSocket = null
        }
        connecting.set(false)
        input = null
        output = null
        responses.clear()
        jobToCancel?.cancel()
        try {
            socketToClose?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing ATT socket", e)
        } finally {
            BluetoothConnectionManager.currentAttSocket = null
            BluetoothConnectionManager.isAttConnected = false
        }
    }

    fun registerListener(handle: ATTHandles, listener: (ByteArray) -> Unit) {
        listeners.computeIfAbsent(handle.value) { CopyOnWriteArrayList() }.add(listener)
    }

    fun unregisterListener(handle: ATTHandles, listener: (ByteArray) -> Unit) {
        listeners[handle.value]?.remove(listener)
    }

    fun enableNotifications(handle: ATTHandles) {
        val cccd = ATTCCCDHandles.entries.find { it.name == handle.name } ?: return
        write(cccd, byteArrayOf(0x01, 0x00))
    }

    fun read(handle: ATTHandles): ByteArray? {
        val lsb = (handle.value and 0xFF).toByte()
        val msb = ((handle.value shr 8) and 0xFF).toByte()
        val pdu = byteArrayOf(OPCODE_READ_REQUEST, lsb, msb)
        if (!writeRaw(pdu)) return null
        // wait for response placed into responses queue by the reader coroutine
        return readResponse()
    }

    fun write(handle: ATTHandles, value: ByteArray) {
        val lsb = (handle.value and 0xFF).toByte()
        val msb = ((handle.value shr 8) and 0xFF).toByte()
        val pdu = byteArrayOf(OPCODE_WRITE_REQUEST, lsb, msb) + value
        if (!writeRaw(pdu)) return
        // usually a Write Response (0x13) will arrive; wait for it (but discard return)
        readResponse()
    }

    fun write(handle: ATTCCCDHandles, value: ByteArray) {
        val lsb = (handle.value and 0xFF).toByte()
        val msb = ((handle.value shr 8) and 0xFF).toByte()
        val pdu = byteArrayOf(OPCODE_WRITE_REQUEST, lsb, msb) + value
        if (!writeRaw(pdu)) return
        // usually a Write Response (0x13) will arrive; wait for it (but discard return)
        readResponse()
    }

    private fun writeRaw(pdu: ByteArray): Boolean {
        return synchronized(writeLock) {
            val out = output ?: return false
            try {
                out.write(pdu)
                out.flush()
                Log.d(TAG, "writeRaw: ${pdu.joinToString(" ") { String.format("%02X", it) }}")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error writing ATT PDU", e)
                false
            }
        }
    }

    // read raw PDU directly from input stream (blocking)
    private fun readPDU(): ByteArray? {
        val inp = input ?: return null
        val buffer = ByteArray(512)
        val len = inp.read(buffer)
        if (len < 0) {
            return null
        }
        if (len == 0) {
            return ByteArray(0)
        }
        return buffer.copyOfRange(0, len)
    }

    // wait for a response PDU produced by the background reader
    private fun readResponse(timeoutMs: Long = 2000): ByteArray? {
        try {
            val resp = responses.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
            if (resp.size <= 1) {
                return ByteArray(0)
            }
            return resp.copyOfRange(1, resp.size)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return null
    }

    private fun createBluetoothSocket(device: BluetoothDevice, uuid: ParcelUuid): BluetoothSocket? {
        @Suppress("DEPRECATION")
        val adapter = bluetoothAdapter ?: BluetoothAdapter.getDefaultAdapter()
        val type = BluetoothSocket.TYPE_L2CAP
        val constructorSpecs = buildList<Array<Any>> {
            if (adapter != null) {
                // Android 17 (API 37+) primary BluetoothSocket constructors
                add(arrayOf(adapter, device, type, true, true, ATT_PSM, uuid))
                add(arrayOf(adapter, device, type, true, true, ATT_PSM, uuid, false, false))
            }
            // Legacy pre-API 37 constructor signatures
            add(arrayOf(device, type, true, true, ATT_PSM, uuid))
            add(arrayOf(device, type, 1, true, true, ATT_PSM, uuid))
            add(arrayOf(type, 1, true, true, device, ATT_PSM, uuid))
            add(arrayOf(type, true, true, device, ATT_PSM, uuid))
        }

        for ((index, params) in constructorSpecs.withIndex()) {
            try {
                val socket =
                    HiddenApiBypass.newInstance(BluetoothSocket::class.java, *params)
                        as BluetoothSocket
                Log.d(TAG, "Created ATT L2CAP BluetoothSocket with constructor spec $index")
                return socket
            } catch (e: Exception) {
                Log.w(TAG, "ATT BluetoothSocket constructor spec $index failed: ${e.message}")
            }
        }

        try {
            val socket =
                HiddenApiBypass.invoke(
                    BluetoothDevice::class.java,
                    device,
                    "createL2capSocket",
                    ATT_PSM,
                ) as? BluetoothSocket
            if (socket != null) {
                Log.d(TAG, "Created ATT L2CAP BluetoothSocket via BluetoothDevice.createL2capSocket")
                return socket
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback BluetoothDevice.createL2capSocket failed", e)
        }
        return null
    }
}
