package com.gtaviradio.subtitles

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gtaviradio.subtitles.audio.DebugDiagnostics
import com.gtaviradio.subtitles.audio.RecognitionController
import com.gtaviradio.subtitles.data.BasePackImporter
import com.gtaviradio.subtitles.data.PolicePackImporter
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.ResourcePackManager
import com.gtaviradio.subtitles.data.SettingsRepository
import com.gtaviradio.subtitles.data.SubtitleSettings
import com.gtaviradio.subtitles.network.LanSubtitleSender
import com.gtaviradio.subtitles.network.LanWebSubtitleServer
import com.gtaviradio.subtitles.ui.DebugPanelDialog
import com.gtaviradio.subtitles.ui.LanSubtitleDialog
import com.gtaviradio.subtitles.ui.PoliceImportState
import com.gtaviradio.subtitles.ui.SettingsSheet
import com.gtaviradio.subtitles.ui.SubtitleScreen
import com.gtaviradio.subtitles.tts.PhoneRecognitionSession
import com.gtaviradio.subtitles.tts.PoliceListeningService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var controller: RecognitionController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()

        DebugDiagnostics.installCrashHandler(filesDir)
        DebugDiagnostics.loadPriorCrashIfPresent(filesDir)

        controller = PhoneRecognitionSession.attachActivity(applicationContext)
        val packManager = ResourcePackManager(applicationContext)
        val baseImporter = BasePackImporter(applicationContext)
        val policeImporter = PolicePackImporter(applicationContext)
        val settingsRepo = SettingsRepository(applicationContext)
        val lanSender = LanSubtitleSender()
        val lanWebServer = LanWebSubtitleServer()

        setContent {
            val scope = rememberCoroutineScope()
            val uiState by controller.uiState.collectAsState()
            val streamingState by controller.streamingState.collectAsState()
            LaunchedEffect(Unit) {
                controller.setChiakiCallbacks()
            }
            val loadedSettings by settingsRepo.settingsFlow.collectAsState(initial = null)
            val settings = loadedSettings ?: SubtitleSettings()
            var packs by remember { mutableStateOf<List<ResourcePackInfo>>(emptyList()) }
            var showSettings by remember { mutableStateOf(false) }
            var showDebugPanel by remember { mutableStateOf(false) }
            var showLanOutput by remember { mutableStateOf(false) }
            var policeImportState by remember { mutableStateOf<PoliceImportState>(PoliceImportState.Idle) }

            var baseImportBusy by remember { mutableStateOf(false) }
            var baseImportError by remember { mutableStateOf<String?>(null) }
            val basePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null && !baseImportBusy) {
                    baseImportBusy = true
                    baseImportError = null
                    scope.launch {
                        try {
                            val result = baseImporter.importFromZip(uri)
                            baseImportError = result.exceptionOrNull()?.message
                            if (result.isSuccess) packs = withContext(Dispatchers.IO) {
                                packManager.listInstalledPacks()
                            }
                        } finally {
                            baseImportBusy = false
                        }
                    }
                }
            }

            val zipPickerLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    scope.launch {
                        val res = policeImporter.importFromZip(uri) { progress ->
                            policeImportState = PoliceImportState.Importing(progress)
                        }
                        if (res.isSuccess) {
                            packs = withContext(Dispatchers.IO) { packManager.listInstalledPacks() }
                            settingsRepo.update { it.copy(enablePolice = true) }
                            policeImportState = PoliceImportState.Idle
                        } else {
                            policeImportState = PoliceImportState.Error(
                                res.exceptionOrNull()?.message ?: "导入失败"
                            )
                        }
                    }
                }
            }

            var hasMicPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                )
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasMicPermission = granted
            }

            val notificationPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { }

            LaunchedEffect(settings.policeSpeechEnabled) {
                if (settings.policeSpeechEnabled) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            val policePackReady = packs.any { it.id == "police" }
            LaunchedEffect(loadedSettings?.policeSpeechEnabled, loadedSettings?.enablePolice, hasMicPermission, policePackReady) {
                val config = loadedSettings ?: return@LaunchedEffect
                val service = Intent(this@MainActivity, PoliceListeningService::class.java)
                if (!config.policeSpeechEnabled || !config.enablePolice || !hasMicPermission || !policePackReady) {
                    stopService(service)
                } else {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        try {
                            ContextCompat.startForegroundService(this@MainActivity, service)
                        } catch (e: IllegalStateException) {
                            Log.w("PoliceSpeech", "Background service not started", e)
                        } catch (e: SecurityException) {
                            Log.w("PoliceSpeech", "Background service unavailable", e)
                        }
                    }
                }
            }

            LaunchedEffect(loadedSettings) {
                loadedSettings?.let { controller.updateSettings(it) }
            }

            LaunchedEffect(settings.lanSubtitleAddress, settings.languageMode, showLanOutput) {
                val destination = LanSubtitleSender.parseAddress(settings.lanSubtitleAddress.orEmpty())
                if (destination == null || showLanOutput) return@LaunchedEffect
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    lanSender.forward(destination, settings.languageMode, controller.uiState)
                }
            }

            val webServerState by lanWebServer.state.collectAsState()
            LaunchedEffect(settings.lanWebServerEnabled) {
                if (settings.lanWebServerEnabled) {
                    lanWebServer.start(scope, controller.uiState, settingsRepo.settingsFlow)
                } else {
                    lanWebServer.stop()
                }
            }

            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    packManager.ensureAllDefaultPacksExtracted()
                    packs = packManager.listInstalledPacks()
                }
                if (!hasMicPermission) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            LaunchedEffect(
                packs,
                loadedSettings?.enableRadio,
                loadedSettings?.enableMusic,
                loadedSettings?.enableNpc,
                loadedSettings?.enablePolice
            ) {
                val activeSettings = loadedSettings ?: return@LaunchedEffect
                if (packs.isEmpty()) return@LaunchedEffect
                val enabled = packs.filter { p ->
                    when (p.id) {
                        "radio" -> activeSettings.enableRadio
                        "music" -> activeSettings.enableMusic
                        "npc" -> activeSettings.enableNpc
                        "police" -> activeSettings.enablePolice
                        else -> false
                    }
                }
                withContext(Dispatchers.IO) {
                    controller.loadPacks(enabled)
                }
                if (hasMicPermission && enabled.isNotEmpty()) {
                    controller.start()
                }
            }

            LaunchedEffect(hasMicPermission, uiState.packName) {
                if (hasMicPermission && uiState.packName.isNotEmpty() && !uiState.isRunning) {
                    controller.start()
                }
            }

            DisposableEffect(Unit) {
                onDispose {
                    lanWebServer.stop()
                    PhoneRecognitionSession.detachActivity()
                }
            }

            SubtitleScreen(
                uiState = uiState,
                settings = settings,
                hasMicPermission = hasMicPermission,
                onRequestMicPermission = {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                onOpenSettings = { showSettings = true }
            )

            if (showSettings) {
                SettingsSheet(
                    settings = settings,
                    packs = packs,
                    policeImportState = policeImportState,
                    baseImportBusy = baseImportBusy,
                    baseImportError = baseImportError,
                    onImportBaseZip = { basePicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                    hardwareBadge = uiState.hardwareSummaryBadge,
                    onImportPoliceZip = {
                        zipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onRemovePolicePack = {
                        scope.launch {
                            settingsRepo.update { it.copy(enablePolice = false) }
                            policeImporter.remove()
                            packs = withContext(Dispatchers.IO) { packManager.listInstalledPacks() }
                        }
                    },
                    onOpenDebugPanel = {
                        showSettings = false
                        showDebugPanel = true
                    },
                    onOpenLanOutput = {
                        showSettings = false
                        showLanOutput = true
                    },
                    onUpdate = { transform ->
                        val enablingSpeech = !settings.policeSpeechEnabled && transform(settings).policeSpeechEnabled
                        if (enablingSpeech && Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        scope.launch { settingsRepo.update(transform) }
                    },
                    onDismiss = { showSettings = false },
                    onPreviewPoliceSpeech = controller::previewPoliceSpeech,
                    streamingState = streamingState,
                    onStartStreaming = { host, accountId, pin ->
                        controller.startStreaming(host, accountId, pin)
                    },
                    onStopStreaming = { controller.stopStreaming() }
                )
            }

            if (showDebugPanel) {
                DebugPanelDialog(
                    onResetProbeCache = { controller.resetAudioProbeCache() },
                    onDismiss = { showDebugPanel = false }
                )
            }

            if (showLanOutput) {
                LanSubtitleDialog(
                    initialAddress = settings.lanSubtitleAddress,
                    webServerEnabled = settings.lanWebServerEnabled,
                    webServerState = webServerState,
                    onToggleWebServer = { enabled ->
                        scope.launch { settingsRepo.update { it.copy(lanWebServerEnabled = enabled) } }
                    },
                    sendTest = lanSender::sendTest,
                    onSave = { address ->
                        scope.launch {
                            settingsRepo.update { it.copy(lanSubtitleAddress = address) }
                            showLanOutput = false
                        }
                    },
                    onDismiss = { showLanOutput = false }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized) {
            controller.onForegroundResumed()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
