package com.gtaviradio.subtitles.streaming

import androidx.annotation.Keep

/** PS5 音频串流的连接阶段。 */
enum class StreamingPhase(val label: String) {
    UNAVAILABLE("未接入"), IDLE("待连接"), AUTHENTICATING("注册主机"), CONNECTING("建立会话"), STREAMING("串流中"), FAILED("失败")
}

/** JNI 层转发 chiaki 回调的目标接口，方法名与签名须与 engine_jni.cpp 保持一致。 */
@Keep
interface ChiakiCallbacks {
    @Keep fun onEvent(type: Int, text: String)
    @Keep fun onRegisterResult(requestId: Int, ok: Boolean, registKey: String, morning: String, nickname: String)
}
