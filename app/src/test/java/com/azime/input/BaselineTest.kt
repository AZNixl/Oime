package com.azime.input
import org.junit.Test
import org.junit.Assert.assertEquals
import com.azime.input.core.diag.Samples
import com.azime.input.core.ai.AiSession
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
class BaselineTest {
    @Test fun ring() {
        val s = Samples(100)
        assertEquals("0/-", s.summary())
        s.add(1000)
        for (i in 1L..100L) s.add(i)
        assertEquals("101/50/95/99", s.summary())
    }
    @Test fun punctuation() {
        assertEquals("a, b!", AiSession.normalizePunctuation("a，b！", "英文"))
        assertEquals("你好。", AiSession.normalizePunctuation("你好。", "中文"))
    }
    @Test fun selectionAndEmoji() {
        val old = AiSession.edit
        try {
            AiSession.edit = TextFieldValue("abc", TextRange(2,1))
            AiSession.insertAtCursor("🌱")
            assertEquals("a🌱c", AiSession.edit.text)
            AiSession.backspaceAtCursor()
            assertEquals("ac", AiSession.edit.text)
            assertEquals(1, AiSession.edit.selection.start)
        } finally { AiSession.edit = old }
    }
}
