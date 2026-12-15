#include "fp_index.hpp"
#include "recognition_session.hpp"

#include <android/log.h>
#include <exception>
#include <jni.h>
#include <memory>
#include <string>
#include <vector>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "GameSubNative", __VA_ARGS__)

namespace {
using IndexHandle = std::shared_ptr<gamesub::FpIndex>;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeOpenIndex(
    JNIEnv* env, jobject /*thiz*/, jstring jpath) {
    try {
        const char* path = env->GetStringUTFChars(jpath, nullptr);
        if (!path) return 0;
        auto idx = std::make_shared<gamesub::FpIndex>();
        std::string err;
        const bool ok = idx->open(path, err);
        env->ReleaseStringUTFChars(jpath, path);
        if (!ok) {
            LOGE("nativeOpenIndex failed: %s", err.c_str());
            return 0;
        }
        return reinterpret_cast<jlong>(new IndexHandle(std::move(idx)));
    } catch (const std::exception& e) {
        LOGE("nativeOpenIndex exception: %s", e.what());
        return 0;
    } catch (...) {
        LOGE("nativeOpenIndex unknown exception");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeSetTrackDurations(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jdoubleArray jdurations) {
    if (!handle || !jdurations) return;
    auto* idx = reinterpret_cast<IndexHandle*>(handle);
    const jsize len = env->GetArrayLength(jdurations);
    std::vector<double> durs(static_cast<size_t>(len));
    env->GetDoubleArrayRegion(jdurations, 0, len, durs.data());
    (*idx)->set_track_durations(std::move(durs));
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeCloseIndex(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete reinterpret_cast<IndexHandle*>(handle);
}

JNIEXPORT jlong JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeCreateSession(
    JNIEnv* env, jobject /*thiz*/, jlongArray jindex_handles, jint input_sample_rate) {
    try {
        std::vector<std::shared_ptr<gamesub::FpIndex>> indices;
        if (jindex_handles) {
            const jsize len = env->GetArrayLength(jindex_handles);
            if (len > 0) {
                std::vector<jlong> handles(static_cast<size_t>(len));
                env->GetLongArrayRegion(jindex_handles, 0, len, handles.data());
                indices.reserve(static_cast<size_t>(len));
                for (jlong h : handles) {
                    if (h) indices.push_back(*reinterpret_cast<IndexHandle*>(h));
                }
            }
        }
        auto* sess = new gamesub::RecognitionSession(std::move(indices), static_cast<int>(input_sample_rate));
        return reinterpret_cast<jlong>(sess);
    } catch (const std::exception& e) {
        LOGE("nativeCreateSession exception: %s", e.what());
        return 0;
    } catch (...) {
        LOGE("nativeCreateSession unknown exception");
        return 0;
    }
}

JNIEXPORT jlong JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeCreateSessionEx(
    JNIEnv* env, jobject /*thiz*/, jlongArray jindex_handles, jintArray jlib_roles,
    jint input_sample_rate, jint channels) {
    try {
        std::vector<std::shared_ptr<gamesub::FpIndex>> indices;
        std::vector<int> roles;
        if (jindex_handles) {
            const jsize len = env->GetArrayLength(jindex_handles);
            if (len > 0) {
                std::vector<jlong> handles(static_cast<size_t>(len));
                env->GetLongArrayRegion(jindex_handles, 0, len, handles.data());
                std::vector<jint> rbuf(static_cast<size_t>(len), 0);
                if (jlib_roles && env->GetArrayLength(jlib_roles) == len) {
                    env->GetIntArrayRegion(jlib_roles, 0, len, rbuf.data());
                }
                indices.reserve(static_cast<size_t>(len));
                roles.reserve(static_cast<size_t>(len));
                for (jsize i = 0; i < len; ++i) {
                    if (handles[static_cast<size_t>(i)]) {
                        indices.push_back(*reinterpret_cast<IndexHandle*>(handles[static_cast<size_t>(i)]));
                        roles.push_back(static_cast<int>(rbuf[static_cast<size_t>(i)]));
                    }
                }
            }
        }
        auto* sess = new gamesub::RecognitionSession(
            std::move(indices),
            static_cast<int>(input_sample_rate),
            static_cast<int>(channels),
            std::move(roles));
        return reinterpret_cast<jlong>(sess);
    } catch (const std::exception& e) {
        LOGE("nativeCreateSessionEx exception: %s", e.what());
        return 0;
    } catch (...) {
        LOGE("nativeCreateSessionEx unknown exception");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeDestroySession(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle) {
    delete reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeConfigure(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle,
    jdouble silence_db, jint min_votes, jdouble margin, jdouble mic_gain, jdouble broadcast_coast) {
    if (!session_handle) return;
    reinterpret_cast<gamesub::RecognitionSession*>(session_handle)
        ->configure(silence_db, min_votes, margin, mic_gain, broadcast_coast);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeConfigureAdvanced(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle,
    jint sensitivity_mode, jint mic_policy) {
    if (!session_handle) return;
    reinterpret_cast<gamesub::RecognitionSession*>(session_handle)
        ->configure_advanced(static_cast<int>(sensitivity_mode), static_cast<int>(mic_policy));
}

JNIEXPORT jboolean JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeAttachPolicePack(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle,
    jstring jfp_path, jstring jpack_dir, jdoubleArray jdurations, jint police_lib_index) {
    if (!session_handle || !jfp_path || !jpack_dir || !jdurations) return JNI_FALSE;
    try {
        auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
        const char* fp_path = env->GetStringUTFChars(jfp_path, nullptr);
        const char* pack_dir = env->GetStringUTFChars(jpack_dir, nullptr);
        const jsize len = env->GetArrayLength(jdurations);
        std::vector<double> durs(static_cast<size_t>(len));
        env->GetDoubleArrayRegion(jdurations, 0, len, durs.data());
        std::string err;
        const bool ok = sess->attach_police(
            fp_path ? fp_path : "",
            pack_dir ? pack_dir : "",
            durs,
            static_cast<uint32_t>(police_lib_index),
            err);
        if (fp_path) env->ReleaseStringUTFChars(jfp_path, fp_path);
        if (pack_dir) env->ReleaseStringUTFChars(jpack_dir, pack_dir);
        if (!ok) {
            LOGE("nativeAttachPolicePack failed: %s", err.c_str());
        }
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("nativeAttachPolicePack exception: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("nativeAttachPolicePack unknown exception");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeAttachNpcConversations(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jstring jconv_path) {
    if (!session_handle || !jconv_path) return JNI_FALSE;
    try {
        auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
        const char* conv_path = env->GetStringUTFChars(jconv_path, nullptr);
        std::string err;
        const bool ok = sess->attach_npc_conversations(conv_path ? conv_path : "", err);
        if (conv_path) env->ReleaseStringUTFChars(jconv_path, conv_path);
        if (!ok) {
            LOGE("nativeAttachNpcConversations failed: %s", err.c_str());
        }
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("nativeAttachNpcConversations exception: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("nativeAttachNpcConversations unknown exception");
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeSetPoliceEnabled(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle, jboolean enabled) {
    if (!session_handle) return;
    reinterpret_cast<gamesub::RecognitionSession*>(session_handle)->set_police_enabled(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeReset(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle) {
    if (!session_handle) return;
    reinterpret_cast<gamesub::RecognitionSession*>(session_handle)->reset();
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativePushPcm16(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jshortArray jpcm, jint count) {
    if (!session_handle || !jpcm || count <= 0) return;
    auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
    jshort* ptr = static_cast<jshort*>(env->GetPrimitiveArrayCritical(jpcm, nullptr));
    if (ptr) {
        sess->push_pcm16(reinterpret_cast<const int16_t*>(ptr), static_cast<size_t>(count));
        env->ReleasePrimitiveArrayCritical(jpcm, ptr, JNI_ABORT);
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativePushInterleavedPcm16(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jshortArray jpcm, jint frames) {
    if (!session_handle || !jpcm || frames <= 0) return;
    try {
        auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
        jshort* ptr = static_cast<jshort*>(env->GetPrimitiveArrayCritical(jpcm, nullptr));
        if (ptr) {
            sess->push_interleaved_pcm16(reinterpret_cast<const int16_t*>(ptr), static_cast<size_t>(frames));
            env->ReleasePrimitiveArrayCritical(jpcm, ptr, JNI_ABORT);
        }
    } catch (const std::exception& e) {
        LOGE("nativePushInterleavedPcm16 exception: %s", e.what());
    } catch (...) {
        LOGE("nativePushInterleavedPcm16 unknown exception");
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativePushInterleavedFloat(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jfloatArray jpcm, jint frames) {
    if (!session_handle || !jpcm || frames <= 0) return;
    try {
        auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
        jfloat* ptr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jpcm, nullptr));
        if (ptr) {
            sess->push_interleaved_float(reinterpret_cast<const float*>(ptr), static_cast<size_t>(frames));
            env->ReleasePrimitiveArrayCritical(jpcm, ptr, JNI_ABORT);
        }
    } catch (const std::exception& e) {
        LOGE("nativePushInterleavedFloat exception: %s", e.what());
    } catch (...) {
        LOGE("nativePushInterleavedFloat unknown exception");
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeStep(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jdouble now_sec, jdoubleArray jout) {
    if (!session_handle || !jout) return;
    try {
        auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
        const auto snap = sess->step(now_sec);
        const jsize cap = env->GetArrayLength(jout);
        double out[24] = {
            static_cast<double>(snap.state),               // 0
            static_cast<double>(snap.track_n),             // 1
            snap.pos_sec,                                  // 2
            snap.confidence,                               // 3
            static_cast<double>(snap.votes),               // 4
            snap.level_db,                                 // 5
            snap.match_ms,                                 // 6
            static_cast<double>(snap.revision),            // 7
            static_cast<double>(snap.lib_index),           // 8
            static_cast<double>(snap.active_domain),       // 9
            static_cast<double>(snap.match_stage),         // 10
            static_cast<double>(snap.hit_view_id),         // 11
            static_cast<double>(snap.effective_channels),  // 12
            static_cast<double>(snap.physical_channels),   // 13
            snap.fake_stereo ? 1.0 : 0.0,                  // 14
            snap.tau_samples,                              // 15
            snap.tau_ms,                                   // 16
            snap.coherence,                                // 17
            snap.voice_snr_db,                             // 18
            snap.step_ema_ms,                              // 19
            static_cast<double>(snap.throttle_level),      // 20
            static_cast<double>(snap.worker_threads),      // 21
            snap.ctx_active ? 1.0 : 0.0,                   // 22
            static_cast<double>(snap.ctx_slot)             // 23
        };
        const jsize n = std::min<jsize>(cap, 24);
        env->SetDoubleArrayRegion(jout, 0, n, out);
    } catch (const std::exception& e) {
        LOGE("nativeStep exception: %s", e.what());
    } catch (...) {
        LOGE("nativeStep unknown exception");
    }
}

JNIEXPORT jstring JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeDrainDebugReport(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle) {
    if (!session_handle) return env->NewStringUTF("");
    try {
        const std::string report = reinterpret_cast<gamesub::RecognitionSession*>(session_handle)->drain_debug_report();
        return env->NewStringUTF(report.c_str());
    } catch (const std::exception& e) {
        LOGE("nativeDrainDebugReport exception: %s", e.what());
        return env->NewStringUTF("");
    } catch (...) {
        return env->NewStringUTF("");
    }
}

} // extern "C"
