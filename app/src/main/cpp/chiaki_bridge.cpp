#include "chiaki_bridge.h"
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <pthread.h>
#ifdef GAMESUB_HAS_CHIAKI
#include "recognition_session.hpp"
#include <chiaki/session.h>
#include <chiaki/log.h>
#include <chiaki/audio.h>
#include <chiaki/audioreceiver.h>
#include <chiaki/regist.h>
#include <chiaki/base64.h>
#include <opus/opus.h>
namespace {
ChiakiLog gs_log;
pthread_once_t gs_lib_once = PTHREAD_ONCE_INIT;
int gs_lib_rc = -1;
void gs_lib_init_fn() { gs_lib_rc = static_cast<int>(chiaki_lib_init()); }
std::mutex gs_ctrl_mutex;
ChiakiSession gs_session;
std::atomic<bool> gs_session_live{false};
void *gs_ev_user = nullptr;
std::atomic<gs_event_cb> gs_ev{nullptr};
std::atomic<int> gs_audio_frames{0};
std::atomic<gamesub::RecognitionSession *> gs_engine{nullptr};
/* Opus 解码状态仅由 chiaki 音频回调线程访问；disconnect 在 join 后销毁 */
OpusDecoder *gs_opus = nullptr;
int gs_opus_rate = 0, gs_opus_channels = 0;
int16_t gs_pcm[8192 * 8];
float gs_mono[8192];
void gs_audio_header_cb(ChiakiAudioHeader *header, void *user) {
    (void)user; if (!header) return;
    /* 识别引擎固定工作在 48 kHz 单声道；Opus 原生支持将任意码流解码为 48 kHz */
    constexpr int kTargetRate = 48000;
    const int raw_ch = static_cast<int>(header->channels);
    const int ch = std::clamp(raw_ch > 0 ? raw_ch : 2, 1, 8);
    if (gs_opus && gs_opus_rate == kTargetRate && gs_opus_channels == ch) return;
    if (gs_opus) { opus_decoder_destroy(gs_opus); gs_opus = nullptr; gs_opus_rate = 0; gs_opus_channels = 0; }
    int err = 0; gs_opus = opus_decoder_create(kTargetRate, ch, &err);
    if (gs_opus && err == OPUS_OK) { gs_opus_rate = kTargetRate; gs_opus_channels = ch; }
    else { if (gs_opus) opus_decoder_destroy(gs_opus); gs_opus = nullptr; }
}
/* buf 里是 Opus 编码帧；支持 1..8 声道下混为单声道后推给识别引擎 */
void gs_audio_frame_cb(uint8_t *buf, size_t buf_size, void *user) {
    (void)user; gs_audio_frames.fetch_add(1, std::memory_order_relaxed);
    if (!gs_opus || !buf || buf_size == 0) return;
    const int ch = std::clamp(gs_opus_channels > 0 ? gs_opus_channels : 2, 1, 8);
    const int max_samples = 8192;
    const int samples = opus_decode(gs_opus, buf, static_cast<opus_int32>(buf_size), gs_pcm, max_samples, 0); if (samples <= 0) return;
    const int n = samples < 8192 ? samples : 8192;
    const float inv = 1.0f / (static_cast<float>(ch) * 32768.0f);
    for (int i = 0; i < n; i++) {
        float sum = 0.0f;
        for (int c = 0; c < ch; ++c) sum += static_cast<float>(gs_pcm[i * ch + c]);
        gs_mono[i] = sum * inv;
    }
    /* 原子读取引擎指针：disconnect 会先置空，避免继续往已销毁的会话推帧 */
    if (gamesub::RecognitionSession *engine = gs_engine.load(std::memory_order_acquire)) engine->push_interleaved_float(gs_mono, static_cast<size_t>(n));
}
void gs_session_event_cb(ChiakiEvent *event, void *user) {
    (void)user;
    gs_event_cb cb = gs_ev.load(std::memory_order_acquire); if (!cb || !event) return;
    char quit_buf[256];
    const char *text = "会话事件";
    switch (event->type) {
    case CHIAKI_EVENT_CONNECTED: text = "已连接"; break;
    case CHIAKI_EVENT_QUIT: {
        const char *reason = chiaki_quit_reason_string(event->quit.reason);
        const char *detail = (event->quit.reason_str && event->quit.reason_str[0]) ? event->quit.reason_str : nullptr;
        if (detail) std::snprintf(quit_buf, sizeof(quit_buf), "会话结束: %s (%s)", reason ? reason : "unknown", detail);
        else std::snprintf(quit_buf, sizeof(quit_buf), "会话结束: %s", reason ? reason : "unknown");
        text = quit_buf;
        break;
    }
    case CHIAKI_EVENT_LOGIN_PIN_REQUEST: text = "需要配对码"; break;
    case CHIAKI_EVENT_RUMBLE: case CHIAKI_EVENT_TRIGGER_EFFECTS: case CHIAKI_EVENT_MOTION_RESET:
    case CHIAKI_EVENT_LED_COLOR: case CHIAKI_EVENT_HAPTIC_INTENSITY: case CHIAKI_EVENT_VIDEO_FEC_FAILURE:
    case CHIAKI_EVENT_PLAYER_INDEX: case CHIAKI_EVENT_TRIGGER_INTENSITY: case CHIAKI_EVENT_NICKNAME_RECEIVED:
    case CHIAKI_EVENT_KEYBOARD_OPEN: case CHIAKI_EVENT_KEYBOARD_TEXT_CHANGE: case CHIAKI_EVENT_KEYBOARD_REMOTE_CLOSE:
        return; /* 仅音频串流，忽略手柄/视频/UI噪声事件 */
    default: break;
    }
    cb(static_cast<int>(event->type), text, gs_ev_user);
}
void gs_sanitize_base64(const char *src, char *dst, size_t dst_len) {
    size_t j = 0;
    for (size_t i = 0; src && src[i] && j + 1 < dst_len; i++) {
        const unsigned char c0 = static_cast<unsigned char>(src[i]);
        if (c0 == ' ' || c0 == '\t' || c0 == '\r' || c0 == '\n') continue;
        if (c0 == 0xE3 && src[i + 1] && src[i + 2] &&
            static_cast<unsigned char>(src[i + 1]) == 0x80 &&
            static_cast<unsigned char>(src[i + 2]) == 0x80) {
            i += 2;
            continue;
        }
        dst[j++] = src[i];
    }
    dst[j] = '\0';
}
int hex_to_bytes(const char *hex, uint8_t *out, size_t out_len) {
    if (!hex) return -1;
    const size_t n = std::strlen(hex);
    if (n % 2 != 0 || n / 2 > out_len) return -1;
    for (size_t i = 0; i < n / 2; i++) {
        unsigned v = 0;
        if (std::sscanf(hex + i * 2, "%2x", &v) != 1) return -1;
        out[i] = static_cast<uint8_t>(v);
    }
    return static_cast<int>(n / 2);
}
template <size_t N>
void to_hex(const void *in, char (&out)[N * 2 + 1]) {
    const uint8_t *p = static_cast<const uint8_t *>(in);
    for (size_t i = 0; i < N; i++) std::snprintf(out + i * 2, 3, "%02x", p[i]);
}
void *gs_reg_user = nullptr;
std::atomic<gs_regist_cb> gs_reg_cb{nullptr};
ChiakiRegist gs_regist;
std::atomic<bool> gs_regist_live{false};
void stop_regist_locked() {
    if (gs_regist_live.exchange(false, std::memory_order_acq_rel)) {
        gs_reg_cb.store(nullptr, std::memory_order_release);
        chiaki_regist_stop(&gs_regist);
        chiaki_regist_fini(&gs_regist);
    }
}
void disconnect_session_locked() {
    if (!gs_session_live.exchange(false, std::memory_order_acq_rel)) return;
    gs_engine.store(nullptr, std::memory_order_release); /* 先切断音频去处，避免回调继续推帧 */
    gs_ev.store(nullptr, std::memory_order_release);
    chiaki_session_stop(&gs_session);
    chiaki_session_join(&gs_session); /* 必须等线程真正退出再 fini，否则 use-after-free */
    chiaki_session_fini(&gs_session);
    if (gs_opus) { opus_decoder_destroy(gs_opus); gs_opus = nullptr; }
    gs_opus_rate = 0;
    gs_opus_channels = 0;
}
void gs_regist_event_cb(ChiakiRegistEvent *event, void *user) {
    (void)user;
    gs_regist_cb cb = gs_reg_cb.load(std::memory_order_acquire); if (!event || !cb) return;
    ChiakiRegisteredHost *host = event->type == CHIAKI_REGIST_EVENT_TYPE_FINISHED_SUCCESS ? event->registered_host : nullptr;
    if (!host) { cb(event->type == CHIAKI_REGIST_EVENT_TYPE_FINISHED_FAILED ? 0 : -1, "", "", "", gs_reg_user); return; }
    char key_hex[CHIAKI_SESSION_AUTH_SIZE * 2 + 1] = {0}, morning_hex[0x10 * 2 + 1] = {0};
    to_hex<CHIAKI_SESSION_AUTH_SIZE>(host->rp_regist_key, key_hex); to_hex<0x10>(host->rp_key, morning_hex);
    cb(1, key_hex, morning_hex, host->server_nickname, gs_reg_user);
}
}  // namespace
extern "C" {
int gs_chiaki_linked(void) { return 1; }
int gs_chiaki_connect(const char *host, const char *regist_key_hex, const char *morning_hex, gs_event_cb cb, void *user) {
    std::lock_guard<std::mutex> lock(gs_ctrl_mutex);
    pthread_once(&gs_lib_once, gs_lib_init_fn);
    stop_regist_locked();
    disconnect_session_locked();
    if (!host || !*host) return -1;
    chiaki_log_init(&gs_log, CHIAKI_LOG_ERROR, nullptr, nullptr);
    ChiakiConnectInfo info = {};
    info.ps5 = true;
    info.host = host;
    info.video_profile_auto_downgrade = true;
    info.audio_video_disabled = CHIAKI_VIDEO_DISABLED; /* 音频-only：告诉主机不要发视频流 */
    info.enable_dualsense = false; info.auto_regist = false;
    if (regist_key_hex && *regist_key_hex &&
        hex_to_bytes(regist_key_hex, reinterpret_cast<uint8_t *>(info.regist_key), sizeof(info.regist_key)) != CHIAKI_SESSION_AUTH_SIZE) return -2;
    if (morning_hex && *morning_hex &&
        hex_to_bytes(morning_hex, reinterpret_cast<uint8_t *>(info.morning), sizeof(info.morning)) < 0) return -6;
    if (chiaki_session_init(&gs_session, &info, &gs_log) != CHIAKI_ERR_SUCCESS) return -3;
    gs_ev_user = user; gs_ev.store(cb, std::memory_order_release);
    if (cb) chiaki_session_set_event_cb(&gs_session, gs_session_event_cb, nullptr);
    ChiakiAudioSink sink = {};
    sink.header_cb = gs_audio_header_cb;
    sink.frame_cb = gs_audio_frame_cb;
    gs_audio_frames.store(0, std::memory_order_relaxed); chiaki_session_set_audio_sink(&gs_session, &sink);
    if (chiaki_session_start(&gs_session) != CHIAKI_ERR_SUCCESS) { gs_ev.store(nullptr, std::memory_order_release); chiaki_session_fini(&gs_session); return -4; }
    gs_session_live.store(true, std::memory_order_release);
    return 0;
}
int gs_chiaki_register(const char *host, const char *psn_online_id, const char *pin, gs_regist_cb cb, void *user) {
    std::lock_guard<std::mutex> lock(gs_ctrl_mutex);
    stop_regist_locked();
    if (!psn_online_id || !*psn_online_id || !pin || !*pin) return -1;
    pthread_once(&gs_lib_once, gs_lib_init_fn); chiaki_log_init(&gs_log, CHIAKI_LOG_ERROR, nullptr, nullptr); gs_reg_user = user;
    gs_reg_cb.store(cb, std::memory_order_release);
    ChiakiRegistInfo info = {};
    info.target = CHIAKI_TARGET_PS5_1;
    info.host = host && *host ? host : nullptr;
    info.broadcast = info.host == nullptr;
    const uint32_t pin_value = static_cast<uint32_t>(std::strtoul(pin, nullptr, 10));
    info.pin = pin_value; info.console_pin = pin_value;
    char cleaned[256];
    gs_sanitize_base64(psn_online_id, cleaned, sizeof(cleaned));
    size_t account_id_size = sizeof(info.psn_account_id);
    if (chiaki_base64_decode(cleaned, std::strlen(cleaned), info.psn_account_id, &account_id_size) != CHIAKI_ERR_SUCCESS ||
        account_id_size != CHIAKI_PSN_ACCOUNT_ID_SIZE) return -7; /* PS5 必须用 Account-ID */
    info.psn_online_id = nullptr;
    if (chiaki_regist_start(&gs_regist, &gs_log, &info, gs_regist_event_cb, nullptr) != CHIAKI_ERR_SUCCESS) return -2;
    gs_regist_live.store(true, std::memory_order_release);
    return 0;
}
void gs_chiaki_disconnect(void) {
    std::lock_guard<std::mutex> lock(gs_ctrl_mutex);
    stop_regist_locked();
    disconnect_session_locked();
}
void gs_chiaki_set_engine(void *engine_session) {
    gs_engine.store(static_cast<gamesub::RecognitionSession *>(engine_session), std::memory_order_release);
}
int gs_chiaki_audio_frames(void) { return gs_audio_frames.load(std::memory_order_relaxed); }
}  // extern "C"
#else /* GAMESUB_HAS_CHIAKI 未定义：未链接 chiaki 依赖时提供安全默认值 */
extern "C" {
int gs_chiaki_linked(void) { return 0; }
int gs_chiaki_connect(const char *, const char *, const char *, gs_event_cb, void *) { return -5; }
int gs_chiaki_register(const char *, const char *, const char *, gs_regist_cb, void *) { return -5; }
void gs_chiaki_disconnect(void) {}
void gs_chiaki_set_engine(void *) {}
int gs_chiaki_audio_frames(void) { return 0; }
}  // extern "C"
#endif /* GAMESUB_HAS_CHIAKI */
