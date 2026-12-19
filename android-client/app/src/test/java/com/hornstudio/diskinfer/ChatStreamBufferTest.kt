package com.hornstudio.diskinfer

import org.junit.Assert.*
import org.junit.Test

class ChatStreamBufferTest {
    @Test fun splitAtEveryMarkerBoundary() {
        for (marker in listOf("</think>", "<|end_of_thinking|>")) {
            for (k in 0 until marker.length) {
                val b = ChatStreamBuffer(true, true)
                b.append(" 思考 " + marker.take(k))
                b.drain()
                b.append(marker.drop(k) + "\n")
                assertEquals("" to "思考", b.drain())
                b.append("  正文")
                b.append("  保留缩进")
                assertEquals("正文  保留缩进" to null, b.drain())
            }
        }
    }

    @Test fun noMarkerAndStop() {
        val b = ChatStreamBuffer(true, false)
        assertTrue(b.append("直"))
        assertEquals("直" to null, b.drain())
        assertTrue(b.append("接"))
        assertFalse(b.append("回答"))
        assertEquals("直接回答" to null, b.drain())
        assertNull(b.drain())
    }

    @Test fun hideInlineThinking() {
        val b = ChatStreamBuffer(true, false)
        b.append("推理</think>正文")
        assertEquals("正文" to null, b.drain())
    }

    @Test fun separateChannelsAndLiteralMarkers() {
        val b = ChatStreamBuffer(false, true)
        b.append("分析", true)
        b.append("原样</think>")
        assertEquals("原样</think>" to "分析", b.drain())
        b.append("完成", true)
        assertEquals(null to "分析完成", b.drain())
    }

    @Test fun longBurstSchedulesOnlyOneUpdate() {
        val b = ChatStreamBuffer(true, true)
        repeat(10000) { assertEquals(it == 0, b.append("长文本")) }
        assertEquals("长文本".repeat(10000), b.drain()?.first)
    }
}
