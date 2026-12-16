package com.example

import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.service.BubbleStateBus
import com.example.service.FloatingBubbleService
import com.example.service.ScreenCaptureHolder
import com.example.service.SessionPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FloatingBubbleServiceLifecycleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenCaptureHolder.clear()
        SessionPreferences.clearExpiredSession(context)
        BubbleStateBus.setServiceRunning(false)
        BubbleStateBus.hideForNoQuestion()
    }

    @Test
    fun `onCreate immediately stops and clears expired persisted session`() {
        SessionPreferences.saveSessionDurationHours(context, 24)
        SessionPreferences.saveSessionEndsAtMillis(context, System.currentTimeMillis() - 10_000L)
        SessionPreferences.saveMonitoringActive(context, true)

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.create().get()

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(BubbleStateBus.state.value.isServiceRunning)
        assertFalse(BubbleStateBus.state.value.isAutoWatchActive)
        assertFalse(SessionPreferences.loadMonitoringActive(context))
        assertEquals(0L, SessionPreferences.loadRawSessionEndsAtMillis(context))
    }

    @Test
    fun `onStartCommand with active session and no MediaProjection token returns START_STICKY and requests renewed consent`() {
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        val result = service.onStartCommand(Intent(context, FloatingBubbleService::class.java), 0, 1)

        assertEquals(Service.START_STICKY, result)
        assertEquals(futureEndsAt, SessionPreferences.loadActiveSessionEndsAtMillis(context))
        assertTrue(BubbleStateBus.state.value.lastStatusMessage.contains("إعادة منح إذن"))
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `onTaskRemoved preserves active unexpired session`() {
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        service.onTaskRemoved(Intent(context, MainActivity::class.java))

        assertFalse(shadowOf(service).isStoppedBySelf)
        assertEquals(futureEndsAt, SessionPreferences.loadActiveSessionEndsAtMillis(context))
        assertTrue(SessionPreferences.loadMonitoringActive(context))
    }

    @Test
    fun `onTaskRemoved stops and cleans up expired session`() {
        SessionPreferences.saveSessionEndsAtMillis(context, System.currentTimeMillis() - 5_000L)
        SessionPreferences.saveMonitoringActive(context, true)

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        service.onTaskRemoved(Intent(context, MainActivity::class.java))

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(SessionPreferences.loadMonitoringActive(context))
        assertEquals(0L, SessionPreferences.loadRawSessionEndsAtMillis(context))
    }

    @Test
    fun `ACTION_STOP returns START_NOT_STICKY clears session and stops service`() {
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)

        val stopIntent = Intent(context, FloatingBubbleService::class.java).apply {
            action = "com.example.action.STOP_BUBBLE"
        }
        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        val result = service.onStartCommand(stopIntent, 0, 1)

        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(BubbleStateBus.state.value.isServiceRunning)
        assertFalse(SessionPreferences.loadMonitoringActive(context))
        assertEquals(0L, SessionPreferences.loadRawSessionEndsAtMillis(context))
    }
}
