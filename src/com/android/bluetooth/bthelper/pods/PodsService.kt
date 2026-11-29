/*
 * SPDX-FileCopyrightText: Federico Dossena
 * SPDX-FileCopyrightText: The MoKee Open Source Project
 * SPDX-FileCopyrightText: Matthias Urhahn
 * SPDX-FileCopyrightText: LibrePods Contributors
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

@file:OptIn(ExperimentalEncodingApi::class)

package com.android.bluetooth.bthelper.pods

import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothAdapter.OnMetadataChangedListener
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import com.android.bluetooth.bthelper.Constants
import com.android.bluetooth.bthelper.Constants.ACTION_ASI_UPDATE_BLUETOOTH_DATA
import com.android.bluetooth.bthelper.Constants.ACTION_BATTERY_LEVEL_CHANGED
import com.android.bluetooth.bthelper.Constants.ACTION_HF_INDICATORS_VALUE_CHANGED
import com.android.bluetooth.bthelper.Constants.COMPANION_TYPE_NONE
import com.android.bluetooth.bthelper.Constants.EXTRA_BATTERY_LEVEL
import com.android.bluetooth.bthelper.Constants.EXTRA_HF_INDICATORS_IND_ID
import com.android.bluetooth.bthelper.Constants.EXTRA_HF_INDICATORS_IND_VALUE
import com.android.bluetooth.bthelper.Constants.HF_INDICATOR_BATTERY_LEVEL_STATUS
import com.android.bluetooth.bthelper.Constants.PACKAGE_ASI
import com.android.bluetooth.bthelper.R
import com.android.bluetooth.bthelper.getSharedPreferences
import com.android.bluetooth.bthelper.getUriAllowlist
import com.android.bluetooth.bthelper.isLowLatencySupported
import com.android.bluetooth.bthelper.setSingleDevice
import com.android.bluetooth.bthelper.utils.A2dpReceiver
import com.android.bluetooth.bthelper.utils.AACPManager
import com.android.bluetooth.bthelper.utils.AACPManager.StemPressType
import com.android.bluetooth.bthelper.utils.ATTManager
import com.android.bluetooth.bthelper.utils.AirPodsNotifications
import com.android.bluetooth.bthelper.utils.BLEManager
import com.android.bluetooth.bthelper.utils.BatteryComponent
import com.android.bluetooth.bthelper.utils.BatteryStatus
import com.android.bluetooth.bthelper.utils.BluetoothConnectionManager
import com.android.bluetooth.bthelper.utils.BluetoothSocketManager
import com.android.bluetooth.bthelper.utils.CameraStateMonitor
import com.android.bluetooth.bthelper.utils.GestureDetector
import com.android.bluetooth.bthelper.utils.HeadTracking
import com.android.bluetooth.bthelper.utils.KeyStorageManager
import com.android.bluetooth.bthelper.utils.MediaController
import com.android.bluetooth.bthelper.utils.PodsA2dpListener
import com.android.bluetooth.bthelper.utils.PodsStatusSnapshot
import com.android.bluetooth.bthelper.utils.PodsStatusState
import com.android.bluetooth.bthelper.utils.PodsUuidListener
import com.android.bluetooth.bthelper.utils.StemAction
import com.android.bluetooth.bthelper.utils.UuidReceiver
import com.android.bluetooth.bthelper.utils.models.IPods
import com.android.bluetooth.bthelper.utils.models.RegularPods
import com.android.bluetooth.bthelper.utils.models.RegularPodsMetadata
import com.android.bluetooth.bthelper.utils.models.SinglePods
import com.android.bluetooth.bthelper.utils.models.SinglePodsMetadata
import com.android.bluetooth.bthelper.utils.setMetadataBoolean
import com.android.bluetooth.bthelper.utils.setMetadataInt
import com.android.bluetooth.bthelper.utils.setMetadataString
import com.android.bluetooth.bthelper.utils.setMetadataUri
import com.android.bluetooth.bthelper.utils.setMetadataValue
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * This is the class that does most of the work. It has 3 functions:
 * - Detect when AirPods are detected
 * - Receive beacons from AirPods and decode them
 */
class PodsService :
    Service(),
    SharedPreferences.OnSharedPreferenceChangeListener,
    PodsUuidListener,
    AACPManager.PacketCallback,
    BLEManager.AirPodsStatusListener,
    PodsA2dpListener,
    OnMetadataChangedListener,
    CameraStateMonitor.Listener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class ServiceConfig(
        var earDetectionEnabled: Boolean = true,
        var conversationalAwareness: Boolean = false,
        var conversationalAwarenessPauseMusic: Boolean = false,
        var relativeConversationalAwarenessVolume: Boolean = true,
        var headGestures: Boolean = true,
        var disconnectWhenNotWearing: Boolean = false,
        var conversationalAwarenessVolume: Int = 43,
        var useAlternatePackets: Boolean = false,
        var leftSinglePressAction: StemAction =
            StemAction.defaultActions[StemPressType.SINGLE_PRESS] ?: StemAction.PLAY_PAUSE,
        var rightSinglePressAction: StemAction =
            StemAction.defaultActions[StemPressType.SINGLE_PRESS] ?: StemAction.PLAY_PAUSE,
        var leftDoublePressAction: StemAction =
            StemAction.defaultActions[StemPressType.DOUBLE_PRESS] ?: StemAction.NEXT_TRACK,
        var rightDoublePressAction: StemAction =
            StemAction.defaultActions[StemPressType.DOUBLE_PRESS] ?: StemAction.NEXT_TRACK,
        var leftTriplePressAction: StemAction =
            StemAction.defaultActions[StemPressType.TRIPLE_PRESS] ?: StemAction.PREVIOUS_TRACK,
        var rightTriplePressAction: StemAction =
            StemAction.defaultActions[StemPressType.TRIPLE_PRESS] ?: StemAction.PREVIOUS_TRACK,
        var leftLongPressAction: StemAction =
            StemAction.defaultActions[StemPressType.LONG_PRESS]
                ?: StemAction.CYCLE_NOISE_CONTROL_MODES,
        var rightLongPressAction: StemAction =
            StemAction.defaultActions[StemPressType.LONG_PRESS]
                ?: StemAction.CYCLE_NOISE_CONTROL_MODES,
        var cameraAction: StemPressType? = null,
    )

    private var localMac = ""

    private var config: ServiceConfig? = null
    private var bluetoothSocketManager: BluetoothSocketManager? = null
    private var attManager: ATTManager? = null

    private var currentDevice: BluetoothDevice? = null

    @Volatile private var isMetaDataSet = false
    @Volatile private var isSliceSet = false
    @Volatile private var isModelDataSet = false
    @Volatile private var lastBroadcastBattery: Int = BluetoothDevice.BATTERY_LEVEL_UNKNOWN

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var sharedPreferences: SharedPreferences? = null

    private var audioManager: AudioManager? = null

    private var telecomManager: TelecomManager? = null
    private var gestureDetector: GestureDetector? = null
    private var telephonyManager: TelephonyManager? = null
    @Suppress("DEPRECATION")
    private var phoneStateListener: PhoneStateListener =
        object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                super.onCallStateChanged(state, phoneNumber)
                handleCallStateChange(state)
            }
        }
    private var cameraStateMonitor: CameraStateMonitor? = null

    private var incomingCallJob: Job? = null
    var cameraActive = false
    private var disconnectedBecauseReversed = false

    val earDetectNotif = AirPodsNotifications.EarDetection()
    val ancNotif = AirPodsNotifications.ANC()
    val batteryNotif = AirPodsNotifications.BatteryNotification()
    val conversAwareNotif = AirPodsNotifications.ConversationalAwarenessNotification()
    val handler = Handler(Looper.getMainLooper())

    @Volatile var isHeadTrackingActive = false

    var uuidReceiver: UuidReceiver? = null
    var a2dpReceiver: A2dpReceiver? = null
    var bleManager: BLEManager? = null
    var keyStorageManager: KeyStorageManager? = null

    val shutdownFilter =
        IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY)
        }
    val shutdownReceiver: BroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SHUTDOWN) {
                    stopSelf()
                }
            }
        }

    private val btRuntimeFilter =
        IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_ACTIVE_DEVICE_CHANGED)
        }

    private val btRuntimeReceiver: BroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                when (intent.action) {
                    BluetoothDevice.ACTION_NAME_CHANGED -> {
                        val device =
                            intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java,
                            ) ?: return
                        if (
                            currentDevice != null &&
                                currentDevice == device &&
                                BluetoothConnectionManager.isConnected
                        ) {
                            val name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                            setName(device, name)
                        }
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state =
                            intent.getIntExtra(
                                BluetoothAdapter.EXTRA_STATE,
                                BluetoothAdapter.ERROR,
                            )
                        if (
                            state == BluetoothAdapter.STATE_OFF ||
                                state == BluetoothAdapter.STATE_TURNING_OFF
                        ) {
                            BluetoothConnectionManager.isConnected = false
                            stopSelf()
                        }
                    }
                    BluetoothA2dp.ACTION_ACTIVE_DEVICE_CHANGED -> {
                        val device =
                            intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java,
                            )
                        if (
                            currentDevice != null &&
                                currentDevice == device &&
                                BluetoothConnectionManager.isConnected
                        ) {
                            manuallyCheckForAudioSource()
                        }
                    }
                }
            }
        }

    override fun onDeviceStatusChanged(
        currstatus: BLEManager.AirPodsStatus,
        prevStatus: BLEManager.AirPodsStatus?,
    ) {
        if (currstatus.connectionState == Constants.STATE_DISCONNECTED) {
            bluetoothSocketManager?.connectToSocket(currentDevice)
        }
        val bleManager = bleManager ?: return
        setRecentBatteryDirect(bleManager.getMostRecentStatus())
        updatePodsStatus(currstatus, currentDevice)
    }

    override fun onBroadcastFromNewAddress(status: BLEManager.AirPodsStatus) {}

    override fun onLidStateChanged(status: BLEManager.AirPodsStatus?, lidOpen: Boolean) {
        if (lidOpen) {
            val bleManager = bleManager ?: return
            setRecentBatteryDirect(bleManager.getMostRecentStatus())
            if (status != null) {
                updatePodsStatus(status, currentDevice)
            }
        }
    }

    override fun onEarStateChanged(
        status: BLEManager.AirPodsStatus,
        leftInEar: Boolean,
        rightInEar: Boolean,
    ) {}

    override fun onBatteryChanged(status: BLEManager.AirPodsStatus) {
        val bleManager = bleManager ?: return
        setRecentBatteryDirect(bleManager.getMostRecentStatus())
        updatePodsStatus(status, currentDevice)
    }

    @Synchronized
    private fun setRecentBatteryDirect(status: BLEManager.AirPodsStatus) {
        val leftLevel = status.leftBattery
        val rightLevel = status.rightBattery
        val caseLevel = status.caseBattery
        val leftCharging = status.isLeftCharging
        val rightCharging = status.isRightCharging
        val caseCharging = status.isCaseCharging

        batteryNotif.setBatteryDirect(
            leftLevel = leftLevel,
            leftCharging = leftCharging,
            rightLevel = rightLevel,
            rightCharging = rightCharging,
            caseLevel = caseLevel,
            caseCharging = caseCharging,
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun handleCallStateChange(state: Int) {
        incomingCallJob?.cancel()

        incomingCallJob =
            serviceScope.launch {
                delay(100)
                handleIncomingCall(state)
            }
    }

    suspend fun handleIncomingCall(state: Int) {
        bleManager ?: return
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                if (config?.headGestures == true) {
                    startHeadTracking()
                    gestureDetector?.startDetection { accepted ->
                        if (accepted) {
                            answerCall()
                        } else {
                            rejectCall()
                        }
                    }
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK,
            TelephonyManager.CALL_STATE_IDLE -> {
                gestureDetector?.stopDetection()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun testHeadGestures(): Boolean {
        return suspendCancellableCoroutine { continuation ->
            gestureDetector?.startDetection(doNotStop = true) { accepted ->
                if (continuation.isActive) {
                    continuation.resume(accepted) { gestureDetector?.stopDetection() }
                }
            }
        }
    }

    private fun answerCall() {
        try {
            if (
                checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) ==
                    PackageManager.PERMISSION_GRANTED
            ) {
                telecomManager?.acceptRingingCall()
            }

            sendToast(getString(R.string.head_gesture_call_answered_toast))
        } catch (e: Exception) {
            Log.e(TAG, "Error answering call", e)
        }
    }

    private fun rejectCall() {
        try {
            if (
                checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) ==
                    PackageManager.PERMISSION_GRANTED
            ) {
                telecomManager?.endCall()
            }
            sendToast(getString(R.string.head_gesture_call_rejected_toast))
        } catch (e: Exception) {
            Log.e(TAG, "Error rejecting call", e)
        }
    }

    fun sendToast(message: String) {
        handler.post { Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show() }
    }

    override fun onBatteryInfoReceived(batteryInfo: ByteArray) {
        val isHeadset = BluetoothConnectionManager.currentModel?.isSingle == true

        batteryNotif.setBattery(batteryInfo)
        updatePodsStatus(null, currentDevice)

        val batteries = batteryNotif.getBattery()
        if (
            (batteries.size >= 2 &&
                batteries[0].status == BatteryStatus.CHARGING &&
                batteries[1].status == BatteryStatus.CHARGING) ||
                (isHeadset && batteries.size >= 4 && batteries[3].status == BatteryStatus.CHARGING)
        ) {
            disconnectAudio()
        } else {
            connectAudio()
        }
    }

    override fun onEarDetectionReceived(earDetection: ByteArray) {
        processEarDetectionChange(earDetection)
    }

    override fun onConversationAwarenessReceived(conversationAwareness: ByteArray) {
        conversAwareNotif.setData(conversationAwareness)
        if (conversAwareNotif.status == 1.toByte() || conversAwareNotif.status == 2.toByte()) {
            MediaController.startSpeaking()
        } else if (
            conversAwareNotif.status == 8.toByte() || conversAwareNotif.status == 9.toByte()
        ) {
            MediaController.stopSpeaking()
        }
    }

    override fun onControlCommandReceived(controlCommand: ByteArray) {
        val command = AACPManager.ControlCommand.fromByteArray(controlCommand) ?: return
        if (command.identifier == AACPManager.ControlCommandIdentifiers.LISTENING_MODE.value) {
            ancNotif.setStatus(
                byteArrayOf(command.value.takeIf { it.isNotEmpty() }?.get(0) ?: 0x00.toByte())
            )
        }
    }

    override fun onOwnershipChangeReceived(owns: Boolean) {
        if (!owns) {
            MediaController.sendPause(true)
            disconnectAudio()
        }
    }

    override fun onOwnershipToFalseRequest(sender: String, reasonReverseTapped: Boolean) {
        AACPManager.sendControlCommand(
            AACPManager.ControlCommandIdentifiers.OWNS_CONNECTION.value,
            byteArrayOf(0x00),
        )
        disconnectAudio()
        if (reasonReverseTapped) {
            disconnectedBecauseReversed = true
            disconnectAudio()
        }
        MediaController.sendPause(true)
    }

    override fun onShowNearbyUI(sender: String) {}

    override fun onHeadTrackingReceived(headTracking: ByteArray) {
        if (isHeadTrackingActive) {
            HeadTracking.processPacket(headTracking)
            processHeadTrackingData(headTracking)
        }
    }

    override fun onProximityKeysReceived(proximityKeys: ByteArray) {
        val keys = AACPManager.parseProximityKeysResponse(proximityKeys)
        if (keys.isEmpty()) return
        val keyStorageManager = this.keyStorageManager ?: return
        sharedPreferences?.edit {
            for (key in keys) {
                try {
                    val (iv, encryptedValue) = keyStorageManager.encrypt(key.value)
                    putString("${key.key.name}_encrypted", Base64.encode(encryptedValue))
                    putString("${key.key.name}_iv", Base64.encode(iv))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to encrypt proximity key ${key.key.name}", e)
                }
            }
            apply()
        }
        bleManager?.invalidateKeyCache()
    }

    override fun onStemPressReceived(stemPress: ByteArray) {
        val (stemPressType, bud) = AACPManager.parseStemPressResponse(stemPress) ?: return

        val action = getActionFor(bud, stemPressType)

        if (cameraActive && config?.cameraAction != stemPressType) {
            executeStemAction(StemAction.CAMERA_SHUTTER)
            return
        }

        action?.let { executeStemAction(it) }
    }

    override fun onAudioSourceReceived(audioSource: ByteArray) {
        if (
            AACPManager.audioSource?.type != AACPManager.AudioSourceType.NONE &&
                AACPManager.audioSource?.mac != localMac
        ) {
            AACPManager.sendControlCommand(
                AACPManager.ControlCommandIdentifiers.OWNS_CONNECTION.value,
                byteArrayOf(0x00),
            )
        }
    }

    override fun onConnectedDevicesReceived(connectedDevices: List<AACPManager.ConnectedDevice>) {
        if (localMac.isEmpty()) return
        val newDevices =
            connectedDevices.filter { newDevice ->
                val notInOld =
                    AACPManager.oldConnectedDevices.none { oldDevice ->
                        oldDevice.mac == newDevice.mac
                    }
                val notLocal = newDevice.mac != localMac
                notInOld && notLocal
            }

        for (device in newDevices) {
            AACPManager.sendMediaInformationNewDevice(
                selfMacAddress = localMac,
                targetMacAddress = device.mac,
            )
            AACPManager.sendAddTiPiDevice(selfMacAddress = localMac, targetMacAddress = device.mac)
        }
    }

    override fun onUnknownPacketReceived(packet: ByteArray) {}

    private fun getActionFor(bud: AACPManager.StemPressBudType, type: StemPressType): StemAction? {
        val config = config ?: return null
        return when (type) {
            StemPressType.SINGLE_PRESS ->
                if (bud == AACPManager.StemPressBudType.LEFT) config.leftSinglePressAction
                else config.rightSinglePressAction
            StemPressType.DOUBLE_PRESS ->
                if (bud == AACPManager.StemPressBudType.LEFT) config.leftDoublePressAction
                else config.rightDoublePressAction
            StemPressType.TRIPLE_PRESS ->
                if (bud == AACPManager.StemPressBudType.LEFT) config.leftTriplePressAction
                else config.rightTriplePressAction
            StemPressType.LONG_PRESS ->
                if (bud == AACPManager.StemPressBudType.LEFT) config.leftLongPressAction
                else config.rightLongPressAction
        }
    }

    private fun executeStemAction(action: StemAction) {
        when (action) {
            StemAction.defaultActions[StemPressType.SINGLE_PRESS] -> {
                // Default single press action: Play/Pause, not taking action.
            }
            StemAction.PLAY_PAUSE -> MediaController.sendPlayPause()
            StemAction.PREVIOUS_TRACK -> MediaController.sendPreviousTrack()
            StemAction.NEXT_TRACK -> MediaController.sendNextTrack()
            StemAction.CAMERA_SHUTTER -> triggerVirtualKeypress(KeyEvent.KEYCODE_CAMERA)
            StemAction.DIGITAL_ASSISTANT -> {
                val intent =
                    Intent(Intent.ACTION_VOICE_COMMAND).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                try {
                    startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "No voice assistant activity available", e)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch digital assistant", e)
                }
            }
            StemAction.CYCLE_NOISE_CONTROL_MODES -> {
                sendBroadcast(Intent(Constants.ACTION_SET_ANC_MODE).setPackage(packageName))
            }
        }
    }

    private fun triggerVirtualKeypress(keyCode: Int) {
        val am = audioManager ?: return
        val now: Long = SystemClock.uptimeMillis()
        val downEvent =
            KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                keyCode,
                0,
                0,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            )
        val upEvent = KeyEvent.changeAction(downEvent, KeyEvent.ACTION_UP)

        try {
            am.dispatchMediaKeyEvent(downEvent)
            am.dispatchMediaKeyEvent(upEvent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to dispatch key event $keyCode", e)
        }
    }

    @Synchronized
    private fun processEarDetectionChange(earDetection: ByteArray) {
        if (earDetection.size < 8 || earDetectNotif.status.size < 2) return
        var inEarData =
            listOf(
                earDetectNotif.status[0] == 0x00.toByte(),
                earDetectNotif.status[1] == 0x00.toByte(),
            )
        var justEnabledA2dp = false
        earDetectNotif.setStatus(earDetection)
        if (config?.earDetectionEnabled != true) return

        val data = earDetection.copyOfRange(earDetection.size - 2, earDetection.size)
        val inEar = data[0] == 0x00.toByte() && data[1] == 0x00.toByte()

        val newInEarData = listOf(data[0] == 0x00.toByte(), data[1] == 0x00.toByte())

        if (newInEarData.contains(true) && inEarData == listOf(false, false)) {
            connectAudio()
            justEnabledA2dp = true
            registerA2dpConnectionReceiver()
            if (MediaController.getMusicActive()) {
                MediaController.userPlayedTheMedia = true
            }
        } else if (newInEarData == listOf(false, false)) {
            MediaController.sendPause(force = true)
            if (config?.disconnectWhenNotWearing == true) {
                disconnectAudio()
            }
        }

        if (inEarData.contains(false) && newInEarData == listOf(true, true)) {
            MediaController.userPlayedTheMedia = false
        }

        if (newInEarData.contains(false) && inEarData == listOf(true, true)) {
            MediaController.userPlayedTheMedia = false
        }

        if (newInEarData.sorted() != inEarData.sorted()) {
            inEarData = newInEarData
            if (inEar) {
                if (!justEnabledA2dp) {
                    justEnabledA2dp = false
                    MediaController.sendPlay()
                    MediaController.userPausedTheMedia = false
                }
            } else {
                MediaController.sendPause()
            }
        }
    }

    @Synchronized
    override fun onPodsA2dpDetected(device: BluetoothDevice?) {
        if (currentDevice != null && currentDevice?.equals(device) == true) {
            MediaController.sendPlay()
            MediaController.userPausedTheMedia = false
        }
    }

    @Synchronized
    private fun registerA2dpConnectionReceiver() {
        currentDevice?.let { a2dpReceiver?.onCreate(this, it) }
    }

    @Synchronized
    fun processHeadTrackingData(data: ByteArray) {
        if (data.size < 55) return
        val horizontal = ByteBuffer.wrap(data, 51, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        val vertical = ByteBuffer.wrap(data, 53, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        gestureDetector?.processHeadOrientation(horizontal, vertical)
    }

    private fun parseStemAction(value: String?, fallback: StemAction): StemAction {
        if (value.isNullOrEmpty()) return fallback
        return StemAction.fromString(value) ?: fallback
    }

    private fun parseStemPressType(value: String?, fallback: StemPressType?): StemPressType? {
        if (value.isNullOrEmpty()) return fallback
        return try {
            StemPressType.valueOf(value)
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }

    private fun initializeConfig() {
        val sharedPreferences = this.sharedPreferences ?: return
        config =
            ServiceConfig(
                earDetectionEnabled =
                    sharedPreferences.getBoolean(Constants.KEY_AUTOMATIC_EAR_DETECTION, true),
                conversationalAwarenessPauseMusic =
                    sharedPreferences.getBoolean(
                        Constants.KEY_CONVERSATIONAL_AWARENESS_PAUSE_MUSIC,
                        false,
                    ),
                relativeConversationalAwarenessVolume =
                    sharedPreferences.getBoolean(
                        Constants.KEY_RELATIVE_CONVERSATIONAL_AWARENESS_VOLUME,
                        true,
                    ),
                headGestures = sharedPreferences.getBoolean(Constants.KEY_HEAD_GESTURES, true),
                disconnectWhenNotWearing =
                    sharedPreferences.getBoolean(Constants.KEY_DISCONNECT_WHEN_NOT_WEARING, false),
                conversationalAwarenessVolume =
                    sharedPreferences.getInt(Constants.KEY_CONVERSATIONAL_AWARENESS_VOLUME, 43),
                useAlternatePackets =
                    sharedPreferences.getBoolean(
                        Constants.KEY_USE_ALTERNATE_HEAD_TRACKING_PACKETS,
                        false,
                    ),
                leftSinglePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_LEFT_SINGLE_PRESS_ACTION,
                            StemAction.PLAY_PAUSE.name,
                        ),
                        StemAction.PLAY_PAUSE,
                    ),
                rightSinglePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_RIGHT_SINGLE_PRESS_ACTION,
                            StemAction.PLAY_PAUSE.name,
                        ),
                        StemAction.PLAY_PAUSE,
                    ),
                leftDoublePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_LEFT_DOUBLE_PRESS_ACTION,
                            StemAction.PREVIOUS_TRACK.name,
                        ),
                        StemAction.PREVIOUS_TRACK,
                    ),
                rightDoublePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_RIGHT_DOUBLE_PRESS_ACTION,
                            StemAction.NEXT_TRACK.name,
                        ),
                        StemAction.NEXT_TRACK,
                    ),
                leftTriplePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_LEFT_TRIPLE_PRESS_ACTION,
                            StemAction.PREVIOUS_TRACK.name,
                        ),
                        StemAction.PREVIOUS_TRACK,
                    ),
                rightTriplePressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_RIGHT_TRIPLE_PRESS_ACTION,
                            StemAction.NEXT_TRACK.name,
                        ),
                        StemAction.NEXT_TRACK,
                    ),
                leftLongPressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_LEFT_LONG_PRESS_ACTION,
                            StemAction.CYCLE_NOISE_CONTROL_MODES.name,
                        ),
                        StemAction.CYCLE_NOISE_CONTROL_MODES,
                    ),
                rightLongPressAction =
                    parseStemAction(
                        sharedPreferences.getString(
                            Constants.KEY_RIGHT_LONG_PRESS_ACTION,
                            StemAction.DIGITAL_ASSISTANT.name,
                        ),
                        StemAction.DIGITAL_ASSISTANT,
                    ),
                cameraAction =
                    parseStemPressType(
                        sharedPreferences.getString(
                            Constants.KEY_CAMERA_ACTION,
                            StemPressType.SINGLE_PRESS.name,
                        ),
                        StemPressType.SINGLE_PRESS,
                    ),
            )
    }

    override fun onSharedPreferenceChanged(preferences: SharedPreferences?, key: String?) {
        if (preferences == null || key == null) return

        val config = config ?: return
        when (key) {
            Constants.KEY_PERSONALIZED_VOLUME ->
                AACPManager.sendControlCommand(
                    AACPManager.ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG.value,
                    preferences.getBoolean(key, false),
                )
            Constants.KEY_CONVERSATIONAL_AWARENESS ->
                AACPManager.sendControlCommand(
                    AACPManager.ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG.value,
                    preferences.getBoolean(key, false),
                )
            Constants.KEY_AUTOMATIC_EAR_DETECTION ->
                config.earDetectionEnabled = preferences.getBoolean(key, true)
            Constants.KEY_CONVERSATIONAL_AWARENESS_PAUSE_MUSIC ->
                config.conversationalAwarenessPauseMusic = preferences.getBoolean(key, false)
            Constants.KEY_RELATIVE_CONVERSATIONAL_AWARENESS_VOLUME ->
                config.relativeConversationalAwarenessVolume = preferences.getBoolean(key, true)
            Constants.KEY_HEAD_GESTURES -> config.headGestures = preferences.getBoolean(key, true)
            Constants.KEY_DISCONNECT_WHEN_NOT_WEARING ->
                config.disconnectWhenNotWearing = preferences.getBoolean(key, false)
            Constants.KEY_CONVERSATIONAL_AWARENESS_VOLUME ->
                config.conversationalAwarenessVolume = preferences.getInt(key, 43)
            Constants.KEY_USE_ALTERNATE_HEAD_TRACKING_PACKETS ->
                config.useAlternatePackets = preferences.getBoolean(key, false)
            Constants.KEY_LEFT_SINGLE_PRESS_ACTION -> {
                config.leftSinglePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.PLAY_PAUSE.name),
                        StemAction.PLAY_PAUSE,
                    )
                setupStemActions()
            }
            Constants.KEY_RIGHT_SINGLE_PRESS_ACTION -> {
                config.rightSinglePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.PLAY_PAUSE.name),
                        StemAction.PLAY_PAUSE,
                    )
                setupStemActions()
            }
            Constants.KEY_LEFT_DOUBLE_PRESS_ACTION -> {
                config.leftDoublePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.PREVIOUS_TRACK.name),
                        StemAction.PREVIOUS_TRACK,
                    )
                setupStemActions()
            }
            Constants.KEY_RIGHT_DOUBLE_PRESS_ACTION -> {
                config.rightDoublePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.NEXT_TRACK.name),
                        StemAction.NEXT_TRACK,
                    )
                setupStemActions()
            }
            Constants.KEY_LEFT_TRIPLE_PRESS_ACTION -> {
                config.leftTriplePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.PREVIOUS_TRACK.name),
                        StemAction.PREVIOUS_TRACK,
                    )
                setupStemActions()
            }
            Constants.KEY_RIGHT_TRIPLE_PRESS_ACTION -> {
                config.rightTriplePressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.NEXT_TRACK.name),
                        StemAction.NEXT_TRACK,
                    )
                setupStemActions()
            }
            Constants.KEY_LEFT_LONG_PRESS_ACTION -> {
                config.leftLongPressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.CYCLE_NOISE_CONTROL_MODES.name),
                        StemAction.CYCLE_NOISE_CONTROL_MODES,
                    )
                setupStemActions()
            }
            Constants.KEY_RIGHT_LONG_PRESS_ACTION -> {
                config.rightLongPressAction =
                    parseStemAction(
                        preferences.getString(key, StemAction.DIGITAL_ASSISTANT.name),
                        StemAction.DIGITAL_ASSISTANT,
                    )
                setupStemActions()
            }
            Constants.KEY_CAMERA_ACTION -> {
                config.cameraAction =
                    parseStemPressType(
                        preferences.getString(key, StemPressType.SINGLE_PRESS.name),
                        StemPressType.SINGLE_PRESS,
                    )
            }
            Constants.KEY_LOW_LATENCY_AUDIO -> {
                if (isLowLatencySupported()) {
                    currentDevice?.setLowLatencyAudioAllowed(preferences.getBoolean(key, false))
                }
            }
        }
    }

    val ancModeFilter = IntentFilter(Constants.ACTION_SET_ANC_MODE)
    val ancModeReceiver: BroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Constants.ACTION_SET_ANC_MODE) return
                if (intent.hasExtra(Constants.EXTRA_MODE)) {
                    val mode = intent.getIntExtra(Constants.EXTRA_MODE, -1)
                    if (mode in 1..4) {
                        AACPManager.sendControlCommand(
                            AACPManager.ControlCommandIdentifiers.LISTENING_MODE.value,
                            mode,
                        )
                    }
                    return
                }
                val currentMode = ancNotif.status
                val allowOffModeValue =
                    AACPManager.controlCommandStatusList.find {
                        it.identifier == AACPManager.ControlCommandIdentifiers.ALLOW_OFF_OPTION
                    }
                val allowOffMode =
                    allowOffModeValue?.value?.takeIf { it.isNotEmpty() }?.get(0) == 0x01.toByte()

                val nextMode =
                    if (allowOffMode) {
                        when (currentMode) {
                            1 -> 2
                            2 -> 3
                            3 -> 4
                            4 -> 1
                            else -> 1
                        }
                    } else {
                        when (currentMode) {
                            1 -> 2
                            2 -> 3
                            3 -> 4
                            4 -> 2
                            else -> 2
                        }
                    }

                AACPManager.sendControlCommand(
                    AACPManager.ControlCommandIdentifiers.LISTENING_MODE.value,
                    nextMode,
                )
            }
        }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        isRunning = true

        bluetoothAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        localMac =
            try {
                Settings.Secure.getString(this.contentResolver, Settings.Secure.BLUETOOTH_ADDRESS)
            } catch (e: SecurityException) {
                Log.w(TAG, "Unable to read BLUETOOTH_ADDRESS from Settings.Secure", e)
                null
            } ?: try {
                bluetoothAdapter?.address
            } catch (_: SecurityException) {
                null
            } ?: ""

        sharedPreferences = getSharedPreferences()
        initializeConfig()
        sharedPreferences?.registerOnSharedPreferenceChangeListener(this@PodsService)

        val ksm = KeyStorageManager()
        keyStorageManager = ksm
        uuidReceiver = UuidReceiver(this)
        a2dpReceiver = A2dpReceiver(this)

        MediaController.onCreate(this)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        gestureDetector = GestureDetector(this, serviceScope) { stopHeadTracking() }

        telecomManager = getSystemService(TELECOM_SERVICE) as? TelecomManager
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager
        telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)

        AACPManager.setPacketCallback(this)

        bluetoothSocketManager =
            BluetoothSocketManager(
                serviceScope,
                bluetoothAdapter,
                { device -> startAttManager(device) },
                { startHeadTracking() },
                { stopHeadTracking() },
                { setupStemActions() },
                {
                    stopAttManager()
                    BluetoothConnectionManager.isConnected = false
                },
            )

        registerReceiver(ancModeReceiver, ancModeFilter, RECEIVER_NOT_EXPORTED)
        registerReceiver(shutdownReceiver, shutdownFilter, RECEIVER_NOT_EXPORTED)
        registerReceiver(btRuntimeReceiver, btRuntimeFilter, RECEIVER_EXPORTED)

        bleManager = BLEManager(this, ksm)
        bleManager?.setAirPodsStatusListener(this)

        cameraStateMonitor = CameraStateMonitor(this)
        cameraStateMonitor?.onCreate()
        cameraStateMonitor?.registerListener(this)
    }

    fun startAttManager(device: BluetoothDevice) {
        attManager?.disconnect()
        attManager = ATTManager(serviceScope, bluetoothAdapter)
        attManager?.connectToSocket(device)
    }

    fun stopAttManager() {
        attManager?.disconnect()
        attManager = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val device: BluetoothDevice? =
            intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)

        if (device == null) {
            if (currentDevice == null) {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (action == Constants.ACTION_DISCONNECTED) {
            if (currentDevice == null || currentDevice == device) {
                BluetoothConnectionManager.isConnected = false
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (currentDevice == null && action == Constants.ACTION_CONNECTED) {
            currentDevice = device
            lastBroadcastBattery = BluetoothDevice.BATTERY_LEVEL_UNKNOWN
            updatePodsStatus(null, device)
            bluetoothAdapter?.addOnMetadataChangedListener(device, mainExecutor, this)
            serviceScope.launch { bluetoothSocketManager?.connectToSocket(device) }
            connect()
            serviceScope.launch { bleManager?.startScanning() }
            return START_NOT_STICKY
        }

        if (
            currentDevice != null &&
                currentDevice == device &&
                action == Constants.ACTION_NAME_CHANGED &&
                BluetoothConnectionManager.isConnected
        ) {
            val name: String? = intent?.getStringExtra(BluetoothDevice.EXTRA_NAME)
            setName(device, name)
            return START_NOT_STICKY
        }

        if (currentDevice != null && BluetoothConnectionManager.isConnected) {
            manuallyCheckForAudioSource()
            return START_NOT_STICKY
        }

        if (currentDevice == null) {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    @Synchronized
    fun manuallyCheckForAudioSource() {
        if (earDetectNotif.status.size < 2) return
        val shouldResume = MediaController.getMusicActive()
        if (earDetectNotif.status[0] != 0.toByte() && earDetectNotif.status[1] != 0.toByte()) {
            disconnectAudio(shouldResume = shouldResume)
        }
    }

    fun connect() {
        currentDevice?.let { uuidReceiver?.onCreate(this, it) }
    }

    override fun onPodsDetected(device: BluetoothDevice?) {
        if (device == null) return
        connectToA2dpProfile(device)
    }

    private fun connectToA2dpProfile(device: BluetoothDevice) {
        val bluetoothAdapter = bluetoothAdapter ?: return

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        val connectedDevices = proxy.connectedDevices
                        if (connectedDevices.contains(device)) {
                            serviceScope.launch { bluetoothSocketManager?.connectToSocket(device) }
                        }
                    }
                    bluetoothAdapter.closeProfileProxy(profile, proxy)
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP,
        )
    }

    fun disconnect() {
        val bluetoothAdapter = bluetoothAdapter ?: return
        val currentDevice = currentDevice ?: return

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        val connectedDevices = proxy.connectedDevices
                        if (connectedDevices.contains(currentDevice)) {
                            MediaController.sendPause()
                        }
                    }
                    bluetoothAdapter.closeProfileProxy(profile, proxy)
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP,
        )
    }

    fun setEarDetection(enabled: Boolean) {
        val config = config ?: return

        if (config.earDetectionEnabled == enabled) return
        config.earDetectionEnabled = enabled
        sharedPreferences?.edit {
            putBoolean(Constants.KEY_AUTOMATIC_EAR_DETECTION, enabled)
            apply()
        }
    }

    override fun onCameraOpened() {
        cameraActive = true
        setupStemActions()
    }

    override fun onCameraClosed() {
        cameraActive = false
        setupStemActions()
    }

    fun isCustomAction(action: StemAction?, default: StemAction?): Boolean =
        action != null && default != null && action != default

    fun setupStemActions() {
        val config = config ?: return

        val singlePressDefault = StemAction.defaultActions[StemPressType.SINGLE_PRESS]
        val doublePressDefault = StemAction.defaultActions[StemPressType.DOUBLE_PRESS]
        val triplePressDefault = StemAction.defaultActions[StemPressType.TRIPLE_PRESS]
        val longPressDefault = StemAction.defaultActions[StemPressType.LONG_PRESS]

        val singlePressCustomized =
            isCustomAction(config.leftSinglePressAction, singlePressDefault) ||
                isCustomAction(config.rightSinglePressAction, singlePressDefault) ||
                (cameraActive && config.cameraAction == StemPressType.SINGLE_PRESS)
        val doublePressCustomized =
            isCustomAction(config.leftDoublePressAction, doublePressDefault) ||
                isCustomAction(config.rightDoublePressAction, doublePressDefault)
        val triplePressCustomized =
            isCustomAction(config.leftTriplePressAction, triplePressDefault) ||
                isCustomAction(config.rightTriplePressAction, triplePressDefault)
        val longPressCustomized =
            isCustomAction(config.leftLongPressAction, longPressDefault) ||
                isCustomAction(config.rightLongPressAction, longPressDefault) ||
                (cameraActive && config.cameraAction == StemPressType.LONG_PRESS)

        AACPManager.sendStemConfigPacket(
            singlePressCustomized,
            doublePressCustomized,
            triplePressCustomized,
            longPressCustomized,
        )
    }

    @Synchronized
    fun disconnectAudio(shouldResume: Boolean = false) {
        val device = currentDevice ?: return
        val bluetoothAdapter = bluetoothAdapter ?: return

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            if (
                                proxy.getConnectionState(device) ==
                                    BluetoothProfile.STATE_DISCONNECTED
                            ) {
                                return
                            }
                            device.disconnect()
                            if (shouldResume) {
                                handler.postDelayed({ MediaController.sendPlay() }, 150)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error disconnecting A2DP", e)
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    Log.d(TAG, "A2DP service disconnected")
                }
            },
            BluetoothProfile.A2DP,
        )

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.HEADSET) {
                        try {
                            device.disconnect()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error disconnecting HEADSET", e)
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    Log.d(TAG, "HEADSET service disconnected")
                }
            },
            BluetoothProfile.HEADSET,
        )
    }

    @Synchronized
    fun connectAudio() {
        val device = currentDevice ?: return
        val bluetoothAdapter = bluetoothAdapter ?: return

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            device.connect()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error connecting A2DP", e)
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                            MediaController.sendPlay()
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    Log.d(TAG, "A2DP service disconnected")
                }
            },
            BluetoothProfile.A2DP,
        )

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.HEADSET) {
                        try {
                            device.connect()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error connecting HEADSET", e)
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    Log.d(TAG, "HEADSET service disconnected")
                }
            },
            BluetoothProfile.HEADSET,
        )
    }

    @Synchronized
    fun setName(device: BluetoothDevice?, name: String?) {
        if (device == null || name == null) {
            return
        }

        if (!device.equals(currentDevice)) {
            return
        }

        AACPManager.sendRename(name)
    }

    @Suppress("DEPRECATION")
    override fun onDestroy() {
        isRunning = false
        lastBroadcastBattery = BluetoothDevice.BATTERY_LEVEL_UNKNOWN
        handler.removeCallbacksAndMessages(null)

        sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)

        cameraStateMonitor?.unregisterListener(this)
        cameraStateMonitor?.onDestroy()
        cameraStateMonitor = null

        try {
            unregisterReceiver(shutdownReceiver)
        } catch (_: IllegalArgumentException) {
        }
        try {
            unregisterReceiver(ancModeReceiver)
        } catch (_: IllegalArgumentException) {
        }
        try {
            unregisterReceiver(btRuntimeReceiver)
        } catch (_: IllegalArgumentException) {
        }

        bleManager?.stopScanning()

        disconnectAudio()

        stopAttManager()
        bluetoothSocketManager?.disconnect()
        gestureDetector?.release()
        audioManager = null
        disconnect()

        config = null
        bluetoothSocketManager = null
        sharedPreferences = null
        bleManager = null
        MediaController.onDestroy()
        gestureDetector = null
        telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        telephonyManager = null
        currentDevice?.let { bluetoothAdapter?.removeOnMetadataChangedListener(it, this) }
        currentDevice = null
        telecomManager = null
        bluetoothAdapter = null
        uuidReceiver?.onDestroy()
        uuidReceiver = null
        a2dpReceiver?.onDestroy()
        a2dpReceiver = null
        keyStorageManager = null

        AACPManager.disconnected()
        PodsStatusState.clear()

        serviceScope.cancel()

        super.onDestroy()
    }

    @Synchronized
    fun startHeadTracking() {
        val config = config ?: return
        isHeadTrackingActive = true
        AACPManager.sendStartHeadTracking(config.useAlternatePackets)
        HeadTracking.reset()
    }

    @Synchronized
    fun stopHeadTracking() {
        val config = config ?: return
        AACPManager.sendStopHeadTracking(config.useAlternatePackets)
        isHeadTrackingActive = false
    }

    private fun resToFile(resId: Int): File? {
        val drawable = ContextCompat.getDrawable(this, resId) ?: return null

        val iconDir = File(filesDir, "icons")
        if (!iconDir.exists()) {
            iconDir.mkdirs()
        }

        val iconFile = File(iconDir, resources.getResourceEntryName(resId) + ".png")
        if (iconFile.exists()) {
            return iconFile
        }

        try {
            val drawableWidth = drawable.intrinsicWidth
            val drawableHeight = drawable.intrinsicHeight
            if (drawableWidth <= 0 || drawableHeight <= 0) {
                Log.e(TAG, "Drawable has invalid intrinsic dimensions.")
                FileOutputStream(iconFile).use { out ->
                    drawable.toBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                return iconFile
            }

            val squareSize = maxOf(drawableWidth, drawableHeight)

            val paddedBitmap = Bitmap.createBitmap(squareSize, squareSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(paddedBitmap)

            canvas.drawColor(Color.TRANSPARENT)

            val offsetX = (squareSize - drawableWidth) / 2f
            val offsetY = (squareSize - drawableHeight) / 2f

            drawable.setBounds(
                offsetX.toInt(),
                offsetY.toInt(),
                offsetX.toInt() + drawableWidth,
                offsetY.toInt() + drawableHeight,
            )
            drawable.draw(canvas)

            FileOutputStream(iconFile).use { out ->
                paddedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }

            paddedBitmap.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "Error processing icon bitmap", e)
            return null
        }

        return iconFile
    }

    // Convert internal resource address to URI
    private fun getIconUri(resId: Int): Uri? {
        val iconFile = resToFile(resId) ?: return null

        val uri = FileProvider.getUriForFile(this, Constants.AUTHORITY_FILE, iconFile)

        getUriAllowlist().forEach { pkg ->
            grantUriPermission(
                pkg,
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }

        return uri
    }

    private fun restoreInitialMetadata(device: BluetoothDevice, key: Int) {
        when (key) {
            BluetoothDevice.METADATA_COMPANION_APP -> {
                device.setMetadataString(
                    BluetoothDevice.METADATA_COMPANION_APP,
                    Constants.AUTHORITY_BTHELPER,
                )
            }
            BluetoothDevice.METADATA_SOFTWARE_VERSION -> {
                device.setMetadataString(
                    BluetoothDevice.METADATA_SOFTWARE_VERSION,
                    COMPANION_TYPE_NONE,
                )
            }
            BluetoothDevice.METADATA_ENHANCED_SETTINGS_UI_URI,
            Constants.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS -> {
                sendSliceSetupIntent(device, key)
            }
        }
    }

    private fun setInitialMetadata(device: BluetoothDevice): Boolean {
        var ret =
            device.setMetadataString(
                BluetoothDevice.METADATA_COMPANION_APP,
                Constants.AUTHORITY_BTHELPER,
            )
        ret =
            device.setMetadataString(BluetoothDevice.METADATA_SOFTWARE_VERSION, COMPANION_TYPE_NONE)
        sendSliceSetupIntent(device, BluetoothDevice.METADATA_ENHANCED_SETTINGS_UI_URI)
        sendSliceSetupIntent(device, Constants.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS)

        return ret
    }

    private fun sendSliceSetupIntent(device: BluetoothDevice, key: Int) {
        val sliceIntent: Intent =
            Intent(Constants.ACTION_SET_SLICE).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                putExtra(Constants.EXTRA_METADATA_KEY, key)
                setPackage(Constants.PACKAGE_BTHELPER_ADAPTER)
            }
        try {
            sendBroadcastAsUser(
                sliceIntent,
                UserHandle.ALL,
                Manifest.permission.BLUETOOTH_PRIVILEGED,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "Failed to send slice setup intent", e)
        }
    }

    private fun setRegularPodsMetadata(
        device: BluetoothDevice,
        metadata: RegularPodsMetadata,
    ): Boolean {
        var ret =
            device.setMetadataString(
                BluetoothDevice.METADATA_MANUFACTURER_NAME,
                metadata.manufacturer,
            )
        ret = device.setMetadataString(BluetoothDevice.METADATA_MODEL_NAME, metadata.model)
        ret =
            device.setMetadataValue(
                BluetoothDevice.METADATA_DEVICE_TYPE,
                BluetoothDevice.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray(),
            )
        ret = device.setMetadataBoolean(BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET, true)
        ret =
            device.setMetadataInt(
                BluetoothDevice.METADATA_MAIN_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            )
        ret =
            device.setMetadataInt(
                BluetoothDevice.METADATA_UNTETHERED_LEFT_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            )
        ret =
            device.setMetadataInt(
                BluetoothDevice.METADATA_UNTETHERED_RIGHT_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            )
        ret =
            device.setMetadataInt(
                BluetoothDevice.METADATA_UNTETHERED_CASE_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            )
        ret =
            setRegularPodsIconMetadata(
                device,
                metadata.drawable,
                metadata.leftDrawable,
                metadata.rightDrawable,
                metadata.caseDrawable,
            )
        return ret
    }

    private fun setRegularPodsIconMetadata(
        device: BluetoothDevice,
        drawable: Int,
        leftDrawable: Int,
        rightDrawable: Int,
        caseDrawable: Int,
    ): Boolean {
        var ret = device.setMetadataUri(BluetoothDevice.METADATA_MAIN_ICON, getIconUri(drawable))
        ret =
            device.setMetadataUri(
                BluetoothDevice.METADATA_UNTETHERED_LEFT_ICON,
                getIconUri(leftDrawable),
            )
        ret =
            device.setMetadataUri(
                BluetoothDevice.METADATA_UNTETHERED_RIGHT_ICON,
                getIconUri(rightDrawable),
            )
        ret =
            device.setMetadataUri(
                BluetoothDevice.METADATA_UNTETHERED_CASE_ICON,
                getIconUri(caseDrawable),
            )
        return ret
    }

    private fun setSinglePodsMetadata(
        device: BluetoothDevice,
        metadata: SinglePodsMetadata,
    ): Boolean {
        var ret =
            device.setMetadataString(
                BluetoothDevice.METADATA_MANUFACTURER_NAME,
                metadata.manufacturer,
            )
        ret =
            device.setMetadataValue(
                BluetoothDevice.METADATA_DEVICE_TYPE,
                BluetoothDevice.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray(),
            )
        ret = device.setMetadataBoolean(BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET, true)
        ret = device.setMetadataString(BluetoothDevice.METADATA_MODEL_NAME, metadata.model)
        ret =
            device.setMetadataInt(
                BluetoothDevice.METADATA_MAIN_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            )
        ret = setSinglePodsIconMetadata(device, metadata.drawable)
        return ret
    }

    private fun setSinglePodsIconMetadata(device: BluetoothDevice, drawable: Int): Boolean {
        return device.setMetadataUri(BluetoothDevice.METADATA_MAIN_ICON, getIconUri(drawable))
    }

    override fun onMetadataChanged(device: BluetoothDevice, key: Int, value: ByteArray?) {
        if (currentDevice?.equals(device) != true) return
        if (isSliceSet) {
            restoreInitialMetadata(device, key)
        }
    }

    // Set metadata (icon, battery, charging status, etc.) for current device
    // and send broadcast that device status has changed
    @Synchronized
    private fun updatePodsStatus(status: BLEManager.AirPodsStatus?, device: BluetoothDevice?) {
        if (device == null) return

        val sp = this.getSharedPreferences()
        val airpods: IPods? = status?.model ?: BluetoothConnectionManager.currentModel
        val single: Boolean? = airpods?.isSingle
        if (single != null) {
            sp.setSingleDevice(single)
        }
        var batteryUnified: Int? = null
        var chargingMain: Boolean? = null

        if (!isMetaDataSet) {
            isSliceSet = setInitialMetadata(device)
        }

        if (single == false) {
            val regularPods: RegularPods? = airpods as? RegularPods
            if (!isMetaDataSet && regularPods != null) {
                val metadata =
                    RegularPodsMetadata(
                        manufacturer = regularPods.manufacturer,
                        model = regularPods.model,
                        lowBattThreshold = regularPods.lowBattThreshold,
                        drawable = regularPods.drawable,
                        leftDrawable = regularPods.leftDrawable,
                        rightDrawable = regularPods.rightDrawable,
                        caseDrawable = regularPods.caseDrawable,
                    )
                isModelDataSet = setRegularPodsMetadata(device, metadata)
            } else if (regularPods != null) {
                val iconDir = File(filesDir, "icons")
                val mainIconFile =
                    File(iconDir, resources.getResourceEntryName(regularPods.drawable) + ".png")
                if (!mainIconFile.exists()) {
                    setRegularPodsIconMetadata(
                        device,
                        regularPods.drawable,
                        regularPods.leftDrawable,
                        regularPods.rightDrawable,
                        regularPods.caseDrawable,
                    )
                }
            }

            val leftCharging: Boolean =
                batteryNotif.getBattery().find { it.component == BatteryComponent.LEFT }?.status ==
                    BatteryStatus.CHARGING
            val rightCharging: Boolean =
                batteryNotif.getBattery().find { it.component == BatteryComponent.RIGHT }?.status ==
                    BatteryStatus.CHARGING
            val caseCharging: Boolean =
                batteryNotif.getBattery().find { it.component == BatteryComponent.CASE }?.status ==
                    BatteryStatus.CHARGING
            val leftBattery: Int =
                batteryNotif.getBattery().find { it.component == BatteryComponent.LEFT }?.level
                    ?: BluetoothDevice.BATTERY_LEVEL_UNKNOWN
            val rightBattery: Int =
                batteryNotif.getBattery().find { it.component == BatteryComponent.RIGHT }?.level
                    ?: BluetoothDevice.BATTERY_LEVEL_UNKNOWN
            val caseBattery: Int =
                batteryNotif.getBattery().find { it.component == BatteryComponent.CASE }?.level
                    ?: BluetoothDevice.BATTERY_LEVEL_UNKNOWN

            device.setMetadataBoolean(
                BluetoothDevice.METADATA_UNTETHERED_LEFT_CHARGING,
                leftCharging,
            )
            device.setMetadataBoolean(
                BluetoothDevice.METADATA_UNTETHERED_RIGHT_CHARGING,
                rightCharging,
            )
            device.setMetadataBoolean(
                BluetoothDevice.METADATA_UNTETHERED_CASE_CHARGING,
                caseCharging,
            )
            device.setMetadataInt(BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY, leftBattery)
            device.setMetadataInt(BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY, rightBattery)
            device.setMetadataInt(BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY, caseBattery)

            chargingMain = leftCharging && rightCharging
            batteryUnified = min(leftBattery.toDouble(), rightBattery.toDouble()).toInt()

            PodsStatusState.update(
                PodsStatusSnapshot(
                    connected = true,
                    modelName = regularPods?.model ?: (device.alias ?: device.name ?: ""),
                    iconRes = regularPods?.drawable ?: R.drawable.ic_earbuds,
                    isSingleDevice = false,
                    leftBattery = leftBattery,
                    rightBattery = rightBattery,
                    caseBattery = caseBattery,
                    leftCharging = leftCharging,
                    rightCharging = rightCharging,
                    caseCharging = caseCharging,
                )
            )
        } else {
            val singlePods: SinglePods? = airpods as? SinglePods
            if (!isMetaDataSet && singlePods != null) {
                val metadata =
                    SinglePodsMetadata(
                        manufacturer = singlePods.manufacturer,
                        model = singlePods.model,
                        lowBattThreshold = singlePods.lowBattThreshold,
                        drawable = singlePods.drawable,
                    )
                isModelDataSet = setSinglePodsMetadata(device, metadata)
            } else if (singlePods != null) {
                val iconDir = File(filesDir, "icons")
                val mainIconFile =
                    File(iconDir, resources.getResourceEntryName(singlePods.drawable) + ".png")
                if (!mainIconFile.exists()) {
                    setSinglePodsIconMetadata(device, singlePods.drawable)
                }
            }
            chargingMain =
                batteryNotif
                    .getBattery()
                    .find { it.component == BatteryComponent.HEADSET }
                    ?.status == BatteryStatus.CHARGING
            batteryUnified =
                batteryNotif.getBattery().find { it.component == BatteryComponent.HEADSET }?.level

            PodsStatusState.update(
                PodsStatusSnapshot(
                    connected = true,
                    modelName = singlePods?.model ?: (device.alias ?: device.name ?: ""),
                    iconRes = singlePods?.drawable ?: R.drawable.ic_headphones,
                    isSingleDevice = true,
                    headsetBattery = batteryUnified ?: BluetoothDevice.BATTERY_LEVEL_UNKNOWN,
                    headsetCharging = chargingMain,
                )
            )
        }

        if (!isMetaDataSet) {
            isMetaDataSet = isSliceSet && isModelDataSet
        }

        if (batteryUnified == null || chargingMain == null) {
            return
        }

        device.setMetadataBoolean(BluetoothDevice.METADATA_MAIN_CHARGING, chargingMain)
        device.setMetadataInt(BluetoothDevice.METADATA_MAIN_BATTERY, batteryUnified)

        broadcastHfIndicatorEventIntent(batteryUnified, device)
    }

    // Send broadcasts to Android Settings Intelligence, Bluetooth app, System Settings
    // to reflect current device status changes
    private fun broadcastHfIndicatorEventIntent(batteryUnified: Int, device: BluetoothDevice) {
        if (batteryUnified == lastBroadcastBattery) return
        lastBroadcastBattery = batteryUnified

        // Update battery status for this device
        val intent: Intent =
            Intent(ACTION_HF_INDICATORS_VALUE_CHANGED).apply {
                putExtra(EXTRA_HF_INDICATORS_IND_ID, HF_INDICATOR_BATTERY_LEVEL_STATUS)
                putExtra(EXTRA_HF_INDICATORS_IND_VALUE, batteryUnified)
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            }
        try {
            sendBroadcastAsUser(intent, UserHandle.ALL, Manifest.permission.BLUETOOTH_CONNECT)
        } catch (e: SecurityException) {
            Log.d(TAG, "Skipping protected HF indicator broadcast: ${e.message}")
        }

        // Broadcast battery level changes
        val batteryIntent: Intent =
            Intent(ACTION_BATTERY_LEVEL_CHANGED).apply {
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                putExtra(EXTRA_BATTERY_LEVEL, batteryUnified)
            }
        try {
            sendBroadcastAsUser(
                batteryIntent,
                UserHandle.ALL,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } catch (e: SecurityException) {
            Log.d(TAG, "Skipping protected battery level broadcast: ${e.message}")
        }

        // Update Android Settings Intelligence battery widget
        val statusIntent: Intent =
            Intent(ACTION_ASI_UPDATE_BLUETOOTH_DATA).apply {
                setPackage(PACKAGE_ASI)
                putExtra(ACTION_BATTERY_LEVEL_CHANGED, intent)
            }
        try {
            sendBroadcastAsUser(statusIntent, UserHandle.ALL)
        } catch (e: SecurityException) {
            Log.w(TAG, "Failed to send ASI battery update broadcast", e)
        }
    }

    companion object {
        const val TAG: String = "PodsService"

        @Volatile var isRunning: Boolean = false
            private set
    }
}
