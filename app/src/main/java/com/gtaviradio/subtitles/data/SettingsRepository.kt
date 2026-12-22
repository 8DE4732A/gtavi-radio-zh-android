package com.gtaviradio.subtitles.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "subtitle_settings")

enum class LanguageMode(val label: String) {
    BILINGUAL("中英双语"),
    ZH_ONLY("仅中文"),
    EN_ONLY("仅原文")
}

enum class SensitivityLevel(val code: Int, val label: String) {
    STANDARD(0, "标准省电"),
    BALANCED(1, "增强均衡"),
    EXTREME(2, "极限高敏")
}

enum class MicPolicyOption(val code: Int, val label: String) {
    AUTO_ADAPTIVE(0, "自动全兼容多麦阵列"),
    TOP_OR_BACK_ONLY(1, "仅顶/背部麦"),
    BOTTOM_ONLY(2, "仅底部主麦"),
    SAFE_MONO(3, "安全兼容单麦")
}

data class SubtitleSettings(
    val languageMode: LanguageMode = LanguageMode.BILINGUAL,
    val fontSizeSp: Float = 28f,
    val textColorArgb: Long = 0xFFFFFFFFL,
    val strokeEnabled: Boolean = true,
    val bgOpacity: Float = 0.55f,
    val verticalPosition: Float = 0.85f,
    val horizontalMarginDp: Float = 48f,
    val syncOffsetMs: Int = 0,
    val silenceDb: Float = -70f,
    val micGain: Float = 2.5f,
    val showStatusPill: Boolean = true,
    val enableRadio: Boolean = true,
    val enableMusic: Boolean = true,
    val enableNpc: Boolean = true,
    val enablePolice: Boolean = false,
    val sensitivityLevel: SensitivityLevel = SensitivityLevel.EXTREME,
    val micPolicy: MicPolicyOption = MicPolicyOption.AUTO_ADAPTIVE,
    val policeMinHoldSec: Float = 4.0f,
    val enableTypeColors: Boolean = true,
    val lanSubtitleAddress: String? = null,
    val policeSpeechEnabled: Boolean = false,
    val policeSpeechVoice: String = "zh-CN-XiaoxiaoNeural",
    val policeSpeechRate: Float = 0f,
    val policeSpeechVolume: Float = 0.85f,
    val policeSpeechEndpoint: String = "",
    val lanWebServerEnabled: Boolean = false
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val LANGUAGE_MODE = stringPreferencesKey("language_mode")
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val TEXT_COLOR = longPreferencesKey("text_color")
        val STROKE_ENABLED = booleanPreferencesKey("stroke_enabled")
        val BG_OPACITY = floatPreferencesKey("bg_opacity")
        val VERTICAL_POS = floatPreferencesKey("vertical_pos")
        val HORIZONTAL_MARGIN = floatPreferencesKey("horizontal_margin")
        val SYNC_OFFSET_MS = intPreferencesKey("sync_offset_ms")
        val SILENCE_DB = floatPreferencesKey("silence_db")
        val MIC_GAIN = floatPreferencesKey("mic_gain")
        val SHOW_STATUS_PILL = booleanPreferencesKey("show_status_pill")
        val ENABLE_RADIO = booleanPreferencesKey("enable_radio")
        val ENABLE_MUSIC = booleanPreferencesKey("enable_music")
        val ENABLE_NPC = booleanPreferencesKey("enable_npc")
        val ENABLE_POLICE = booleanPreferencesKey("enable_police")
        val SENSITIVITY_LEVEL = stringPreferencesKey("sensitivity_level")
        val MIC_POLICY = stringPreferencesKey("mic_policy")
        val POLICE_MIN_HOLD_SEC = floatPreferencesKey("police_min_hold_sec")
        val ENABLE_TYPE_COLORS = booleanPreferencesKey("enable_type_colors")
        val LAN_SUBTITLE_ADDRESS = stringPreferencesKey("lan_subtitle_address")
        val POLICE_SPEECH_ENABLED = booleanPreferencesKey("police_speech_enabled")
        val POLICE_SPEECH_VOICE = stringPreferencesKey("police_speech_voice")
        val POLICE_SPEECH_RATE = floatPreferencesKey("police_speech_rate")
        val POLICE_SPEECH_VOLUME = floatPreferencesKey("police_speech_volume")
        val POLICE_SPEECH_ENDPOINT = stringPreferencesKey("police_speech_endpoint")
        val LAN_WEB_SERVER_ENABLED = booleanPreferencesKey("lan_web_server_enabled")
    }

    val settingsFlow: Flow<SubtitleSettings> = context.dataStore.data.map { p ->
        val modeName = p[Keys.LANGUAGE_MODE] ?: LanguageMode.BILINGUAL.name
        val mode = runCatching { LanguageMode.valueOf(modeName) }.getOrDefault(LanguageMode.BILINGUAL)
        val sens = runCatching {
            SensitivityLevel.valueOf(p[Keys.SENSITIVITY_LEVEL] ?: SensitivityLevel.EXTREME.name)
        }.getOrDefault(SensitivityLevel.EXTREME)
        val micPol = runCatching {
            MicPolicyOption.valueOf(p[Keys.MIC_POLICY] ?: MicPolicyOption.AUTO_ADAPTIVE.name)
        }.getOrDefault(MicPolicyOption.AUTO_ADAPTIVE)
        SubtitleSettings(
            languageMode = mode,
            fontSizeSp = p[Keys.FONT_SIZE_SP] ?: 28f,
            textColorArgb = p[Keys.TEXT_COLOR] ?: 0xFFFFFFFFL,
            strokeEnabled = p[Keys.STROKE_ENABLED] ?: true,
            bgOpacity = p[Keys.BG_OPACITY] ?: 0.55f,
            verticalPosition = p[Keys.VERTICAL_POS] ?: 0.85f,
            horizontalMarginDp = p[Keys.HORIZONTAL_MARGIN] ?: 48f,
            syncOffsetMs = p[Keys.SYNC_OFFSET_MS] ?: 0,
            silenceDb = p[Keys.SILENCE_DB] ?: -70f,
            micGain = p[Keys.MIC_GAIN] ?: 2.5f,
            showStatusPill = p[Keys.SHOW_STATUS_PILL] ?: true,
            enableRadio = p[Keys.ENABLE_RADIO] ?: true,
            enableMusic = p[Keys.ENABLE_MUSIC] ?: true,
            enableNpc = p[Keys.ENABLE_NPC] ?: true,
            enablePolice = p[Keys.ENABLE_POLICE] ?: false,
            sensitivityLevel = sens,
            micPolicy = micPol,
            policeMinHoldSec = p[Keys.POLICE_MIN_HOLD_SEC] ?: 4.0f,
            enableTypeColors = p[Keys.ENABLE_TYPE_COLORS] ?: true,
            lanSubtitleAddress = p[Keys.LAN_SUBTITLE_ADDRESS],
            policeSpeechEnabled = p[Keys.POLICE_SPEECH_ENABLED] ?: false,
            policeSpeechVoice = p[Keys.POLICE_SPEECH_VOICE] ?: "zh-CN-XiaoxiaoNeural",
            policeSpeechRate = p[Keys.POLICE_SPEECH_RATE] ?: 0f,
            policeSpeechVolume = p[Keys.POLICE_SPEECH_VOLUME] ?: 0.85f,
            policeSpeechEndpoint = p[Keys.POLICE_SPEECH_ENDPOINT] ?: "",
            lanWebServerEnabled = p[Keys.LAN_WEB_SERVER_ENABLED] ?: false
        )
    }

    suspend fun update(transform: (SubtitleSettings) -> SubtitleSettings) {
        context.dataStore.edit { p ->
            val current = SubtitleSettings(
                languageMode = runCatching {
                    LanguageMode.valueOf(p[Keys.LANGUAGE_MODE] ?: LanguageMode.BILINGUAL.name)
                }.getOrDefault(LanguageMode.BILINGUAL),
                fontSizeSp = p[Keys.FONT_SIZE_SP] ?: 28f,
                textColorArgb = p[Keys.TEXT_COLOR] ?: 0xFFFFFFFFL,
                strokeEnabled = p[Keys.STROKE_ENABLED] ?: true,
                bgOpacity = p[Keys.BG_OPACITY] ?: 0.55f,
                verticalPosition = p[Keys.VERTICAL_POS] ?: 0.85f,
                horizontalMarginDp = p[Keys.HORIZONTAL_MARGIN] ?: 48f,
                syncOffsetMs = p[Keys.SYNC_OFFSET_MS] ?: 0,
                silenceDb = p[Keys.SILENCE_DB] ?: -70f,
                micGain = p[Keys.MIC_GAIN] ?: 2.5f,
                showStatusPill = p[Keys.SHOW_STATUS_PILL] ?: true,
                enableRadio = p[Keys.ENABLE_RADIO] ?: true,
                enableMusic = p[Keys.ENABLE_MUSIC] ?: true,
                enableNpc = p[Keys.ENABLE_NPC] ?: true,
                enablePolice = p[Keys.ENABLE_POLICE] ?: false,
                sensitivityLevel = runCatching {
                    SensitivityLevel.valueOf(p[Keys.SENSITIVITY_LEVEL] ?: SensitivityLevel.EXTREME.name)
                }.getOrDefault(SensitivityLevel.EXTREME),
                micPolicy = runCatching {
                    MicPolicyOption.valueOf(p[Keys.MIC_POLICY] ?: MicPolicyOption.AUTO_ADAPTIVE.name)
                }.getOrDefault(MicPolicyOption.AUTO_ADAPTIVE),
                policeMinHoldSec = p[Keys.POLICE_MIN_HOLD_SEC] ?: 4.0f,
                enableTypeColors = p[Keys.ENABLE_TYPE_COLORS] ?: true,
                lanSubtitleAddress = p[Keys.LAN_SUBTITLE_ADDRESS],
                policeSpeechEnabled = p[Keys.POLICE_SPEECH_ENABLED] ?: false,
                policeSpeechVoice = p[Keys.POLICE_SPEECH_VOICE] ?: "zh-CN-XiaoxiaoNeural",
                policeSpeechRate = p[Keys.POLICE_SPEECH_RATE] ?: 0f,
                policeSpeechVolume = p[Keys.POLICE_SPEECH_VOLUME] ?: 0.85f,
                policeSpeechEndpoint = p[Keys.POLICE_SPEECH_ENDPOINT] ?: "",
                lanWebServerEnabled = p[Keys.LAN_WEB_SERVER_ENABLED] ?: false
            )
            val next = transform(current)
            p[Keys.LANGUAGE_MODE] = next.languageMode.name
            p[Keys.FONT_SIZE_SP] = next.fontSizeSp
            p[Keys.TEXT_COLOR] = next.textColorArgb
            p[Keys.STROKE_ENABLED] = next.strokeEnabled
            p[Keys.BG_OPACITY] = next.bgOpacity
            p[Keys.VERTICAL_POS] = next.verticalPosition
            p[Keys.HORIZONTAL_MARGIN] = next.horizontalMarginDp
            p[Keys.SYNC_OFFSET_MS] = next.syncOffsetMs
            p[Keys.SILENCE_DB] = next.silenceDb
            p[Keys.MIC_GAIN] = next.micGain
            p[Keys.SHOW_STATUS_PILL] = next.showStatusPill
            p[Keys.ENABLE_RADIO] = next.enableRadio
            p[Keys.ENABLE_MUSIC] = next.enableMusic
            p[Keys.ENABLE_NPC] = next.enableNpc
            p[Keys.ENABLE_POLICE] = next.enablePolice
            p[Keys.SENSITIVITY_LEVEL] = next.sensitivityLevel.name
            p[Keys.MIC_POLICY] = next.micPolicy.name
            p[Keys.POLICE_MIN_HOLD_SEC] = next.policeMinHoldSec
            p[Keys.ENABLE_TYPE_COLORS] = next.enableTypeColors
            val lanAddress = next.lanSubtitleAddress
            if (lanAddress == null) p.remove(Keys.LAN_SUBTITLE_ADDRESS)
            else p[Keys.LAN_SUBTITLE_ADDRESS] = lanAddress
            p[Keys.POLICE_SPEECH_ENABLED] = next.policeSpeechEnabled
            p[Keys.POLICE_SPEECH_VOICE] = next.policeSpeechVoice
            p[Keys.POLICE_SPEECH_RATE] = next.policeSpeechRate
            p[Keys.POLICE_SPEECH_VOLUME] = next.policeSpeechVolume
            p[Keys.POLICE_SPEECH_ENDPOINT] = next.policeSpeechEndpoint
            p[Keys.LAN_WEB_SERVER_ENABLED] = next.lanWebServerEnabled
        }
    }
}
