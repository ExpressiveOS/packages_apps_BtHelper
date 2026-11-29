/*
 * SPDX-FileCopyrightText: LibrePods Contributors
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

@file:OptIn(ExperimentalEncodingApi::class)

package com.android.bluetooth.bthelper.utils

import android.content.Context
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GestureDetector(
    context: Context,
    private val serviceScope: CoroutineScope,
    private val stopHeadTracking: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioLock = Any()
    @Volatile private var audio: GestureFeedback? = null
    private val gestureProcessor = GestureProcessor()

    @Volatile private var isRunning = false
    private var detectionJob: Job? = null
    @Volatile private var gestureDetectedCallback: ((Boolean) -> Unit)? = null

    private fun getOrCreateAudio(): GestureFeedback {
        audio?.let { return it }
        return synchronized(audioLock) {
            audio ?: GestureFeedback(appContext).also { audio = it }
        }
    }

    @Synchronized
    fun startDetection(doNotStop: Boolean = false, onGestureDetected: (Boolean) -> Unit) {
        if (isRunning) return

        isRunning = true
        gestureDetectedCallback = onGestureDetected
        val feedback = getOrCreateAudio()

        gestureProcessor.clearData()

        detectionJob =
            serviceScope.launch(Dispatchers.Default) {
                while (isActive && isRunning) {
                    delay(50)

                    val gesture = gestureProcessor.detectGestures()
                    if (gesture != null) {
                        withContext(Dispatchers.Main) {
                            feedback.playConfirmation(gesture)

                            gestureDetectedCallback?.invoke(gesture)
                            stopDetection(doNotStop)
                        }
                        break
                    }
                }
            }
    }

    @Synchronized
    fun stopDetection(doNotStop: Boolean = false) {
        if (!isRunning) return

        isRunning = false

        if (!doNotStop) stopHeadTracking()

        detectionJob?.cancel()
        detectionJob = null
        gestureDetectedCallback = null
    }

    fun processHeadOrientation(horizontal: Int, vertical: Int) {
        if (!isRunning) return
        val feedback = audio ?: return
        gestureProcessor.processHeadOrientation(horizontal, vertical, feedback)
    }

    @Synchronized
    fun release() {
        stopDetection(doNotStop = true)
        synchronized(audioLock) {
            audio?.release()
            audio = null
        }
    }
}
