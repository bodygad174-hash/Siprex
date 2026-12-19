package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.AiOperationMode
import com.example.ai.OwnerDashboardSnapshot
import com.example.ai.SecretProvidersRegistry
import com.example.ai.SiprexBackendClient
import com.example.ai.configureAppCheck
import com.example.offline.DeviceCapabilityInspector
import com.example.offline.LlamaNativeBridge
import com.example.offline.OfflineModelDownloadManager
import com.example.service.BubbleStateBus
import com.example.service.CaptureConsentState
import com.example.service.CapturePipelineStatus
import com.example.service.FloatingBubbleService
import com.example.service.ScreenCaptureHolder
import com.example.offline.LocalOfflineProgrammingProvider
import com.example.service.SessionPreferences
import com.example.ui.screens.AiStatusAndSettingsScreen
import com.example.ui.screens.LocalChatMessage
import com.example.ui.screens.OfflineAiManagerScreen
import com.example.ui.screens.OwnerDashboardScreen
import com.example.ui.theme.DarkAmber
import com.example.ui.theme.DarkAmberContainer
import com.example.ui.theme.DarkSuccess
import com.example.ui.theme.DarkSuccessContainer
import com.example.ui.theme.LightAmber
import com.example.ui.theme.LightAmberContainer
import com.example.ui.theme.LightSuccess
import com.example.ui.theme.LightSuccessContainer
import com.example.ui.theme.TrainingBubbleTheme
import kotlinx.coroutines.launch

enum class SiprexNavTab(val testTag: String) {
    MONITOR("tab_monitor"),
    AI_STATUS("tab_ai_status"),
    OFFLINE_AI("tab_offline_ai"),
    OWNER("tab_owner")
}

private const val PREFS_NAME = "tofas_assistant_prefs"
private const val KEY_DARK_THEME = "dark_theme"
private const val KEY_SESSION_HOURS = "session_hours"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)
        BubbleStateBus.initFromPrefs(this)
        enableEdgeToEdge()
        setContent {
            TofasAssistantApp()
        }
    }
}

@Composable
private fun TofasAssistantApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var currentTab by remember { mutableStateOf(SiprexNavTab.MONITOR) }
    var isDarkTheme by remember { mutableStateOf(prefs.getBoolean(KEY_DARK_THEME, true)) }
    var selectedSessionHours by remember {
        mutableStateOf(if (prefs.getInt(KEY_SESSION_HOURS, 24) == 48) 48 else 24)
    }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val bubbleState by BubbleStateBus.state.collectAsStateWithLifecycle()

    val backendClient = remember(context) { SiprexBackendClient(context = context.applicationContext) }
    val offlineDownloadManager = remember(context) { OfflineModelDownloadManager(context.applicationContext) }
    val localOfflineProvider = remember(context) {
        LocalOfflineProgrammingProvider(context.applicationContext, offlineDownloadManager)
    }
    val offlineStates by offlineDownloadManager.states.collectAsStateWithLifecycle()
    val loadedLocalModel by localOfflineProvider.loadedModel.collectAsStateWithLifecycle()
    val isLocalGenerating by localOfflineProvider.isGenerating.collectAsStateWithLifecycle()
    val localEngineError by localOfflineProvider.lastError.collectAsStateWithLifecycle()
    var isLocalLoading by remember { mutableStateOf(false) }
    var localChatMessages by remember { mutableStateOf<List<LocalChatMessage>>(emptyList()) }
    var localChatJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    DisposableEffect(localOfflineProvider) {
        localOfflineProvider.registerMemoryCallbacks()
        onDispose {
            localChatJob?.cancel()
            localOfflineProvider.release()
        }
    }

    var deviceCaps by remember { mutableStateOf(DeviceCapabilityInspector.inspect(context.applicationContext)) }
    var backendUrl by remember {
        mutableStateOf(
            SessionPreferences.loadBackendBaseUrl(context.applicationContext)
                .ifBlank { BuildConfig.OPENROUTER_PROXY_URL.trim() }
        )
    }
    var aiOperationMode by remember {
        mutableStateOf(AiOperationMode.fromKey(SessionPreferences.loadAiOperationModeKey(context.applicationContext)))
    }
    var isRefreshingStatus by remember { mutableStateOf(false) }
    var ownerSnapshot by remember { mutableStateOf<OwnerDashboardSnapshot?>(null) }
    var isLoadingOwner by remember { mutableStateOf(false) }
    var ownerStatusMessage by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = currentTab != SiprexNavTab.MONITOR) {
        currentTab = SiprexNavTab.MONITOR
    }

    fun refreshCloudAndOfflineStatus(forceCatalog: Boolean = false) {
        coroutineScope.launch {
            isRefreshingStatus = true
            try {
                deviceCaps = DeviceCapabilityInspector.inspect(context.applicationContext)
                val readyOffline = offlineDownloadManager.getReadyModelFile()
                val bundledPresent = offlineDownloadManager.isBundledAssetPresent()
                val nativeAvailable = LlamaNativeBridge.isNativeLibraryAvailable()
                val statusResp = if (backendClient.isConfigured()) backendClient.fetchStatus() else null
                val catalog = if (backendClient.isConfigured()) {
                    backendClient.fetchVerifiedFreeModels(forceRefresh = forceCatalog)
                } else {
                    emptyList()
                }
                val currentOrch = BubbleStateBus.state.value.aiOrchestratorStatus
                BubbleStateBus.updateAiOrchestratorStatus(
                    currentOrch.copy(
                        operationMode = aiOperationMode,
                        quotaSnapshot = statusResp?.quota ?: currentOrch.quotaSnapshot,
                        cloudAvailable = statusResp?.ok == true,
                        offlineAvailable = loadedLocalModel != null || ((readyOffline != null || bundledPresent) && nativeAvailable),
                        offlineStatusSummary = when {
                            loadedLocalModel != null ->
                                "محمّل: ${loadedLocalModel?.displayName}"
                            readyOffline != null && nativeAvailable ->
                                "مهيّأ على الجهاز: ${readyOffline.first.displayName}"
                            bundledPresent && nativeAvailable ->
                                "مدمج وجاهز للتشغيل: ${com.example.offline.OfflineModelCatalog.bundledModel.displayName}"
                            readyOffline != null || bundledPresent ->
                                "${com.example.offline.OfflineModelCatalog.bundledModel.displayName} (يتطلب arm64-v8a / libsiprex_llama.so)"
                            else -> "النموذج المدمج غير متاح في هذه الحزمة"
                        },
                        providerStatuses = statusResp?.providers ?: currentOrch.providerStatuses,
                        verifiedFreeCatalog = if (catalog.isNotEmpty()) catalog else currentOrch.verifiedFreeCatalog,
                        lastConnectionError = statusResp?.errorMessage
                    )
                )
            } finally {
                isRefreshingStatus = false
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshCloudAndOfflineStatus(forceCatalog = false)
    }

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(checkNotificationPermission(context))
    }
    var hasScreenCaptureConsent by remember {
        mutableStateOf(ScreenCaptureHolder.hasUsableConsent)
    }
    var consentState by remember {
        mutableStateOf(ScreenCaptureHolder.consentState)
    }

    LaunchedEffect(isDarkTheme) {
        BubbleStateBus.setDarkTheme(isDarkTheme)
    }

    LaunchedEffect(selectedSessionHours) {
        BubbleStateBus.setSessionDurationHours(selectedSessionHours)
    }

    LaunchedEffect(bubbleState.isServiceRunning, bubbleState.sessionEndsAtMillis) {
        while (bubbleState.isServiceRunning && bubbleState.sessionEndsAtMillis != null) {
            nowMillis = System.currentTimeMillis()
            kotlinx.coroutines.delay(30_000L)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                hasNotificationPermission = checkNotificationPermission(context)
                hasScreenCaptureConsent = ScreenCaptureHolder.hasUsableConsent
                consentState = ScreenCaptureHolder.consentState
                ScreenCaptureHolder.isConsentRequestInFlight = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val overlayLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted || checkNotificationPermission(context)
    }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        ScreenCaptureHolder.isConsentRequestInFlight = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureHolder.setProjectionResult(result.resultCode, result.data)
            hasScreenCaptureConsent = ScreenCaptureHolder.hasUsableConsent
            consentState = ScreenCaptureHolder.consentState
            if (Settings.canDrawOverlays(context)) {
                FloatingBubbleService.start(context)
                BubbleStateBus.setPreviewVisibleInApp(false)
            }
        } else {
            hasScreenCaptureConsent = ScreenCaptureHolder.hasUsableConsent
            consentState = ScreenCaptureHolder.consentState
        }
    }

    fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        overlayLauncher.launch(intent)
    }

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun requestScreenCapturePermission() {
        if (!ScreenCaptureHolder.tryBeginConsentRequest()) {
            return
        }
        val manager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    fun toggleSmartWatcher() {
        if (bubbleState.isServiceRunning) {
            FloatingBubbleService.stop(context)
            return
        }
        if (!hasOverlayPermission) {
            requestOverlayPermission()
            return
        }
        if (!hasNotificationPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotificationPermission()
            return
        }
        if (!hasScreenCaptureConsent && !ScreenCaptureHolder.hasUsableConsent) {
            requestScreenCapturePermission()
            return
        }
        FloatingBubbleService.start(context)
        BubbleStateBus.setPreviewVisibleInApp(false)
    }

    val isCaptureActivelyWorking =
        bubbleState.isServiceRunning && bubbleState.captureStatus == CapturePipelineStatus.ACTIVE_RECEIVING_FRAMES
    val isCaptureInitializing =
        bubbleState.captureStatus == CapturePipelineStatus.INITIALIZING ||
            bubbleState.captureStatus == CapturePipelineStatus.PROJECTION_ACTIVE
    val allPermissionsGranted =
        hasOverlayPermission && hasNotificationPermission && (hasScreenCaptureConsent || isCaptureActivelyWorking)

    TrainingBubbleTheme(darkTheme = isDarkTheme) {
        val bgGradient = if (isDarkTheme) {
            Brush.verticalGradient(
                colors = listOf(Color(0xFF0A1D3D), Color(0xFF060E1C), Color(0xFF050B16))
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(Color(0xFFDDEAFF), Color(0xFFF3F7FD), Color(0xFFF8FAFF))
            )
        }

        val successColor = if (isDarkTheme) DarkSuccess else LightSuccess
        val successBg = if (isDarkTheme) DarkSuccessContainer else LightSuccessContainer
        val amberColor = if (isDarkTheme) DarkAmber else LightAmber
        val amberBg = if (isDarkTheme) DarkAmberContainer else LightAmberContainer

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(bgGradient)
        ) {
            val useNavRail = maxWidth >= 600.dp

            val tabItems = listOf(
                Triple(SiprexNavTab.MONITOR, stringResource(R.string.nav_monitor), Icons.Rounded.SmartToy),
                Triple(SiprexNavTab.AI_STATUS, stringResource(R.string.nav_ai_status), Icons.Rounded.CloudQueue),
                Triple(SiprexNavTab.OFFLINE_AI, stringResource(R.string.nav_offline_ai), Icons.Rounded.DownloadForOffline),
                Triple(SiprexNavTab.OWNER, stringResource(R.string.nav_owner), Icons.Rounded.AdminPanelSettings)
            )

            Row(modifier = Modifier.fillMaxSize()) {
                if (useNavRail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)) {
                        tabItems.forEach { (tab, label, icon) ->
                            NavigationRailItem(
                                selected = currentTab == tab,
                                onClick = { currentTab = tab },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Scaffold(
                    containerColor = Color.Transparent,
                    bottomBar = {
                        if (!useNavRail) {
                            NavigationBar(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)) {
                                tabItems.forEach { (tab, label, icon) ->
                                    NavigationBarItem(
                                        selected = currentTab == tab,
                                        onClick = { currentTab = tab },
                                        icon = { Icon(icon, contentDescription = label) },
                                        label = { Text(label) },
                                        modifier = Modifier.testTag(tab.testTag)
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 560.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                        // شريط علوي أنيق بألوان منصة توفاس وسيبريكس
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(99.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Text(
                                    text = "TOFAS × SPRIX",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }

                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                IconButton(
                                    onClick = {
                                        isDarkTheme = !isDarkTheme
                                        prefs.edit().putBoolean(KEY_DARK_THEME, isDarkTheme).apply()
                                    },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("theme_toggle_button")
                                ) {
                                    Icon(
                                        imageVector = if (isDarkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                        contentDescription = if (isDarkTheme) "الوضع النهاري" else "الوضع الليلي",
                                        tint = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }

                        when (currentTab) {
                            SiprexNavTab.AI_STATUS -> {
                                AiStatusAndSettingsScreen(
                                    orchestratorStatus = bubbleState.aiOrchestratorStatus.copy(
                                        operationMode = aiOperationMode
                                    ),
                                    backendUrl = backendUrl,
                                    isRefreshing = isRefreshingStatus,
                                    onSaveBackendUrl = { raw ->
                                        val cleaned = raw.trim()
                                        backendUrl = cleaned
                                        SessionPreferences.saveBackendBaseUrl(context.applicationContext, cleaned)
                                        refreshCloudAndOfflineStatus(forceCatalog = true)
                                    },
                                    onRefreshStatus = { refreshCloudAndOfflineStatus(forceCatalog = true) },
                                    onOperationModeSelected = { nextMode ->
                                        aiOperationMode = nextMode
                                        SessionPreferences.saveAiOperationModeKey(context.applicationContext, nextMode.key)
                                        BubbleStateBus.updateAiOrchestratorStatus(
                                            bubbleState.aiOrchestratorStatus.copy(operationMode = nextMode)
                                        )
                                    }
                                )
                            }

                            SiprexNavTab.OFFLINE_AI -> {
                                OfflineAiManagerScreen(
                                    deviceCaps = deviceCaps,
                                    modelStates = offlineStates,
                                    nativeEngineAvailable = LlamaNativeBridge.isNativeLibraryAvailable(),
                                    loadedModel = loadedLocalModel,
                                    isLoadingModel = isLocalLoading,
                                    isGenerating = isLocalGenerating,
                                    engineError = localEngineError,
                                    chatMessages = localChatMessages,
                                    onRefreshDeviceCaps = {
                                        deviceCaps = DeviceCapabilityInspector.inspect(context.applicationContext)
                                    },
                                    onStartOrResumeDownload = { modelId, consented, allowMetered ->
                                        offlineDownloadManager.startOrResumeDownload(
                                            modelId = modelId,
                                            userConsented = consented,
                                            allowMeteredCellular = allowMetered
                                        )
                                    },
                                    onPauseDownload = { modelId ->
                                        offlineDownloadManager.pauseDownload(modelId)
                                    },
                                    onCancelDownload = { modelId ->
                                        offlineDownloadManager.cancelDownload(modelId)
                                    },
                                    onDeleteModel = { modelId ->
                                        if (loadedLocalModel?.modelId == modelId) {
                                            localOfflineProvider.unloadModel()
                                        }
                                        offlineDownloadManager.deleteModel(modelId)
                                    },
                                    onLoadModel = { modelId, ctxLen ->
                                        coroutineScope.launch {
                                            isLocalLoading = true
                                            try {
                                                localOfflineProvider.loadModel(modelId = modelId, contextLength = ctxLen)
                                                refreshCloudAndOfflineStatus(forceCatalog = false)
                                            } finally {
                                                isLocalLoading = false
                                            }
                                        }
                                    },
                                    onUnloadModel = {
                                        localChatJob?.cancel()
                                        localOfflineProvider.unloadModel()
                                        refreshCloudAndOfflineStatus(forceCatalog = false)
                                    },
                                    onSendChatPrompt = { prompt, maxTokens ->
                                        val userMsg = LocalChatMessage("u_${System.currentTimeMillis()}", true, prompt)
                                        val botId = "a_${System.currentTimeMillis() + 1}"
                                        localChatMessages = localChatMessages + userMsg + LocalChatMessage(botId, false, "")
                                        localChatJob?.cancel()
                                        localChatJob = coroutineScope.launch {
                                            val acc = StringBuilder()
                                            try {
                                                localOfflineProvider.streamChat(
                                                    userPrompt = prompt,
                                                    maxTokens = maxTokens
                                                ).collect { piece ->
                                                    acc.append(piece)
                                                    val currentText = acc.toString()
                                                    localChatMessages = localChatMessages.map {
                                                        if (it.id == botId) it.copy(text = currentText) else it
                                                    }
                                                }
                                                if (acc.isEmpty()) {
                                                    localChatMessages = localChatMessages.map {
                                                        if (it.id == botId) it.copy(text = localOfflineProvider.lastError.value ?: "تم إيقاف التوليد.") else it
                                                    }
                                                }
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                if (acc.isEmpty()) {
                                                    localChatMessages = localChatMessages.map {
                                                        if (it.id == botId) it.copy(text = "تم إيقاف التوليد.") else it
                                                    }
                                                }
                                            } catch (e: Exception) {
                                                localChatMessages = localChatMessages.map {
                                                    if (it.id == botId) it.copy(text = "خطأ: ${e.message ?: "تعذّر التوليد المحلي"}") else it
                                                }
                                            }
                                        }
                                    },
                                    onStopGeneration = {
                                        localOfflineProvider.stopGeneration()
                                        localChatJob?.cancel()
                                    },
                                    onClearChat = {
                                        localChatJob?.cancel()
                                        localChatMessages = emptyList()
                                    },
                                    onSelectLocalMode = {
                                        aiOperationMode = AiOperationMode.OFFLINE_ONLY
                                        SessionPreferences.saveAiOperationModeKey(context.applicationContext, AiOperationMode.OFFLINE_ONLY.key)
                                        BubbleStateBus.updateAiOrchestratorStatus(
                                            bubbleState.aiOrchestratorStatus.copy(operationMode = AiOperationMode.OFFLINE_ONLY)
                                        )
                                    }
                                )
                            }

                            SiprexNavTab.OWNER -> {
                                OwnerDashboardScreen(
                                    snapshot = ownerSnapshot,
                                    isLoading = isLoadingOwner,
                                    statusMessage = ownerStatusMessage,
                                    onLoadDashboard = { token, forceRefresh ->
                                        coroutineScope.launch {
                                            isLoadingOwner = true
                                            ownerStatusMessage = null
                                            try {
                                                ownerSnapshot = backendClient.fetchOwnerDashboard(token, forceRefresh)
                                                if (ownerSnapshot?.ok == true) {
                                                    ownerStatusMessage = "تم تحديث لوحة المالك بنجاح"
                                                }
                                            } finally {
                                                isLoadingOwner = false
                                            }
                                        }
                                    },
                                    onToggleProvider = { token, providerId, enabled ->
                                        coroutineScope.launch {
                                            isLoadingOwner = true
                                            try {
                                                val (ok, msg) = backendClient.toggleOwnerProvider(token, providerId, enabled)
                                                ownerStatusMessage = msg
                                                if (ok) {
                                                    ownerSnapshot = backendClient.fetchOwnerDashboard(token, forceRefresh = false)
                                                }
                                            } finally {
                                                isLoadingOwner = false
                                            }
                                        }
                                    }
                                )
                            }

                            SiprexNavTab.MONITOR -> {

                        // شعار وهوية مساعد توفاس
                        val statusChipColor by animateColorAsState(
                            targetValue = when {
                                bubbleState.isServiceRunning -> successBg
                                !allPermissionsGranted -> amberBg
                                else -> MaterialTheme.colorScheme.primaryContainer
                            },
                            animationSpec = tween(250),
                            label = "statusChipBg"
                        )
                        val statusTextColor by animateColorAsState(
                            targetValue = when {
                                bubbleState.isServiceRunning -> successColor
                                !allPermissionsGranted -> amberColor
                                else -> MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            animationSpec = tween(250),
                            label = "statusChipText"
                        )

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(92.dp)
                                    .clip(RoundedCornerShape(28.dp))
                                    .background(
                                        Brush.linearGradient(
                                            colors = listOf(
                                                MaterialTheme.colorScheme.primary,
                                                MaterialTheme.colorScheme.secondary
                                            )
                                        )
                                    )
                                    .padding(3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(25.dp))
                                        .background(Color(0xFF0A0E1A)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.app_launcher_art),
                                        contentDescription = "شعار روبوت مساعد توفاس",
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .clip(RoundedCornerShape(25.dp))
                                    )
                                }
                            }

                            Text(
                                text = "مساعد توفاس",
                                fontSize = 30.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                                textAlign = TextAlign.Center
                            )

                            Surface(
                                shape = RoundedCornerShape(99.dp),
                                color = statusChipColor,
                                border = BorderStroke(1.dp, statusTextColor.copy(alpha = 0.35f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(statusTextColor)
                                    )
                                    Text(
                                        text = when {
                                            isCaptureActivelyWorking -> "قراءة الشاشة تعمل"
                                            isCaptureInitializing -> "جارٍ تهيئة قراءة الشاشة"
                                            bubbleState.captureStatus == CapturePipelineStatus.FAILED_INIT ||
                                                bubbleState.captureStatus == CapturePipelineStatus.FAILED_NO_FRAMES ->
                                                "تعذّر بدء قراءة الشاشة"
                                            bubbleState.lastStatusMessage.contains("انتهت مدة الجلسة") ->
                                                "انتهت جلسة المراقبة"
                                            bubbleState.isServiceRunning -> bubbleState.lastStatusMessage
                                            !allPermissionsGranted -> "مطلوب تفعيل الصلاحيات بالأسفل"
                                            else -> "جاهز لتشغيل المراقبة التلقائية"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        color = statusTextColor,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }

                            val providersSummary = remember(bubbleState.aiOrchestratorStatus) {
                                SecretProvidersRegistry.describeActiveProvidersSummaryArabic(
                                    orchestratorStatus = bubbleState.aiOrchestratorStatus
                                )
                            }
                            Text(
                                text = providersSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("active_ai_providers_text")
                            )

                            if (bubbleState.isServiceRunning) {
                                val remainingLabel = bubbleState.sessionEndsAtMillis?.let { endsAt ->
                                    val remMinutes = ((endsAt - nowMillis).coerceAtLeast(0L)) / 60_000L
                                    val hours = remMinutes / 60
                                    val mins = remMinutes % 60
                                    "  •  المتبقي: ${hours} س ${mins} د"
                                } ?: ""
                                Text(
                                    text = "الإطارات الملتقطة: ${bubbleState.framesCapturedCount}$remainingLabel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.testTag("frames_captured_text")
                                )
                                if (bubbleState.lastStatusMessage.isNotBlank()) {
                                    Text(
                                        text = "حالة الفحص: ${bubbleState.lastStatusMessage}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("pipeline_diagnostic_text")
                                    )
                                }
                                if (bubbleState.lastStageTimingsMs.isNotBlank()) {
                                    Text(
                                        text = bubbleState.lastStageTimingsMs,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("pipeline_timings_text")
                                    )
                                }
                            }
                        }

                        // بطاقة الصلاحيات الثلاث المطلوبة للعمل التلقائي بدون نسخ
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(24.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.outlineVariant),
                            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = "صلاحيات المراقبة التلقائية",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )

                                PermissionRow(
                                    icon = Icons.Rounded.Layers,
                                    title = "الظهور فوق التطبيقات الأخرى",
                                    subtitle = if (hasOverlayPermission) "إذن الظهور فوق التطبيقات مفعّل" else "لإظهار الروبوت فوق الأسئلة فقط",
                                    isGranted = hasOverlayPermission,
                                    actionLabel = "تفعيل",
                                    successColor = successColor,
                                    successBg = successBg,
                                    amberColor = amberColor,
                                    amberBg = amberBg,
                                    testTag = "grant_overlay_button",
                                    onAction = ::requestOverlayPermission
                                )

                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    PermissionRow(
                                        icon = Icons.Rounded.NotificationsActive,
                                        title = "الإشعارات في الخلفية",
                                        subtitle = if (hasNotificationPermission) "إذن الإشعارات مفعّل" else "لإبقاء المراقبة نشطة في الخلفية",
                                        isGranted = hasNotificationPermission,
                                        actionLabel = "سماح",
                                        successColor = successColor,
                                        successBg = successBg,
                                        amberColor = amberColor,
                                        amberBg = amberBg,
                                        testTag = "grant_notification_button",
                                        onAction = ::requestNotificationPermission
                                    )
                                }

                                val captureSubtitle = when {
                                    isCaptureActivelyWorking -> "قراءة الشاشة تعمل"
                                    isCaptureInitializing -> "جارٍ تهيئة قراءة الشاشة"
                                    bubbleState.captureStatus == CapturePipelineStatus.FAILED_INIT ||
                                        bubbleState.captureStatus == CapturePipelineStatus.FAILED_NO_FRAMES ->
                                        "تعذّر بدء قراءة الشاشة"
                                    consentState == CaptureConsentState.CONSUMED ||
                                        consentState == CaptureConsentState.REVOKED ->
                                        "موافقة قراءة الشاشة مطلوبة من جديد"
                                    hasScreenCaptureConsent -> "موافقة قراءة الشاشة جاهزة لبدء التشغيل"
                                    else -> "موافقة قراءة الشاشة مطلوبة"
                                }

                                PermissionRow(
                                    icon = Icons.Rounded.RemoveRedEye,
                                    title = "قراءة الشاشة التلقائية",
                                    subtitle = captureSubtitle,
                                    isGranted = isCaptureActivelyWorking,
                                    actionLabel = if (isCaptureInitializing) "جارٍ البدء" else "موافقة",
                                    successColor = successColor,
                                    successBg = successBg,
                                    amberColor = amberColor,
                                    amberBg = amberBg,
                                    testTag = "grant_capture_button",
                                    onAction = ::requestScreenCapturePermission
                                )

                                // اختيار مدة الجلسة الواحدة (24 أو 48 ساعة)
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "مدة الجلسة",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            listOf(24, 48).forEach { hours ->
                                                val selected = selectedSessionHours == hours
                                                Surface(
                                                    onClick = {
                                                        selectedSessionHours = hours
                                                        prefs.edit().putInt(KEY_SESSION_HOURS, hours).apply()
                                                        if (bubbleState.isServiceRunning) {
                                                            BubbleStateBus.setSessionEndsAtMillis(
                                                                System.currentTimeMillis() + hours * 3_600_000L
                                                            )
                                                            nowMillis = System.currentTimeMillis()
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = if (selected) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.surface
                                                    },
                                                    border = BorderStroke(
                                                        1.dp,
                                                        if (selected) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.outlineVariant
                                                        }
                                                    ),
                                                    modifier = Modifier.testTag("session_${hours}h_button")
                                                ) {
                                                    Text(
                                                        text = "$hours ساعة",
                                                        style = MaterialTheme.typography.labelLarge,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (selected) {
                                                            MaterialTheme.colorScheme.onPrimary
                                                        } else {
                                                            MaterialTheme.colorScheme.onSurface
                                                        },
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // الزر الرئيسي لتشغيل أو إيقاف المراقبة التلقائية
                        Button(
                            onClick = ::toggleSmartWatcher,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(58.dp)
                                .testTag("toggle_system_bubble_button"),
                            shape = RoundedCornerShape(18.dp),
                            colors = if (bubbleState.isServiceRunning) {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                )
                            } else {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                )
                            }
                        ) {
                            Icon(
                                imageVector = if (bubbleState.isServiceRunning) Icons.Rounded.Close else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (bubbleState.isServiceRunning) {
                                    "إيقاف المراقبة التلقائية"
                                } else {
                                    "تشغيل الروبوت الذكي"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                            }
                        }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isGranted: Boolean,
    actionLabel: String,
    successColor: Color,
    successBg: Color,
    amberColor: Color,
    amberBg: Color,
    testTag: String,
    onAction: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (isGranted) successBg.copy(alpha = 0.55f) else amberBg.copy(alpha = 0.55f),
        border = BorderStroke(
            1.dp,
            if (isGranted) successColor.copy(alpha = 0.35f) else amberColor.copy(alpha = 0.4f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isGranted) successBg else amberBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isGranted) successColor else amberColor,
                    modifier = Modifier.size(21.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isGranted) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "مفعّلة",
                    tint = successColor,
                    modifier = Modifier.size(26.dp)
                )
            } else {
                Button(
                    onClick = onAction,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .height(38.dp)
                        .testTag(testTag),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}
