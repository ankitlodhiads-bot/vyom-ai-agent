package com.vyom.agent

import com.vyom.agent.core.LocalCommandParser
import com.vyom.agent.core.VyomConversationMemory
import com.vyom.agent.model.AgentAction
import com.vyom.agent.service.WakeWordMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VyomExtensionsTest {

    @Test
    fun matchesEnglishHindiAndHinglishWakeWords() {
        val oneShot = WakeWordMatcher.match("Hey Vyom torch jalao")
        assertTrue(oneShot.matched)
        assertEquals("hey vyom", oneShot.wakePhrase)
        assertEquals("torch jalao", oneShot.trailingCommand)

        val hindiOneShot = WakeWordMatcher.match("सुनो व्योम, मम्मी को कॉल करो")
        assertTrue(hindiOneShot.matched)
        assertEquals("सुनो व्योम", hindiOneShot.wakePhrase)
        assertEquals("मम्मी को कॉल करो", hindiOneShot.trailingCommand)

        val bareWake = WakeWordMatcher.match("OK Vyom")
        assertTrue(bareWake.matched)
        assertNull(bareWake.trailingCommand)

        val miss = WakeWordMatcher.match("turn on bluetooth")
        assertFalse(miss.matched)
    }

    @Test
    fun supportsCustomWakePhraseList() {
        val custom = "sathi, mitra, hey boss"
        val res = WakeWordMatcher.match("Sathi open YouTube", custom)
        assertTrue(res.matched)
        assertEquals("sathi", res.wakePhrase)
        assertEquals("open YouTube", res.trailingCommand)

        val miss = WakeWordMatcher.match("Hey Vyom open maps", custom)
        assertFalse(miss.matched)
    }

    @Test
    fun retainsMultiTurnConversationAndAlternatesRoles() {
        VyomConversationMemory.clear()
        val t0 = 1_000_000L

        VyomConversationMemory.recordExchange(
            "tumne mera 9 baje ka alarm set kiya tha lekin wo baja hi nahi",
            "Shayad AM ka PM ho gaya hoga. Kya main abhi 9 AM ka alarm set karoon?",
            nowMs = t0
        )

        val history = VyomConversationMemory.buildHistoryWithCurrent("haan", nowMs = t0 + 5_000L)
        assertEquals(3, history.size)
        assertEquals("user", history[0].role)
        assertEquals("model", history[1].role)
        assertEquals("user", history[2].role)
        assertEquals("haan", history[2].text)

        // Expires after > 45 minutes of inactivity
        val stale = VyomConversationMemory.buildHistoryWithCurrent("light on", nowMs = t0 + 50 * 60_000L)
        assertEquals(1, stale.size)
        assertEquals("light on", stale[0].text)

        VyomConversationMemory.clear()
        assertEquals(0, VyomConversationMemory.size())
    }

    @Test
    fun doesNotAccidentallySetAlarmOnPastComplaint() {
        val complaint = LocalCommandParser.parse("tumne mera 9 baje ka alarm set kiya tha lekin wo baja hi nahi").action
        assertFalse(complaint is AgentAction.SetAlarm)

        val realAlarm = LocalCommandParser.parse("subah 9 baje alarm lagao").action
        assertTrue(realAlarm is AgentAction.SetAlarm)
    }
}
