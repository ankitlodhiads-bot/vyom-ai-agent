package com.vyom.agent.controllers

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import com.vyom.agent.model.SettingAction
import com.vyom.agent.model.SettingType

data class SettingOutcome(
    val ok: Boolean,
    val detail: String,
    val permissionHint: String? = null
)

class SettingsController(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Volatile
    private var torchEnabled = false

    fun apply(type: SettingType, action: SettingAction, value: Int?): SettingOutcome {
        return when (type) {
            SettingType.FLASHLIGHT -> toggleFlashlight(action)
            SettingType.BRIGHTNESS -> adjustBrightness(action, value)
            SettingType.AUTO_BRIGHTNESS -> toggleAutoBrightness(action)
            SettingType.AUTO_ROTATE -> toggleAutoRotate(action)
            SettingType.VOLUME_MEDIA -> adjustVolume(AudioManager.STREAM_MUSIC, "Media volume", action, value)
            SettingType.VOLUME_RING -> adjustVolume(AudioManager.STREAM_RING, "Ring volume", action, value)
            SettingType.VOLUME_ALARM -> adjustVolume(AudioManager.STREAM_ALARM, "Alarm volume", action, value)
            SettingType.VOLUME_CALL -> adjustVolume(AudioManager.STREAM_VOICE_CALL, "Call volume", action, value)
            SettingType.MUTE -> setRinger(if (action == SettingAction.OFF) AudioManager.RINGER_MODE_NORMAL else AudioManager.RINGER_MODE_SILENT)
            SettingType.VIBRATE -> setRinger(if (action == SettingAction.OFF) AudioManager.RINGER_MODE_NORMAL else AudioManager.RINGER_MODE_VIBRATE)
            SettingType.RING_NORMAL -> setRinger(AudioManager.RINGER_MODE_NORMAL)
            SettingType.DND -> toggleDnd(action)
            SettingType.WIFI -> controlWifi(action)
            SettingType.BLUETOOTH -> controlBluetooth(action)
            SettingType.MOBILE_DATA -> openPanelOrSettings(
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_DATA_ROAMING_SETTINGS,
                fallback = Settings.ACTION_DATA_ROAMING_SETTINGS,
                label = "Mobile Data"
            )
            SettingType.HOTSPOT -> openSettings(Settings.ACTION_WIRELESS_SETTINGS, "Hotspot & Tethering")
            SettingType.AIRPLANE_MODE -> openSettings(Settings.ACTION_AIRPLANE_MODE_SETTINGS, "Airplane Mode")
            SettingType.LOCATION -> openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS, "Location / GPS")
            SettingType.DARK_MODE -> openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Dark Mode / Display")
            SettingType.BATTERY_SAVER -> openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS, "Battery Saver")
            SettingType.NFC -> openPanelOrSettings(
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_NFC else Settings.ACTION_NFC_SETTINGS,
                fallback = Settings.ACTION_NFC_SETTINGS,
                label = "NFC"
            )
            SettingType.SCREEN_TIMEOUT -> openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Screen Timeout")
            SettingType.SOUND_SETTINGS -> openSettings(Settings.ACTION_SOUND_SETTINGS, "Sound Settings")
            SettingType.DISPLAY_SETTINGS -> openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Display Settings")
            SettingType.STORAGE_SETTINGS -> openSettings(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "Storage Settings")
            SettingType.BATTERY_SETTINGS -> openSettings(Intent.ACTION_POWER_USAGE_SUMMARY, "Battery Settings")
            SettingType.APPS_SETTINGS -> openSettings(Settings.ACTION_APPLICATION_SETTINGS, "Apps Settings")
            SettingType.SECURITY_SETTINGS -> openSettings(Settings.ACTION_SECURITY_SETTINGS, "Security Settings")
            SettingType.ACCESSIBILITY_SETTINGS -> openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "Accessibility Settings")
            SettingType.ALL_SETTINGS -> openSettings(Settings.ACTION_SETTINGS, "Settings")
        }
    }

    private fun toggleFlashlight(action: SettingAction): SettingOutcome {
        return runCatching {
            val camId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return SettingOutcome(false, "No flashlight hardware found")

            val target = when (action) {
                SettingAction.ON -> true
                SettingAction.OFF -> false
                else -> !torchEnabled
            }
            cameraManager.setTorchMode(camId, target)
            torchEnabled = target
            SettingOutcome(true, if (target) "Flashlight ON" else "Flashlight OFF")
        }.getOrElse {
            SettingOutcome(false, "Could not toggle flashlight: ${it.message}")
        }
    }

    private fun adjustBrightness(action: SettingAction, value: Int?): SettingOutcome {
        if (action == SettingAction.OPEN_PANEL) {
            return openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Display Brightness")
        }
        if (!Settings.System.canWrite(context)) {
            return SettingOutcome(
                false,
                "Modify System Settings permission required for brightness",
                permissionHint = "Grant 'Modify system settings' in Vyom Settings"
            )
        }
        return runCatching {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val current = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val target = when (action) {
                SettingAction.SET -> ((value ?: 50).coerceIn(0, 100) * 255) / 100
                SettingAction.INCREASE -> (current + 50).coerceAtMost(255)
                SettingAction.DECREASE -> (current - 50).coerceAtLeast(10)
                else -> current
            }
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
            val pct = (target * 100) / 255
            SettingOutcome(true, "Brightness set to $pct%")
        }.getOrElse { SettingOutcome(false, "Could not change brightness") }
    }

    private fun toggleAutoBrightness(action: SettingAction): SettingOutcome {
        if (!Settings.System.canWrite(context)) {
            return SettingOutcome(false, "Modify System Settings permission required", "Grant 'Modify system settings'")
        }
        val mode = when (action) {
            SettingAction.ON -> Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            SettingAction.OFF -> Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            else -> {
                val cur = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                if (cur == 1) 0 else 1
            }
        }
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
        return SettingOutcome(true, if (mode == 1) "Auto-brightness ON" else "Auto-brightness OFF")
    }

    private fun toggleAutoRotate(action: SettingAction): SettingOutcome {
        if (!Settings.System.canWrite(context)) {
            return SettingOutcome(false, "Modify System Settings permission required", "Grant 'Modify system settings'")
        }
        val cur = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        val target = when (action) {
            SettingAction.ON -> 1
            SettingAction.OFF -> 0
            else -> if (cur == 1) 0 else 1
        }
        Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, target)
        return SettingOutcome(true, if (target == 1) "Auto-rotate ON" else "Auto-rotate OFF")
    }

    private fun adjustVolume(stream: Int, label: String, action: SettingAction, value: Int?): SettingOutcome {
        if (action == SettingAction.OPEN_PANEL) {
            return openPanelOrSettings(
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS,
                fallback = Settings.ACTION_SOUND_SETTINGS,
                label = "Volume Panel"
            )
        }
        val max = audioManager.getStreamMaxVolume(stream)
        val cur = audioManager.getStreamVolume(stream)
        val target = when (action) {
            SettingAction.SET -> (((value ?: 50).coerceIn(0, 100) / 100f) * max).toInt()
            SettingAction.INCREASE -> (cur + (max / 5).coerceAtLeast(1)).coerceAtMost(max)
            SettingAction.DECREASE -> (cur - (max / 5).coerceAtLeast(1)).coerceAtLeast(0)
            else -> cur
        }
        return runCatching {
            audioManager.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
            val pct = if (max > 0) (target * 100) / max else 0
            SettingOutcome(true, "$label set to $pct%")
        }.getOrElse {
            SettingOutcome(false, "Could not adjust $label (check DND permission)")
        }
    }

    private fun setRinger(mode: Int): SettingOutcome {
        if (mode == AudioManager.RINGER_MODE_SILENT && !notificationManager.isNotificationPolicyAccessGranted) {
            return SettingOutcome(false, "Do Not Disturb access needed to silence phone", "Grant DND access in Vyom Settings")
        }
        return runCatching {
            audioManager.ringerMode = mode
            val text = when (mode) {
                AudioManager.RINGER_MODE_SILENT -> "Phone muted (Silent)"
                AudioManager.RINGER_MODE_VIBRATE -> "Phone set to Vibrate"
                else -> "Phone set to Normal Ring mode"
            }
            SettingOutcome(true, text)
        }.getOrElse { SettingOutcome(false, "Could not change ringer mode") }
    }

    private fun toggleDnd(action: SettingAction): SettingOutcome {
        if (!notificationManager.isNotificationPolicyAccessGranted) {
            return SettingOutcome(false, "Do Not Disturb access required", "Grant DND access in Vyom Settings")
        }
        val cur = notificationManager.currentInterruptionFilter
        val enable = when (action) {
            SettingAction.ON -> true
            SettingAction.OFF -> false
            else -> cur == NotificationManager.INTERRUPTION_FILTER_ALL
        }
        notificationManager.setInterruptionFilter(
            if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
            else NotificationManager.INTERRUPTION_FILTER_ALL
        )
        return SettingOutcome(true, if (enable) "Do Not Disturb ON" else "Do Not Disturb OFF")
    }

    @Suppress("DEPRECATION")
    private fun controlWifi(action: SettingAction): SettingOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && action != SettingAction.OPEN_PANEL) {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val enable = when (action) {
                SettingAction.ON -> true
                SettingAction.OFF -> false
                else -> !wm.isWifiEnabled
            }
            wm.isWifiEnabled = enable
            return SettingOutcome(true, if (enable) "Wi-Fi ON" else "Wi-Fi OFF")
        }
        // Android 10+ blocks silent Wi-Fi toggling by third-party apps; open the native Wi-Fi panel
        return openPanelOrSettings(
            panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS,
            fallback = Settings.ACTION_WIFI_SETTINGS,
            label = "Wi-Fi panel"
        )
    }

    @Suppress("DEPRECATION")
    private fun controlBluetooth(action: SettingAction): SettingOutcome {
        val btAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && btAdapter != null && action != SettingAction.OPEN_PANEL) {
            return runCatching {
                val enable = when (action) {
                    SettingAction.ON -> true
                    SettingAction.OFF -> false
                    else -> !btAdapter.isEnabled
                }
                if (enable) btAdapter.enable() else btAdapter.disable()
                SettingOutcome(true, if (enable) "Bluetooth ON" else "Bluetooth OFF")
            }.getOrElse { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth Settings") }
        }
        return openSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth Settings")
    }

    private fun openPanelOrSettings(panelAction: String, fallback: String, label: String): SettingOutcome {
        return runCatching {
            val intent = Intent(panelAction).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            SettingOutcome(true, "Opened $label")
        }.getOrElse { openSettings(fallback, label) }
    }

    private fun openSettings(action: String, label: String): SettingOutcome {
        return runCatching {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            SettingOutcome(true, "Opened $label")
        }.getOrElse { SettingOutcome(false, "Could not open $label") }
    }
}
