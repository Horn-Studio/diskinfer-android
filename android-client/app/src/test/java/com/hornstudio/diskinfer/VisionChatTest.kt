package com.hornstudio.diskinfer

import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.engine.visionUpload
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VisionChatTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun imageOnlyTargetsCurrentUserNotEarlierQuestion() {
        val messages = listOf(
            StoredMessage(1, "user", "旧问题", imagePath = "old.jpg"),
            StoredMessage(2, "assistant", "旧回复"),
            StoredMessage(3, "user", "", imagePath = "new.jpg"),
            StoredMessage(4, "assistant", ""),
        )
        val turns = buildChatHistory(messages, 3, "系统")
        assertEquals(listOf("系统", "旧问题", "旧回复", ""), turns.map { it.content })
        assertNull(turns[1].imagePath)
        assertEquals("new.jpg", turns.last().imagePath)
    }

    @Test fun textFollowupDoesNotResendOldImage() {
        val messages = listOf(StoredMessage(1, "user", "", imagePath = "old.jpg"), StoredMessage(3, "user", "后续"))
        val turn = buildChatHistory(messages, 3, "").single()
        assertEquals("后续", turn.content)
        assertNull(turn.imagePath)
    }

    @Test fun imageOnlyWireFormatAndBase64Padding() {
        val file = tmp.newFile("image.jpg")
        for (size in listOf(1, 2, 3, 32771)) {
            val bytes = ByteArray(size) { it.toByte() }
            file.writeBytes(bytes)
            val request = visionUpload("""{"stream":true}""", "[]", null, file)
            val out = ByteArrayOutputStream()
            request.writeTo(out)
            val base64 = Base64.getEncoder().encodeToString(bytes)
            assertEquals(out.size().toLong(), request.length)
            assertEquals("""{"stream":true,"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,$base64"}}]}]}""", out.toString("UTF-8"))
        }
    }

    @Test fun mixedContentKeepsEarlierMessagesAndEscaping() {
        val file = tmp.newFile("image.jpg").apply { writeBytes(byteArrayOf(1)) }
        val request = visionUpload("""{"stream":true}""", """[{"role":"system","content":"系统"}]""", "\"说明\\n\"", file)
        val out = ByteArrayOutputStream()
        request.writeTo(out)
        assertEquals(out.size().toLong(), request.length)
        assertEquals("""{"stream":true,"messages":[{"role":"system","content":"系统"},{"role":"user","content":[{"type":"text","text":"说明\n"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AQ=="}}]}]}""", out.toString("UTF-8"))
    }
}
