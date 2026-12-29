package com.vyom.agent.controllers

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.provider.Settings

class AppLauncher(private val context: Context) {

    private val aliasToPackageHints = mapOf(
        "whatsapp" to listOf("com.whatsapp"),
        "व्हाट्सएप" to listOf("com.whatsapp"),
        "wa" to listOf("com.whatsapp"),
        "youtube" to listOf("com.google.android.youtube"),
        "yt" to listOf("com.google.android.youtube"),
        "यूट्यूब" to listOf("com.google.android.youtube"),
        "instagram" to listOf("com.instagram.android"),
        "insta" to listOf("com.instagram.android"),
        "इंस्टाग्राम" to listOf("com.instagram.android"),
        "facebook" to listOf("com.facebook.katana"),
        "fb" to listOf("com.facebook.katana"),
        "telegram" to listOf("org.telegram.messenger"),
        "chrome" to listOf("com.android.chrome"),
        "browser" to listOf("com.android.chrome", "com.sec.android.app.sbrowser"),
        "google" to listOf("com.google.android.googlequicksearchbox", "com.android.chrome"),
        "गूगल" to listOf("com.google.android.googlequicksearchbox", "com.android.chrome"),
        "maps" to listOf("com.google.android.apps.maps"),
        "google maps" to listOf("com.google.android.apps.maps"),
        "मैप" to listOf("com.google.android.apps.maps"),
        "gmail" to listOf("com.google.android.gm"),
        "mail" to listOf("com.google.android.gm"),
        "spotify" to listOf("com.spotify.music"),
        "calendar" to listOf("com.google.android.calendar", "com.android.calendar"),
        "कैलेंडर" to listOf("com.google.android.calendar", "com.android.calendar"),
        "clock" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "alarm" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "photos" to listOf("com.google.android.apps.photos", "com.miui.gallery", "com.sec.android.gallery3d"),
        "gallery" to listOf(
            "com.sec.android.gallery3d",
            "com.miui.gallery",
            "com.coloros.gallery3d",
            "com.vivo.gallery",
            "com.oneplus.gallery",
            "com.oppo.gallery3d",
            "com.android.gallery3d",
            "com.google.android.apps.photos"
        ),
        "गैलरी" to listOf(
            "com.sec.android.gallery3d",
            "com.miui.gallery",
            "com.coloros.gallery3d",
            "com.vivo.gallery",
            "com.oneplus.gallery",
            "com.oppo.gallery3d",
            "com.android.gallery3d",
            "com.google.android.apps.photos"
        ),
        "play store" to listOf("com.android.vending"),
        "playstore" to listOf("com.android.vending"),
        "calculator" to listOf("com.google.android.calculator", "com.android.calculator2"),
        "files" to listOf("com.google.android.apps.nbu.files"),
        "paytm" to listOf("net.one97.paytm"),
        "phonepe" to listOf("com.phonepe.app"),
        "gpay" to listOf("com.google.android.apps.nbu.paisa.user"),
        "google pay" to listOf("com.google.android.apps.nbu.paisa.user"),
        "swiggy" to listOf("in.swiggy.android"),
        "zomato" to listOf("com.application.zomato"),
        "amazon" to listOf("in.amazon.mShop.android.shopping"),
        "flipkart" to listOf("com.flipkart.android"),
        "uber" to listOf("com.ubercab"),
        "ola" to listOf("com.olacabs.customer"),
        "twitter" to listOf("com.twitter.android"),
        "x" to listOf("com.twitter.android"),
        "settings" to listOf("com.android.settings"),
        "सेटिंग्स" to listOf("com.android.settings")
    )

    fun launch(rawName: String): Pair<Boolean, String> {
        val query = rawName.lowercase().trim()

        // Special intents for camera, dialer, settings, gallery
        if (query in setOf("camera", "कैमरा")) {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching { context.startActivity(intent); true to "Camera" }
                .getOrElse { false to rawName }
        }
        if (query in setOf("settings", "सेटिंग्स", "सेटिंग", "phone settings")) {
            val intent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching { context.startActivity(intent); true to "Settings" }
                .getOrElse { false to rawName }
        }
        if (query in setOf("dialer", "phone", "call app", "फ़ोन")) {
            val intent = Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return runCatching { context.startActivity(intent); true to "Phone" }
                .getOrElse { false to rawName }
        }
        if (query in setOf("gallery", "गैलरी", "photos")) {
            val pm = context.packageManager
            aliasToPackageHints[query]?.forEach { pkg ->
                pm.getLaunchIntentForPackage(pkg)?.let { launchIntent ->
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    return true to labelFor(pm, pkg, "Gallery")
                }
            }
            val catIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_GALLERY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(catIntent); return true to "Gallery" }
        }

        val pm = context.packageManager

        // 1. Exact alias package hints
        aliasToPackageHints[query]?.forEach { pkg ->
            pm.getLaunchIntentForPackage(pkg)?.let { launchIntent ->
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                return true to labelFor(pm, pkg, rawName)
            }
        }

        // 2. Fuzzy match across all launchable installed apps
        val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val exactMatch = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().trim() == query
        }
        val partialMatch = exactMatch ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase()
            label.contains(query) || query.contains(label)
        }

        if (partialMatch != null) {
            val pkg = partialMatch.activityInfo.packageName
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                return true to partialMatch.loadLabel(pm).toString()
            }
        }

        return false to rawName
    }

    private fun labelFor(pm: PackageManager, pkg: String, fallback: String): String {
        return runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(fallback)
    }
}
