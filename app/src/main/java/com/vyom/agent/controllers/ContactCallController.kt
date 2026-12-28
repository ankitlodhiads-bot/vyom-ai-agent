package com.vyom.agent.controllers

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

data class ContactMatch(val name: String, val number: String)

class ContactCallController(private val context: Context) {

    private val relationAliases = mapOf(
        "mummy" to listOf("mummy", "mom", "maa", "mother", "amma", "मम्मी", "माँ", "मां"),
        "mom" to listOf("mom", "mummy", "maa", "mother", "amma"),
        "maa" to listOf("maa", "mummy", "mom", "mother"),
        "मम्मी" to listOf("mummy", "mom", "maa", "मम्मी"),
        "papa" to listOf("papa", "dad", "father", "pitaji", "पापा", "डैड", "पिताजी"),
        "dad" to listOf("dad", "papa", "father"),
        "पापा" to listOf("papa", "dad", "पापा"),
        "bhai" to listOf("bhai", "brother", "bhaiya", "भाई", "भैया"),
        "भाई" to listOf("bhai", "bhaiya", "brother", "भाई"),
        "didi" to listOf("didi", "sister", "sis", "दीदी"),
        "दीदी" to listOf("didi", "sister", "दीदी")
    )

    fun isPhoneNumber(raw: String): Boolean {
        val digits = raw.replace(Regex("[^0-9+]"), "")
        return digits.length >= 6 && raw.all { it.isDigit() || it in "+- ()" }
    }

    fun findContacts(query: String): List<ContactMatch> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val q = query.lowercase().trim()
        val searchTerms = (listOf(q) + (relationAliases[q] ?: emptyList())).distinct()
        val results = mutableListOf<ContactMatch>()

        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null,
            null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                val lowName = name.lowercase()
                if (searchTerms.any { term -> lowName.contains(term) }) {
                    results.add(ContactMatch(name, number))
                }
            }
        }
        return results.distinctBy { it.number.replace(Regex("\\s+"), "") }
    }

    fun placeCall(target: String, speakerOn: Boolean = false): Triple<Boolean, String, String?> {
        val (displayName, number) = if (isPhoneNumber(target)) {
            target to target.replace(Regex("[^0-9+]"), "")
        } else {
            val hasContactsPerm = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasContactsPerm) {
                return Triple(false, "Contacts permission needed", "Grant Contacts permission in Vyom Settings")
            }
            val match = findContacts(target).firstOrNull()
                ?: return Triple(false, "No contact found for \"$target\"", null)
            match.name to match.number.replace(Regex("[^0-9+]"), "")
        }

        val hasCallPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val intentAction = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(intentAction, Uri.parse("tel:$number")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (speakerOn) putExtra("android.telecom.extra.START_CALL_WITH_SPEAKERPHONE", true)
        }

        if (speakerOn) {
            runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) am.setCommunicationDevice(speaker)
                } else {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = true
                }
            }
        }

        return runCatching {
            context.startActivity(intent)
            val hint = if (hasCallPerm) null else "Grant Phone Call permission for direct calling"
            Triple(true, "$displayName ($number)", hint)
        }.getOrElse {
            Triple(false, "Could not start call: ${it.message}", null)
        }
    }

    fun composeSms(target: String, message: String): Pair<Boolean, String> {
        val number = if (isPhoneNumber(target)) {
            target.replace(Regex("[^0-9+]"), "")
        } else {
            findContacts(target).firstOrNull()?.number?.replace(Regex("[^0-9+]"), "")
                ?: return false to "No contact found for \"$target\""
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Opened SMS to $target"
        }.getOrElse { false to "Could not open SMS app" }
    }
}
