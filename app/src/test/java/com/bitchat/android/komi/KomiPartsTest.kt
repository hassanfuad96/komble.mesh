package com.bitchat.android.komi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KomiPartsTest {
    @Test
    fun shortMessagesGoAsTheyAre() {
        val wire = KomiLink.PREFIX + """{"t":"say","text":"hi"}"""
        assertEquals(listOf(wire), KomiParts.split(wire))
    }

    @Test
    fun longMessagesGoInPartsThatFitAndJoinInAnyOrder() {
        val text = "Hi! Today we submitted to AppWorks, Genesia — and emailed ✅ 中文 ".repeat(12)
        val wire = KomiLink.PREFIX + """{"t":"say","text":"$text"}"""
        val parts = KomiParts.split(wire, id = "ab12")
        assertTrue(parts.size > 1)
        parts.forEach { assertTrue(it.toByteArray(Charsets.UTF_8).size <= KomiParts.MAX_WIRE_BYTES) }
        val shuffled = parts.reversed()
        shuffled.dropLast(1).forEach { assertNull(KomiParts.join("peer1", it)) }
        assertEquals(wire, KomiParts.join("peer1", shuffled.last()))
    }

    @Test
    fun partsFromDifferentPhonesDontMix() {
        val wire = KomiLink.PREFIX + """{"t":"say","text":"${"x".repeat(600)}"}"""
        val parts = KomiParts.split(wire, id = "cd34")
        parts.dropLast(1).forEach { KomiParts.join("peerA", it) }
        assertNull(KomiParts.join("peerB", parts.last()))
    }
}
