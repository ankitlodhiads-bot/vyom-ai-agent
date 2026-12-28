package com.vyom.agent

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
}
