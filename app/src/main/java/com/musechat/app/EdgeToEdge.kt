package com.musechat.app

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * True edge-to-edge: transparent status and navigation/gesture bars,
 * with content kept clear of them via window-insets padding.
 *
 * [topPadded] receives the status-bar (top) inset as extra top padding,
 * [bottomPadded] receives the navigation-bar inset (or the IME inset
 * when the keyboard is taller) as extra bottom padding. Both also get
 * left/right insets (display cutout / landscape gesture bars). The
 * views' own backgrounds then extend behind the transparent bars —
 * e.g. the home bottom bar's surface fills the gesture area instead of
 * MIUI painting its own opaque strip there.
 *
 * Bar icon appearance follows the app's light/dark theme.
 */
fun Activity.enableEdgeToEdge(root: View, topPadded: View, bottomPadded: View) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // No system contrast scrim behind the gesture bar.
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
    }
    val lightBars = !ThemeStore.isNight(this)
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = lightBars
        isAppearanceLightNavigationBars = lightBars
    }

    val topInitial = intArrayOf(
        topPadded.paddingLeft, topPadded.paddingTop,
        topPadded.paddingRight, topPadded.paddingBottom,
    )
    val bottomInitial = intArrayOf(
        bottomPadded.paddingLeft, bottomPadded.paddingTop,
        bottomPadded.paddingRight, bottomPadded.paddingBottom,
    )
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout(),
        )
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        topPadded.setPadding(
            topInitial[0] + bars.left,
            topInitial[1] + bars.top,
            topInitial[2] + bars.right,
            topInitial[3],
        )
        bottomPadded.setPadding(
            bottomInitial[0] + bars.left,
            bottomInitial[1],
            bottomInitial[2] + bars.right,
            bottomInitial[3] + maxOf(bars.bottom, ime.bottom),
        )
        insets
    }
    ViewCompat.requestApplyInsets(root)
}
