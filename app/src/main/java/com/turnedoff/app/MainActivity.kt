package com.turnedoff.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.turnedoff.app.data.QueueStatus
import com.turnedoff.app.ui.MainViewModel
import com.turnedoff.app.update.AppSelfUpdater
import com.turnedoff.app.voice.JarvisAccessibilityService
import com.turnedoff.app.voice.JarvisLog
import com.turnedoff.app.voice.JarvisVoiceService
import java.io.File
import com.turnedoff.app.ui.components.ChipModelIcon
import com.turnedoff.app.ui.components.FeedWaveIcon
import com.turnedoff.app.ui.components.QueueClockIcon
import com.turnedoff.app.ui.components.RobotFaceIcon
import com.turnedoff.app.ui.components.SparkIcon
import com.turnedoff.app.ui.components.StatusPill
import com.turnedoff.app.ui.components.TurnedOffLogoMark
import com.turnedoff.app.ui.screens.ArticleReaderDialog
import com.turnedoff.app.ui.screens.AskScreen
import com.turnedoff.app.ui.screens.FeedsScreen
import com.turnedoff.app.ui.screens.JarvisGuideScreen
import com.turnedoff.app.ui.screens.ModelsSettingsScreen
import com.turnedoff.app.ui.screens.QueueScreen
import com.turnedoff.app.ui.theme.TurnedOffColors
import com.turnedoff.app.ui.theme.TurnedOffTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { enableEdgeToEdge() }
        val turnedOffApp = application as TurnedOffApp
        setContent {
            TurnedOffTheme {
                val vm: MainViewModel = viewModel(factory = MainViewModel.factory(turnedOffApp))
                TurnedOffRoot(vm = vm)
            }
        }
    }
}

@Composable
private fun TurnedOffRoot(vm: MainViewModel) {
    val state by vm.uiState.collectAsState()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    fun checkMic(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    fun checkOverlay(): Boolean = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun checkNotif(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else true

    fun checkCamera(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    fun checkAccessibility(): Boolean = JarvisAccessibilityService.isEnabled(context)

    var hasMicPermission by remember { mutableStateOf(checkMic()) }
    var hasOverlayPermission by remember { mutableStateOf(checkOverlay()) }
    var hasNotificationPermission by remember { mutableStateOf(checkNotif()) }
    var hasCameraPermission by remember { mutableStateOf(checkCamera()) }
    var hasAccessibilityPermission by remember { mutableStateOf(checkAccessibility()) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingInstallApkPath by remember { mutableStateOf<String?>(null) }
    var needsInstallPermissionNote by remember { mutableStateOf(false) }

    fun launchApkInstaller(apkPath: String) {
        val apkFile = File(apkPath)
        if (!apkFile.exists()) return
        if (!AppSelfUpdater.canInstallPackages(context)) {
            pendingInstallApkPath = apkPath
            needsInstallPermissionNote = true
            runCatching {
                context.startActivity(AppSelfUpdater.buildInstallPermissionIntent(context))
            }
        } else {
            pendingInstallApkPath = null
            needsInstallPermissionNote = false
            runCatching {
                context.startActivity(AppSelfUpdater.buildInstallApkIntent(context, apkFile))
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = checkMic()
                hasOverlayPermission = checkOverlay()
                hasNotificationPermission = checkNotif()
                hasCameraPermission = checkCamera()
                hasAccessibilityPermission = checkAccessibility()
                vm.refreshAllState()
                val waitingApk = pendingInstallApkPath
                if (waitingApk != null && AppSelfUpdater.canInstallPackages(context)) {
                    launchApkInstaller(waitingApk)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importLocalModel(uri)
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            vm.scanFolderForModels(uri)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted || checkNotif()
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted || checkCamera()
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted || checkMic()
        if (granted) {
            pendingMicAction?.invoke()
        } else {
            vm.reportMicPermissionDenied()
        }
        pendingMicAction = null
    }

    fun requestMicThen(onGranted: () -> Unit) {
        if (checkMic()) {
            hasMicPermission = true
            JarvisLog.d("ASK_MIC_UI", "RECORD_AUDIO granted; invoking mic action immediately")
            onGranted()
        } else {
            JarvisLog.d("ASK_MIC_UI", "RECORD_AUDIO missing; requesting runtime permission")
            pendingMicAction = onGranted
            try {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } catch (t: Throwable) {
                JarvisLog.e("ASK_MIC_UI", "Failed to launch RECORD_AUDIO permission dialog", t)
                pendingMicAction = null
                vm.reportMicPermissionDenied()
            }
        }
    }

    fun openOverlaySettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:${context.packageName}".toUri()
            )
            context.startActivity(intent)
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !checkNotif()) {
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Auto-restore background JARVIS listening on app launch if user kept it enabled
    LaunchedEffect(state.settings.jarvisBackgroundEnabled, hasMicPermission) {
        if (state.settings.jarvisBackgroundEnabled && hasMicPermission && !state.jarvisVoiceState.isBackgroundRunning) {
            runCatching { JarvisVoiceService.startBackground(context) }
        }
    }

    // Automatically launch Android installer as soon as the in-app update APK is downloaded & SHA-256 verified
    LaunchedEffect(state.downloadedUpdateApkPath) {
        val apkPath = state.downloadedUpdateApkPath
        if (!apkPath.isNullOrBlank()) {
            launchApkInstaller(apkPath)
        }
    }

    LaunchedEffect(state.statusBanner) {
        val msg = state.statusBanner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            vm.dismissBanner()
        }
    }

    val pendingQueueCount = state.queuedQueries.count {
        it.status == QueueStatus.PENDING || it.status == QueueStatus.FAILED
    }

    Scaffold(
        containerColor = TurnedOffColors.Canvas,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TurnedOffColors.Canvas)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TurnedOffLogoMark(size = 34.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "turnedoff",
                        style = MaterialTheme.typography.titleLarge,
                        color = TurnedOffColors.TextPrimary
                    )
                }

                StatusPill(
                    label = when {
                        state.jarvisVoiceState.isBackgroundRunning -> "JARVIS ON"
                        state.isSyncing -> "SYNCING"
                        state.networkStatus.isOnline -> if (state.networkStatus.isWifi) "ONLINE · WI-FI" else "ONLINE"
                        else -> "OFFLINE READY"
                    },
                    accent = when {
                        state.jarvisVoiceState.isBackgroundRunning -> TurnedOffColors.Emerald
                        state.isSyncing -> TurnedOffColors.Amber
                        state.networkStatus.isOnline -> TurnedOffColors.Cyan
                        else -> TurnedOffColors.Emerald
                    },
                    background = when {
                        state.jarvisVoiceState.isBackgroundRunning -> TurnedOffColors.EmeraldDim
                        state.isSyncing -> TurnedOffColors.AmberDim
                        state.networkStatus.isOnline -> TurnedOffColors.CyanDim
                        else -> TurnedOffColors.EmeraldDim
                    }
                )
            }
        },
        bottomBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TurnedOffColors.Surface)
                    .border(1.dp, TurnedOffColors.Border)
                    .navigationBarsPadding()
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                NavTabItem(
                    label = "Ask",
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { tint -> SparkIcon(tint) },
                    modifier = Modifier.weight(1f)
                )
                NavTabItem(
                    label = "JARVIS",
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { tint -> RobotFaceIcon(tint) },
                    modifier = Modifier.weight(1f)
                )
                NavTabItem(
                    label = "Feeds",
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { tint -> FeedWaveIcon(tint) },
                    modifier = Modifier.weight(1f)
                )
                NavTabItem(
                    label = if (pendingQueueCount > 0) "Queue ($pendingQueueCount)" else "Queue",
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { tint -> QueueClockIcon(tint) },
                    modifier = Modifier.weight(1f)
                )
                NavTabItem(
                    label = "Models",
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { tint -> ChipModelIcon(tint) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> AskScreen(
                    state = state,
                    hasMicPermission = hasMicPermission,
                    onSendQuestion = { q -> vm.askQuestion(q, fromVoice = false) },
                    onOpenCitation = vm::openArticleById,
                    onQueueQuestion = vm::queueQuestionForNextSync,
                    onSyncNow = vm::syncNow,
                    onVoiceButtonClick = {
                        requestMicThen { vm.startInAppVoice() }
                    },
                    onFinishDictation = vm::finishInAppDictationNow,
                    onStopVoice = vm::stopInAppVoice
                )
                1 -> JarvisGuideScreen(
                    state = state,
                    hasMicPermission = hasMicPermission,
                    hasOverlayPermission = hasOverlayPermission,
                    hasNotificationPermission = hasNotificationPermission,
                    hasCameraPermission = hasCameraPermission,
                    hasAccessibilityPermission = hasAccessibilityPermission,
                    onToggleBackgroundJarvis = { enabled ->
                        if (enabled) {
                            requestMicThen { vm.setJarvisBackgroundEnabled(true) }
                        } else {
                            vm.setJarvisBackgroundEnabled(false)
                        }
                    },
                    onToggleAutoSpeak = vm::setJarvisAutoSpeak,
                    onToggleDeviceControl = vm::setJarvisDeviceControlEnabled,
                    onTalkInAppNow = {
                        requestMicThen { vm.startInAppVoice() }
                    },
                    onSummonFloatingJarvis = {
                        if (!checkOverlay()) {
                            openOverlaySettings()
                        } else {
                            requestMicThen { vm.summonFloatingJarvisNow() }
                        }
                    },
                    onStopVoice = vm::stopInAppVoice,
                    onDownloadNeuralVoicePack = { vm.downloadNeuralVoicePack(autoRestartBackground = false) },
                    onDownloadOfflineVoicePack = { vm.downloadOfflineVoicePack(autoRestartBackground = false) },
                    onCancelVoicePackDownload = vm::cancelVoicePackDownload,
                    onDeleteOfflineVoicePack = vm::deleteOfflineVoicePack,
                    onRequestMicPermission = { requestMicThen {} },
                    onRequestOverlayPermission = { openOverlaySettings() },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            runCatching {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    },
                    onRequestCameraPermission = {
                        runCatching { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
                    },
                    onRequestAccessibilityPermission = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    },
                    onClearLearnedApps = vm::clearLearnedAppLayouts,
                    onDownloadSpeakerModel = vm::downloadSpeakerModel,
                    onToggleVoiceprint = vm::setVoiceprintEnabled,
                    onSelectVoiceprintSensitivity = vm::setVoiceprintSensitivity,
                    onStartVoiceprintEnrollment = { requestMicThen { vm.startVoiceprintEnrollment() } },
                    onRecordEnrollmentPhrase = { requestMicThen { vm.recordNextEnrollmentPhrase() } },
                    onStopEnrollmentPhrase = vm::stopEnrollmentRecordingEarly,
                    onCancelVoiceprintEnrollment = vm::cancelVoiceprintEnrollment,
                    onDeleteVoiceprint = vm::deleteVoiceprint
                )
                2 -> FeedsScreen(
                    state = state,
                    onSyncNow = vm::syncNow,
                    onToggleFeed = vm::toggleFeed,
                    onAddCustomFeed = vm::addCustomFeed,
                    onDeleteCustomFeed = vm::deleteCustomFeed,
                    onCategoryFilterChange = vm::updateFeedCategoryFilter,
                    onSearchArticlesChange = vm::updateArticleSearchQuery,
                    onOpenArticle = vm::openArticle
                )
                3 -> QueueScreen(
                    state = state,
                    onQueueQuestion = vm::queueQuestionForNextSync,
                    onFlushQueueNow = vm::flushQueueNow,
                    onDeleteQueued = vm::deleteQueuedQuery,
                    onOpenCitation = vm::openArticleById
                )
                4 -> ModelsSettingsScreen(
                    state = state,
                    onDownloadModel = vm::downloadCatalogModel,
                    onCancelDownload = vm::cancelModelDownload,
                    onImportLocalModelClick = {
                        modelPickerLauncher.launch(arrayOf("*/*"))
                    },
                    onRescanModels = vm::rescanDeviceModels,
                    onScanFolderClick = {
                        folderPickerLauncher.launch(null)
                    },
                    onSelectModel = vm::selectActiveModel,
                    onDeleteModel = vm::deleteInstalledModel,
                    onWifiOnlyChanged = vm::setWifiOnlySync,
                    onSyncIntervalChanged = vm::setAutoSyncIntervalHours,
                    onRetentionDaysChanged = vm::setRetentionDays,
                    onCheckForUpdates = { vm.checkForUpdates(manual = true) },
                    onClearChat = vm::clearChatHistory,
                    onClearArticles = vm::clearCachedArticles
                )
            }
        }
    }

    state.readerArticle?.let { article ->
        ArticleReaderDialog(
            article = article,
            isOnline = state.networkStatus.isOnline,
            onDismiss = vm::closeReader
        )
    }

    state.availableUpdate?.let { update ->
        val readyApkPath = state.downloadedUpdateApkPath
        AlertDialog(
            onDismissRequest = {
                if (!state.isDownloadingUpdate) {
                    vm.dismissUpdateDialog(rememberDismissal = false)
                }
            },
            containerColor = TurnedOffColors.Surface,
            titleContentColor = TurnedOffColors.TextPrimary,
            textContentColor = TurnedOffColors.TextSecondary,
            title = {
                Text("Update Available: v${update.versionName}")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "A newer version of turnedoff is ready (installed: v${BuildConfig.VERSION_NAME}). Update automatically right inside the app, then restart turnedoff to apply v${update.versionName}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TurnedOffColors.TextPrimary
                    )
                    Text(
                        text = update.releaseNotes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TurnedOffColors.TextSecondary
                    )
                    if (update.sha256.isNotBlank()) {
                        Text(
                            text = "Verified SHA-256: ${update.sha256.take(16)}...",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Emerald
                        )
                    }
                    if (state.isDownloadingUpdate) {
                        LinearProgressIndicator(
                            progress = { state.updateDownloadProgress },
                            modifier = Modifier.fillMaxWidth(),
                            color = TurnedOffColors.Cyan,
                            trackColor = TurnedOffColors.SurfaceElevated
                        )
                    }
                    if (state.updateStatusText.isNotBlank()) {
                        Text(
                            text = state.updateStatusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (readyApkPath != null) TurnedOffColors.Emerald else TurnedOffColors.Cyan
                        )
                    }
                    if (needsInstallPermissionNote) {
                        Text(
                            text = "Enable \"Allow from this source\" for turnedoff, then press Back to install automatically.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TurnedOffColors.Amber
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (readyApkPath != null) {
                            launchApkInstaller(readyApkPath)
                        } else {
                            vm.startInAppUpdate(update)
                        }
                    },
                    enabled = !state.isDownloadingUpdate,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (readyApkPath != null) TurnedOffColors.Emerald else TurnedOffColors.Cyan,
                        contentColor = TurnedOffColors.Canvas
                    )
                ) {
                    Text(
                        when {
                            state.isDownloadingUpdate -> "Updating..."
                            readyApkPath != null -> "Install & Restart"
                            else -> "Update Now"
                        }
                    )
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!state.isDownloadingUpdate) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, update.siteUrl.toUri()))
                                }
                            }
                        ) {
                            Text("Site", color = TurnedOffColors.Cyan)
                        }
                    }
                    TextButton(
                        onClick = {
                            if (state.isDownloadingUpdate) {
                                vm.cancelInAppUpdate()
                            } else {
                                needsInstallPermissionNote = false
                                vm.dismissUpdateDialog(rememberDismissal = true)
                            }
                        }
                    ) {
                        Text(
                            if (state.isDownloadingUpdate) "Cancel" else "Later",
                            color = TurnedOffColors.TextSecondary
                        )
                    }
                }
            }
        )
    }
}

@Composable
private fun NavTabItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (androidx.compose.ui.graphics.Color) -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (selected) TurnedOffColors.Cyan else TurnedOffColors.TextMuted
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) TurnedOffColors.CyanDim.copy(alpha = 0.55f) else TurnedOffColors.Surface)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        icon(tint)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint
        )
    }
}
