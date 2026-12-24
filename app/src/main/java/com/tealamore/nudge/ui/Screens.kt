package com.tealamore.nudge.ui

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/** Keeps a screen clear of the status bar, the navigation bar and the keyboard. */
fun View.padForSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val space = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        )
        view.updatePadding(left = space.left, top = space.top, right = space.right, bottom = space.bottom)
        WindowInsetsCompat.CONSUMED
    }
}
