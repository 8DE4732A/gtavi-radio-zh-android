package com.gtaviradio.subtitles.tts

internal data class PoliceLine(val text: String, val observedMs: Long)

internal class PoliceSpeechQueue(
    private val limit: Int = 4,
    private val expiryMs: Long = 7_000,
    private val repeatMs: Long = 12_000
) {
    private val lines = ArrayDeque<PoliceLine>()
    private val recent = mutableMapOf<String, Long>()

    @Synchronized fun offer(packId: String, text: String, now: Long): Boolean {
        if (packId != "police") return false
        val key = text.trim().replace(Regex("\\s+"), " ")
        if (key.isEmpty() || key.length > 500) return false
        recent.entries.removeAll { now - it.value >= repeatMs }
        if (key in recent) {
            recent[key] = now // Continuously tracked cues must not replay after the window.
            return false
        }
        recent[key] = now
        if (lines.size >= limit) lines.removeFirst()
        lines.addLast(PoliceLine(key, now))
        return true
    }

    @Synchronized fun poll(now: Long): PoliceLine? {
        while (lines.isNotEmpty()) {
            val item = lines.removeFirst()
            if (!expired(item, now)) return item
        }
        return null
    }

    fun expired(item: PoliceLine, now: Long) = now - item.observedMs >= expiryMs

    @Synchronized fun clear() {
        lines.clear()
        recent.clear()
    }
}
