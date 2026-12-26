package com.example.smspdf

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

fun normalize(number: String): String {
    val digits = number.filter { it.isDigit() }
    return if (digits.length >= 7) digits.takeLast(10) else number.lowercase(Locale.US)
}

/** kind "s" = SMS, "c" = call. type uses Android's own SMS / call type numbers. */
data class Item(
    val kind: String, val number: String, val name: String, val date: Long,
    val type: Int, val body: String, val seconds: Long
) {
    val key: String
        get() = "$kind|$date|$type|${normalize(number)}|" + (if (kind == "s") body else seconds.toString())

    fun callLabel() = when (type) {
        1 -> "incoming"; 2 -> "outgoing"; 3 -> "missed"
        4 -> "voicemail"; 5 -> "rejected"; 6 -> "blocked"; else -> "other"
    }

    fun duration() = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)

    fun text(): String {
        val time = SimpleDateFormat("dd-MMM-yyyy hh:mm a", Locale.US).format(Date(date))
        val who = if (name == number) number else "$name ($number)"
        return if (kind == "s") "SMS ${if (type == 1) "from" else "to"} $who\n$time\n$body"
        else "Call ${callLabel()}: $who\n$time  |  ${duration()}"
    }
}

object Phone {
    private fun contactName(c: Context, number: String, cache: MutableMap<String, String>): String {
        if (number.isBlank()) return "Unknown"
        return cache.getOrPut(number) {
            var name = number
            try {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) name = it.getString(0) ?: number }
            } catch (e: Exception) { }
            name
        }
    }

    fun read(c: Context): List<Item> {
        val names = mutableMapOf<String, String>()
        val list = mutableListOf<Item>()
        c.contentResolver.query(
            Uri.parse("content://sms"), arrayOf("address", "date", "type", "body"),
            "type IN (1,2)", null, "date ASC"
        )?.use {
            while (it.moveToNext()) {
                val number = it.getString(0) ?: ""
                list.add(Item("s", number, contactName(c, number, names), it.getLong(1), it.getInt(2),
                    it.getString(3) ?: "", 0))
            }
        }
        c.contentResolver.query(
            Uri.parse("content://call_log/calls"), arrayOf("number", "date", "type", "duration"),
            null, null, "date ASC"
        )?.use {
            while (it.moveToNext()) {
                val number = it.getString(0) ?: ""
                list.add(Item("c", number, contactName(c, number, names), it.getLong(1), it.getInt(2),
                    "", it.getLong(3)))
            }
        }
        return list
    }

    /** Adds only what is missing. SMS can be written only while this is the default SMS app. */
    fun restore(c: Context, items: List<Item>): String {
        val existing = read(c).map { it.key }.toHashSet()
        val smsAllowed = Telephony.Sms.getDefaultSmsPackage(c) == c.packageName
        var sms = 0
        var calls = 0
        for (item in items) {
            Backup.checkStop()
            if (!existing.add(item.key)) continue
            val values = ContentValues()
            if (item.kind == "s") {
                if (!smsAllowed) continue
                values.put("address", item.number)
                values.put("date", item.date)
                values.put("type", item.type)
                values.put("body", item.body)
                values.put("read", 1)
                values.put("seen", 1)
                if (c.contentResolver.insert(Uri.parse("content://sms"), values) != null) sms++
            } else {
                values.put("number", item.number)
                values.put("date", item.date)
                values.put("type", item.type)
                values.put("duration", item.seconds)
                values.put("new", 0)
                if (c.contentResolver.insert(Uri.parse("content://call_log/calls"), values) != null) calls++
            }
        }
        val note = if (smsAllowed) "" else " (SMS skipped: not the default SMS app)"
        return "Restored $sms SMS and $calls calls$note"
    }
}

/** Password-protected backup file: header, salt, iv, then AES-GCM of gzipped JSON. */
object Vault {
    private val header = "SBK1".toByteArray()

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 200000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    fun seal(items: List<Item>, password: String): ByteArray {
        val array = JSONArray()
        for (i in items) {
            array.put(JSONArray().put(i.kind).put(i.number).put(i.name).put(i.date).put(i.type).put(i.body).put(i.seconds))
        }
        val zipped = ByteArrayOutputStream()
        GZIPOutputStream(zipped).use { it.write(JSONObject().put("items", array).toString().toByteArray()) }
        val salt = ByteArray(16)
        val iv = ByteArray(12)
        SecureRandom().nextBytes(salt)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        return header + salt + iv + cipher.doFinal(zipped.toByteArray())
    }

    fun open(data: ByteArray, password: String): List<Item> {
        try {
            if (data.size < 32 || !data.copyOfRange(0, 4).contentEquals(header)) throw Exception()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(password, data.copyOfRange(4, 20)),
                GCMParameterSpec(128, data.copyOfRange(20, 32)))
            val zipped = cipher.doFinal(data.copyOfRange(32, data.size))
            val json = GZIPInputStream(ByteArrayInputStream(zipped)).readBytes().toString(Charsets.UTF_8)
            val array = JSONObject(json).getJSONArray("items")
            return (0 until array.length()).map { n ->
                val a = array.getJSONArray(n)
                Item(a.getString(0), a.getString(1), a.getString(2), a.getLong(3), a.getInt(4),
                    a.getString(5), a.getLong(6))
            }
        } catch (e: Exception) {
            throw Exception("Wrong backup password or damaged file")
        }
    }
}
