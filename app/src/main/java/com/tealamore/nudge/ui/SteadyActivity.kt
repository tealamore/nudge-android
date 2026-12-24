package com.tealamore.nudge.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.core.view.isVisible

/**
 * A screen whose buttons can move while you're reaching for one: a question arrives and pushes the
 * list down, or the next question takes this one's place. A tap that lands right after that was
 * meant for what stood there before, and so was the second half of a double tap. Neither counts.
 * A button that stayed where it was always counts, whatever moved around it.
 */
abstract class SteadyActivity : AppCompatActivity() {

    private val taps = Taps()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) taps.pressed(event.eventTime)
        return super.dispatchTouchEvent(event)
    }

    /** The buttons in [part] are somewhere else now, or mean something else. */
    protected fun moved(part: View) = taps.moved(part, SystemClock.uptimeMillis())

    /** Calls [moved] for each part of [parent] that ends up in another place, or comes into view. */
    protected fun watchForMoves(parent: ViewGroup) {
        var places = emptyMap<View, Int?>()
        parent.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            // A list that gets shorter while you're at its end slides down as a whole.
            val shorter = bottom - top < oldBottom - oldTop
            val now = parent.children.associateWith { if (it.isVisible) it.top else null }
            now.forEach { (part, place) ->
                if (place != null && part in places && (shorter || place != places[part])) moved(part)
            }
            places = now
        }
    }

    /**
     * [list] shows through [window]. When something below it goes away, like the Undo bar, the window
     * grows and rows come into view right where that was.
     */
    protected fun watchForRoom(window: View, list: ViewGroup) {
        window.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (oldBottom > oldTop && bottom - top > oldBottom - oldTop) list.children.forEach { moved(it) }
        }
    }

    /** [part] is what the button moves with: its list, its bar, or the button itself. */
    protected fun View.onTap(part: View, act: () -> Unit) =
        setOnClickListener { if (taps.wasMeant(part, SystemClock.uptimeMillis())) act() }
}
