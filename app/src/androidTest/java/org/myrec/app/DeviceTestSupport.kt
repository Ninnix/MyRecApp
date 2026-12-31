package org.myrec.app

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.media.MediaRecorder
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

@Suppress("DEPRECATION")
internal fun Context.testRecorder() =
    if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.switchIsOn() =
    if (Build.VERSION.SDK_INT >= 36) getChecked() == AccessibilityNodeInfo.CHECKED_STATE_TRUE else isChecked

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.recycleIfPooled() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}

// These tests resize an already open panel without changing the phone's settings.
@Suppress("DEPRECATION")
internal fun Resources.testConfiguration(config: Configuration) = updateConfiguration(config,displayMetrics)
