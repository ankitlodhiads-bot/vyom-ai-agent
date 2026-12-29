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

    @Test
    fun mapsLightOnOffToTorchAndScreenLightToBrightness() {
        val lightOn = LocalCommandParser.parse("light on").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, lightOn.setting)
        assertEquals(SettingAction.ON, lightOn.action)

        val lightOff = LocalCommandParser.parse("light off").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, lightOff.setting)
        assertEquals(SettingAction.OFF, lightOff.action)

        val lightJalao = LocalCommandParser.parse("light jalao").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, lightJalao.setting)
        assertEquals(SettingAction.ON, lightJalao.action)

        val lightHi = LocalCommandParser.parse("लाइट बंद करो").action as AgentAction.ChangeSetting
        assertEquals(SettingType.FLASHLIGHT, lightHi.setting)
        assertEquals(SettingAction.OFF, lightHi.action)

        val screenLight = LocalCommandParser.parse("screen light 50%").action as AgentAction.ChangeSetting
        assertEquals(SettingType.BRIGHTNESS, screenLight.setting)
        assertEquals(SettingAction.SET, screenLight.action)
        assertEquals(50, screenLight.value)

        val lightUp = LocalCommandParser.parse("light badhao").action as AgentAction.ChangeSetting
        assertEquals(SettingType.BRIGHTNESS, lightUp.setting)
        assertEquals(SettingAction.INCREASE, lightUp.action)
    }

    @Test
    fun parsesMultiTaskAndCoalescedCommands() {
        // "open youtube and search best camera" -> directly opens YouTube search
        val ytChain = LocalCommandParser.parseMulti("open youtube and search best camera")
        assertEquals(1, ytChain.size)
        val ytAction = ytChain[0].action as AgentAction.BrowseUrl
        assertTrue(ytAction.youtube)
        assertEquals("best camera", ytAction.urlOrQuery)

        // Hindi multi-task YouTube search
        val ytHi = LocalCommandParser.parseMulti("यूट्यूब खोलो और बेस्ट कैमरा सर्च करो")
        assertEquals(1, ytHi.size)
        val ytHiAction = ytHi[0].action as AgentAction.BrowseUrl
        assertTrue(ytHiAction.youtube)
        assertEquals("बेस्ट कैमरा", ytHiAction.urlOrQuery)

        // 3-step chain: YouTube search + scroll down
        val ytScroll = LocalCommandParser.parseMulti("open youtube and search best camera and scroll down")
        assertEquals(2, ytScroll.size)
        assertTrue((ytScroll[0].action as AgentAction.BrowseUrl).youtube)
        assertEquals(ScrollDirection.DOWN, (ytScroll[1].action as AgentAction.Scroll).direction)

        // Two settings in Hinglish
        val twoSettings = LocalCommandParser.parseMulti("light on aur wifi band karo")
        assertEquals(2, twoSettings.size)
        assertEquals(SettingType.FLASHLIGHT, (twoSettings[0].action as AgentAction.ChangeSetting).setting)
        assertEquals(SettingAction.ON, (twoSettings[0].action as AgentAction.ChangeSetting).action)
        assertEquals(SettingType.WIFI, (twoSettings[1].action as AgentAction.ChangeSetting).setting)
        assertEquals(SettingAction.OFF, (twoSettings[1].action as AgentAction.ChangeSetting).action)

        // Three tasks chained with phir / aur
        val three = LocalCommandParser.parseMulti("torch jalao phir brightness 70% aur volume 50%")
        assertEquals(3, three.size)
        assertEquals(SettingType.FLASHLIGHT, (three[0].action as AgentAction.ChangeSetting).setting)
        assertEquals(SettingType.BRIGHTNESS, (three[1].action as AgentAction.ChangeSetting).setting)
        assertEquals(SettingType.VOLUME_MEDIA, (three[2].action as AgentAction.ChangeSetting).setting)

        // Two planner actions
        val planner = LocalCommandParser.parseMulti("add habit morning walk and add task buy milk")
        assertEquals(2, planner.size)
        assertTrue(planner[0].action is AgentAction.AddHabit)
        assertTrue(planner[1].action is AgentAction.AddTask)

        // Safeguard: single task containing "and" stays ONE task
        val singleTask = LocalCommandParser.parseMulti("add task buy milk and eggs")
        assertEquals(1, singleTask.size)
        assertTrue(singleTask[0].action is AgentAction.AddTask)
    }

    @Test
    fun parsesWeatherNewsTimeMathAndGoogleSearchRead() {
        val w1 = LocalCommandParser.parse("aaj ka mausam kaisa hai batao").action as AgentAction.GetWeather
        assertEquals(null, w1.city)
        assertEquals(false, w1.tomorrow)

        val w2 = LocalCommandParser.parse("today's weather").action as AgentAction.GetWeather
        assertEquals(null, w2.city)

        val w3 = LocalCommandParser.parse("Delhi ka mausam batao").action as AgentAction.GetWeather
        assertEquals("delhi", w3.city)

        val w4 = LocalCommandParser.parse("kal barish hogi kya").action as AgentAction.GetWeather
        assertEquals(true, w4.tomorrow)

        val w5 = LocalCommandParser.parse("आज का मौसम कैसा है").action as AgentAction.GetWeather
        assertEquals(null, w5.city)

        val n1 = LocalCommandParser.parse("aaj ki news batao").action as AgentAction.GetNews
        assertEquals(null, n1.topic)

        val n2 = LocalCommandParser.parse("cricket news").action as AgentAction.GetNews
        assertEquals("cricket", n2.topic)

        val t1 = LocalCommandParser.parse("abhi kitne baje hain").action
        assertEquals(AgentAction.GetDateTime, t1)

        val c1 = LocalCommandParser.parse("15% of 2000").action as AgentAction.Calculate
        assertTrue(c1.expression.contains("15%"))

        val gs1 = LocalCommandParser.parse("google search gold rate today").action as AgentAction.Research
        assertEquals("gold rate today", gs1.query)

        val gs2 = LocalCommandParser.parseMulti("open google and search IPL score")[0].action as AgentAction.Research
        assertEquals("ipl score", gs2.query)

        val mh = LocalCommandParser.parse("mausam ka haal batao").action as AgentAction.GetWeather
        assertEquals(null, mh.city)

        val mb = LocalCommandParser.parse("mausam ke bare me batao").action as AgentAction.GetWeather
        assertEquals(null, mb.city)

        val ap = LocalCommandParser.parse("mere aas paas petrol pump").action as AgentAction.OpenMap
        assertTrue(ap.nearby)
        assertEquals("petrol pump", ap.query.lowercase())

        val nm = LocalCommandParser.parse("hospital near me").action as AgentAction.OpenMap
        assertTrue(nm.nearby)
        assertEquals("hospital", nm.query.lowercase())

        val hiNear = LocalCommandParser.parse("पास में मेडिकल").action as AgentAction.OpenMap
        assertTrue(hiNear.nearby)
        assertEquals("मेडिकल", hiNear.query)
    }
}
