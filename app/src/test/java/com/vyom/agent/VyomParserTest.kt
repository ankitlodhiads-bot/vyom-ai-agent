package com.vyom.agent

import com.vyom.agent.core.LanguageDetector
import com.vyom.agent.core.LocalCommandParser
import com.vyom.agent.model.AgentAction
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.ScrollDirection
import com.vyom.agent.model.SettingAction
import com.vyom.agent.model.SettingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VyomParserTest {

    @Test
    fun detectsEnglishHindiAndHinglish() {
        assertEquals(DetectedLanguage.ENGLISH, LanguageDetector.detect("Open YouTube and scroll down"))
        assertEquals(DetectedLanguage.HINGLISH, LanguageDetector.detect("Rahul ko call karo"))
        assertEquals(DetectedLanguage.HINDI, LanguageDetector.detect("मम्मी को कॉल करो"))
    }

    @Test
    fun parsesCallsAcrossLanguages() {
        val en = LocalCommandParser.parse("call Rahul on speaker").action as AgentAction.CallContact
        assertEquals("rahul", en.target)
        assertTrue(en.speakerOn)

        val hi = LocalCommandParser.parse("मम्मी को कॉल करो").action as AgentAction.CallContact
        assertEquals("मम्मी", hi.target)

        val hinglish = LocalCommandParser.parse("Papa ko phone lagao").action as AgentAction.CallContact
        assertEquals("papa", hinglish.target)

        val num = LocalCommandParser.parse("dial 9876543210").action as AgentAction.CallContact
        assertEquals("9876543210", num.target)
    }

    @Test
    fun parsesSettingsInAllLanguages() {
        val torchHi = LocalCommandParser.parse("टॉर्च चालू करो").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, torchHi.setting)
        assertEquals(SettingAction.ON, torchHi.action)

        val torchHinglish = LocalCommandParser.parse("torch band karo").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, torchHinglish.setting)
        assertEquals(SettingAction.OFF, torchHinglish.action)

        val bright = LocalCommandParser.parse("set brightness to 80%").action as AgentAction.ChangeSetting
        assertEquals(SettingType.BRIGHTNESS, bright.setting)
        assertEquals(SettingAction.SET, bright.action)
        assertEquals(80, bright.value)

        val vol = LocalCommandParser.parse("awaz kam karo").action as AgentAction.ChangeSetting
        assertEquals(SettingType.VOLUME_MEDIA, vol.setting)
        assertEquals(SettingAction.DECREASE, vol.action)

        val wifi = LocalCommandParser.parse("वाईफाई बंद करो").action as AgentAction.ChangeSetting
        assertEquals(SettingType.WIFI, wifi.setting)
        assertEquals(SettingAction.OFF, wifi.action)

        val dnd = LocalCommandParser.parse("turn on DND").action as AgentAction.ChangeSetting
        assertEquals(SettingType.DND, dnd.setting)
        assertEquals(SettingAction.ON, dnd.action)

        val dark = LocalCommandParser.parse("dark mode on").action as AgentAction.ChangeSetting
        assertEquals(SettingType.DARK_MODE, dark.setting)
        assertEquals(SettingAction.ON, dark.action)
    }

    @Test
    fun parsesAppsAndScroll() {
        val openWa = LocalCommandParser.parse("WhatsApp kholo").action as AgentAction.OpenApp
        assertEquals("whatsapp", openWa.appName)

        val openHi = LocalCommandParser.parse("यूट्यूब खोलो").action as AgentAction.OpenApp
        assertEquals("यूट्यूब", openHi.appName)

        val scrollDown = LocalCommandParser.parse("नीचे स्क्रॉल करो").action as AgentAction.Scroll
        assertEquals(ScrollDirection.DOWN, scrollDown.direction)

        val close = LocalCommandParser.parse("app band karo").action
        assertEquals(AgentAction.CloseApp, close)
    }

    @Test
    fun parsesHabitsTasksCalendarAlarmsMapsAndResearch() {
        val habit = LocalCommandParser.parse("Add habit Morning running").action as AgentAction.AddHabit
        assertEquals("Morning running", habit.title)

        val task = LocalCommandParser.parse("add task Buy milk today").action as AgentAction.AddTask
        assertEquals("Buy milk", task.title)
        assertEquals("Today", task.dueLabel)

        val alarm = LocalCommandParser.parse("subah 6:30 baje alarm lagao").action as AgentAction.SetAlarm
        assertEquals(6, alarm.hour)
        assertEquals(30, alarm.minute)

        val timer = LocalCommandParser.parse("10 minute ka timer lagao").action as AgentAction.SetTimer
        assertEquals(600, timer.seconds)

        val map = LocalCommandParser.parse("India Gate ka rasta dikhao").action as AgentAction.OpenMap
        assertEquals("india gate", map.query)
        assertTrue(map.navigate)

        val research = LocalCommandParser.parse("Research quantum computing").action as AgentAction.Research
        assertEquals("quantum computing", research.query)

        val yt = LocalCommandParser.parse("search youtube for lo-fi songs").action as AgentAction.BrowseUrl
        assertTrue(yt.youtube)
    }
}
