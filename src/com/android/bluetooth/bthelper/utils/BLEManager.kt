/*
 * SPDX-FileCopyrightText: LibrePods Contributors
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */
package com.android.bluetooth.bthelper.utils

import android.bluetooth.BluetoothAssignedNumbers
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.android.bluetooth.bthelper.Constants
import com.android.bluetooth.bthelper.getSharedPreferences
import com.android.bluetooth.bthelper.utils.models.*
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Manager for Bluetooth Low Energy scanning operations specifically for AirPods */
@OptIn(ExperimentalEncodingApi::class)
class BLEManager(private val context: Context, private val keyStorageManager: KeyStorageManager) {

    data class AirPodsStatus(
        val address: String = "",
        val lastSeen: Long = System.currentTimeMillis(),
        val paired: Boolean = false,
        val model: IPods? = null,
        val leftBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
        val rightBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
        val caseBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
        val headsetBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
        val isLeftInEar: Boolean = false,
        val isRightInEar: Boolean = false,
        val isLeftCharging: Boolean = false,
        val isRightCharging: Boolean = false,
        val isCaseCharging: Boolean = false,
        val isHeadsetCharging: Boolean = false,
        val lidOpen: Boolean = false,
        val connectionState: String = Constants.STATE_UNKNOWN,
    )

    private data class CachedKeyEntry(
        val encryptedBase64: String,
        val ivBase64: String,
        val decrypted: ByteArray,
    )

    fun getMostRecentStatus(): AirPodsStatus {
        return deviceStatusMap.values.maxByOrNull { it.lastSeen } ?: AirPodsStatus()
    }

    interface AirPodsStatusListener {
        fun onDeviceStatusChanged(currStatus: AirPodsStatus, prevStatus: AirPodsStatus?)

        fun onBroadcastFromNewAddress(status: AirPodsStatus)

        fun onLidStateChanged(status: AirPodsStatus?, lidOpen: Boolean)

        fun onEarStateChanged(status: AirPodsStatus, leftInEar: Boolean, rightInEar: Boolean)

        fun onBatteryChanged(status: AirPodsStatus)
    }

    private val scanLock = Any()
    private val cacheLock = Any()

    private var bluetoothLeScanner: BluetoothLeScanner? = null
    @Volatile private var scanCallback: ScanCallback? = null
    @Volatile private var airPodsStatusListener: AirPodsStatusListener? = null
    private val deviceStatusMap = ConcurrentHashMap<String, AirPodsStatus>()
    private val verifiedAddresses = LinkedHashSet<String>()
    private val rejectedAddresses = LinkedHashMap<String, Long>(64, 0.75f, true)
    private val lastProcessedAt = LinkedHashMap<String, Long>(32, 0.75f, true)
    private val cachedKeys = HashMap<AACPManager.ProximityKeyType, CachedKeyEntry>()

    private val sharedPreferences: SharedPreferences = context.getSharedPreferences()
    private val powerManager: PowerManager? = context.getSystemService(PowerManager::class.java)

    @Volatile private var scanningRequested: Boolean = false
    private var screenReceiverRegistered: Boolean = false
    private var currentGlobalLidState: Boolean? = null
    private var lastBroadcastTime: Long = 0

    private val cleanupHandler = Handler(Looper.getMainLooper())
    private val cleanupRunnable =
        object : Runnable {
            override fun run() {
                if (!scanningRequested || scanCallback == null) return
                cleanupStaleDevices()
                checkLidStateTimeout()
                cleanupHandler.removeCallbacks(this)
                if (scanningRequested && scanCallback != null) {
                    cleanupHandler.postDelayed(this, CLEANUP_INTERVAL_MS)
                }
            }
        }

    private val screenStateReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        synchronized(scanLock) {
                            stopActiveScanLocked()
                        }
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        synchronized(scanLock) {
                            if (scanningRequested) {
                                startActiveScanLocked()
                            }
                        }
                    }
                }
            }
        }

    fun setAirPodsStatusListener(listener: AirPodsStatusListener) {
        airPodsStatusListener = listener
    }

    fun invalidateKeyCache() {
        synchronized(cacheLock) {
            cachedKeys.values.forEach { it.decrypted.fill(0) }
            cachedKeys.clear()
            rejectedAddresses.clear()
            verifiedAddresses.clear()
        }
    }

    fun startScanning() {
        synchronized(scanLock) {
            scanningRequested = true
            registerScreenReceiverLocked()
            if (powerManager?.isInteractive == false) {
                stopActiveScanLocked()
                return
            }
            startActiveScanLocked()
        }
    }

    private fun registerScreenReceiverLocked() {
        if (screenReceiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
        try {
            context.registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register screen state receiver", e)
        }
    }

    private fun unregisterScreenReceiverLocked() {
        if (!screenReceiverRegistered) return
        try {
            context.unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
        } finally {
            screenReceiverRegistered = false
        }
    }

    private fun startActiveScanLocked() {
        try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val btAdapter = btManager.adapter ?: return

            stopActiveScanLocked()

            if (!btAdapter.isEnabled) {
                return
            }

            bluetoothLeScanner = btAdapter.bluetoothLeScanner
            val scanner = bluetoothLeScanner ?: return

            val scanSettings =
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .setReportDelay(SCAN_REPORT_DELAY_MS)
                    .build()

            val manufacturerData = ByteArray(27)
            val manufacturerDataMask = ByteArray(27)

            manufacturerData[0] = 7
            manufacturerData[1] = 25

            manufacturerDataMask[0] = -1
            manufacturerDataMask[1] = -1

            val scanFilter =
                ScanFilter.Builder()
                    .setManufacturerData(
                        BluetoothAssignedNumbers.APPLE,
                        manufacturerData,
                        manufacturerDataMask,
                    )
                    .build()

            val callback =
                object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val address = result.device?.address ?: return
                        val now = SystemClock.elapsedRealtime()
                        val shouldSkip =
                            synchronized(cacheLock) {
                                val prev = lastProcessedAt[address]
                                if (prev != null && now - prev < UNBATCHED_THROTTLE_MS) {
                                    true
                                } else {
                                    lastProcessedAt[address] = now
                                    trimMapLocked(lastProcessedAt, MAX_PROCESSED_CACHE_SIZE)
                                    false
                                }
                            }
                        if (!shouldSkip) {
                            processScanResult(result)
                        }
                    }

                    override fun onBatchScanResults(results: List<ScanResult>) {
                        if (results.isEmpty()) return
                        // Keep only the latest advertisement per address within this batch.
                        val latestByAddress = LinkedHashMap<String, ScanResult>(results.size)
                        for (result in results) {
                            val address = result.device?.address ?: continue
                            latestByAddress[address] = result
                        }
                        synchronized(cacheLock) { lastProcessedAt.clear() }
                        for (result in latestByAddress.values) {
                            processScanResult(result)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        Log.w(TAG, "BLE scan failed with errorCode=$errorCode")
                    }
                }

            scanCallback = callback
            scanner.startScan(listOf(scanFilter), scanSettings, callback)

            cleanupHandler.removeCallbacks(cleanupRunnable)
            cleanupHandler.postDelayed(cleanupRunnable, CLEANUP_INTERVAL_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "Error starting BLE scan", t)
        }
    }

    private fun stopActiveScanLocked() {
        try {
            val scanner = bluetoothLeScanner
            val callback = scanCallback
            if (scanner != null && callback != null) {
                scanner.stopScan(callback)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping BLE scan", t)
        } finally {
            scanCallback = null
            cleanupHandler.removeCallbacks(cleanupRunnable)
        }
    }

    fun stopScanning() {
        synchronized(scanLock) {
            scanningRequested = false
            unregisterScreenReceiverLocked()
            stopActiveScanLocked()
            cleanupHandler.removeCallbacksAndMessages(null)
        }
        synchronized(cacheLock) {
            cachedKeys.values.forEach { it.decrypted.fill(0) }
            cachedKeys.clear()
            rejectedAddresses.clear()
            verifiedAddresses.clear()
            lastProcessedAt.clear()
        }
        deviceStatusMap.clear()
        currentGlobalLidState = null
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun getKeyFromPreferences(type: AACPManager.ProximityKeyType): ByteArray? {
        val encryptedKeyBase64 = sharedPreferences.getString(type.name + "_encrypted", null)
        val ivBase64 = sharedPreferences.getString(type.name + "_iv", null)

        if (encryptedKeyBase64 == null || ivBase64 == null) {
            return null
        }

        synchronized(cacheLock) {
            val cached = cachedKeys[type]
            if (
                cached != null &&
                    cached.encryptedBase64 == encryptedKeyBase64 &&
                    cached.ivBase64 == ivBase64
            ) {
                return cached.decrypted
            }
        }

        val decrypted =
            try {
                val encryptedKey = Base64.decode(encryptedKeyBase64)
                val iv = Base64.decode(ivBase64)
                keyStorageManager.decrypt(iv, encryptedKey)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decrypt proximity key ${type.name}", e)
                return null
            }

        synchronized(cacheLock) {
            val previous = cachedKeys.put(
                type,
                CachedKeyEntry(encryptedKeyBase64, ivBase64, decrypted),
            )
            previous?.decrypted?.fill(0)
            if (type == AACPManager.ProximityKeyType.IRK) {
                // Key changed; re-evaluate RPA addresses against the new IRK.
                rejectedAddresses.clear()
                verifiedAddresses.clear()
            }
        }
        return decrypted
    }

    private fun decryptLastBytes(data: ByteArray, key: ByteArray): ByteArray? {
        return try {
            if (data.size < 16) {
                return null
            }

            val block = data.copyOfRange(data.size - 16, data.size)
            val cipher = Cipher.getInstance(Constants.CRYPTO_AES_ECB_NO_PADDING)
            val secretKey = SecretKeySpec(key, "AES")
            cipher.init(Cipher.DECRYPT_MODE, secretKey)
            cipher.doFinal(block)
        } catch (e: Exception) {
            null
        }
    }

    private fun processScanResult(result: ScanResult) {
        try {
            val scanRecord = result.scanRecord ?: return
            val address = result.device?.address ?: return

            val manufacturerData =
                scanRecord.getManufacturerSpecificData(BluetoothAssignedNumbers.APPLE) ?: return
            if (manufacturerData.size <= 20) return

            val nowElapsed = SystemClock.elapsedRealtime()
            val alreadyVerified =
                synchronized(cacheLock) {
                    if (verifiedAddresses.contains(address)) {
                        true
                    } else {
                        val rejectedAt = rejectedAddresses[address]
                        if (rejectedAt != null && nowElapsed - rejectedAt < NEGATIVE_CACHE_TTL_MS) {
                            return
                        }
                        if (rejectedAt != null) {
                            rejectedAddresses.remove(address)
                        }
                        false
                    }
                }

            if (!alreadyVerified) {
                val irk = getKeyFromPreferences(AACPManager.ProximityKeyType.IRK) ?: return
                if (!BluetoothCryptography.verifyRPA(address, irk)) {
                    synchronized(cacheLock) {
                        rejectedAddresses[address] = nowElapsed
                        trimMapLocked(rejectedAddresses, MAX_NEGATIVE_CACHE_SIZE)
                    }
                    return
                }
                synchronized(cacheLock) {
                    rejectedAddresses.remove(address)
                    verifiedAddresses.add(address)
                    while (verifiedAddresses.size > MAX_VERIFIED_CACHE_SIZE) {
                        val iterator = verifiedAddresses.iterator()
                        if (iterator.hasNext()) {
                            iterator.next()
                            iterator.remove()
                        }
                    }
                }
            }

            lastBroadcastTime = System.currentTimeMillis()

            val encryptionKey = getKeyFromPreferences(AACPManager.ProximityKeyType.ENC_KEY)
            val decryptedData =
                if (encryptionKey != null) decryptLastBytes(manufacturerData, encryptionKey)
                else null
            val parsedStatus =
                if (decryptedData != null && decryptedData.size == 16) {
                    AirPodsParser.parseProximityMessageWithDecryption(
                        address,
                        manufacturerData,
                        decryptedData,
                    )
                } else {
                    AirPodsParser.parseProximityMessage(address, manufacturerData)
                }

            val previousStatus = deviceStatusMap[address]
            deviceStatusMap[address] = parsedStatus

            airPodsStatusListener?.let { listener ->
                if (previousStatus == null) {
                    listener.onBroadcastFromNewAddress(parsedStatus)

                    if (
                        currentGlobalLidState == null ||
                            currentGlobalLidState != parsedStatus.lidOpen
                    ) {
                        currentGlobalLidState = parsedStatus.lidOpen
                        listener.onLidStateChanged(parsedStatus, parsedStatus.lidOpen)
                    }
                } else {
                    if (parsedStatus != previousStatus) {
                        listener.onDeviceStatusChanged(parsedStatus, previousStatus)
                    }

                    if (parsedStatus.lidOpen != previousStatus.lidOpen) {
                        val previousGlobalState = currentGlobalLidState
                        currentGlobalLidState = parsedStatus.lidOpen

                        if (previousGlobalState != parsedStatus.lidOpen) {
                            listener.onLidStateChanged(parsedStatus, parsedStatus.lidOpen)
                        }
                    }

                    if (
                        parsedStatus.isLeftInEar != previousStatus.isLeftInEar ||
                            parsedStatus.isRightInEar != previousStatus.isRightInEar
                    ) {
                        listener.onEarStateChanged(
                            parsedStatus,
                            parsedStatus.isLeftInEar,
                            parsedStatus.isRightInEar,
                        )
                    }

                    if (
                        parsedStatus.leftBattery != previousStatus.leftBattery ||
                            parsedStatus.rightBattery != previousStatus.rightBattery ||
                            parsedStatus.caseBattery != previousStatus.caseBattery
                    ) {
                        listener.onBatteryChanged(parsedStatus)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error processing BLE scan result", t)
        }
    }

    private fun <K, V> trimMapLocked(map: LinkedHashMap<K, V>, maxSize: Int) {
        while (map.size > maxSize) {
            val iterator = map.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            } else {
                break
            }
        }
    }

    private fun cleanupStaleDevices() {
        val now = System.currentTimeMillis()
        val staleCutoff = now - STALE_DEVICE_TIMEOUT_MS

        val staleKeys = deviceStatusMap.entries.filter { it.value.lastSeen < staleCutoff }.map { it.key }
        for (key in staleKeys) {
            deviceStatusMap.remove(key)
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            val negIt = rejectedAddresses.entries.iterator()
            while (negIt.hasNext()) {
                if (nowElapsed - negIt.next().value >= NEGATIVE_CACHE_TTL_MS) {
                    negIt.remove()
                }
            }
            val procIt = lastProcessedAt.entries.iterator()
            while (procIt.hasNext()) {
                if (nowElapsed - procIt.next().value >= STALE_DEVICE_TIMEOUT_MS) {
                    procIt.remove()
                }
            }
        }
    }

    private fun checkLidStateTimeout() {
        val currentTime = System.currentTimeMillis()
        if (
            currentTime - lastBroadcastTime > LID_CLOSE_TIMEOUT_MS && currentGlobalLidState == true
        ) {
            currentGlobalLidState = false
            airPodsStatusListener?.onLidStateChanged(null, false)
        }
    }

    companion object {
        private const val TAG = "AirPodsBLE"
        private const val SCAN_REPORT_DELAY_MS = 3000L
        private const val UNBATCHED_THROTTLE_MS = 1000L
        private const val CLEANUP_INTERVAL_MS = 30000L
        private const val STALE_DEVICE_TIMEOUT_MS = 60000L
        private const val LID_CLOSE_TIMEOUT_MS = 2000L
        private const val NEGATIVE_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_NEGATIVE_CACHE_SIZE = 256
        private const val MAX_VERIFIED_CACHE_SIZE = 32
        private const val MAX_PROCESSED_CACHE_SIZE = 128
    }
}
