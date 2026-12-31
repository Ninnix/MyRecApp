package org.myrec.app

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager

internal object SafeArea {
    fun window(insets: WindowInsets): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val types = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            val edges = insets.getInsets(types)
            return Rect(edges.left, edges.top, edges.right, edges.bottom)
        }
        return legacyWindow(insets)
    }

    // Before Android 11 there is no typed inset for the keyboard.
    @Suppress("DEPRECATION")
    val keyboardMode = if (Build.VERSION.SDK_INT < 30) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED

    @Suppress("DEPRECATION")
    private fun legacyWindow(insets: WindowInsets): Rect {
        val cutout = insets.displayCutout
        return Rect(maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
            maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
            maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
            maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0))
    }

    fun insets(view: View): Rect {
        val cutout = view.rootWindowInsets?.displayCutout ?: return Rect()
        val at = IntArray(2)
        view.getLocationInWindow(at)
        val window = view.rootView
        return Rect(
            (cutout.safeInsetLeft-at[0]).coerceAtLeast(0),
            (cutout.safeInsetTop-at[1]).coerceAtLeast(0),
            (at[0]+view.width-window.width+cutout.safeInsetRight).coerceAtLeast(0),
            (at[1]+view.height-window.height+cutout.safeInsetBottom).coerceAtLeast(0))
    }
}
