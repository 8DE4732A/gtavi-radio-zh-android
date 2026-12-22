package com.gtaviradio.subtitles.tts

import org.junit.Assert.*
import org.junit.Test

class PoliceSpeechQueueTest {
    @Test fun filtersNonPoliceBlankAndDuplicateText() {
        val queue = PoliceSpeechQueue()
        assertFalse(queue.offer("npc", "测试一", 0))
        assertFalse(queue.offer("police", " ", 0))
        assertTrue(queue.offer("police", " 测试一 ", 0))
        assertFalse(queue.offer("police", "测试一", 100))
        assertEquals(PoliceLine("测试一", 0), queue.poll(100))
        assertNull(queue.poll(101))
    }

    @Test fun queueDropsOldestWhenFullAndUsesFifo() {
        val queue = PoliceSpeechQueue(limit = 2)
        queue.offer("police", "第一条", 1)
        queue.offer("police", "第二条", 2)
        queue.offer("police", "第三条", 3)
        assertEquals("第二条", queue.poll(4)?.text)
        assertEquals("第三条", queue.poll(4)?.text)
    }

    @Test fun dropsExpiredAndAllowsPreviouslyHeardCueAfterSilence() {
        val queue = PoliceSpeechQueue(expiryMs = 100, repeatMs = 200)
        queue.offer("police", "第一条", 0)
        assertNull(queue.poll(100))
        assertFalse(queue.offer("police", "第一条", 101))
        assertFalse(queue.offer("police", "第一条", 300))
        assertTrue(queue.offer("police", "第一条", 500))
        queue.clear()
        assertTrue(queue.offer("police", "第一条", 501))
    }
}
