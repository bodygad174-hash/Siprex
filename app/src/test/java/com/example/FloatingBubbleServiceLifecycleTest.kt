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
        BubbleStateBus.updateCaptureState(
            status = com.example.service.CapturePipelineStatus.IDLE,
            mediaProjectionInitialized = false,
            virtualDisplayCreated = false,
            receivedValidFrame = false,
            monitoringLoopRunning = false,
            statusMessage = "جاهز للتشغيل"
        )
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

    private fun markServiceInitialized(service: FloatingBubbleService) {
        val field = FloatingBubbleService::class.java.getDeclaredField("isServiceInitialized")
        field.isAccessible = true
        field.setBoolean(service, true)
    }

    @Test
    fun `onStartCommand with active session and no MediaProjection token returns START_STICKY and requests renewed consent`() {
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        markServiceInitialized(service)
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

    @Test
    fun `ScreenCaptureHolder enforces single-use token consumption and revocation state transitions`() {
        assertEquals(com.example.service.CaptureConsentState.MISSING, ScreenCaptureHolder.consentState)
        assertFalse(ScreenCaptureHolder.hasUsableConsent)
        assertEquals(null, ScreenCaptureHolder.consumeProjectionResult())

        ScreenCaptureHolder.setProjectionResult(-1, Intent("fake_projection_data"))
        assertEquals(com.example.service.CaptureConsentState.AVAILABLE, ScreenCaptureHolder.consentState)
        assertTrue(ScreenCaptureHolder.hasUsableConsent)

        val consumed = ScreenCaptureHolder.consumeProjectionResult()
        assertTrue(consumed != null)
        assertEquals(com.example.service.CaptureConsentState.CONSUMED, ScreenCaptureHolder.consentState)
        assertFalse(ScreenCaptureHolder.hasUsableConsent)
        assertEquals(null, ScreenCaptureHolder.consumeProjectionResult())

        ScreenCaptureHolder.markRevoked("توقفت المشاركة")
        assertEquals(com.example.service.CaptureConsentState.REVOKED, ScreenCaptureHolder.consentState)
        assertEquals(com.example.service.CapturePipelineStatus.STOPPED, ScreenCaptureHolder.pipelineStatus)
        assertEquals("توقفت المشاركة", ScreenCaptureHolder.lastErrorMessage)
    }

    @Test
    fun `resolveMissingConsentMessage distinguishes MISSING CONSUMED REVOKED and active sessions`() {
        assertEquals(
            "موافقة قراءة الشاشة مطلوبة",
            FloatingBubbleService.resolveMissingConsentMessage(
                com.example.service.CaptureConsentState.MISSING,
                hasActiveSession = false
            )
        )
        assertEquals(
            "يلزم إعادة منح إذن قراءة الشاشة لاستئناف الجلسة",
            FloatingBubbleService.resolveMissingConsentMessage(
                com.example.service.CaptureConsentState.MISSING,
                hasActiveSession = true
            )
        )
        assertEquals(
            "موافقة قراءة الشاشة مطلوبة من جديد",
            FloatingBubbleService.resolveMissingConsentMessage(
                com.example.service.CaptureConsentState.CONSUMED,
                hasActiveSession = false
            )
        )
        assertEquals(
            "موافقة قراءة الشاشة مطلوبة من جديد لاستئناف الجلسة",
            FloatingBubbleService.resolveMissingConsentMessage(
                com.example.service.CaptureConsentState.REVOKED,
                hasActiveSession = true
            )
        )
        assertEquals(
            "جارٍ تهيئة قراءة الشاشة",
            FloatingBubbleService.resolveMissingConsentMessage(
                com.example.service.CaptureConsentState.AVAILABLE,
                hasActiveSession = true
            )
        )
    }

    @Test
    fun `onStartCommand with consumed token reports fresh consent required and does not overwrite FAILED_NO_FRAMES`() {
        ScreenCaptureHolder.setProjectionResult(-1, Intent("fake_token"))
        ScreenCaptureHolder.consumeProjectionResult()

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        markServiceInitialized(service)
        val result = service.onStartCommand(Intent(context, FloatingBubbleService::class.java), 0, 1)

        assertEquals(Service.START_STICKY, result)
        assertEquals(
            com.example.service.CapturePipelineStatus.CONSENT_REQUIRED,
            BubbleStateBus.state.value.captureStatus
        )
        assertTrue(BubbleStateBus.state.value.lastStatusMessage.contains("مطلوبة من جديد"))

        // لا ينبغي استبدال خطأ FAILED_NO_FRAMES برسالة إذن مضللة
        BubbleStateBus.updateCaptureState(
            status = com.example.service.CapturePipelineStatus.FAILED_NO_FRAMES,
            statusMessage = "تعذّر بدء قراءة الشاشة — لم تصل إطارات من الشاشة"
        )
        service.onStartCommand(Intent(context, FloatingBubbleService::class.java), 0, 2)
        assertEquals(
            com.example.service.CapturePipelineStatus.FAILED_NO_FRAMES,
            BubbleStateBus.state.value.captureStatus
        )
        assertTrue(BubbleStateBus.state.value.lastStatusMessage.contains("لم تصل إطارات"))
    }

    @Test
    fun `onStartCommand rejects startup and calls stopSelf when service initialization failed`() {
        val futureEndsAt = System.currentTimeMillis() + 3_600_000L
        SessionPreferences.saveSessionEndsAtMillis(context, futureEndsAt)
        SessionPreferences.saveMonitoringActive(context, true)
        ScreenCaptureHolder.setProjectionResult(-1, Intent("valid_token"))

        val controller = Robolectric.buildService(FloatingBubbleService::class.java)
        val service = controller.get()
        // لم يتم ضبط isServiceInitialized = true (يحاكي فشل onCreate عند غياب إذن الظهور أو WindowManager)
        val result = service.onStartCommand(Intent(context, FloatingBubbleService::class.java), 0, 1)

        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(BubbleStateBus.state.value.isServiceRunning)
        // يجب عدم استهلاك الرمز إذا فشلت تهيئة الخدمة
        assertTrue(ScreenCaptureHolder.hasUsableConsent)
    }

    @Test
    fun `ScreenCaptureHolder consumeProjectionResult is strictly atomic across 8 concurrent threads`() {
        ScreenCaptureHolder.setProjectionResult(-1, Intent("single_use_token"))

        val threadCount = 8
        val startLatch = java.util.concurrent.CountDownLatch(1)
        val doneLatch = java.util.concurrent.CountDownLatch(threadCount)
        val winners = java.util.concurrent.atomic.AtomicInteger(0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threadCount)

        repeat(threadCount) {
            pool.execute {
                try {
                    startLatch.await()
                    if (ScreenCaptureHolder.consumeProjectionResult() != null) {
                        winners.incrementAndGet()
                    }
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        pool.shutdownNow()

        assertEquals(1, winners.get())
        assertEquals(com.example.service.CaptureConsentState.CONSUMED, ScreenCaptureHolder.consentState)
        assertFalse(ScreenCaptureHolder.hasUsableConsent)
        assertEquals(null, ScreenCaptureHolder.consumeProjectionResult())
    }

    @Test
    fun `ScreenCaptureHolder tryBeginConsentRequest allows only one concurrent launch`() {
        ScreenCaptureHolder.clear()

        val threadCount = 6
        val startLatch = java.util.concurrent.CountDownLatch(1)
        val doneLatch = java.util.concurrent.CountDownLatch(threadCount)
        val accepted = java.util.concurrent.atomic.AtomicInteger(0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threadCount)

        repeat(threadCount) {
            pool.execute {
                try {
                    startLatch.await()
                    if (ScreenCaptureHolder.tryBeginConsentRequest()) {
                        accepted.incrementAndGet()
                    }
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        pool.shutdownNow()

        assertEquals(1, accepted.get())
        assertTrue(ScreenCaptureHolder.isConsentRequestInFlight)
    }
}
