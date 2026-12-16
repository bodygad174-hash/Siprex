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
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.GeminiTrainingAssistant
import com.example.ai.UserAnswerCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var scanJob: Job? = null

    @Volatile
    private var latestFrame: Bitmap? = null
    @Volatile
    private var lastFrameCapturedAtMs: Long = 0L
    private val frameLock = Any()

    private val geminiSolver = GeminiTrainingAssistant()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lastQuestionFingerprint: String = ""
    private var dismissedFingerprint: String = ""
    private var lockedQuestionFingerprint: String = ""
    private var lockedExpectedDisplay: String = ""
    private var lockedCopyPayload: String = ""
    private var lockedIsManualInput: Boolean = false
    private var lockedWrongAttemptKey: String = ""
    private var lockedAnswerCount: Int = 0
    private var consecutiveErrors: Int = 0
    private var lastAnalyzedFrameHash: Long = 0L
    private var pendingFrameHash: Long = 0L
    private var pendingFrameStableSinceMs: Long = 0L
    private var lastUpdateTick: Int = -1
    private var keyboardPaused: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BubbleStateBus.initFromPrefs(this)
        startForegroundNotification()
        if (!Settings.canDrawOverlays(this)) {
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createBubbleView()
        observeBubbleState()
        BubbleStateBus.setServiceRunning(true)
        startScreenWatchingIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (scanJob?.isActive != true) {
            if (ScreenCaptureHolder.hasPermission) {
                startScreenWatchingIfPermitted()
            } else {
                BubbleStateBus.setAutoWatchActive(false)
                BubbleStateBus.setDiagnosticStatus("يلزم إعادة منح إذن قراءة الشاشة")
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // إبقاء الخدمة الأمامية ومشاركة الشاشة شغالين عند مسح التطبيق من التطبيقات المفتوحة (Recents)
        startForegroundNotification()
        if (scanJob?.isActive != true && ScreenCaptureHolder.hasPermission) {
            startScreenWatchingIfPermitted()
        }
        super.onTaskRemoved(rootIntent)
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (ScreenCaptureHolder.hasPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (ScreenCaptureHolder.hasPermission) {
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
        val code = ScreenCaptureHolder.resultCode ?: return
        val data = ScreenCaptureHolder.resultData ?: return

        try {
            // ضمان تسجيل الخدمة كـ Foreground Service من نوع mediaProjection قبل استدعاء getMediaProjection
            startForegroundNotification()

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(code, data) ?: run {
                BubbleStateBus.setDiagnosticStatus("فشل إنشاء جلسة تصوير الشاشة")
                BubbleStateBus.hideForNoQuestion()
                return
            }

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopScreenWatching()
                    ScreenCaptureHolder.clear()
                    BubbleStateBus.setDiagnosticStatus("توقفت مشاركة الشاشة")
                }
            }, Handler(Looper.getMainLooper()))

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
                if (latestFrame != null && now - lastFrameCapturedAtMs < FRAME_CAPTURE_THROTTLE_MS) {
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
                    val rowPadding = rowStride - pixelStride * image.width
                    val rawBitmap = Bitmap.createBitmap(
                        image.width + rowPadding / pixelStride,
                        image.height,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBitmap.copyPixelsFromBuffer(buffer)
                    val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height)
                    if (cropped != rawBitmap) {
                        rawBitmap.recycle()
                    }
                    synchronized(frameLock) {
                        latestFrame?.recycle()
                        latestFrame = cropped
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
            )

            mediaProjection = projection
            imageReader = reader
            virtualDisplay = display

            val sessionHours = BubbleStateBus.state.value.sessionDurationHours
            val sessionEndsAtMillis = SessionPreferences.loadActiveSessionEndsAtMillis(this)
                ?: (System.currentTimeMillis() + sessionHours * 3_600_000L)
            BubbleStateBus.setAutoWatchActive(true)
            BubbleStateBus.setSessionEndsAtMillis(sessionEndsAtMillis)
            BubbleStateBus.hideForNoQuestion()
            BubbleStateBus.setDiagnosticStatus("يراقب الشاشة (${sessionHours} ساعة)")
            updateNotification("يراقب الشاشة (${sessionHours} ساعة)")

            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager

            scanJob = serviceScope.launch {
                while (isActive) {
                    val endsAt = BubbleStateBus.state.value.sessionEndsAtMillis ?: sessionEndsAtMillis
                    if (System.currentTimeMillis() >= endsAt) {
                        val expiredMsg = "انتهت مدة الجلسة (${sessionHours} ساعة)"
                        BubbleStateBus.setDiagnosticStatus(expiredMsg)
                        updateNotification(expiredMsg)
                        stopSelf()
                        break
                    }

                    // إيقاف التحليل أثناء قفل الشاشة
                    if (!powerManager.isInteractive) {
                        delay(SCAN_INTERVAL_IDLE_MS)
                        continue
                    }

                    val bitmapCopy = synchronized(frameLock) {
                        latestFrame?.let { frame ->
                            if (!frame.isRecycled) frame.copy(Bitmap.Config.ARGB_8888, false) else null
                        }
                    }

                    if (bitmapCopy == null) {
                        delay(SCAN_INTERVAL_IDLE_MS)
                        continue
                    }

                    val currentHash = computeQuickFrameHash(bitmapCopy)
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
                    try {
                        val isLockedOnQuestion = lockedQuestionFingerprint.isNotEmpty()

                        // إبقاء الفقاعة مخفية تماماً أثناء الفحص العادي لمنع القفز والظهور/الاختفاء المتكرر على الشاشة
                        BubbleStateBus.setSyncing()
                        BubbleStateBus.setDiagnosticStatus(
                            if (isLockedOnQuestion) "جارٍ التحقق الصامت..." else "جارٍ الفحص..."
                        )

                        val activeHint = if (isLockedOnQuestion) lockedExpectedDisplay else null
                        val result = geminiSolver.analyzeScreen(bitmapCopy, activeQuestionHint = activeHint)
                        consecutiveErrors = 0
                        lastAnalyzedFrameHash = currentHash

                        // حارس لوحة المفاتيح: إخفاء الفقاعة فوراً وإيقاف الإزعاج أثناء الكتابة
                        if (result.isKeyboardOpen) {
                            keyboardPaused = true
                            BubbleStateBus.hideForNoQuestion()
                            BubbleStateBus.setDiagnosticStatus("متوقف مؤقتاً أثناء الكتابة")
                            delay(SCAN_INTERVAL_KEYBOARD_MS)
                            continue
                        }
                        keyboardPaused = false

                        // بصمة ثابتة مستندة للإجابات المرتبة نفسها لمنع إعادة الوميض العشوائي على الأسئلة المتجاورة
                        val fp = if (result.answers.isNotEmpty()) {
                            result.answers.joinToString("|") { "q${it.number}:${it.shortText.trim().lowercase()}" }
                        } else {
                            result.questionFingerprint.trim().lowercase()
                        }

                        if (isLockedOnQuestion) {
                            when {
                                result.userAnswerCheck == UserAnswerCheck.UNKNOWN -> {
                                    // نتيجة غير مؤكدة — لا نخفي السؤال ولا نعتبره صحيحاً بالخطأ
                                    nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                                }
                                !result.hasProgrammingQuestion && result.answers.isEmpty() && result.userAnswerCheck == UserAnswerCheck.NONE -> {
                                    clearQuestionLock()
                                    BubbleStateBus.hideForNoQuestion()
                                    BubbleStateBus.setDiagnosticStatus("يراقب الشاشة في الخلفية")
                                }
                                result.userAnswerCheck == UserAnswerCheck.CORRECT -> {
                                    lockedWrongAttemptKey = ""
                                    dismissedFingerprint = lockedQuestionFingerprint
                                    BubbleStateBus.hideForNoQuestion()
                                    BubbleStateBus.setDiagnosticStatus("إجابة صحيحة — مخفي")
                                }
                                result.userAnswerCheck == UserAnswerCheck.WRONG -> {
                                    val attemptKey = result.detectedUserInput.ifBlank { "wrong_attempt" }
                                    if (attemptKey != lockedWrongAttemptKey) {
                                        lockedWrongAttemptKey = attemptKey
                                        BubbleStateBus.showWrongAnswerAlert(
                                            expectedDisplay = lockedExpectedDisplay,
                                            copyPayload = lockedCopyPayload,
                                            isManualInput = lockedIsManualInput
                                        )
                                        BubbleStateBus.setDiagnosticStatus("تنبيه: تحقق من الإجابة")
                                    }
                                    nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                                }
                                result.answers.size > lockedAnswerCount -> {
                                    // اكتمل رصد سؤالين متجاورين بعد قراءة جزئية — التحديث بهدوء بدون وميض مزعج
                                    lockAndShowAnswer(fp, result.answers)
                                    nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                                }
                                fp.isNotBlank() && fp != lockedQuestionFingerprint && result.answers.isNotEmpty() && fp != dismissedFingerprint -> {
                                    // سؤال جديد (سواء سؤال واحد أو سؤالان) — عرض الإجابة الجديدة فوراً
                                    lockAndShowAnswer(fp, result.answers)
                                    nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                                }
                                else -> {
                                    // نفس السؤال أو الأسئلة المتجاورة — ثبات تام بدون إعادة وميض
                                    nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                                }
                            }
                        } else if (result.hasProgrammingQuestion && result.answers.isNotEmpty()) {
                            if (fp != dismissedFingerprint) {
                                lockAndShowAnswer(fp, result.answers)
                                nextDelayMs = SCAN_INTERVAL_SHOWN_MS
                            } else {
                                BubbleStateBus.hideForNoQuestion()
                            }
                        } else {
                            clearQuestionLock()
                            BubbleStateBus.hideForNoQuestion()
                            BubbleStateBus.setDiagnosticStatus("يراقب الشاشة في الخلفية")
                        }
                    } catch (e: TimeoutCancellationException) {
                        Log.w(TAG, "Screen analysis timed out — exponentially backing off", e)
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                        lastAnalyzedFrameHash = 0L
                        pendingFrameHash = 0L
                        BubbleStateBus.hideForNoQuestion()
                        BubbleStateBus.setDiagnosticStatus("يراقب الشاشة في الخلفية")
                        nextDelayMs = computeExponentialBackoffMs(consecutiveErrors)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Screen analysis transient error — exponentially backing off", e)
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                        lastAnalyzedFrameHash = 0L
                        pendingFrameHash = 0L
                        BubbleStateBus.hideForNoQuestion()
                        BubbleStateBus.setDiagnosticStatus("يراقب الشاشة في الخلفية")
                        nextDelayMs = computeExponentialBackoffMs(consecutiveErrors)
                    } finally {
                        bitmapCopy.recycle()
                    }
                    delay(nextDelayMs)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaProjection", e)
            BubbleStateBus.setAutoWatchActive(false)
            BubbleStateBus.hideForNoQuestion()
            BubbleStateBus.setDiagnosticStatus("تعذّر تشغيل قراءة الشاشة")
            updateNotification("تعذّر تشغيل قراءة الشاشة")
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
        scanJob?.cancel()
        scanJob = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        synchronized(frameLock) {
            latestFrame?.recycle()
            latestFrame = null
        }
        lastFrameCapturedAtMs = 0L
        lastAnalyzedFrameHash = 0L
        pendingFrameHash = 0L
        pendingFrameStableSinceMs = 0L
        keyboardPaused = false
        clearQuestionLock()
        mediaProjection?.stop()
        mediaProjection = null
        BubbleStateBus.setAutoWatchActive(false)
        BubbleStateBus.setSessionEndsAtMillis(null)
        BubbleStateBus.hideForNoQuestion()
    }

    private fun lockAndShowAnswer(fingerprint: String, answers: List<OrderedBubbleAnswer>) {
        BubbleStateBus.showOrderedAnswers(answers)
        val shownState = BubbleStateBus.state.value
        lockedQuestionFingerprint = fingerprint
        lastQuestionFingerprint = fingerprint
        lockedAnswerCount = answers.size
        lockedExpectedDisplay = shownState.shortAnswerText.removePrefix("نسخ: ").trim()
        lockedCopyPayload = shownState.copyPayload
        lockedIsManualInput = shownState.isManualInputMode
        lockedWrongAttemptKey = ""
        BubbleStateBus.setDiagnosticStatus("جاهز (${answers.size} سؤال)")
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
            maxLines = 6
            ellipsize = null
            maxWidth = dp(260)
            includeFontPadding = false
            setTextColor(Color.WHITE)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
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
                dismissedFingerprint = lastQuestionFingerprint
                BubbleStateBus.hideForNoQuestion()
            }
        }

        root.addView(iconContainer)
        root.addView(pillText)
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
                        val isActionable = state.displayMode == BubbleDisplayMode.ANSWER ||
                            state.displayMode == BubbleDisplayMode.WRONG_ALERT
                        if (isActionable && state.copyPayload.isNotBlank()) {
                            // نسخ مباشر وإخفاء فوري للفقاعة لترك الكيبورد وحقل الإدخال مكشوفين تماماً
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("tofas_answer", state.copyPayload))
                            Toast.makeText(this@FloatingBubbleService, "تم النسخ", Toast.LENGTH_SHORT).show()
                            dismissedFingerprint = lockedQuestionFingerprint.ifBlank { lastQuestionFingerprint }
                            BubbleStateBus.hideForNoQuestion()
                        }
                    }
                    true
                }

                else -> false
            }
        }

        bubbleRoot = root
        iconContainerRef = iconContainer
        robotIconRef = icon
        answerPillText = pillText
        closeButton = close

        try {
            windowManager?.addView(root, layoutParams)
        } catch (_: Exception) {
            BubbleStateBus.setServiceRunning(false)
            stopSelf()
        }
    }

    private fun observeBubbleState() {
        serviceScope.launch {
            BubbleStateBus.state.collectLatest { state ->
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
            BubbleDisplayMode.HIDDEN -> {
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

            BubbleDisplayMode.ANSWER -> {
                // إظهار هادئ وثابت لشارة النتيجة المختصرة مع تخصيص الألوان حسب المظهر الداكن/الفاتح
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
                root.setPadding(dp(8), dp(5), dp(6), dp(5))
                root.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(if (state.shortAnswerText.length > 26) 18 else 99).toFloat()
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
        private const val CAPTURE_FLASH_MS = 300L
        private const val STABILITY_DEBOUNCE_MS = 500L
        private const val STABILITY_CHECK_STEP_MS = 200L
        private const val SCAN_INTERVAL_IDLE_MS = 600L
        private const val SCAN_INTERVAL_SHOWN_MS = 1_500L
        private const val SCAN_INTERVAL_UNCHANGED_MS = 450L
        private const val SCAN_INTERVAL_KEYBOARD_MS = 800L
        private const val FRAME_CAPTURE_THROTTLE_MS = 500L
        private const val MAX_CAPTURE_WIDTH = 1080

        internal fun computeExponentialBackoffMs(
            attempt: Int,
            baseMs: Long = 1_000L,
            maxMs: Long = 32_000L
        ): Long {
            val safeAttempt = attempt.coerceAtLeast(1)
            val multiplier = 1L shl (safeAttempt - 1).coerceAtMost(6)
            return (baseMs * multiplier).coerceAtMost(maxMs)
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
