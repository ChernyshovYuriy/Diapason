package com.yuriy.diapason.analytics

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yuriy.diapason.analytics.AppAnalytics.LeftTo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `left_to` on `analysis_abandoned` tells leaving the app apart from moving within it. It rests
 * on one lifecycle fact checked here with a real activity: when the whole app stops, the
 * activity's state is already CREATED while ON_STOP is being delivered to observers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LeftToTest {

    @Test
    fun `finishing wins, then whether the activity is still started`() {
        assertEquals(LeftTo.Exit, LeftTo.of(activityFinishing = true, activityStillStarted = false))
        assertEquals(LeftTo.Exit, LeftTo.of(activityFinishing = true, activityStillStarted = true))
        assertEquals(LeftTo.InApp, LeftTo.of(activityFinishing = false, activityStillStarted = true))
        assertEquals(LeftTo.Background, LeftTo.of(activityFinishing = false, activityStillStarted = false))
    }

    @Test
    fun `no activity reads as background`() {
        assertEquals(LeftTo.Background, LeftTo.of(null))
    }

    /** What [LeftTo.of] returns from inside the activity's own ON_STOP. */
    private fun leftToSeenOnStop(finish: Boolean): LeftTo? {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        var seen: LeftTo? = null
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) seen = LeftTo.of(activity)
        })
        if (finish) activity.finish()
        controller.pause().stop()
        return seen
    }

    @Test
    fun `the app going to the background reads as background`() {
        assertEquals(LeftTo.Background, leftToSeenOnStop(finish = false))
    }

    @Test
    fun `the app closing reads as exit`() {
        assertEquals(LeftTo.Exit, leftToSeenOnStop(finish = true))
    }

    @Test
    fun `a running activity reads as in-app`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

        assertEquals(LeftTo.InApp, LeftTo.of(activity))
    }
}
