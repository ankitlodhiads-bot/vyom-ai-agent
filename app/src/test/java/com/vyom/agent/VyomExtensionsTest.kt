package com.vyom.agent

import com.vyom.agent.core.LocalCommandParser
import com.vyom.agent.core.VyomConversationMemory
import com.vyom.agent.model.AgentAction
import com.vyom.agent.reminders.ReminderTimeParser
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
    fun supportsPhoneticWakeVariantsWithoutFalsePositives() {
        val byom = WakeWordMatcher.match("hey byom light on")
        assertTrue(byom.matched)
        assertEquals("light on", byom.trailingCommand)

        val hindiPhonetic = WakeWordMatcher.match("हे वियोम टॉर्च चालू करो")
        assertTrue(hindiPhonetic.matched)
        assertEquals("टॉर्च चालू करो", hindiPhonetic.trailingCommand)

        val viom = WakeWordMatcher.match("suno viom")
        assertTrue(viom.matched)
        assertNull(viom.trailingCommand)

        val okOm = WakeWordMatcher.match("ok om")
        assertTrue(okOm.matched)
        assertNull(okOm.trailingCommand)

        val falsePositive = WakeWordMatcher.match("axiom is a math concept")
        assertFalse(falsePositive.matched)
    }

    @Test
    fun parsesReminderTimesFromNaturalTitles() {
        assertEquals(9 to 0, ReminderTimeParser.extractHourMinute("9 am morning walk"))
        assertEquals(7 to 0, ReminderTimeParser.extractHourMinute("subah 7 baje medicine"))
        assertEquals(18 to 30, ReminderTimeParser.extractHourMinute("shaam 6:30 baje gym"))
        assertNull(ReminderTimeParser.extractHourMinute("Drink 3L water"))
        assertNull(ReminderTimeParser.extractHourMinute("Read 20 pages"))
        assertEquals("9:00 AM", ReminderTimeParser.format12h("09:00"))
        assertEquals("6:30 PM", ReminderTimeParser.format12h("18:30"))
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

    @Test
    fun personaVoiceAndPowerConfigAreSubtleAndDistinct() {
        val personas = com.vyom.agent.model.VyomPersona.entries
        assertEquals(5, personas.size)
        assertEquals(5, personas.map { it.powerTitle }.distinct().size)
        // Subtle natural voice tuning only (no extreme robotic pitch/speed shifts)
        personas.forEach { p ->
            assertTrue("${p.name} pitch out of subtle range", p.ttsPitch in 0.92f..1.08f)
            assertTrue("${p.name} rate out of subtle range", p.ttsRate in 0.92f..1.08f)
        }
    }

    @Test
    fun detectsEndConversationPhrases() {
        assertTrue(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("bas"))
        assertTrue(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("Ok bye!"))
        assertTrue(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("chup ho jao"))
        assertTrue(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("stop listening"))
        assertTrue(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("बस करो"))
        assertFalse(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("aaj ka mausam kaisa hai"))
        assertFalse(com.vyom.agent.core.VyomOrchestrator.isEndConversationPhrase("mujhe ek joke sunao"))
    }

    @Test
    fun parsesLongImplicitMultiCommandChain() {
        val chain = LocalCommandParser.parseMulti(
            "vyom open youtube take screenshot then go to gallery and then open Google and search python"
        ).map { it.action }

        assertEquals(4, chain.size)
        assertTrue(chain[0] is AgentAction.OpenApp && (chain[0] as AgentAction.OpenApp).appName == "youtube")
        assertTrue(chain[1] is AgentAction.TakeScreenshot)
        assertTrue(chain[2] is AgentAction.OpenApp && (chain[2] as AgentAction.OpenApp).appName == "gallery")
        assertTrue(chain[3] is AgentAction.Research)
        val research = chain[3] as AgentAction.Research
        assertEquals("python", research.query)
        assertTrue(research.openBrowserToo)
    }

    @Test
    fun stopDoesNotMapToCloseApp() {
        val stopAction = LocalCommandParser.parse("stop").action
        assertFalse(stopAction is AgentAction.CloseApp)
        val chupAction = LocalCommandParser.parse("chup ho jao").action
        assertFalse(chupAction is AgentAction.CloseApp)
        val closeApp = LocalCommandParser.parse("close app").action
        assertTrue(closeApp is AgentAction.CloseApp)
    }
}
