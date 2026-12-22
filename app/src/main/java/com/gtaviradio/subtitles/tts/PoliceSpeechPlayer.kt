package com.gtaviradio.subtitles.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.SystemClock
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import android.util.Log
import com.gtaviradio.subtitles.data.SubtitleSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val policeVoices = linkedMapOf(
    "zh-CN-XiaoxiaoNeural" to "晓晓",
    "zh-CN-YunxiNeural" to "云希",
    "zh-CN-YunyangNeural" to "云扬"
)

internal class PoliceSpeechPlayer(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = PoliceSpeechQueue()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var settings = SubtitleSettings()
    private var consumer: Job? = null
    private var local: TextToSpeech? = null
    private var localReady: CompletableDeferred<Int>? = null
    private var sequence = 0L

    fun update(next: SubtitleSettings) {
        val was = settings
        settings = next
        if (!next.policeSpeechEnabled) {
            consumer?.cancel()
            consumer = null
            queue.clear()
            return
        }
        if (was.policeSpeechEndpoint != next.policeSpeechEndpoint || (was.enablePolice && !next.enablePolice)) {
            consumer?.cancel()
            consumer = null
            queue.clear()
        }
        if (consumer == null) consumer = scope.launch {
            for (ignored in changed) {
                while (true) {
                    val item = queue.poll(SystemClock.elapsedRealtime()) ?: break
                    val config = settings
                    var file: File? = null
                    try {
                        var remote = false
                        if (config.policeSpeechEndpoint.isNotBlank()) {
                            val candidate = File.createTempFile("police-speech-", ".mp3", context.cacheDir)
                            file = candidate
                            try {
                                withContext(Dispatchers.IO) { synthesize(config, item.text, candidate) }
                                remote = true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w("PoliceSpeech", "Relay unavailable; trying local speech")
                                candidate.delete()
                            }
                        }
                        if (!remote && !queue.expired(item, SystemClock.elapsedRealtime())) {
                            val candidate = File.createTempFile("police-speech-", ".wav", context.cacheDir)
                            file = candidate
                            withTimeout(5_000) { synthesizeLocal(config, item.text, candidate) }
                        }
                        if (!queue.expired(item, SystemClock.elapsedRealtime())) {
                            val readyFile = file ?: continue
                            withTimeout(20_000) { play(readyFile, config.policeSpeechVolume, item) }
                        }
                    } catch (e: TimeoutCancellationException) {
                        Log.w("PoliceSpeech", "Playback timed out")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("PoliceSpeech", "Speech unavailable (${e.javaClass.simpleName})")
                    } finally {
                        file?.delete()
                    }
                }
            }
        }
    }

    fun offer(packId: String, text: String, now: Long) {
        if (settings.policeSpeechEnabled && settings.enablePolice &&
            queue.offer(packId, text, now)) {
            changed.trySend(Unit)
        }
    }

    fun preview() {
        if (settings.policeSpeechEnabled &&
            queue.offer("police", "这里是中文语音测试。播报清晰，测试完毕。", SystemClock.elapsedRealtime())) {
            changed.trySend(Unit)
        }
    }

    private fun synthesize(config: SubtitleSettings, text: String, file: File) {
        val url = URL(config.policeSpeechEndpoint)
        require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null)
        val conn = url.openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = 3_000
            conn.readTimeout = 4_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val payload = JSONObject().put("text", text)
                .put("voice", config.policeSpeechVoice.takeIf { it in policeVoices } ?: policeVoices.keys.first())
                .put("rate", config.policeSpeechRate.toInt().coerceIn(-40, 60))
                .toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            check(conn.responseCode == 200 && conn.contentType?.substringBefore(';') == "audio/mpeg")
            val deadline = SystemClock.elapsedRealtime() + 4_000
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(8192)
                    var size = 0
                    while (true) {
                        val got = input.read(buffer)
                        if (got < 0) break
                        size += got
                        check(size <= 1_000_000 && SystemClock.elapsedRealtime() <= deadline)
                        out.write(buffer, 0, got)
                    }
                    check(size > 0)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun synthesizeLocal(config: SubtitleSettings, text: String, file: File) {
        val tts = local ?: run {
            val ready = CompletableDeferred<Int>()
            localReady = ready
            TextToSpeech(context) { status -> ready.complete(status) }.also { local = it }
        }
        check(localReady?.await() == TextToSpeech.SUCCESS)
        val voices = tts.voices.orEmpty().filter { it.locale.language == Locale.CHINESE.language &&
            !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
        }.sortedWith(compareBy({ it.locale.country != "CN" }, { it.name }))
        check(voices.isNotEmpty())
        val selection = policeVoices.keys.indexOf(config.policeSpeechVoice).coerceAtLeast(0)
        check(tts.setVoice(voices[selection % voices.size]) == TextToSpeech.SUCCESS)
        check(tts.setSpeechRate(1f + config.policeSpeechRate.coerceIn(-40f, 60f) / 100f) == TextToSpeech.SUCCESS)
        val id = "police-${++sequence}"
        val result = CompletableDeferred<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { if (utteranceId == id) result.complete(true) }
            override fun onError(utteranceId: String?) { if (utteranceId == id) result.complete(false) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == id) result.complete(false)
            }
        })
        try {
            check(tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS)
            check(result.await() && file.length() > 0)
        } finally {
            if (!result.isCompleted) tts.stop()
            tts.setOnUtteranceProgressListener(null)
        }
    }

    private suspend fun play(file: File, volume: Float, item: PoliceLine) {
        val player = MediaPlayer()
        try {
            suspendCancellableCoroutine<Unit> { callback ->
                player.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                player.setDataSource(file.absolutePath)
                val v = volume.coerceIn(0f, 1f)
                player.setVolume(v, v)
                player.setOnPreparedListener {
                    if (callback.isActive) {
                        if (queue.expired(item, SystemClock.elapsedRealtime())) {
                            callback.resume(Unit)
                        } else try {
                            it.start()
                        } catch (e: IllegalStateException) {
                            callback.resumeWithException(e)
                        }
                    }
                }
                player.setOnCompletionListener { if (callback.isActive) callback.resume(Unit) }
                player.setOnErrorListener { _, _, _ ->
                    if (callback.isActive) callback.resume(Unit)
                    true
                }
                player.prepareAsync()
            }
        } finally {
            player.release()
        }
    }

    fun release() {
        scope.cancel()
        local?.shutdown()
        queue.clear()
    }
}
