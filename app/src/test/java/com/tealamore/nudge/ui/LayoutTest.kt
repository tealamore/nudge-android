package com.tealamore.nudge.ui

import android.Manifest
import android.graphics.Rect
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.R
import com.tealamore.nudge.contract.Opt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Measures every question at the Pixel 7a's size: nothing cut off, and buttons a thumb can hit. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = PIXEL_7A)
class LayoutTest {

    private val app = ApplicationProvider.getApplicationContext<NudgeApp>()

    @Before
    fun setUp() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun `everything fits at the normal text size`() = checkAll()

    @Test
    fun `everything fits at the largest text size`() {
        RuntimeEnvironment.setFontScale(2f)
        checkAll()
    }

    private fun checkAll() = Examples.names.keys.forEach { kind ->
        ActivityScenario.launch<QuestionActivity>(QuestionActivity.example(app, kind)).use { screen ->
            screen.onActivity { activity ->
                ShadowLooper.idleMainLooper()
                val window = activity.window.decorView
                val buttons = activity.findViewById<android.view.ViewGroup>(R.id.buttons).all()
                    .filterIsInstance<MaterialButton>()
                val expected = Examples.of(kind)!!.options.filter { it.id != Opt.UNDO }.map { it.label }
                assertEquals(expected, buttons.map { it.text.toString() })

                val dp = activity.resources.displayMetrics.density
                val places = buttons.map { button ->
                    val place = Rect(0, 0, button.width, button.height)
                    (window as android.view.ViewGroup).offsetDescendantRectToMyCoords(button, place)
                    val what = "$kind: ${button.text} at $place in ${window.width}x${window.height}"
                    assertTrue(what, place.left >= 0 && place.right <= window.width)
                    assertTrue(what, place.top >= 0 && place.bottom <= window.height)
                    assertTrue("$what is small", place.height() >= 56 * dp && place.width() >= 300 * dp)
                    assertFits(what, button)
                    place
                }
                places.zipWithNext { above, below -> assertTrue("$kind: buttons overlap", above.bottom <= below.top) }
                assertTrue("$kind: buttons sit low, near a thumb", places.last().bottom > window.height * 0.85)
                assertFits(kind, activity.findViewById(R.id.text))
            }
        }
    }

    private fun assertFits(what: String, view: TextView) {
        val layout = view.layout ?: throw AssertionError("$what was never laid out")
        for (line in 0 until layout.lineCount) assertEquals("$what is cut short", 0, layout.getEllipsisCount(line))
        val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
        assertTrue("$what: ${layout.height} of text in $room", layout.height <= room)
    }
}
