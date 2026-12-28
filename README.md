# Vyom — Personal AI Agent for Android

**Vyom** is a native Android personal AI agent that understands **English**, **Hindi (हिन्दी)**, and **Hinglish** voice & text commands. It uses a **hybrid AI brain**:
1. **Gemini Function Calling** (optional API key) for free-form natural language understanding and AI research.
2. **Offline Multilingual Parser** (built-in, zero API key required) for instant phone control, even offline.

## Capabilities
- **Voice Calling & SMS:** Call contacts by name, phone number, or Hindi/English relation (*mummy, papa, bhai, didi*), optional speakerphone, and SMS composition.
- **App & Screen Control:** Open any installed app, close current app, go home/back, open recents/notifications/quick settings, scroll up/down/left/right, tap visible text, type into focused fields, take screenshots, and lock screen (via `VyomAccessibilityService`).
- **All Phone Settings:** Flashlight/torch, brightness & auto-brightness, media/ring/alarm/call volume, mute/vibrate/normal ring, Do Not Disturb, auto-rotate, plus native panels & settings screens for Wi-Fi, Bluetooth, Mobile Data, Hotspot, Airplane Mode, Location/GPS, Dark Mode, Battery Saver, NFC, Display, Sound, Storage, Battery, Apps, Security, and Accessibility.
- **Habits & Tasks:** Local SQLite database with daily habit streaks, task lists, voice add/complete/delete/list.
- **Calendar, Alarms & Timers:** Schedule calendar events, set alarms, and start countdown timers by voice.
- **Maps, Browse & Research:** Turn-by-turn navigation & nearby search via Google Maps, open websites/Google/YouTube search, and research summaries via Gemini (or Wikipedia REST API fallback).
- **Home-Screen Widget:** Live habit/task counts, one-tap voice orb (`ACTION_VOICE_COMMAND`), planner shortcut, and quick flashlight toggle (`VyomWidgetProvider`).
- **Custom Wake-Word Listener:** Foreground microphone service (`VyomWakeWordService`) listening for customizable English/Hindi/Hinglish wake phrases (*"hey vyom", "vyom", "व्योम", "सुनो व्योम"*), supporting one-shot commands like *"Hey Vyom torch jalao"*.
- **Cloud Sync & JSON Backup:** Two-way timestamp-merged (`updated_at` + UUID `sync_key` + soft-delete tombstones) sync with any Firebase Realtime DB `.json` or custom REST endpoint, plus one-tap Export/Import JSON backup (`CloudSyncManager`).

## Project Structure
- `app/src/main/java/com/vyom/agent/core/LanguageDetector.kt` — EN / HI / Hinglish detection & localized responses
- `app/src/main/java/com/vyom/agent/core/LocalCommandParser.kt` — Offline multilingual command parser
- `app/src/main/java/com/vyom/agent/ai/GeminiBrain.kt` — Gemini function-calling & research client
- `app/src/main/java/com/vyom/agent/service/VyomAccessibilityService.kt` — Global phone navigation, scroll gestures, tap & type
- `app/src/main/java/com/vyom/agent/controllers/` — `AppLauncher`, `SettingsController`, `ContactCallController`, `ProductivityController`
- `app/src/main/java/com/vyom/agent/data/` — `VyomDatabase` (SQLite) & `VyomPrefs`
- `app/src/main/java/com/vyom/agent/ui/` — `MainActivity` & `ChatAdapter`

## Build & Install
```bash
cd VyomAgent
gradle testDebugUnitTest assembleDebug
```
The installable APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`

## First-Time Phone Setup
1. Install `app-debug.apk` on your Android phone (Android 8.0+ / API 26+).
2. Open **Vyom → Settings** tab and grant:
   - **Mic, Contacts, Call & Calendar** runtime permissions
   - **Accessibility Service** → enable *Vyom Phone Control* (for scrolling, tapping, closing apps, back/home)
   - **Modify System Settings** (for direct brightness & auto-rotate control)
   - **Do Not Disturb Access** (for silent/mute & DND control)
3. *(Optional)* Paste your **Gemini API key** in Settings to unlock free-form AI understanding & Gemini research summaries.

> **Android OS Note:** Starting in Android 10–13, Google restricts third-party apps from silently toggling Wi-Fi, Bluetooth, Mobile Data, and Airplane Mode in the background. Vyom handles these gracefully by opening the native Quick Panel or Settings screen directly.
