package com.gtaviradio.subtitles.audio

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.gtaviradio.subtitles.data.ResourcePackInfo
import com.gtaviradio.subtitles.data.SubtitleCue
import com.gtaviradio.subtitles.data.SubtitleRepository
import com.gtaviradio.subtitles.data.SubtitleSettings
import com.gtaviradio.subtitles.engine.NativeEngine
import com.gtaviradio.subtitles.streaming.ChiakiCallbacks
import com.gtaviradio.subtitles.streaming.StreamingClient
import com.gtaviradio.subtitles.streaming.StreamingPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

enum class EngineState(val label: String) {
    LOADING("加载索引中"),
    SEARCHING("监听中"),
    SWITCHING("切换节目中"),
    LOCKED("已锁定"),
    LOST("信号丢失"),
    ERROR("错误")
}


/** PS5 串流 UI 状态。 */
data class StreamingUiState(
    val phase: StreamingPhase = StreamingPhase.UNAVAILABLE, val active: Boolean = false,
    val status: String = "", val host: String = "", val psnAccountId: String = ""
)

data class SubtitleUiState(
    val engineState: EngineState = EngineState.LOADING,
    val statusMessage: String = "正在初始化...",
    val stationName: String = "",
    val trackTitle: String = "",
    val libIndex: Int = 0,
    val trackN: Int = 0,
    val cues: List<SubtitleCue> = emptyList(),
    val activeCueIndex: Int = -1,
    val zhText: String = "",
    val srcText: String = "",
    val speaker: String = "",
    val levelDb: Float = -100f,
    val matchMs: Float = 0f,
    val votes: Int = 0,
    val confidence: Float = 0f,
    val packName: String = "",
    val packId: String = "",
    val isRunning: Boolean = false,
    val activeDomainTag: String = "",
    val hardwareSummaryBadge: String = "",
    val audioSourceLabel: String = "麦克风"
)

interface CaptureStreamInput {
    fun runCaptureLoop(listener: CaptureStreamListener)
    fun stop()
}

class RecognitionController(
    context: Context,
    private val captureInput: CaptureStreamInput? = null,
    private val broadcastCoastSeconds: Double = 12.0
) {
    private val policeSpeech = com.gtaviradio.subtitles.tts.PoliceSpeechPlayer(context.applicationContext)
    private val engine = NativeEngine()
    private val captureManager = AudioCaptureManager(context.applicationContext)
    private val _uiState = MutableStateFlow(SubtitleUiState())
    val uiState: StateFlow<SubtitleUiState> = _uiState.asStateFlow()

    private val _streamingState = MutableStateFlow(StreamingUiState())
    val streamingState: StateFlow<StreamingUiState> = _streamingState.asStateFlow()
    private val streamingPrefs =
        context.applicationContext.getSharedPreferences("streaming_ps5", Context.MODE_PRIVATE)

    private val streamingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ChiakiStream").apply { isDaemon = true }
    }
    private val lifecycleLock = Any()
    /** 串流生命周期的唯一权威状态；只在 streamingExecutor 内、lifecycleLock 下变更。 */
    private enum class StreamPhase { IDLE, PREPARING, STREAMING, TEARING_DOWN }
    private class SavedPairing(val host: String, val accountId: String, val registKey: String, val morning: String) {
        val complete get() = host.isNotEmpty() && accountId.isNotEmpty() && registKey.isNotEmpty() && morning.isNotEmpty()
    }
    @Volatile private var streamPhase = StreamPhase.IDLE
    @Volatile private var streamConfigActive = false
    @Volatile private var audioSourceLabel = "麦克风"
    @Volatile private var lastStreamFrames = 0
    private var streamWatchdog: java.util.Timer? = null
    @Volatile private var streamGeneration = 0
    @Volatile private var pendingRegisterGeneration = 0
    private var pendingStreamHost = ""; private var pendingStreamAccountId = ""
    private var pendingStreamRegistKey = ""; private var pendingStreamMorning = ""
    private var pendingStreamUsingSaved = false; private var pendingStreamConnected = false
    private var savedStreaming = SavedPairing("", "", "", "")

    private val running = AtomicBoolean(false)
    @Volatile private var captureThreadsStopping = false
    @Volatile private var captureThread: Thread? = null
    private var workerThread: Thread? = null

    @Volatile private var indexHandles: LongArray = LongArray(0)
    @Volatile private var libRoles: IntArray = IntArray(0)
    private var sessionHandle: Long = 0L
    @Volatile private var activeSampleRate: Int = 0
    @Volatile private var activeChannels: Int = 0
    @Volatile private var subtitleRepos: List<SubtitleRepository> = emptyList()
    @Volatile private var loadedPacks: List<ResourcePackInfo> = emptyList()
    @Volatile private var loadedSignature: String = ""
    @Volatile private var policePack: ResourcePackInfo? = null
    @Volatile private var policeLibIndex: Int = -1
    @Volatile private var policeDurations: DoubleArray? = null
    @Volatile private var npcConversationsPath: String? = null
    @Volatile private var currentSettings = SubtitleSettings()
    @Volatile private var activeTierBadge: String = ""
    // PCM and recognition can run together, but a session must outlive every JNI call using it.
    private val sessionLock = ReentrantReadWriteLock(true)

    // Shared lock state between worker and display tick (60ms interpolation)
    private val stateLock = Any()

    init {
        savedStreaming = SavedPairing(streamingPrefs.getString("host", "").orEmpty(),
            streamingPrefs.getString("psn_account_id", "").orEmpty(),
            streamingPrefs.getString("regist_key", "").orEmpty(), streamingPrefs.getString("morning", "").orEmpty())
        streamingPrefs.edit().remove("pin").apply() // PIN 为一次性凭据，不保留在本地；顺带清理旧版本写入的值
        val linked = StreamingClient.isLinked
        if (!linked) DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "串流库未接入")
        _streamingState.value = StreamingUiState(
            phase = if (linked) StreamingPhase.IDLE else StreamingPhase.UNAVAILABLE,
            status = if (!linked) "串流库未接入（需 arm64 构建并编译 chiaki 依赖）" else if (savedStreaming.complete) "已配对，下次可直接连接（无需 PIN）" else "",
            host = savedStreaming.host,
            psnAccountId = savedStreaming.accountId
        )
    }
    private var lastEngineState = EngineState.SEARCHING
    private var lastLibIndex = 0
    private var lastTrackN = 0
    private var lastPosSec = 0.0
    private var lastStampSec = 0.0
    private var lastLevelDb = -100f
    private var lastMatchMs = 0f
    private var lastVotes = 0
    private var lastConfidence = 0f
    private var lastActiveDomain = 0
    private var lastMatchStage = 0
    private var lastHitViewId = 0
    private var lastEffChannels = 1
    private var lastPhysChannels = 1
    private var lastFakeStereo = false
    private var lastTauSamples = 0.0
    private var lastTauMs = 0.0
    private var lastCoherence = 0.0
    private var lastVoiceSnrDb = 0.0
    private var lastStepEmaMs = 0.0
    private var lastThrottleLevel = 0
    private var lastWorkerThreads = 1
    private var lastCtxActive = false
    private var lastCtxSlot = 0
    private var monotonicLib = -1
    private var monotonicTrack = -1
    private var monotonicPos = 0.0
    private var heldPoliceState: SubtitleUiState? = null
    private var heldPoliceUntilMs: Long = 0L
    private var heldPoliceKey: String = ""

    fun loadPacks(packs: List<ResourcePackInfo>) {
        val sig = packs.joinToString(",") { "${it.id}:${it.edition}:${it.conversationsFile != null}" }
        synchronized(this) {
            if (sig.isNotEmpty() && sig == loadedSignature) {
                return
            }
            stop()
            loadedSignature = sig
            closeResources()
            heldPoliceState = null
            heldPoliceUntilMs = 0L
            heldPoliceKey = ""
            if (packs.isEmpty()) {
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.ERROR,
                    statusMessage = "未启用任何识别资源库",
                    packName = ""
                )
                return
            }
            val names = packs.joinToString(" + ") { it.name }
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.LOADING,
                statusMessage = "正在映射 ${packs.size} 个指纹索引...",
                packName = names
            )
            val regularHandles = ArrayList<Long>(packs.size)
            val regularRoles = ArrayList<Int>(packs.size)
            val repos = ArrayList<SubtitleRepository>(packs.size)
            val validPacks = ArrayList<ResourcePackInfo>(packs.size)
            var foundPolice: ResourcePackInfo? = null
            var foundPoliceIdx = -1
            var foundPoliceDurs: DoubleArray? = null
            var foundConvPath: String? = null

            for (i in packs.indices) {
                val pack = packs[i]
                val repoResult = runCatching { SubtitleRepository(pack.subtitlesDbFile) }
                val repo = repoResult.getOrNull()
                if (repo == null) {
                    val err = repoResult.exceptionOrNull()?.message ?: "unknown error"
                    Log.e("GameSub", "Failed opening pack[${pack.id}] db: $err")
                    DebugDiagnostics.log(DebugLogLevel.ERROR, "GameSub", "打开 ${pack.name} 字幕库失败，已跳过: $err")
                    continue
                }
                val dursResult = runCatching { repo.loadAllTrackDurations() }
                val durations = dursResult.getOrNull()
                if (durations == null) {
                    val err = dursResult.exceptionOrNull()?.message ?: "unknown error"
                    Log.e("GameSub", "Failed reading durations for pack[${pack.id}]: $err")
                    DebugDiagnostics.log(DebugLogLevel.ERROR, "GameSub", "读取 ${pack.name} 时长表失败，已跳过: $err")
                    repo.close()
                    continue
                }
                if (pack.id == "police") {
                    foundPolice = pack
                    foundPoliceIdx = validPacks.size
                    foundPoliceDurs = durations
                    repos.add(repo)
                    validPacks.add(pack)
                    Log.i("GameSub", "Prepared external police pack[$foundPoliceIdx]: ${pack.tracks} tracks")
                    continue
                }
                val idx = engine.nativeOpenIndex(pack.fpIndexFile.absolutePath)
                if (idx == 0L) {
                    repo.close()
                    repos.forEach { it.close() }
                    regularHandles.forEach { engine.nativeCloseIndex(it) }
                    _uiState.value = _uiState.value.copy(
                        engineState = EngineState.ERROR,
                        statusMessage = "无法加载 ${pack.name} 索引"
                    )
                    return
                }
                engine.nativeSetTrackDurations(idx, durations)
                regularHandles.add(idx)
                regularRoles.add(if (pack.id == "npc") 1 else 0)
                repos.add(repo)
                validPacks.add(pack)
                if (pack.id == "npc") {
                    foundConvPath = pack.conversationsFile?.absolutePath
                }
                Log.i("GameSub", "Loaded pack[${validPacks.size - 1}]: ${pack.id} (${pack.tracks} tracks)")
            }
            subtitleRepos = repos
            indexHandles = regularHandles.toLongArray()
            libRoles = regularRoles.toIntArray()
            policePack = foundPolice
            policeLibIndex = foundPoliceIdx
            policeDurations = foundPoliceDurs
            npcConversationsPath = foundConvPath
            loadedPacks = validPacks
            _uiState.value = _uiState.value.copy(
                engineState = EngineState.SEARCHING,
                statusMessage = "监听中",
                packName = names
            )
        }
    }

    fun updateSettings(settings: SubtitleSettings) {
        policeSpeech.update(settings)
        captureManager.setPolicy(settings.micPolicy)
        sessionLock.write {
            currentSettings = settings
            // 串流参数生效期间只缓存设置，不覆盖当前会话的音频-only 识别参数。
            if (streamConfigActive) return@write
            val sess = sessionHandle
            if (sess != 0L) {
                engine.nativeConfigure(
                    sess,
                    settings.silenceDb.toDouble(),
                    9,
                    1.55,
                    settings.micGain.toDouble(),
                    broadcastCoastSeconds
                )
                engine.nativeConfigureAdvanced(
                    sess,
                    settings.sensitivityLevel.code,
                    settings.micPolicy.code
                )
                engine.nativeSetPoliceEnabled(sess, settings.enablePolice)
            }
        }
    }

    fun previewPoliceSpeech() = policeSpeech.preview()

    fun resetAudioProbeCache() {
        captureManager.clearProbeCacheAndRestart()
    }

    fun onForegroundResumed() {
        captureManager.onForegroundResumed()
    }

    @Synchronized
    fun start() {
        if (running.get() || (indexHandles.isEmpty() && policePack == null)) return
        if (captureThreadsStopping) {
            if (captureThread?.isAlive == true) { Log.w("GameSub", "忽略 start：采集线程正在退出"); return }
            captureThread = null; captureThreadsStopping = false // 旧采集线程已退出，避免永久无法恢复
        }

        captureManager.setPolicy(currentSettings.micPolicy)
        running.set(true)
        synchronized(stateLock) {
            lastEngineState = EngineState.SEARCHING
            lastLibIndex = 0
            lastTrackN = 0
            lastPosSec = 0.0
            lastStampSec = 0.0
        }

        startCaptureThread()

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val stepOut = DoubleArray(24)
            var nextStepMs = SystemClock.elapsedRealtime()
            var debugTick = 0

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs >= nextStepMs) {
                    val nowSec = nowMs / 1000.0
                    val report = sessionLock.read {
                        val sess = sessionHandle
                        if (!running.get() || sess == 0L) return@read null
                        engine.nativeStep(sess, nowSec, stepOut)
                        if (++debugTick % 2 == 0) engine.nativeDrainDebugReport(sess) else ""
                    }
                    if (report != null) {
                        val st = when (stepOut[0].toInt()) {
                            1 -> EngineState.SWITCHING
                            2 -> EngineState.LOCKED
                            3 -> EngineState.LOST
                            else -> EngineState.SEARCHING
                        }
                        val newTrackN = stepOut[1].toInt()
                        val newPosSec = stepOut[2]
                        val newLibIdx = stepOut[8].toInt()
                        synchronized(stateLock) {
                            val sameLockedTrack = st == EngineState.LOCKED &&
                                lastEngineState == EngineState.LOCKED &&
                                newLibIdx == lastLibIndex &&
                                newTrackN == lastTrackN
                            val posChanged = kotlin.math.abs(newPosSec - lastPosSec) > 1e-4
                            lastEngineState = st
                            lastTrackN = newTrackN
                            lastPosSec = newPosSec
                            lastConfidence = stepOut[3].toFloat()
                            lastVotes = stepOut[4].toInt()
                            lastLevelDb = stepOut[5].toFloat()
                            lastMatchMs = stepOut[6].toFloat()
                            lastLibIndex = newLibIdx
                            lastActiveDomain = stepOut[9].toInt()
                            lastMatchStage = stepOut[10].toInt()
                            lastHitViewId = stepOut[11].toInt()
                            lastEffChannels = stepOut[12].toInt()
                            lastPhysChannels = stepOut[13].toInt()
                            lastFakeStereo = stepOut[14] >= 0.5
                            lastTauSamples = stepOut[15]
                            lastTauMs = stepOut[16]
                            lastCoherence = stepOut[17]
                            lastVoiceSnrDb = stepOut[18]
                            lastStepEmaMs = stepOut[19]
                            lastThrottleLevel = stepOut[20].toInt()
                            lastWorkerThreads = stepOut[21].toInt()
                            lastCtxActive = stepOut[22] >= 0.5
                            lastCtxSlot = stepOut[23].toInt()
                            if (!sameLockedTrack || posChanged) {
                                lastStampSec = nowSec
                            }
                        }

                        if (debugTick % 2 == 0) {
                            publishDebugTelemetry(report)
                        }
                    }

                    val s = currentSettings
                    val intervalMs = when {
                        policePack != null && s.enablePolice -> 250L
                        s.sensitivityLevel.code == 2 -> 420L
                        else -> 500L
                    }
                    nextStepMs += intervalMs
                    if (nextStepMs <= nowMs) {
                        nextStepMs = nowMs + intervalMs
                    }
                }

                publishUiTick()
                val sleepMs = if (lastEngineState == EngineState.LOCKED) {
                    60L
                } else if (policePack != null && currentSettings.enablePolice) {
                    80L
                } else {
                    140L
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "RecognitionWorker").apply { start() }
    }

    private fun ensureNativeSessionForStream(sampleRate: Int, channels: Int): Long {
        return sessionLock.write {
            if (!running.get()) return@write 0L
            if (sessionHandle != 0L && activeSampleRate == sampleRate && activeChannels == channels) {
                return@write sessionHandle
            }
            val old = sessionHandle
            sessionHandle = 0L
            if (old != 0L) {
                engine.nativeDestroySession(old)
            }
            val sess = engine.nativeCreateSessionEx(indexHandles, libRoles, sampleRate, channels)
            if (sess == 0L) {
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.ERROR,
                    statusMessage = "识别会话创建失败"
                )
                return@write 0L
            }
            val s = currentSettings
            engine.nativeConfigure(sess, s.silenceDb.toDouble(), 9, 1.55, s.micGain.toDouble(), broadcastCoastSeconds)
            engine.nativeConfigureAdvanced(sess, s.sensitivityLevel.code, s.micPolicy.code)
            val convPath = npcConversationsPath
            if (!convPath.isNullOrBlank()) {
                val cOk = engine.nativeAttachNpcConversations(sess, convPath)
                Log.i("GameSub", "Attached GSCNV1 conversations ok=$cOk")
            }
            val pol = policePack
            val polDurs = policeDurations
            if (pol != null && polDurs != null && policeLibIndex >= 0) {
                val ok = engine.nativeAttachPolicePack(
                    sess,
                    pol.fpIndexFile.absolutePath,
                    pol.packDir.absolutePath,
                    polDurs,
                    policeLibIndex
                )
                engine.nativeSetPoliceEnabled(sess, ok && s.enablePolice)
                Log.i("GameSub", "Attached police pack ok=$ok enabled=${s.enablePolice}")
            }
            activeSampleRate = sampleRate
            activeChannels = channels
            sessionHandle = sess
            sessionHandle
        }
    }

    private fun publishDebugTelemetry(nativeReport: String) {
        val s = currentSettings
        val stageName = stageNameOf(lastMatchStage)
        val viewName = when {
            lastEffChannels >= 2 && lastHitViewId == 0 -> "Beam_GCC"
            lastEffChannels >= 2 && lastHitViewId == 1 -> "Beam_Coh"
            else -> "Ch$lastHitViewId"
        }
        val trkSummary = if (lastEngineState == EngineState.LOCKED && lastTrackN > 0) {
            "lib=$lastLibIndex trk=#$lastTrackN pos=${String.format("%.2f", lastPosSec)}s votes=$lastVotes"
        } else {
            "未锁定"
        }
        val ctxText = if (lastCtxActive) "已锚定 · 槽位 #$lastCtxSlot" else "待触发"

        DebugDiagnostics.updateEngine(
            sensitivityLabel = s.sensitivityLevel.label,
            micPolicyLabel = s.micPolicy.label,
            silenceDb = s.silenceDb,
            micGain = s.micGain,
            syncOffsetMs = s.syncOffsetMs,
            loadedPacksSummary = loadedPacks.joinToString(", ") { "${it.id}(${it.tracks})" },
            workerThreads = lastWorkerThreads,
            throttleLevel = lastThrottleLevel,
            stepEmaMs = lastStepEmaMs,
            lastStepMs = lastMatchMs.toDouble(),
            physicalChannels = lastPhysChannels,
            effectiveChannels = lastEffChannels,
            fakeStereo = lastFakeStereo,
            tauSamples = lastTauSamples,
            tauMs = lastTauMs,
            coherence = lastCoherence,
            rawLevelDb = lastLevelDb.toDouble(),
            voiceSnrDb = lastVoiceSnrDb,
            activeDomain = if (lastActiveDomain == 1) "FG 前景语音" else "BG 背景电台",
            engineStateLabel = lastEngineState.name,
            hitViewName = viewName,
            matchStageName = stageName,
            activeTrackSummary = trkSummary,
            ctxSummary = ctxText,
            nativeReportRaw = nativeReport
        )
    }

    private fun stageNameOf(stage: Int): String = when (stage) {
        0 -> "Fast2.35s"
        1 -> "Long4.5s"
        2 -> "EQ4Band"
        3 -> "MCRA"
        4 -> "DenseCont"
        5 -> "CtxScoped"
        6 -> "CtxPred"
        7 -> "PoliceWVT1"
        8 -> "PoliceHPF650"
        9 -> "PoliceSPF1"
        10 -> "PoliceEnvNCC"
        else -> "Stage$stage"
    }

    private fun publishUiTick() {
        val st: EngineState
        val libIdx: Int
        val trackN: Int
        val posSec: Double
        val stampSec: Double
        val levelDb: Float
        val matchMs: Float
        val votes: Int
        val conf: Float
        val domain: Int
        val effCh: Int
        val fakeSt: Boolean

        synchronized(stateLock) {
            st = lastEngineState
            libIdx = lastLibIndex
            trackN = lastTrackN
            posSec = lastPosSec
            stampSec = lastStampSec
            levelDb = lastLevelDb
            matchMs = lastMatchMs
            votes = lastVotes
            conf = lastConfidence
            domain = lastActiveDomain
            effCh = lastEffChannels
            fakeSt = lastFakeStereo
        }

        val hwBadge = buildString {
            append(activeTierBadge)
            if (effCh >= 2) append("·阵$effCh") else if (fakeSt) append("·镜像合并")
        }

        val repos = subtitleRepos
        val repo = repos.getOrNull(libIdx)
        val settings = currentSettings
        val packNames = loadedPacks.joinToString(" + ") { it.name }
        val currentPackId = loadedPacks.getOrNull(libIdx)?.id ?: ""
        val nowMs = SystemClock.elapsedRealtime()

        if (st == EngineState.LOCKED && trackN > 0 && repo != null) {
            val nowSec = nowMs / 1000.0
            var interpPos = posSec + (nowSec - stampSec) + (settings.syncOffsetMs / 1000.0)
            if (libIdx == monotonicLib && trackN == monotonicTrack) {
                if (interpPos < monotonicPos && (monotonicPos - interpPos) < 1.5) {
                    interpPos = monotonicPos
                } else {
                    monotonicPos = interpPos
                }
            } else {
                monotonicLib = libIdx
                monotonicTrack = trackN
                monotonicPos = interpPos
            }
            val track = repo.getTrack(trackN)
            val cues = repo.getTrackCues(trackN)
            val activeIdx = repo.findActiveCueIndex(cues, interpPos)
            val cue = if (activeIdx >= 0 && interpPos < cues[activeIdx].endSec) cues[activeIdx] else null
            if (currentPackId == "police" && cue != null && cue.zhText.isNotBlank()) {
                policeSpeech.offer(currentPackId, cue.zhText, nowMs)
            }
            val hasText = cue != null && (cue.zhText.isNotBlank() || cue.srcText.isNotBlank())
            val station = when {
                track == null -> ""
                track.stationZh.isNotEmpty() && track.stationEn.isNotEmpty() ->
                    "${track.stationZh} · ${track.stationEn}"
                track.stationZh.isNotEmpty() -> track.stationZh
                track.stationEn.isNotEmpty() -> track.stationEn
                else -> track.title
            }
            val domainTag = if (domain == 1) "前景" else ""
            val liveState = SubtitleUiState(
                engineState = st,
                statusMessage = station.ifEmpty { "已锁定" },
                stationName = station,
                trackTitle = track?.title ?: "",
                libIndex = libIdx,
                trackN = trackN,
                cues = cues,
                activeCueIndex = activeIdx,
                zhText = cue?.zhText ?: "",
                srcText = cue?.srcText ?: "",
                speaker = cue?.speaker ?: "",
                levelDb = levelDb,
                matchMs = matchMs,
                votes = votes,
                confidence = conf,
                packName = packNames,
                packId = currentPackId,
                isRunning = true,
                activeDomainTag = domainTag,
                hardwareSummaryBadge = hwBadge,
                audioSourceLabel = audioSourceLabel
            )

            if (currentPackId == "police" && hasText && settings.policeMinHoldSec > 0f) {
                val key = "${trackN}_${activeIdx}_${cue!!.zhText}_${cue.srcText}"
                if (key != heldPoliceKey || nowMs >= heldPoliceUntilMs) {
                    heldPoliceKey = key
                    heldPoliceUntilMs = nowMs + (settings.policeMinHoldSec * 1000L).toLong()
                }
                heldPoliceState = liveState
                _uiState.value = liveState
            } else if (domain == 1 && hasText) {
                // Another foreground speech line (e.g. NPC or different police clip) overrides hold immediately
                heldPoliceState = null
                heldPoliceUntilMs = 0L
                heldPoliceKey = ""
                _uiState.value = liveState
            } else if (settings.policeMinHoldSec > 0f && heldPoliceState != null && nowMs < heldPoliceUntilMs) {
                // Keep showing the held police subtitle briefly while coasting/transitioning
                _uiState.value = heldPoliceState!!.copy(
                    levelDb = levelDb,
                    matchMs = matchMs,
                    hardwareSummaryBadge = hwBadge,
                    audioSourceLabel = audioSourceLabel,
                    isRunning = true
                )
            } else {
                heldPoliceState = null
                heldPoliceUntilMs = 0L
                _uiState.value = liveState
            }
        } else if (settings.policeMinHoldSec > 0f && heldPoliceState != null && nowMs < heldPoliceUntilMs) {
            _uiState.value = heldPoliceState!!.copy(
                levelDb = levelDb,
                matchMs = matchMs,
                hardwareSummaryBadge = hwBadge,
                audioSourceLabel = audioSourceLabel,
                isRunning = true
            )
        } else {
            heldPoliceState = null
            heldPoliceUntilMs = 0L
            heldPoliceKey = ""
            _uiState.value = SubtitleUiState(
                engineState = st,
                statusMessage = st.label,
                stationName = "",
                trackTitle = "",
                libIndex = 0,
                trackN = 0,
                cues = emptyList(),
                activeCueIndex = -1,
                zhText = "",
                srcText = "",
                speaker = "",
                levelDb = levelDb,
                matchMs = matchMs,
                votes = votes,
                confidence = conf,
                packName = packNames,
                packId = "",
                isRunning = true,
                activeDomainTag = "",
                hardwareSummaryBadge = hwBadge,
                audioSourceLabel = audioSourceLabel
            )
        }
    }

    /** 创建并启动麦克风采集线程；串流结束后恢复音频源时复用。 */
    private fun startCaptureThread() {
        // 检查旧线程、创建并启动新线程必须在同一把锁内，避免两个生产者并发写 SPSC ring。
        synchronized(lifecycleLock) {
            if (captureThread?.isAlive == true) return
            captureThreadsStopping = false
            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val listener = object : CaptureStreamListener {
                    override fun onStreamStarted(tier: CaptureTier) { activeTierBadge = "${tier.sampleRate / 1000}k·${tier.channels}ch"; ensureNativeSessionForStream(tier.sampleRate, tier.channels) }
                    override fun onPcm16Frames(samples: ShortArray, frames: Int) = sessionLock.read {
                        val s = sessionHandle; if (running.get() && s != 0L && frames > 0) engine.nativePushInterleavedPcm16(s, samples, frames)
                    }
                    override fun onFloatFrames(samples: FloatArray, frames: Int) = sessionLock.read {
                        val s = sessionHandle; if (running.get() && s != 0L && frames > 0) engine.nativePushInterleavedFloat(s, samples, frames)
                    }
                    override fun onCaptureFatal(message: String) { _uiState.value = _uiState.value.copy(engineState = EngineState.ERROR, statusMessage = message) }
                }
                if (captureInput != null) captureInput.runCaptureLoop(listener) else captureManager.runCaptureLoop(listener)
            }, "AudioCapture").apply { start() }
        }
    }
    /** 自愈式重启采集：仅当旧线程已退出时清引用并重建，避免与仍在退出的线程并发。 */
    private fun ensureCaptureThread() { if (running.get()) startCaptureThread() }
    /** 设置 chiaki 回调目标，必须在串流前调用。 */
    fun setChiakiCallbacks() {
        StreamingClient.setCallbacks(object : ChiakiCallbacks {
            override fun onEvent(type: Int, text: String) = handleStreamingEvent(text)
            override fun onRegisterResult(requestId: Int, ok: Boolean, registKey: String, morning: String, nickname: String) =
                submitStream { handleRegisterResult(requestId, ok, registKey, morning, nickname) }
        })
    }
    /** 投递任务到串行执行器；release 后执行器已关闭，忽略迟到回调与看门狗任务。 */
    private fun submitStream(task: () -> Unit) { runCatching { streamingExecutor.execute(task) } }
    /** 开始串流：已保存配对且输入匹配时直接连接（无需 PIN）；首次或重新配对时才用 PIN 注册。 */
    fun startStreaming(host: String, psnAccountId: String, pin: String) {
        if (!StreamingClient.isLinked) {
            _streamingState.update { it.copy(phase = StreamingPhase.UNAVAILABLE, active = false, status = "当前构建未接入 PS5 串流（需 arm64 构建）") }
            return
        }
        val trimmedHost = host.trim(); val trimmedAccountId = psnAccountId.trim(); val trimmedPin = pin.trim()
        val inputError = if (trimmedHost.isEmpty()) "请填写主机 IP" else if (trimmedAccountId.isEmpty()) "请填写 PSN Account-ID（Base64）" else null
        if (inputError != null) { _streamingState.update { it.copy(status = inputError) }; return }
        submitStream {
            var error: String? = null
            val useSaved: Boolean
            val generation: Int
            synchronized(lifecycleLock) {
                val pinProvided = trimmedPin.isNotEmpty()
                // 已配对且未填写 PIN 时直接连接；填写 PIN 表示重新配对，无保存配对时必须填写。
                useSaved = !pinProvided && savedStreaming.complete &&
                    savedStreaming.host == trimmedHost && savedStreaming.accountId == trimmedAccountId
                error = when {
                    !running.get() -> "引擎尚未启动"; streamPhase != StreamPhase.IDLE -> "串流正在进行中"
                    pinProvided && !trimmedPin.all { it.isDigit() } -> "配对码 PIN 应为纯数字"
                    !useSaved && !pinProvided -> "首次连接或重新配对时，请填写主机屏幕显示的配对码 PIN"
                    else -> null
                }
                generation = if (error == null) ++streamGeneration else 0
                if (error == null) {
                    streamPhase = StreamPhase.PREPARING; streamConfigActive = true; setAudioSourceLabel("PS5 串流")
                    pendingStreamHost = trimmedHost; pendingStreamAccountId = trimmedAccountId
                    pendingStreamRegistKey = ""; pendingStreamMorning = ""
                    pendingStreamUsingSaved = false; pendingStreamConnected = false; pendingRegisterGeneration = 0
                }
            }
            val startError = error
            if (startError != null) { _streamingState.update { it.copy(status = startError) }; return@submitStream }
            DebugDiagnostics.log(DebugLogLevel.MIC, "Chiaki", "开始串流：$trimmedHost")
            if (!stopCaptureForStreaming()) {
                Log.w("GameSub", "采集线程未能退出，放弃串流"); DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "采集线程未能退出，放弃串流")
                synchronized(lifecycleLock) { streamPhase = StreamPhase.IDLE }
                _streamingState.update { it.copy(active = false, phase = StreamingPhase.FAILED, status = "采集线程未退出，放弃串流") }
                setAudioSourceLabel("麦克风"); restoreMicConfig(); recoverCaptureAfterFailedStop()
                return@submitStream
            }
            synchronized(lifecycleLock) { if (!isStreamGenerationCurrent(generation)) return@submitStream; StreamingClient.setEngine(0L) }
            val handle = sessionLock.write {
                if (ensureNativeSessionForStream(48000, 1) == 0L) return@write 0L
                engine.nativeConfigure(sessionHandle, -65.0, 9, 1.55, 1.0, broadcastCoastSeconds)
                engine.nativeConfigureAdvanced(sessionHandle, currentSettings.sensitivityLevel.code, 0)
                engine.nativeSetPoliceEnabled(sessionHandle, currentSettings.enablePolice)
                sessionHandle
            }
            if (handle == 0L) {
                DebugDiagnostics.log(DebugLogLevel.ERROR, "Chiaki", "创建串流识别会话失败")
                synchronized(lifecycleLock) { if (isStreamGenerationCurrent(generation)) endAttemptLocked("会话已释放", failure = false) }; return@submitStream
            }
            if (useSaved) {
                synchronized(lifecycleLock) {
                    if (!isStreamGenerationCurrent(generation)) return@submitStream; pendingRegisterGeneration = 0
                    _streamingState.update { it.copy(active = false, phase = StreamingPhase.CONNECTING, status = "已保存配对信息，正在直接连接 PS5…") }
                }
                DebugDiagnostics.log(DebugLogLevel.INFO, "Chiaki", "使用已保存的配对信息，直接连接 $trimmedHost")
                connectStream(handle, trimmedHost, savedStreaming.registKey, savedStreaming.morning, generation, usingSaved = true); return@submitStream
            }
            synchronized(lifecycleLock) {
                if (!isStreamGenerationCurrent(generation)) return@submitStream; pendingRegisterGeneration = generation
                _streamingState.update { it.copy(active = false, phase = StreamingPhase.AUTHENTICATING, status = "正在注册 PS5 主机…") }
            }
            DebugDiagnostics.log(DebugLogLevel.INFO, "Chiaki", "注册 PS5 主机")
            val rc = StreamingClient.register(trimmedHost, trimmedAccountId, trimmedPin, generation)
            if (rc < 0) {
                DebugDiagnostics.log(DebugLogLevel.ERROR, "Chiaki", "注册启动失败 rc=$rc")
                synchronized(lifecycleLock) { if (isStreamGenerationCurrent(generation)) endAttemptLocked("注册启动失败 rc=$rc", failure = true) }
            }
        }
    }
    /** 注册回调在 executor 内继续：成功后直接连接，失败则恢复麦克风。 */
    private fun handleRegisterResult(requestId: Int, ok: Boolean, registKey: String, morning: String, nickname: String) {
        val host: String
        val handle: Long
        synchronized(lifecycleLock) {
            if (!running.get() || streamPhase != StreamPhase.PREPARING || pendingRegisterGeneration != requestId || streamGeneration != requestId) return
            pendingRegisterGeneration = 0
            if (!ok) { DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "注册失败"); endAttemptLocked("注册失败，请检查 PSN Account-ID 与配对码 PIN", failure = true); return }
            host = pendingStreamHost; handle = sessionLock.read { sessionHandle }
            _streamingState.update { it.copy(active = false, phase = StreamingPhase.CONNECTING, status = "正在连接 PS5 主机…") }
        }
        val name = nickname.ifBlank { "未知" }; DebugDiagnostics.log(DebugLogLevel.INFO, "Chiaki", "注册成功（$name），开始连接 $host")
        connectStream(handle, host, registKey, morning, requestId, usingSaved = false)
    }
    /** executor 内连接 PS5；成功后切换引擎到串流音频并保存配对信息，失败则恢复麦克风。 */
    private fun connectStream(handle: Long, host: String, registKey: String, morning: String, generation: Int, usingSaved: Boolean) {
        if (handle == 0L) {
            DebugDiagnostics.log(DebugLogLevel.ERROR, "Chiaki", "识别会话不可用")
            synchronized(lifecycleLock) { if (isStreamGenerationCurrent(generation)) endAttemptLocked("识别会话不可用", failure = true) }
            return
        }
        val rc = StreamingClient.connect(host, registKey, morning)
        synchronized(lifecycleLock) {
            if (!isStreamGenerationCurrent(generation)) return
            if (rc < 0) {
                StreamingClient.setEngine(0L); DebugDiagnostics.log(DebugLogLevel.ERROR, "Chiaki", "连接启动失败 rc=$rc")
                if (usingSaved) DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "连接启动失败，保留已保存配对信息")
                endAttemptLocked(if (usingSaved) "连接未成功，请确认 PS5 在线；重新开始将复用配对，重新配对请填 PIN" else "连接启动失败 rc=$rc", failure = true)
                return
            }
            StreamingClient.setEngine(handle); streamPhase = StreamPhase.STREAMING
            pendingStreamRegistKey = registKey; pendingStreamMorning = morning
            pendingStreamUsingSaved = usingSaved; pendingStreamConnected = false
            lastStreamFrames = StreamingClient.audioFrames(); startStreamWatchdog(generation, initialDelayMs = 15000L)
            _streamingState.update { it.copy(active = true, phase = StreamingPhase.CONNECTING, status = "正在建立 PS5 串流会话…") }
            DebugDiagnostics.log(DebugLogLevel.MIC, "Chiaki", "会话已启动，等待 PS5 音频流（麦克风采集已停止）")
        }
    }
    /** 保存本次成功连接的主机与配对结果，不保存一次性 PIN；下次可直接连接。 */
    private fun persistStreamingCredentials(host: String, accountId: String, registKey: String, morning: String) {
        savedStreaming = SavedPairing(host, accountId, registKey, morning)
        streamingPrefs.edit().putString("host", host).putString("psn_account_id", accountId).remove("pin")
            .putString("regist_key", registKey).putString("morning", morning).apply()
        _streamingState.update { it.copy(host = host, psnAccountId = accountId, status = "已连接，配对已保存，下次直接连接（无需 PIN）") }
        DebugDiagnostics.log(DebugLogLevel.INFO, "Chiaki", "配对信息已保存，PIN 已清除，下次将直接连接")
    }
    /** 当前是否为使用已保存配对、尚未收到“已连接”即失败的尝试。 */
    private fun isUnconfirmedSavedAttempt(): Boolean = synchronized(lifecycleLock) { pendingStreamUsingSaved && !pendingStreamConnected }
    /** 停止串流：投递到 executor，与 stop / 迟到事件共用同一条 teardown 路径。 */
    fun stopStreaming() {
        submitStream { if (streamPhase != StreamPhase.IDLE) teardownStreaming("已断开串流，麦克风恢复") }
    }
    private fun isStreamGenerationCurrent(generation: Int): Boolean = running.get() && streamGeneration == generation
    /** 在 lifecycleLock 内调用：结束当前尝试并恢复麦克风；failure 时保留失败提示。 */
    private fun endAttemptLocked(status: String, failure: Boolean = true) { pendingRegisterGeneration = 0; streamPhase = StreamPhase.IDLE; resumeCaptureLocked(status, failure) }
    /** 停止采集并确认线程退出；超时立即置 stopping 标志，禁止任何路径启动第二生产者。 */
    private fun stopCaptureForStreaming(): Boolean {
        captureManager.stop(); captureInput?.stop()
        val thread = synchronized(lifecycleLock) { captureThread }; thread?.interrupt()
        // 串流期间必须确认采集线程退出，保证 SPSC ring buffer 只有一个生产者
        runCatching { thread?.join(1200) }
        if (thread?.isAlive == true) {
            synchronized(lifecycleLock) { captureThreadsStopping = true }; Log.e("GameSub", "采集线程未能退出，放弃串流"); return false
        }
        synchronized(lifecycleLock) { captureThread = null }
        return true
    }
    /** 放弃串流后复查采集线程；仍存活则置标志禁止第二生产者，后续重启点由 ensureCaptureThread 自愈。 */
    private fun recoverCaptureAfterFailedStop() {
        val thread = captureThread; if (thread?.isAlive == true) runCatching { thread.join(600) }
        if (thread?.isAlive == true) captureThreadsStopping = true else ensureCaptureThread()
    }
    /** 直接恢复麦克风参数，绕过 updateSettings 的串流保护。 */
    private fun restoreMicConfig() {
        sessionLock.write {
            val sess = sessionHandle; val s = currentSettings
            if (sess != 0L) {
                engine.nativeConfigure(sess, s.silenceDb.toDouble(), 9, 1.55, s.micGain.toDouble(), broadcastCoastSeconds)
                engine.nativeConfigureAdvanced(sess, s.sensitivityLevel.code, s.micPolicy.code)
                engine.nativeSetPoliceEnabled(sess, s.enablePolice)
            }
        }
        streamConfigActive = false // 麦克风参数恢复完成后才解除 updateSettings 保护
    }
    /** 在 lifecycleLock 内调用：停看门狗、恢复麦克风并按需重启采集；不改写 UI 相位。 */
    private fun resumeCaptureLocked(status: String, failure: Boolean = false) {
        streamWatchdog?.cancel(); streamWatchdog = null
        setAudioSourceLabel("麦克风"); restoreMicConfig()
        _streamingState.update { it.copy(active = false, phase = if (failure) StreamingPhase.FAILED else StreamingPhase.IDLE, status = status) }
        ensureCaptureThread()
    }
    /** executor 内唯一的 teardown 路径，供 stopStreaming / stop / 迟到事件共用；引擎运行时保留会话并恢复麦克风采集，停止时销毁会话。 */
    private fun teardownStreaming(status: String = "已断开串流，麦克风恢复", done: CountDownLatch? = null) {
        try {
            DebugDiagnostics.log(DebugLogLevel.INFO, "Chiaki", "断开串流：$status")
            synchronized(lifecycleLock) {
                // 无条件收敛：即使当前为 IDLE，setEngine(0)/disconnect 在无会话时也是安全的 no-op；代次自增使所有迟到事件失效。
                streamGeneration++; streamPhase = StreamPhase.TEARING_DOWN; pendingRegisterGeneration = 0
                pendingStreamHost = ""; pendingStreamAccountId = ""; pendingStreamRegistKey = ""
                pendingStreamMorning = ""; pendingStreamUsingSaved = false; pendingStreamConnected = false
                streamWatchdog?.cancel(); streamWatchdog = null
            }
            // disconnect 同步阻塞并 join chiaki 音频线程，返回后不再有原生音频写入会话。
            StreamingClient.setEngine(0L); StreamingClient.disconnect()
            synchronized(lifecycleLock) {
                if (!running.get()) { // 引擎已停止：断开确认后销毁会话。
                    sessionLock.write { val sess = sessionHandle; sessionHandle = 0L; activeSampleRate = 0; activeChannels = 0; if (sess != 0L) engine.nativeDestroySession(sess) }
                }
                _streamingState.update { it.copy(active = false, phase = StreamingPhase.IDLE, status = status) }
                setAudioSourceLabel("麦克风")
                if (running.get()) { restoreMicConfig(); ensureCaptureThread() } // 引擎仍在运行：保留会话并恢复麦克风采集
                streamConfigActive = false // 麦克风参数恢复完成后才解除 updateSettings 保护
                streamPhase = StreamPhase.IDLE
            }
        } finally { done?.countDown() }
    }
    private fun handleStreamingEvent(text: String) {
        // JNI 回调可能来自 chiaki 线程；统一切到串行执行器处理，避免看门狗/停止竞态。
        submitStream {
            // 停止后（含 stop 已置 running=false 但 teardown 尚未执行）的迟到事件一律忽略。
            val generation = synchronized(lifecycleLock) {
                if (!running.get() || streamPhase == StreamPhase.IDLE || streamPhase == StreamPhase.TEARING_DOWN) return@submitStream; streamGeneration
            }
            if (text.contains("需要配对码")) {
                _streamingState.update { it.copy(status = text) }; DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "主机请求登录 PIN"); return@submitStream
            }
            if (text.contains("已连接")) {
                synchronized(lifecycleLock) {
                    // connect 可能先于本事件完成并启动看门狗；这里做幂等更新，不能因相位已为 STREAMING 而丢弃事件。
                    if (!running.get() || (streamPhase != StreamPhase.PREPARING && streamPhase != StreamPhase.STREAMING) || streamGeneration != generation) return@submitStream
                    _streamingState.update { it.copy(phase = StreamingPhase.STREAMING, status = text) }
                    streamPhase = StreamPhase.STREAMING; lastStreamFrames = StreamingClient.audioFrames()
                    // 仅在真正收到主机“已连接”后保存配对信息，避免保存连接失败的无效结果。
                    if (!pendingStreamConnected) {
                        pendingStreamConnected = true
                        if (pendingStreamRegistKey.isNotEmpty() && pendingStreamMorning.isNotEmpty()) persistStreamingCredentials(pendingStreamHost, pendingStreamAccountId, pendingStreamRegistKey, pendingStreamMorning)
                    }
                    startStreamWatchdog(generation, initialDelayMs = 5000L) // 看门狗的取消与创建都在锁内完成，避免与 teardown 交错产生孤儿 Timer
                }
                return@submitStream
            }
            _streamingState.update { it.copy(status = text) }
            if (text.contains("会话结束") || text.contains("失败")) {
                DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "串流事件：$text")
                val unconfirmedSaved = isUnconfirmedSavedAttempt()
                teardownStreaming(if (unconfirmedSaved) "连接未成功，请确认 PS5 在线；重新开始将复用配对，重新配对请填 PIN" else "已断开串流，麦克风恢复")
            }
        }
    }
    /** 无音频帧看门狗：握手期给足 15s，稳定串流后 5s 无音频帧自动断开并恢复麦克风。 */
    private fun startStreamWatchdog(generation: Int, initialDelayMs: Long = 5000L) {
        streamWatchdog?.cancel(); streamWatchdog = java.util.Timer("ChiakiWatchdog", true).apply {
            scheduleAtFixedRate(object : java.util.TimerTask() {
                override fun run() = submitStream {
                    if (!isStreamGenerationCurrent(generation) || streamPhase != StreamPhase.STREAMING) return@submitStream
                    val frames = StreamingClient.audioFrames()
                    if (frames != lastStreamFrames) lastStreamFrames = frames
                    else {
                        DebugDiagnostics.log(DebugLogLevel.WARN, "Chiaki", "5 秒无音频帧，自动断开")
                        teardownStreaming(if (isUnconfirmedSavedAttempt()) "5 秒无音频帧已断开；重新开始将复用配对，重新配对请填 PIN" else "5 秒无音频帧，已断开")
                    }
                }
            }, initialDelayMs, 5000L)
        }
    }
    private fun setAudioSourceLabel(label: String) { audioSourceLabel = label; _uiState.value = _uiState.value.copy(audioSourceLabel = label) }
    /** 返回 true 表示可以安全释放底层资源；false 表示 teardown 超时，需保留会话。 */
    @Synchronized
    private fun stopInternal(): Boolean {
        // 调用线程只置 running=false、投递 teardown 并等待；所有状态转换留在 executor 内。
        val teardownPhase: StreamPhase?
        synchronized(lifecycleLock) {
            running.set(false)
            teardownPhase = streamPhase.takeIf { it != StreamPhase.IDLE }
        }
        var teardownDone = true
        if (teardownPhase != null) {
            val latch = CountDownLatch(1)
            val scheduled = runCatching { streamingExecutor.execute { teardownStreaming(status = "已停止串流", done = latch) } }.isSuccess
            teardownDone = if (scheduled) runCatching { latch.await(5, TimeUnit.SECONDS) }.getOrDefault(false) else false
            // 不做延迟销毁登记；由 executor 的 teardown 任务自行完成，避免 chiaki 活跃时释放会话。
            if (!teardownDone) Log.e("GameSub", "等待 chiaki 断开超时或执行器已关闭，保留会话")
        }
        heldPoliceState = null
        heldPoliceUntilMs = 0L
        heldPoliceKey = ""
        captureManager.stop()
        captureInput?.stop()
        captureThread?.interrupt()
        workerThread?.interrupt()
        if (captureInput != null) {
            // HDMI shutdown runs on Dispatchers.IO. Finish both workers before closing the packs.
            captureThread?.join()
            workerThread?.join()
        } else {
            runCatching { captureThread?.join(900) }
            if (captureThread?.isAlive == true) { captureThreadsStopping = true; Log.w("GameSub", "采集线程在 stop 超时后仍存活，保留引用避免重复启动") }
            runCatching { workerThread?.join(800) }
            if (workerThread?.isAlive == true) Log.w("GameSub", "识别线程在 stop 超时后仍存活")
        }
        if (!captureThreadsStopping) captureThread = null
        workerThread = null
        // teardown 未完成时绝不销毁会话（chiaki 可能仍在写）；由 executor 任务负责。
        if (teardownPhase == null) {
            sessionLock.write {
                val sess = sessionHandle
                sessionHandle = 0L
                activeSampleRate = 0
                activeChannels = 0
                if (sess != 0L) {
                    engine.nativeDestroySession(sess)
                }
            }
        }
        _uiState.value = _uiState.value.copy(isRunning = false)
        return teardownDone
    }

    fun stop() { stopInternal() }

    @Synchronized
    fun release() {
        policeSpeech.release()
        val safeToClose = stopInternal()
        // stop 已在 latch 后完成断开与会话清理；此处不再中断 executor，避免 teardown 半途而废。
        StreamingClient.setCallbacks(null)
        streamingExecutor.shutdown()
        if (safeToClose) closeResources()
        else Log.w("GameSub", "chiaki 断开超时，保留底层资源以避免原生内存错误")
    }

    private fun closeResources() {
        val handles = indexHandles
        indexHandles = LongArray(0)
        handles.forEach { engine.nativeCloseIndex(it) }
        val repos = subtitleRepos
        subtitleRepos = emptyList()
        repos.forEach { it.close() }
        policePack = null
        policeDurations = null
        policeLibIndex = -1
        npcConversationsPath = null
        loadedPacks = emptyList()
        loadedSignature = ""
    }
}
