package com.gtaviradio.subtitles.streaming

import com.gtaviradio.subtitles.engine.NativeEngine

/** chiaki-ng 音频-only 串流的 Kotlin 接入点。阻塞调用由调用方保证在后台线程执行。 */
object StreamingClient {
    private val engine = NativeEngine()
    val isLinked: Boolean get() = engine.nativeChiakiLinked()

    /** 注册 JNI 回调目标；传 null 可注销。 */
    fun setCallbacks(cb: ChiakiCallbacks?) = engine.nativeChiakiSetCallbacks(cb)

    fun connect(host: String, registKey: String, morning: String): Int = engine.nativeChiakiConnect(host, registKey, morning)

    /** 本地注册 PS5；requestId 原样随回调返回，用于丢弃过期注册结果。 */
    fun register(host: String, psnOnlineId: String, pin: String, requestId: Int): Int = engine.nativeChiakiRegister(host, psnOnlineId, pin, requestId)

    /** 断开会话：内部会 join chiaki 线程，调用方必须保证在后台线程执行。 */
    fun disconnect() = engine.nativeChiakiDisconnect()
    fun setEngine(sessionHandle: Long) = engine.nativeChiakiSetEngine(sessionHandle)
    fun audioFrames(): Int = engine.nativeChiakiAudioFrames()
}
