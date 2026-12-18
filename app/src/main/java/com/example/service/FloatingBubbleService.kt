package com.example.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.FormattedProgrammingSolution
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.QuestionDetectionResult
import com.example.ai.QuestionStateDecision
import com.example.ai.UserAnswerCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * خدمة الفقاعة العائمة وقراءة الشاشة التلقائية:
 * - مخفية افتراضياً تماماً (GONE) عند عدم وجود سؤال أو أثناء الحساب.
 * - خطوتان فقط:
 *   1) وميض أيقونة الروبوت الدائرية (~1 ثانية) لتأكيد التقاط سؤال جديد ثم الإخفاء أثناء الحل.
 *   2) إظهار كبسولة النتيجة المختصرة فقط (أو نسخ مباشر للإدخال اليدوي يُخفي الفقاعة فوراً بعد اللمس).
 */
class FloatingBubbleService : Service() {

    private var windowManager: WindowManager? = null
    private var bubbleRoot: LinearLayout? = null
    private var iconContainerRef: FrameLayout? = null
    private var robotIconRef: ImageView? = null
    private var answerPillText: TextView? = null
    private var closeButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var cairoTypeface: Typeface? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var scanJob: Job? = null
    private var sessionExpiryJob: Job? = null
    private var frameInitTimeoutJob: Job? = null
    @Volatile
    private var isStoppingCapture: Boolean = false
    private val isStartingCapture = AtomicBoolean(false)
    @Volatile
    private var isServiceInitialized: Boolean = false
    @Volatile
    private var hasReceivedFrameThisSession: Boolean = false

    @Volatile
    private var latestFrame: Bitmap? = null
    @Volatile
    private var lastFrameCapturedAtMs: Long = 0L
    private val frameLock = Any()

    private val geminiSolver: GeminiTrainingAssistant by lazy {
        GeminiTrainingAssistant(context = applicationContext)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lastQuestionFingerprint: String = ""
    private var dismissedFingerprint: String = ""
    private var lockedQuestionFingerprint: String = ""
    private var lockedExpectedDisplay: String = ""
    private var lockedCopyPayload: String = ""
    private var lockedIsManualInput: Boolean = false
    private var lockedWrongAttemptKey: String = ""
    private var pendingWrongAttemptKey: String = ""
    private var lockedAnswerCount: Int = 0
    private val completedQuestionIds = mutableSetOf<String>()
    private var consecutiveErrors: Int = 0
    private var consecutiveNonQuestionFrames: Int = 0
    private var lastAnalyzedFrameHash: Long = 0L
    private var pendingFrameHash: Long = 0L
    private var pendingFrameStableSinceMs: Long = 0L
    private var lastUpdateTick: Int = -1
    private var lastAppliedTick: Int = -1
    private var activePipelineJob: Job? = null
    private var solutionAutoHideJob: Job? = null
    private var wrongAlertAutoHideJob: Job? = null
    private var pipelineGeneration: Long = 0L
    private var cachedDetectionHash: Long = 0L
    private var cachedDetection: QuestionDetectionResult? = null
    private var previousIncompleteDetection: QuestionDetectionResult? = null
    @Volatile
    private var nextPipelineAllowedAtMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // يجب فحص انتهاء الجلسة قبل initFromPrefs لأن initFromPrefs يصفّر KEY_SESSION_ENDS_AT عند الانتهاء
        val expiredBeforeInit = isPersistedSessionExpired()
        BubbleStateBus.initFromPrefs(this)
        if (expiredBeforeInit) {
            handleSessionExpired()
            return
        }
        startForegroundNotification()
        if (!Settings.canDrawOverlays(this)) {
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createBubbleView()
        if (bubbleRoot == null) {
            isServiceInitialized = false
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
            return
        }
        isServiceInitialized = true
        observeBubbleState()
        observeOrchestratorStatus()
        BubbleStateBus.setServiceRunning(true)
        SessionPreferences.loadActiveSessionEndsAtMillis(this)?.let { endsAt ->
            scheduleSessionExpiryWatcher(endsAt)
        }
        startScreenWatchingIfPermitted()
    }

    private fun observeOrchestratorStatus() {
        BubbleStateBus.updateAiOrchestratorStatus(geminiSolver.orchestrator.status.value)
        serviceScope.launch {
            geminiSolver.orchestrator.status.collect { status ->
                BubbleStateBus.updateAiOrchestratorStatus(status)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopScreenWatching()
            SessionPreferences.clearExpiredSession(this)
            BubbleStateBus.setServiceRunning(false)
            try {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (isPersistedSessionExpired()) {
            handleSessionExpired()
            return START_NOT_STICKY
        }
        if (!isServiceInitialized) {
            Log.w(TAG, "onStartCommand rejected because service initialization did not complete")
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }
        val activeEndsAt = SessionPreferences.loadActiveSessionEndsAtMillis(this)
        if (activeEndsAt != null) {
            scheduleSessionExpiryWatcher(activeEndsAt)
        }
        if (scanJob?.isActive != true && !isStartingCapture.get()) {
            if (ScreenCaptureHolder.hasUsableConsent) {
                startScreenWatchingIfPermitted()
            } else {
                val currentCaptureStatus = BubbleStateBus.state.value.captureStatus
                val alreadyHasSpecificFailure = currentCaptureStatus == CapturePipelineStatus.FAILED_INIT ||
                    currentCaptureStatus == CapturePipelineStatus.FAILED_NO_FRAMES ||
                    currentCaptureStatus == CapturePipelineStatus.INITIALIZING
                if (!alreadyHasSpecificFailure) {
                    // في Android 14+ لا يمكن استعادة رمز MediaProjection بعد استهلاكه أو موت العملية؛
                    // نميّز بين عدم وجود موافقة وبين انتهاء/استهلاك رمز سابق.
                    val status = resolveMissingConsentMessage(
                        consentState = ScreenCaptureHolder.consentState,
                        hasActiveSession = activeEndsAt != null
                    )
                    BubbleStateBus.updateCaptureState(
                        status = CapturePipelineStatus.CONSENT_REQUIRED,
                        mediaProjectionInitialized = false,
                        virtualDisplayCreated = false,
                        receivedValidFrame = false,
                        monitoringLoopRunning = false,
                        statusMessage = status
                    )
                    updateNotification(status)
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // إبقاء الخدمة الأمامية ومشاركة الشاشة شغالين عند إزالة التطبيق من Recent Apps / Clear All
        if (isPersistedSessionExpired()) {
            handleSessionExpired()
        } else {
            startForegroundNotification()
            SessionPreferences.loadActiveSessionEndsAtMillis(this)?.let { endsAt ->
                scheduleSessionExpiryWatcher(endsAt)
            }
            if (isServiceInitialized && scanJob?.isActive != true && !isStartingCapture.get() && ScreenCaptureHolder.hasUsableConsent) {
                startScreenWatchingIfPermitted()
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun isPersistedSessionExpired(): Boolean {
        val rawEndsAt = SessionPreferences.loadRawSessionEndsAtMillis(this)
        return rawEndsAt > 0L && SessionPreferences.isSessionExpired(rawEndsAt)
    }

    private fun scheduleSessionExpiryWatcher(endsAtMillis: Long) {
        sessionExpiryJob?.cancel()
        val remainingMs = (endsAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        sessionExpiryJob = serviceScope.launch {
            if (remainingMs > 0L) {
                delay(remainingMs)
            }
            handleSessionExpired()
        }
    }

    private fun handleSessionExpired() {
        val sessionHours = BubbleStateBus.state.value.sessionDurationHours
        val expiredMsg = "انتهت مدة الجلسة (${sessionHours} ساعة)"
        BubbleStateBus.setDiagnosticStatus(expiredMsg)
        stopScreenWatching()
        SessionPreferences.clearExpiredSession(this)
        BubbleStateBus.setServiceRunning(false)
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.bubble_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.bubble_notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingBubbleService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_robot_bubble)
            .setContentTitle(getString(R.string.bubble_notification_title))
            .setContentText("يراقب الشاشة في الخلفية")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.bubble_notification_stop), stopIntent)
            .build()

        val shouldIncludeMediaProjectionType =
            ScreenCaptureHolder.hasUsableConsent || mediaProjection != null || isStartingCapture.get()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (shouldIncludeMediaProjectionType) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (shouldIncludeMediaProjectionType) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            if (fgsType != 0) {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("WrongConstant")
    private fun startScreenWatchingIfPermitted() {
        if (mediaProjection != null && scanJob?.isActive == true) {
            return
        }
        if (!isStartingCapture.compareAndSet(false, true)) {
            return
        }
        val consent = ScreenCaptureHolder.consumeProjectionResult()
        if (consent == null) {
            isStartingCapture.set(false)
            val hasActiveSession = SessionPreferences.loadActiveSessionEndsAtMillis(this) != null
            val status = resolveMissingConsentMessage(
                consentState = ScreenCaptureHolder.consentState,
                hasActiveSession = hasActiveSession
            )
            BubbleStateBus.updateCaptureState(
                status = CapturePipelineStatus.CONSENT_REQUIRED,
                mediaProjectionInitialized = false,
                virtualDisplayCreated = false,
                receivedValidFrame = false,
                monitoringLoopRunning = false,
                statusMessage = status
            )
            updateNotification(status)
            return
        }
        val (code, data) = consent
        // منع وراثة أي إطارات أو بصمات قديمة من جلسة سابقة
        synchronized(frameLock) {
            latestFrame?.recycle()
            latestFrame = null
        }
        lastFrameCapturedAtMs = 0L
        lastAnalyzedFrameHash = 0L
        pendingFrameHash = 0L
        pendingFrameStableSinceMs = 0L
        hasReceivedFrameThisSession = false
        BubbleStateBus.updateCaptureState(
            status = CapturePipelineStatus.INITIALIZING,
            mediaProjectionInitialized = false,
            virtualDisplayCreated = false,
            receivedValidFrame = false,
            monitoringLoopRunning = false,
            statusMessage = "جارٍ تهيئة قراءة الشاشة"
        )
        updateNotification("جارٍ تهيئة قراءة الشاشة")

        try {
            // ضمان تسجيل الخدمة كـ Foreground Service من نوع mediaProjection قبل استدعاء getMediaProjection
            startForegroundNotification()

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(code, data) ?: run {
                val msg = "تعذّر بدء قراءة الشاشة (فشل إنشاء جلسة التصوير)"
                ScreenCaptureHolder.markConsumed()
                BubbleStateBus.updateCaptureState(
                    status = CapturePipelineStatus.FAILED_INIT,
                    mediaProjectionInitialized = false,
                    virtualDisplayCreated = false,
                    receivedValidFrame = false,
                    monitoringLoopRunning = false,
                    statusMessage = msg
                )
                BubbleStateBus.hideForNoQuestion()
                updateNotification(msg)
                return
            }

            BubbleStateBus.updateCaptureState(
                status = CapturePipelineStatus.INITIALIZING,
                mediaProjectionInitialized = true,
                statusMessage = "جارٍ تهيئة قراءة الشاشة"
            )

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!isStoppingCapture) {
                        val stoppedMsg = "توقفت مشاركة الشاشة — موافقة قراءة الشاشة مطلوبة من جديد"
                        ScreenCaptureHolder.markRevoked(stoppedMsg)
                        stopScreenWatching()
                        BubbleStateBus.updateCaptureState(
                            status = CapturePipelineStatus.STOPPED,
                            mediaProjectionInitialized = false,
                            virtualDisplayCreated = false,
                            receivedValidFrame = false,
                            monitoringLoopRunning = false,
                            statusMessage = stoppedMsg
                        )
                        updateNotification(stoppedMsg)
                    }
                }
            }
            projectionCallback = callback
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(metrics)
            val width = metrics.widthPixels.coerceAtLeast(360)
            val height = metrics.heightPixels.coerceAtLeast(640)
            val dpi = metrics.densityDpi.coerceAtLeast(160)

            val scale = if (width > MAX_CAPTURE_WIDTH) {
                MAX_CAPTURE_WIDTH.toFloat() / width.toFloat()
            } else {
                1f
            }
            val targetW = (width * scale).roundToInt().coerceAtLeast(240)
            val targetH = (height * scale).roundToInt().coerceAtLeast(360)

            val thread = HandlerThread("TofasCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            captureThread = thread
            captureHandler = handler

            val reader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ imgReader ->
                val image = try {
                    imgReader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                val shouldThrottle = synchronized(frameLock) {
                    latestFrame != null && now - lastFrameCapturedAtMs < FRAME_CAPTURE_THROTTLE_MS
                }
                if (shouldThrottle) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                lastFrameCapturedAtMs = now
                try {
                    val plane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val buffer = plane.buffer
                    buffer.rewind()
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    if (pixelStride <= 0 || image.width <= 0 || image.height <= 0) {
                        return@setOnImageAvailableListener
                    }
                    val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
                    val rawBitmap = Bitmap.createBitmap(
                        image.width + rowPadding / pixelStride,
                        image.height,
                        Bitmap.Config.ARGB_8888
                    )
                    val cropped = try {
                        rawBitmap.copyPixelsFromBuffer(buffer)
                        if (rawBitmap.width == image.width && rawBitmap.height == image.height) {
                            rawBitmap
                        } else {
                            Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height)
                        }
                    } catch (e: Exception) {
                        if (!rawBitmap.isRecycled) {
                            rawBitmap.recycle()
                        }
                        throw e
                    }
                    if (cropped !== rawBitmap && !rawBitmap.isRecycled) {
                        rawBitmap.recycle()
                    }
                    synchronized(frameLock) {
                        latestFrame?.recycle()
                        latestFrame = cropped
                    }
                    if (!hasReceivedFrameThisSession) {
                        hasReceivedFrameThisSession = true
                        frameInitTimeoutJob?.cancel()
                        frameInitTimeoutJob = null
                        val activeHours = BubbleStateBus.state.value.sessionDurationHours
                        val activeMsg = "قراءة الشاشة تعمل ($activeHours ساعة)"
                        BubbleStateBus.updateCaptureState(
                            status = CapturePipelineStatus.ACTIVE_RECEIVING_FRAMES,
                            receivedValidFrame = true,
                            statusMessage = activeMsg
                        )
                        updateNotification(activeMsg)
                    }
                    BubbleStateBus.incrementFramesCaptured()
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)

            val display = projection.createVirtualDisplay(
                "TofasScreenWatcher",
                targetW,
                targetH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")

            mediaProjection = projection
            imageReader = reader
            virtualDisplay = display

            val sessionHours = BubbleStateBus.state.value.sessionDurationHours
            val sessionEndsAtMillis = SessionPreferences.loadActiveSessionEndsAtMillis(this)
                ?: (System.currentTimeMillis() + sessionHours * 3_600_000L)
            BubbleStateBus.setAutoWatchActive(true)
            BubbleStateBus.setSessionEndsAtMillis(sessionEndsAtMillis)
            BubbleStateBus.hideForNoQuestion()
            BubbleStateBus.updateCaptureState(
                status = CapturePipelineStatus.PROJECTION_ACTIVE,
                mediaProjectionInitialized = true,
                virtualDisplayCreated = true,
                receivedValidFrame = false,
                monitoringLoopRunning = true,
                statusMessage = "جارٍ تهيئة قراءة الشاشة"
            )
            scheduleSessionExpiryWatcher(sessionEndsAtMillis)

            frameInitTimeoutJob?.cancel()
            frameInitTimeoutJob = serviceScope.launch {
                delay(FRAME_INIT_TIMEOUT_MS)
                if (!hasReceivedFrameThisSession && virtualDisplay != null) {
                    val timeoutMsg = "تعذّر بدء قراءة الشاشة — لم تصل إطارات من الشاشة"
                    BubbleStateBus.updateCaptureState(
                        status = CapturePipelineStatus.FAILED_NO_FRAMES,
                        receivedValidFrame = false,
                        statusMessage = timeoutMsg
                    )
                    updateNotification(timeoutMsg)
                }
            }

            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager

            scanJob = serviceScope.launch {
                while (isActive) {
                    val endsAt = BubbleStateBus.state.value.sessionEndsAtMillis ?: sessionEndsAtMillis
                    if (SessionPreferences.isSessionExpired(endsAt)) {
                        handleSessionExpired()
                        break
                    }

                    // إيقاف التحليل أثناء قفل الشاشة
                    if (!powerManager.isInteractive) {
                        delay(SCAN_INTERVAL_IDLE_MS)
                        continue
                    }

                    // تنفيذ نسخ الإطار وحساب البصمة خارج الخيط الرئيسي (Dispatchers.Default) لمنع تجميد الواجهة
                    val snapshot = withContext(Dispatchers.Default) {
                        val copy = synchronized(frameLock) {
                            latestFrame?.let { frame ->
                                try {
                                    if (!frame.isRecycled) frame.copy(Bitmap.Config.ARGB_8888, false) else null
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        } ?: return@withContext null
                        val hash = computeQuickFrameHash(copy)
                        copy to hash
                    }

                    if (snapshot == null) {
                        delay(SCAN_INTERVAL_IDLE_MS)
                        continue
                    }

                    val (bitmapCopy, currentHash) = snapshot
                    if (currentHash != 0L && currentHash == lastAnalyzedFrameHash) {
                        bitmapCopy.recycle()
                        delay(SCAN_INTERVAL_UNCHANGED_MS)
                        continue
                    }

                    // تثبيت سريع (~500ms) بعد تغيّر الشاشة قبل التحليل
                    val nowMs = System.currentTimeMillis()
                    if (currentHash != pendingFrameHash) {
                        pendingFrameHash = currentHash
                        pendingFrameStableSinceMs = nowMs
                        bitmapCopy.recycle()
                        delay(STABILITY_CHECK_STEP_MS)
                        continue
                    }
                    if (nowMs - pendingFrameStableSinceMs < STABILITY_DEBOUNCE_MS) {
                        bitmapCopy.recycle()
                        delay(STABILITY_CHECK_STEP_MS)
                        continue
                    }

                    var nextDelayMs = SCAN_INTERVAL_IDLE_MS
                    val stageStartMs = System.currentTimeMillis()
                    val captureAgeMs = (stageStartMs - lastFrameCapturedAtMs).coerceAtLeast(0L)
                    var recycleInFinally = true
                    try {
                        // إذا كان هناك تحليل جارٍ لنفس الإطار أو تأخير أسي بعد خطأ عابر، ننتظر بهدوء دون حرق طلبات إضافية
                        val inFlightJob = activePipelineJob
                        if (inFlightJob?.isActive == true && lastAnalyzedFrameHash == currentHash) {
                            delay(SCAN_INTERVAL_SHOWN_MS)
                            continue
                        }
                        val backoffWaitMs = nextPipelineAllowedAtMs - System.currentTimeMillis()
                        if (backoffWaitMs > 0L) {
                            delay(backoffWaitMs.coerceAtMost(SCAN_INTERVAL_MONITOR_MS))
                            continue
                        }

                        // المرحلة 1: تصغير الصورة خارج الخيط الرئيسي لتجنب أي لاج بالواجهة قبل الاكتشاف السريع
                        val quickBitmap = withContext(Dispatchers.Default) {
                            createScaledCopy(bitmapCopy, QUICK_DETECT_MAX_WIDTH)
                        }
                        val quickDetect = try {
                            geminiSolver.detectProgrammingQuestion(quickBitmap)
                        } finally {
                            if (quickBitmap !== bitmapCopy && !quickBitmap.isRecycled) {
                                quickBitmap.recycle()
                            }
                        }
                        val activeId = BubbleStateBus.state.value.activeQuestionId
                        val currentMode = BubbleStateBus.state.value.displayMode

                        if (quickDetect.isKeyboardOpen) {
                            BubbleStateBus.hideForNoQuestion()
                            BubbleStateBus.setDiagnosticStatus("متوقف مؤقتاً أثناء الكتابة")
                            lastAnalyzedFrameHash = currentHash
                            nextDelayMs = SCAN_INTERVAL_KEYBOARD_MS
                            delay(nextDelayMs)
                            continue
                        }

                        if (!geminiSolver.isValidDetectedQuestion(quickDetect)) {
                            // إطار غير مهم أو دردشة أو كود معزول بدون سؤال: نراقب استمرار الخروج من صفحة السؤال لإبطال الحالة القديمة بأمان
                            Log.d(
                                TAG,
                                "Stage1 rejected frame hash=$currentHash hasQ=${quickDetect.hasProgrammingQuestion} " +
                                    "hasPrompt=${quickDetect.hasQuestionPrompt} hasChoices=${quickDetect.hasAnswerAreaOrChoices} " +
                                    "isChat=${quickDetect.isChatOrMessagingOrFeed} kbd=${quickDetect.isKeyboardOpen} ms=${quickDetect.quickDetectDurationMs}"
                            )
                            consecutiveNonQuestionFrames++
                            lastAnalyzedFrameHash = currentHash
                            val isActivelySolving = activePipelineJob?.isActive == true
                            if (consecutiveNonQuestionFrames >= NON_QUESTION_CLEAR_THRESHOLD && !isActivelySolving) {
                                val hadLockedOrCached = lockedQuestionFingerprint.isNotEmpty() ||
                                    cachedDetection != null ||
                                    BubbleStateBus.state.value.pipelinePhase != PipelinePhase.IDLE
                                if (hadLockedOrCached) {
                                    solutionAutoHideJob?.cancel()
                                    wrongAlertAutoHideJob?.cancel()
                                    clearQuestionLock()
                                    if (currentMode != BubbleDisplayMode.ERROR) {
                                        BubbleStateBus.hideForNoQuestion()
                                    }
                                }
                            }
                            val hasActiveValidQuestion = lockedQuestionFingerprint.isNotEmpty() || (
                                activeId.isNotEmpty() &&
                                    BubbleStateBus.state.value.pipelinePhase != PipelinePhase.IDLE &&
                                    BubbleStateBus.state.value.pipelinePhase != PipelinePhase.COMPLETED
                                )
                            if (!hasActiveValidQuestion && currentMode != BubbleDisplayMode.ERROR) {
                                BubbleStateBus.setDiagnosticStatus("يراقب الشاشة في الخلفية (لم يُكتشف سؤال)")
                            }
                            delay(SCAN_INTERVAL_IDLE_MS)
                            continue
                        }

                        consecutiveNonQuestionFrames = 0
                        val detectedId = resolveQuickQuestionId(quickDetect.questionId, currentHash)

                        // السؤال مكتمل بالفعل -> التحقق فقط بمعرّفات المحتوى الحقيقية (cf_...) أو بصمة الإطار الدقيقة حتى لا تصطدم أسئلة مختلفة
                        val isCompletedQuestion = isQuestionCompleted(
                            detectedId = detectedId,
                            completedIds = completedQuestionIds
                        )
                        if (isCompletedQuestion) {
                            lastAnalyzedFrameHash = currentHash
                            delay(SCAN_INTERVAL_MONITOR_MS)
                            continue
                        }

                        // مراقبة خفية لإجابة المستخدم على السؤال الحالي المقفل (دون إعادة إظهار مراحل الاكتشاف أو الحل أو استهلاك الحصة بسرعة)
                        if (lockedQuestionFingerprint.isNotEmpty() && detectedId == lockedQuestionFingerprint) {
                            val currentPhase = BubbleStateBus.state.value.pipelinePhase
                            if (currentPhase == PipelinePhase.SOLVING) {
                                lastAnalyzedFrameHash = currentHash
                                delay(SCAN_INTERVAL_MONITOR_MS)
                                continue
                            }
                            recycleInFinally = false
                            try {
                                val cached = cachedDetection
                                val detection = if (cached != null && cachedDetectionHash == currentHash && cached.readSucceeded) {
                                    cached.copy(questionId = detectedId, detectDurationMs = 0L)
                                } else {
                                    val fresh = geminiSolver.readQuestionText(
                                        screenshot = bitmapCopy,
                                        knownQuestionId = detectedId
                                    )
                                    if (fresh.readSucceeded && fresh.hasProgrammingQuestion) {
                                        cachedDetectionHash = currentHash
                                        cachedDetection = fresh
                                    }
                                    fresh
                                }
                                if (detection.readSucceeded && detection.questions.isNotEmpty()) {
                                    val checkResult = geminiSolver.solveExtractedQuestions(
                                        detection = detection,
                                        activeQuestionHint = lockedExpectedDisplay
                                    )
                                    when (checkResult.userAnswerCheck) {
                                        UserAnswerCheck.CORRECT -> {
                                            if (checkResult.isCurrentQuestionAnswered) {
                                                // إكمال صامت تماماً: لا فقاعة ولا رسالة نجاح
                                                if (detectedId.startsWith("cf_")) {
                                                    completedQuestionIds.add(detectedId)
                                                }
                                                if (detection.questionId.startsWith("cf_")) {
                                                    completedQuestionIds.add(detection.questionId)
                                                }
                                                geminiSolver.questionSessionManager.markCompleted(detectedId, detection.questionId)
                                                clearQuestionLock()
                                                BubbleStateBus.markQuestionCompleted(detectedId)
                                            } else {
                                                pendingWrongAttemptKey = ""
                                            }
                                        }
                                        UserAnswerCheck.WRONG -> {
                                            val (shouldAlert, nextPending) = isReliableWrongSubmission(
                                                isCurrentQuestionAnswered = checkResult.isCurrentQuestionAnswered,
                                                detectedUserInput = checkResult.detectedUserInput,
                                                lastAlertedAttempt = lockedWrongAttemptKey,
                                                pendingAttempt = pendingWrongAttemptKey
                                            )
                                            pendingWrongAttemptKey = nextPending
                                            if (shouldAlert) {
                                                lockedWrongAttemptKey = checkResult.detectedUserInput.trim()
                                                BubbleStateBus.showWrongAnswerAlert(
                                                    expectedDisplay = lockedExpectedDisplay,
                                                    copyPayload = lockedCopyPayload,
                                                    isManualInput = lockedIsManualInput,
                                                    explanation = checkResult.explanation,
                                                    questionId = detectedId
                                                )
                                            }
                                        }
                                        UserAnswerCheck.NONE,
                                        UserAnswerCheck.UNKNOWN -> {
                                            // لا توجد إجابة مؤكدة مرسلة بعد — إعادة ضبط المرشح وإبقاء الفقاعة مخفية
                                            pendingWrongAttemptKey = ""
                                        }
                                    }
                                }
                                lastAnalyzedFrameHash = currentHash
                                nextDelayMs = SCAN_INTERVAL_MONITOR_MS
                            } finally {
                                bitmapCopy.recycle()
                            }
                            delay(nextDelayMs)
                            continue
                        }

                        // تجنب تكرار معالجة سؤال قيد التحليل حالياً
                        val currentPhase = BubbleStateBus.state.value.pipelinePhase
                        val isSameInFlightQuestion = detectedId == activeId && (
                            currentPhase == PipelinePhase.DETECTED ||
                                currentPhase == PipelinePhase.READING_CONFIRMED ||
                                currentPhase == PipelinePhase.SOLVING
                            )
                        if (isSameInFlightQuestion && !shouldCancelActiveQuestion(
                                hasProgrammingQuestion = true,
                                newQuestionId = detectedId,
                                activeQuestionId = activeId
                            )
                        ) {
                            geminiSolver.metrics.recordDuplicateSkip()
                            lastAnalyzedFrameHash = currentHash
                            delay(SCAN_INTERVAL_SHOWN_MS)
                            continue
                        }

                        // تم التأكد من ظهور سؤال برمجة جديد -> إلغاء المهمة السابقة وبدء الدورة من الخطوة 1
                        solutionAutoHideJob?.cancel()
                        wrongAlertAutoHideJob?.cancel()
                        if (cachedDetectionHash != currentHash) {
                            cachedDetection = null
                            cachedDetectionHash = 0L
                        }
                        val generation = ++pipelineGeneration
                        activePipelineJob?.cancel()
                        val activeHint: String? = null

                        // نسخة مستقلة خارج الخيط الرئيسي للقراءة لمنع لاج الواجهة أو إعادة تدوير الـ Bitmap أثناء عمل Coroutine أخرى
                        val readBitmapCopy = withContext(Dispatchers.Default) {
                            bitmapCopy.copy(bitmapCopy.config ?: Bitmap.Config.ARGB_8888, false)
                        }
                        if (readBitmapCopy == null) {
                            Log.w(TAG, "Failed to allocate readBitmapCopy — skipping frame safely")
                            lastAnalyzedFrameHash = 0L
                            delay(SCAN_INTERVAL_IDLE_MS)
                            continue
                        }
                        lastAnalyzedFrameHash = currentHash
                        recycleInFinally = false
                        val pipelineJob = serviceScope.launch {
                            var detectMs = quickDetect.quickDetectDurationMs
                            var solveMs = 0L
                            try {
                                val solved = geminiSolver.runThreeStagePipeline(
                                    quickDetection = quickDetect.copy(questionId = detectedId),
                                    readFn = { quick ->
                                        // إعادة استخدام قراءة السؤال لنفس الإطار أو تجميع الأجزاء الطويلة بدون تكرار
                                        val cached = cachedDetection
                                        if (cached != null && cachedDetectionHash == currentHash && cached.readSucceeded) {
                                            cached.copy(questionId = quick.questionId, detectDurationMs = 0L)
                                        } else {
                                            val fresh = geminiSolver.readQuestionText(
                                                screenshot = readBitmapCopy,
                                                knownQuestionId = ""
                                            )
                                            val assembled = geminiSolver.questionAssembler.assemble(
                                                previous = previousIncompleteDetection,
                                                incoming = fresh
                                            )
                                            if (!assembled.completeness.isComplete) {
                                                previousIncompleteDetection = assembled.detection
                                            } else {
                                                previousIncompleteDetection = null
                                            }
                                            val assembledDetection = assembled.detection
                                            if (assembledDetection.readSucceeded && assembledDetection.hasProgrammingQuestion) {
                                                cachedDetectionHash = currentHash
                                                cachedDetection = assembledDetection
                                            }
                                            assembledDetection
                                        }
                                    },
                                    onQuestionIdResolved = { provisionalId, canonicalId ->
                                        if (generation == pipelineGeneration) {
                                            BubbleStateBus.promoteQuestionId(provisionalId, canonicalId)
                                        }
                                    },
                                    solveFn = { detection ->
                                        // المرحلة 3: التحقق من عدم تكرار نفس بصمة المحتوى ثم الحل نصياً بدون إعادة إرسال الصورة
                                        val contentFp = detection.questions.firstOrNull()?.structured?.contentFingerprint
                                            ?.ifBlank { detection.questionId }
                                            ?: detection.questionId
                                        val stateDecision = geminiSolver.questionSessionManager.evaluateIncomingQuestion(
                                            questionId = detection.questionId,
                                            contentFingerprint = contentFp,
                                            isComplete = true
                                        )
                                        if (stateDecision is QuestionStateDecision.SkipDuplicateOrCompleted && stateDecision.cachedResult != null) {
                                            stateDecision.cachedResult
                                        } else {
                                            val needsImage = detection.questions.any { it.hasDiagramOrTable } ||
                                                detection.primaryCategory == com.example.ai.QuestionCategory.DIAGRAM_IMAGE
                                            val imageDataUrl = if (needsImage && !readBitmapCopy.isRecycled) {
                                                com.example.ai.OpenRouterProvider.bitmapToJpegDataUrl(readBitmapCopy, quality = 76)
                                            } else {
                                                null
                                            }
                                            geminiSolver.solveExtractedQuestions(
                                                detection = detection,
                                                activeQuestionHint = activeHint,
                                                multimodalImageDataUrl = imageDataUrl
                                            )
                                        }
                                    },
                                    onDetected = { qId ->
                                        if (generation == pipelineGeneration && qId != dismissedFingerprint) {
                                            // المرحلة 1: إظهار الفقاعة فوراً عند اكتشاف سؤال برمجة قبل قراءة النص
                                            BubbleStateBus.showQuestionDetected(qId)
                                        }
                                    },
                                    onReadingSucceeded = { qId ->
                                        if (generation == pipelineGeneration && qId != dismissedFingerprint) {
                                            // المرحلة 2: تأكيد حقيقي بعد نجاح استخراج نص السؤال فقط
                                            BubbleStateBus.showQuestionReadingSucceeded(qId)
                                        }
                                    },
                                    onSolving = { qId ->
                                        if (generation == pipelineGeneration && qId != dismissedFingerprint) {
                                            // الخطوة 2: إخفاء الفقاعة تماماً أثناء التحليل والحل بدون أي رسالة وسيطة
                                            BubbleStateBus.showSolving(qId)
                                        }
                                    },
                                    onMissingInfo = { qId, message ->
                                        if (generation == pipelineGeneration) {
                                            Log.i(TAG, "Question incomplete ($qId): $message")
                                            BubbleStateBus.setDiagnosticStatus(message)
                                            BubbleStateBus.showMissingInfoPrompt(qId, message)
                                        }
                                    },
                                    onAnswerReady = { qId, result ->
                                        if (generation != pipelineGeneration) return@runThreeStagePipeline
                                        solveMs = result.analysisDurationMs
                                        val displayStartMs = System.currentTimeMillis()
                                        if (qId in completedQuestionIds) {
                                            BubbleStateBus.markQuestionCompleted(qId)
                                        } else if (qId == dismissedFingerprint && result.userAnswerCheck != UserAnswerCheck.WRONG) {
                                            BubbleStateBus.hideAndMonitorAnswer(qId)
                                        } else {
                                            // الخطوة 3: الظهور الثاني — عرض الحل النهائي الكامل والمنظّم
                                            lockAndShowAnswer(qId, result.answers, result.formattedSolution)
                                        }
                                        val displayMs = (System.currentTimeMillis() - displayStartMs).coerceAtLeast(0L)
                                        val readMs = cachedDetection?.takeIf { cachedDetectionHash == currentHash }?.detectDurationMs ?: 0L
                                        val totalMs = (System.currentTimeMillis() - stageStartMs).coerceAtLeast(0L)
                                        val parallelTag = geminiSolver.orchestrator.status.value.lastParallelReport
                                            ?.takeIf { result.usedFallback }
                                            ?.let { " | ${it.formatCompactTimingsLine()}" }
                                            .orEmpty()
                                        val timingText = "capture=${captureAgeMs}ms detect=${detectMs}ms read=${readMs}ms solve=${solveMs}ms display=${displayMs}ms total=${totalMs}ms model=${result.modelUsed} esc=${result.escalated}$parallelTag | ${geminiSolver.metrics.formatCompactSummary()}"
                                        BubbleStateBus.setStageTimings(timingText)
                                        Log.d(TAG, "Pipeline timings: $timingText")
                                    },
                                    onError = { qId, message ->
                                        if (generation == pipelineGeneration) {
                                            Log.w(TAG, "Pipeline silent error for $qId: $message")
                                            geminiSolver.questionSessionManager.markFailed(qId)
                                            BubbleStateBus.setDiagnosticStatus(message)
                                            if (lockedQuestionFingerprint.isEmpty()) {
                                                BubbleStateBus.hideForNoQuestion()
                                            } else {
                                                BubbleStateBus.hideAndMonitorAnswer(lockedQuestionFingerprint)
                                            }
                                        }
                                    },
                                    isCurrent = { generation == pipelineGeneration && isActive }
                                )

                                if (generation != pipelineGeneration) {
                                    return@launch
                                }

                                val canonical = cachedDetection?.takeIf { cachedDetectionHash == currentHash }?.questionId
                                if (canonical != null && canonical.startsWith("cf_") && isQuestionCompleted(canonical, completedQuestionIds)) {
                                    BubbleStateBus.markQuestionCompleted(canonical)
                                }
                                consecutiveErrors = 0
                                nextPipelineAllowedAtMs = 0L
                                lastAnalyzedFrameHash = currentHash
                            } catch (e: TimeoutCancellationException) {
                                if (generation != pipelineGeneration) return@launch
                                Log.w(TAG, "Three-stage pipeline timed out — retrying silently", e)
                                consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(5)
                                lastAnalyzedFrameHash = 0L
                                pendingFrameHash = 0L
                                BubbleStateBus.setDiagnosticStatus("انتهت مهلة تحليل السؤال — جارٍ إعادة المحاولة")
                                if (lockedQuestionFingerprint.isEmpty()) {
                                    BubbleStateBus.hideForNoQuestion()
                                } else {
                                    BubbleStateBus.hideAndMonitorAnswer(lockedQuestionFingerprint)
                                }
                                nextPipelineAllowedAtMs = System.currentTimeMillis() + computeExponentialBackoffMs(consecutiveErrors)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (generation != pipelineGeneration) return@launch
                                val parallelFail = e as? com.example.ai.ParallelFallbackFailedException
                                val providerError = if (parallelFail != null) {
                                    listOf(parallelFail.hydrogenError, parallelFail.astraError).firstOrNull { err ->
                                        err is com.example.ai.AiProviderError.InsufficientCredits ||
                                            err is com.example.ai.AiProviderError.Unauthorized ||
                                            err is com.example.ai.AiProviderError.Forbidden ||
                                            err is com.example.ai.AiProviderError.BackendNotConfigured
                                    } ?: parallelFail.hydrogenError
                                } else {
                                    com.example.ai.AIErrorClassifier.classifyBlocking(e)
                                }
                                val diagnosticMsg = com.example.ai.AIErrorClassifier.diagnosticMessageArabic(providerError)

                                parallelFail?.executionReport?.let { report ->
                                    BubbleStateBus.setStageTimings(report.formatCompactTimingsLine())
                                } ?: run {
                                    BubbleStateBus.setStageTimings("error=${providerError::class.simpleName}")
                                }

                                val isNonRetryableFallback = providerError is com.example.ai.AiProviderError.InsufficientCredits ||
                                    providerError is com.example.ai.AiProviderError.Unauthorized ||
                                    providerError is com.example.ai.AiProviderError.Forbidden ||
                                    providerError is com.example.ai.AiProviderError.BackendNotConfigured

                                val isTransient = !isNonRetryableFallback && (
                                    geminiSolver.isTransientAiFailure(e) ||
                                        e is java.io.IOException ||
                                        parallelFail != null
                                    )
                                if (isTransient) {
                                    Log.w(TAG, "Three-stage pipeline transient error: ${e.message}", e)
                                    consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(5)
                                    lastAnalyzedFrameHash = 0L
                                    pendingFrameHash = 0L
                                    BubbleStateBus.setDiagnosticStatus(diagnosticMsg)
                                    if (lockedQuestionFingerprint.isEmpty()) {
                                        BubbleStateBus.hideForNoQuestion()
                                    } else {
                                        BubbleStateBus.hideAndMonitorAnswer(lockedQuestionFingerprint)
                                    }
                                    nextPipelineAllowedAtMs = System.currentTimeMillis() + computeExponentialBackoffMs(consecutiveErrors)
                                } else {
                                    Log.e(TAG, "Three-stage pipeline error ($diagnosticMsg): ${e.message}", e)
                                    lastAnalyzedFrameHash = currentHash
                                    BubbleStateBus.setDiagnosticStatus(diagnosticMsg)
                                    if (lockedQuestionFingerprint.isEmpty()) {
                                        BubbleStateBus.hideForNoQuestion()
                                    } else {
                                        BubbleStateBus.hideAndMonitorAnswer(lockedQuestionFingerprint)
                                    }
                                    nextPipelineAllowedAtMs = 0L
                                }
                            } finally {
                                if (generation == pipelineGeneration) {
                                    activePipelineJob = null
                                }
                                if (!readBitmapCopy.isRecycled) {
                                    readBitmapCopy.recycle()
                                }
                                if (!bitmapCopy.isRecycled) {
                                    bitmapCopy.recycle()
                                }
                            }
                        }
                        activePipelineJob = pipelineJob.takeIf { it.isActive }
                        nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                    } catch (e: TimeoutCancellationException) {
                        Log.w(TAG, "Quick detection timed out — backing off", e)
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                        lastAnalyzedFrameHash = 0L
                        pendingFrameHash = 0L
                        BubbleStateBus.setDiagnosticStatus("انتهت مهلة فحص الشاشة — جارٍ إعادة المحاولة")
                        nextDelayMs = computeQuickDetectBackoffMs(consecutiveErrors)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val providerError = com.example.ai.AIErrorClassifier.classifyBlocking(e)
                        val action = geminiSolver.classifyAiFailure(e)
                        Log.e(TAG, "Quick detection failed ($providerError / action=$action): ${e.message}", e)
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                        lastAnalyzedFrameHash = if (action == com.example.ai.AiFailureAction.FAIL_FAST &&
                            (providerError is com.example.ai.AiProviderError.Unauthorized ||
                                providerError is com.example.ai.AiProviderError.Forbidden ||
                                providerError is com.example.ai.AiProviderError.InsufficientCredits)
                        ) {
                            currentHash
                        } else {
                            0L
                        }
                        pendingFrameHash = 0L
                        BubbleStateBus.setDiagnosticStatus(
                            com.example.ai.AIErrorClassifier.diagnosticMessageArabic(providerError)
                        )
                        nextDelayMs = computeQuickDetectBackoffMs(consecutiveErrors)
                    } finally {
                        if (recycleInFinally) {
                            bitmapCopy.recycle()
                        }
                    }
                    delay(nextDelayMs)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaProjection", e)
            stopScreenWatching()
            val errorDetail = e.message?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            val failMsg = "تعذّر بدء قراءة الشاشة$errorDetail"
            BubbleStateBus.updateCaptureState(
                status = CapturePipelineStatus.FAILED_INIT,
                mediaProjectionInitialized = false,
                virtualDisplayCreated = false,
                receivedValidFrame = false,
                monitoringLoopRunning = false,
                statusMessage = failMsg
            )
            BubbleStateBus.setAutoWatchActive(false)
            BubbleStateBus.hideForNoQuestion()
            updateNotification("تعذّر بدء قراءة الشاشة")
        } finally {
            isStartingCapture.set(false)
        }
    }

    private fun updateNotification(statusText: String) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openAppIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE
            )
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, FloatingBubbleService::class.java).apply {
                    action = ACTION_STOP
                },
                PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_robot_bubble)
                .setContentTitle(getString(R.string.bubble_notification_title))
                .setContentText(statusText)
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, getString(R.string.bubble_notification_stop), stopIntent)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun stopScreenWatching() {
        frameInitTimeoutJob?.cancel()
        frameInitTimeoutJob = null
        scanJob?.cancel()
        scanJob = null
        activePipelineJob?.cancel()
        activePipelineJob = null
        solutionAutoHideJob?.cancel()
        isStoppingCapture = true
        try {
            sessionExpiryJob?.cancel()
            sessionExpiryJob = null
            solutionAutoHideJob?.cancel()
            solutionAutoHideJob = null
            wrongAlertAutoHideJob?.cancel()
            wrongAlertAutoHideJob = null
            imageReader?.setOnImageAvailableListener(null, null)
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.close()
            imageReader = null
            captureThread?.let { thread ->
                thread.quitSafely()
                try {
                    thread.join(250L)
                } catch (_: InterruptedException) {
                }
            }
            captureThread = null
            captureHandler = null
            synchronized(frameLock) {
                latestFrame?.recycle()
                latestFrame = null
            }
            hasReceivedFrameThisSession = false
            lastFrameCapturedAtMs = 0L
            lastAnalyzedFrameHash = 0L
            pendingFrameHash = 0L
            pendingFrameStableSinceMs = 0L
            nextPipelineAllowedAtMs = 0L
            completedQuestionIds.clear()
            clearQuestionLock()
            val proj = mediaProjection
            val cb = projectionCallback
            mediaProjection = null
            projectionCallback = null
            if (proj != null) {
                if (cb != null) {
                    try {
                        proj.unregisterCallback(cb)
                    } catch (_: Exception) {
                    }
                }
                try {
                    proj.stop()
                } catch (_: Exception) {
                }
            }
            BubbleStateBus.setAutoWatchActive(false)
            BubbleStateBus.setSessionEndsAtMillis(null)
            BubbleStateBus.hideForNoQuestion()
        } finally {
            isStoppingCapture = false
            isStartingCapture.set(false)
        }
    }

    private fun lockAndShowAnswer(
        questionId: String,
        answers: List<OrderedBubbleAnswer>,
        formattedSolution: FormattedProgrammingSolution? = null
    ) {
        BubbleStateBus.showOrderedAnswers(answers, questionId, formattedSolution)
        val shownState = BubbleStateBus.state.value
        lockedQuestionFingerprint = questionId
        lastQuestionFingerprint = questionId
        lockedAnswerCount = answers.size
        lockedExpectedDisplay = if (formattedSolution != null && formattedSolution.finalCode.isNotBlank()) {
            shownState.copyPayload.ifBlank { formattedSolution.finalCode.trim() }
        } else {
            shownState.shortAnswerText
                .removePrefix("الحل: ")
                .removePrefix("نسخ: ")
                .trim()
        }
        lockedCopyPayload = shownState.copyPayload
        lockedIsManualInput = shownState.isManualInputMode
        lockedWrongAttemptKey = ""
        BubbleStateBus.setDiagnosticStatus("جاهز (${answers.size} سؤال)")
    }

    private fun scheduleSolutionAutoHide(questionId: String, expectedTick: Int) {
        solutionAutoHideJob?.cancel()
        solutionAutoHideJob = serviceScope.launch {
            delay(SOLUTION_AUTO_HIDE_MS)
            val state = BubbleStateBus.state.value
            if (state.updateTick == expectedTick &&
                state.displayMode == BubbleDisplayMode.ANSWER_READY &&
                (questionId.isBlank() || state.activeQuestionId == questionId)
            ) {
                BubbleStateBus.hideAndMonitorAnswer(questionId.ifBlank { state.activeQuestionId })
            }
        }
    }

    private fun scheduleWrongAlertAutoHide(questionId: String, expectedTick: Int) {
        wrongAlertAutoHideJob?.cancel()
        wrongAlertAutoHideJob = serviceScope.launch {
            delay(WRONG_ALERT_AUTO_HIDE_MS)
            val state = BubbleStateBus.state.value
            if (state.updateTick == expectedTick &&
                state.displayMode == BubbleDisplayMode.WRONG_ALERT &&
                (questionId.isBlank() || state.activeQuestionId == questionId)
            ) {
                BubbleStateBus.hideAndMonitorAnswer(questionId.ifBlank { state.activeQuestionId })
            }
        }
    }

    private fun clearQuestionLock() {
        lastQuestionFingerprint = ""
        dismissedFingerprint = ""
        lockedQuestionFingerprint = ""
        lockedAnswerCount = 0
        lockedExpectedDisplay = ""
        lockedCopyPayload = ""
        lockedIsManualInput = false
        lockedWrongAttemptKey = ""
        pendingWrongAttemptKey = ""
        cachedDetectionHash = 0L
        cachedDetection = null
        previousIncompleteDetection = null
        consecutiveNonQuestionFrames = 0
        geminiSolver.questionSessionManager.clearActiveQuestion()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView() {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(180)
        }

        cairoTypeface = try {
            ResourcesCompat.getFont(this, R.font.cairo)
        } catch (_: Exception) {
            Typeface.DEFAULT_BOLD
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            elevation = dp(12).toFloat()
            visibility = View.GONE // مخفي تماماً افتراضياً
        }

        val iconContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }

        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_tofas_robot_avatar)
            contentDescription = getString(R.string.bubble_cd_robot)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
        }
        iconContainer.addView(icon)

        val pillText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(cairoTypeface, Typeface.BOLD)
            ellipsize = null
            includeFontPadding = false
            setTextColor(Color.WHITE)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val pillScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
            addView(pillText)
        }

        val close = TextView(this).apply {
            text = "×"
            contentDescription = getString(R.string.bubble_cd_close)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            setOnClickListener {
                solutionAutoHideJob?.cancel()
                wrongAlertAutoHideJob?.cancel()
                val activeQ = lockedQuestionFingerprint.ifBlank { lastQuestionFingerprint }
                dismissedFingerprint = activeQ
                if (activeQ.isNotEmpty() && activeQ !in completedQuestionIds) {
                    // إخفاء الفقاعة فقط مع استمرار المراقبة الخلفية لإجابة المستخدم
                    BubbleStateBus.hideAndMonitorAnswer(activeQ)
                } else {
                    BubbleStateBus.hideForNoQuestion()
                }
            }
        }

        root.addView(iconContainer)
        root.addView(pillScroll)
        root.addView(close)

        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false

        root.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        params.x = initialX - dx
                        params.y = initialY + dy
                        try {
                            windowManager?.updateViewLayout(root, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        val state = BubbleStateBus.state.value
                        val isActionable = state.displayMode == BubbleDisplayMode.ANSWER_READY ||
                            state.displayMode == BubbleDisplayMode.ANSWER ||
                            state.displayMode == BubbleDisplayMode.WRONG_ALERT
                        if (isActionable && state.copyPayload.isNotBlank()) {
                            // نسخ الإجابة كاملة وإخفاء الفقاعة عند اختيار المستخدم
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("tofas_answer", state.copyPayload))
                            Toast.makeText(this@FloatingBubbleService, "تم نسخ الإجابة كاملة", Toast.LENGTH_SHORT).show()
                            dismissedFingerprint = state.activeQuestionId.ifBlank {
                                lockedQuestionFingerprint.ifBlank { lastQuestionFingerprint }
                            }
                            solutionAutoHideJob?.cancel()
                            wrongAlertAutoHideJob?.cancel()
                            if (dismissedFingerprint.isNotEmpty() && dismissedFingerprint !in completedQuestionIds) {
                                // إخفاء الفقاعة بعد النسخ مع استمرار المراقبة الخلفية لإجابة المستخدم
                                BubbleStateBus.hideAndMonitorAnswer(dismissedFingerprint)
                            } else {
                                BubbleStateBus.hideForNoQuestion()
                            }
                        }
                    }
                    true
                }

                else -> false
            }
        }

        try {
            windowManager?.addView(root, layoutParams)
            bubbleRoot = root
            iconContainerRef = iconContainer
            robotIconRef = icon
            answerPillText = pillText
            closeButton = close
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach floating bubble view to WindowManager", e)
            clearBubbleViewRefs()
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
        }
    }

    private fun clearBubbleViewRefs() {
        bubbleRoot = null
        iconContainerRef = null
        robotIconRef = null
        answerPillText = null
        closeButton = null
    }

    private fun observeBubbleState() {
        serviceScope.launch {
            BubbleStateBus.events.collect { state ->
                // رفض أي حدث قديم متأخر حتى لا يستبدل حالة سؤال أحدث
                if (state.updateTick < lastAppliedTick) {
                    return@collect
                }
                lastAppliedTick = state.updateTick
                applyBubbleStyle(state)
            }
        }
    }

    private fun applyBubbleStyle(state: BubbleState) {
        val root = bubbleRoot ?: return
        val iconBox = iconContainerRef ?: return
        val icon = robotIconRef ?: return
        val pillText = answerPillText ?: return
        val close = closeButton ?: return

        when (state.displayMode) {
            BubbleDisplayMode.HIDDEN,
            BubbleDisplayMode.SOLVING -> {
                // إخفاء كامل للفقاعة أثناء الحل والمراقبة الخلفية واكتمال السؤال
                solutionAutoHideJob?.cancel()
                wrongAlertAutoHideJob?.cancel()
                root.animate().cancel()
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
                root.visibility = View.GONE
            }

            BubbleDisplayMode.CAPTURE_FLASH -> {
                // الخطوة 1: أيقونة الروبوت الدائرية فقط (#0A0E1A + إطار #00F0FF) مع نبضة خفيفة
                root.animate().cancel()
                root.alpha = 1f
                root.visibility = View.VISIBLE
                root.setPadding(dp(2), dp(2), dp(2), dp(2))
                root.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#0A0E1A"))
                    setStroke(dp(2), Color.parseColor("#00F0FF"))
                }
                iconBox.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                icon.layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
                pillText.visibility = View.GONE
                close.visibility = View.GONE

                root.scaleX = 0.92f
                root.scaleY = 0.92f
                root.animate()
                    .scaleX(1.04f)
                    .scaleY(1.04f)
                    .setDuration(140)
                    .withEndAction {
                        root.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(120)
                            .start()
                    }
                    .start()
            }

            BubbleDisplayMode.QUESTION_DETECTED,
            BubbleDisplayMode.QUESTION_READING -> {
                solutionAutoHideJob?.cancel()
                wrongAlertAutoHideJob?.cancel()
                val isDark = state.isDarkTheme
                val bgColor = if (isDark) Color.parseColor("#0A0E1A") else Color.parseColor("#FFFFFF")
                val strokeColor = when (state.displayMode) {
                    BubbleDisplayMode.QUESTION_DETECTED -> Color.parseColor("#00F0FF")
                    else -> Color.parseColor("#22C55E")
                }
                val textColor = if (isDark) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A")
                val closeBg = if (isDark) Color.parseColor("#172947") else Color.parseColor("#E2E8F0")
                val closeText = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")

                root.animate().cancel()
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
                root.visibility = View.VISIBLE
                root.setPadding(dp(10), dp(6), dp(8), dp(6))
                root.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(99).toFloat()
                    setColor(bgColor)
                    setStroke(dp(2), strokeColor)
                }
                iconBox.layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                icon.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)

                pillText.text = state.shortAnswerText.ifBlank { state.stageMessage }
                pillText.setTextColor(textColor)
                pillText.visibility = View.VISIBLE

                close.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(closeBg)
                }
                close.setTextColor(closeText)
                close.visibility = View.VISIBLE
            }

            BubbleDisplayMode.ERROR -> {
                // حصر ظهور الفقاعة في الحالات الثلاث المتفق عليها فقط — الأخطاء الخلفية تُسجل في الحالة الداخلية دون إزعاج المستخدم
                solutionAutoHideJob?.cancel()
                wrongAlertAutoHideJob?.cancel()
                root.animate().cancel()
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
                root.visibility = View.GONE
            }

            BubbleDisplayMode.ANSWER_READY,
            BubbleDisplayMode.ANSWER -> {
                // عرض الحل الكامل بدون اقتطاع أو maxLines مع تخصيص الألوان حسب المظهر الداكن/الفاتح
                val isDark = state.isDarkTheme
                val bgColor = if (isDark) Color.parseColor("#0A0E1A") else Color.parseColor("#FFFFFF")
                val strokeColor = when {
                    state.isManualInputMode -> Color.parseColor("#00C8E6")
                    isDark -> Color.parseColor("#00F0FF")
                    else -> Color.parseColor("#1557B0")
                }
                val textColor = when {
                    state.isManualInputMode && isDark -> Color.parseColor("#00F0FF")
                    isDark -> Color.parseColor("#F8FAFC")
                    else -> Color.parseColor("#0F172A")
                }
                val closeBg = if (isDark) Color.parseColor("#172947") else Color.parseColor("#E2E8F0")
                val closeText = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")

                root.animate().cancel()
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
                root.visibility = View.VISIBLE
                root.setPadding(dp(10), dp(6), dp(8), dp(6))
                root.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(if (state.shortAnswerText.length > 26 || state.shortAnswerText.contains("\n")) 18 else 99).toFloat()
                    setColor(bgColor)
                    setStroke(dp(2), strokeColor)
                }
                iconBox.layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                icon.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)

                pillText.text = state.shortAnswerText
                pillText.setTextColor(textColor)
                pillText.visibility = View.VISIBLE

                close.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(closeBg)
                }
                close.setTextColor(closeText)
                close.visibility = View.VISIBLE
                scheduleSolutionAutoHide(state.activeQuestionId, state.updateTick)
            }
            BubbleDisplayMode.WRONG_ALERT -> {
                // تنبيه مدمج فقط عند اختيار/كتابة إجابة خاطئة
                root.visibility = View.VISIBLE
                root.setPadding(dp(8), dp(5), dp(6), dp(5))
                root.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(99).toFloat()
                    setColor(Color.parseColor("#2A0E14"))
                    setStroke(dp(2), Color.parseColor("#FF5252"))
                }
                iconBox.layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
                icon.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)

                pillText.text = state.shortAnswerText
                pillText.setTextColor(Color.parseColor("#FFCDD2"))
                pillText.visibility = View.VISIBLE

                close.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#4A1822"))
                }
                close.setTextColor(Color.parseColor("#FF8A80"))
                close.visibility = View.VISIBLE

                if (lastUpdateTick != state.updateTick) {
                    root.animate().cancel()
                    root.scaleX = 0.92f
                    root.scaleY = 0.92f
                    root.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(180)
                        .setInterpolator(OvershootInterpolator(2.0f))
                        .start()
                }
                scheduleWrongAlertAutoHide(state.activeQuestionId, state.updateTick)
            }
        }
        lastUpdateTick = state.updateTick
    }

    private fun computeQuickFrameHash(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return 0L
        var hash = 1125899906842597L
        // تجاهل شريط الحالة العلوي (~6%) وشريط التنقل السفلي (~4%) لمنع إعادة الفحص بسبب تغيّر الساعة أو البطارية
        val startY = (bitmap.height * 0.06f).toInt().coerceAtLeast(0)
        val endY = (bitmap.height * 0.96f).toInt().coerceAtMost(bitmap.height)
        val regionH = (endY - startY).coerceAtLeast(16)
        val stepX = (bitmap.width / 8).coerceAtLeast(1)
        val stepY = (regionH / 12).coerceAtLeast(1)
        var y = startY + stepY / 2
        while (y < endY) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16 and 0xFF) shr 3
                val g = (pixel shr 8 and 0xFF) shr 3
                val b = (pixel and 0xFF) shr 3
                hash = hash * 31L + ((r shl 10) or (g shl 5) or b)
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScreenWatching()
        serviceScope.cancel()
        BubbleStateBus.setServiceRunning(false)
        bubbleRoot?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleRoot = null
    }

    companion object {
        private const val TAG = "FloatingBubbleService"
        private const val CHANNEL_ID = "tofas_bubble_watcher_channel"
        private const val NOTIFICATION_ID = 2048
        private const val ACTION_STOP = "com.example.action.STOP_BUBBLE"
        private const val STAGE_MIN_VISIBLE_MS = 650L
        private const val FRAME_INIT_TIMEOUT_MS = 10_000L
        private const val SOLUTION_AUTO_HIDE_MS = 12_000L
        private const val WRONG_ALERT_AUTO_HIDE_MS = 6_000L
        private const val STABILITY_DEBOUNCE_MS = 220L
        private const val STABILITY_CHECK_STEP_MS = 90L
        private const val SCAN_INTERVAL_IDLE_MS = 220L
        private const val SCAN_INTERVAL_SHOWN_MS = 900L
        private const val SCAN_INTERVAL_MONITOR_MS = 1_800L
        private const val SCAN_INTERVAL_UNCHANGED_MS = 180L
        private const val SCAN_INTERVAL_KEYBOARD_MS = 600L
        private const val FRAME_CAPTURE_THROTTLE_MS = 220L
        private const val MAX_CAPTURE_WIDTH = 960
        private const val QUICK_DETECT_MAX_WIDTH = 540
        private const val QUICK_DETECT_MAX_BACKOFF_MS = 8_000L

        internal fun resolveMissingConsentMessage(
            consentState: CaptureConsentState,
            hasActiveSession: Boolean
        ): String {
            return when (consentState) {
                CaptureConsentState.CONSUMED,
                CaptureConsentState.REVOKED -> if (hasActiveSession) {
                    "موافقة قراءة الشاشة مطلوبة من جديد لاستئناف الجلسة"
                } else {
                    "موافقة قراءة الشاشة مطلوبة من جديد"
                }
                CaptureConsentState.MISSING -> if (hasActiveSession) {
                    "يلزم إعادة منح إذن قراءة الشاشة لاستئناف الجلسة"
                } else {
                    "موافقة قراءة الشاشة مطلوبة"
                }
                CaptureConsentState.AVAILABLE -> "جارٍ تهيئة قراءة الشاشة"
            }
        }

        internal fun shouldShowWrongAnswerAlert(
            detectedAttempt: String,
            lastAlertedAttempt: String
        ): Boolean {
            val normalizedAttempt = detectedAttempt.trim()
            if (normalizedAttempt.isEmpty()) return false
            return normalizedAttempt != lastAlertedAttempt.trim()
        }

        /**
         * تأكيد مستقل وموثوق قبل إطلاق تنبيه الخطأ:
         * - يتطلب أن تكون الإجابة مرسلة/مكتملة (isCurrentQuestionAnswered == true).
         * - يتجاهل الإدخال الفارغ أو نفس الإجابة التي نُبّه عليها سابقاً.
         * - يتطلب ثبات الإجابة عبر فحصين متتاليين لمنع التنبيه المبكر أثناء الكتابة.
         */
        internal fun isReliableWrongSubmission(
            isCurrentQuestionAnswered: Boolean,
            detectedUserInput: String,
            lastAlertedAttempt: String,
            pendingAttempt: String
        ): Pair<Boolean, String> {
            if (!isCurrentQuestionAnswered) return false to ""
            val normalized = detectedUserInput.trim()
            if (normalized.isEmpty()) return false to ""
            if (normalized == lastAlertedAttempt.trim()) return false to ""
            return if (normalized == pendingAttempt.trim()) {
                true to ""
            } else {
                false to normalized
            }
        }

        internal fun shouldCancelActiveQuestion(
            hasProgrammingQuestion: Boolean,
            newQuestionId: String,
            activeQuestionId: String
        ): Boolean {
            if (!hasProgrammingQuestion) return false
            if (newQuestionId.isBlank()) return false
            if (activeQuestionId.isBlank()) return false
            return newQuestionId != activeQuestionId
        }

        internal const val NON_QUESTION_CLEAR_THRESHOLD = 2

        private val GENERIC_QUESTION_ID_REGEX = Regex("^(q|question|prob|problem|item|task)?[_-]?\\d+$", RegexOption.IGNORE_CASE)

        /**
         * يمنع تصادم المعرّفات العامة التي قد يعيدها النموذج (مثل "q1" أو "question_1") بين أسئلة مختلفة.
         * إذا كان المعرّف عاماً أو فارغاً نُقيّده ببصمة الإطار الحالي لضمان دورة حياة مستقلة لكل سؤال.
         */
        internal fun resolveQuickQuestionId(rawId: String, frameHash: Long): String {
            val trimmed = rawId.trim()
            if (trimmed.isEmpty() || GENERIC_QUESTION_ID_REGEX.matches(trimmed)) {
                return "q_$frameHash"
            }
            return trimmed
        }

        internal fun isQuestionCompleted(detectedId: String, completedIds: Set<String>): Boolean {
            if (detectedId.isBlank()) return false
            // فقط البصمة الدلالية الكاملة cf_... أو بصمة الإطار الدقيقة q_<digits> تمنع إعادة العرض،
            // أما المعرّفات الموضوعية العامة من المرحلة 1 (مثل q_js_loop) فلا تحجب أسئلة جديدة.
            val isStrictId = detectedId.startsWith("cf_") ||
                (detectedId.startsWith("q_") && detectedId.removePrefix("q_").toLongOrNull() != null)
            return isStrictId && detectedId in completedIds
        }

        internal fun computeExponentialBackoffMs(
            attempt: Int,
            baseMs: Long = 1_000L,
            maxMs: Long = 32_000L
        ): Long {
            val safeAttempt = attempt.coerceAtLeast(1)
            val multiplier = 1L shl (safeAttempt - 1).coerceAtMost(6)
            return (baseMs * multiplier).coerceAtMost(maxMs)
        }

        internal fun computeQuickDetectBackoffMs(attempt: Int): Long {
            return computeExponentialBackoffMs(
                attempt = attempt,
                baseMs = 1_000L,
                maxMs = QUICK_DETECT_MAX_BACKOFF_MS
            )
        }

        internal fun createScaledCopy(source: Bitmap, maxWidth: Int): Bitmap {
            if (source.isRecycled || maxWidth <= 0 || source.width <= maxWidth) {
                return source
            }
            val ratio = maxWidth.toFloat() / source.width.toFloat()
            val targetH = (source.height * ratio).roundToInt().coerceAtLeast(1)
            return try {
                Bitmap.createScaledBitmap(source, maxWidth, targetH, true)
            } catch (_: Exception) {
                source
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java)
            context.stopService(intent)
        }
    }
}
