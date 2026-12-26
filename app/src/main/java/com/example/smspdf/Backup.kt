package com.example.smspdf

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val FOLDER = "Phone Backup"
private const val SUBJECT = "Phone backup file"

/** Minimal Gmail IMAP client. Items go straight into labels; nothing is "sent". */
class Imap(user: String, password: String) {
    private val socket = SSLSocketFactory.getDefault().createSocket("imap.gmail.com", 993) as SSLSocket
    private val input: BufferedInputStream
    private var tag = 0
    private var literal: ByteArray? = null

    init {
        socket.soTimeout = 120000
        socket.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify("imap.gmail.com", socket.session))
            throw Exception("Unsafe connection")
        input = BufferedInputStream(socket.inputStream)
        readLine()
        try {
            command("LOGIN ${quote(user)} ${quote(password)}")
        } catch (e: Exception) {
            throw Exception("Gmail login failed. Check address and app password")
        }
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun readLine(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) throw Exception("Connection lost")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("UTF-8")
    }

    private fun send(s: String) {
        socket.outputStream.write(s.toByteArray())
        socket.outputStream.flush()
    }

    private fun response(id: String): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val line = readLine()
            if (line.startsWith("$id ")) {
                if (!line.startsWith("$id OK")) throw Exception("Gmail refused: $line")
                return lines
            }
            lines.add(line)
            // {n} at the end of a line means n raw bytes follow
            val size = Regex("\\{(\\d+)\\}$").find(line)?.groupValues?.get(1)?.toInt() ?: continue
            val data = ByteArray(size)
            var done = 0
            while (done < size) {
                val n = input.read(data, done, size - done)
                if (n < 0) throw Exception("Connection lost")
                done += n
            }
            literal = data
        }
    }

    private fun command(text: String): List<String> {
        val id = "a${++tag}"
        send("$id $text\r\n")
        return response(id)
    }

    fun createLabel(name: String) {
        try { command("CREATE ${quote(name)}") } catch (e: Exception) { } // already exists
    }

    fun append(label: String, date: Long, mail: ByteArray) {
        val id = "a${++tag}"
        val time = SimpleDateFormat("dd-MMM-yyyy HH:mm:ss Z", Locale.US).format(Date(date))
        send("$id APPEND ${quote(label)} (\\Seen) \"$time\" {${mail.size}}\r\n")
        while (true) {
            val line = readLine()
            if (line.startsWith("+")) break
            if (line.startsWith("$id ")) throw Exception("Gmail refused: $line")
        }
        socket.outputStream.write(mail)
        send("\r\n")
        response(id)
    }

    /** Backup files in the label, oldest first. */
    fun backups(): List<Long> {
        command("SELECT ${quote(FOLDER)}")
        val line = command("UID SEARCH SUBJECT ${quote(SUBJECT)}").firstOrNull { it.startsWith("* SEARCH") }
        return line?.removePrefix("* SEARCH")?.trim()?.split(" ")?.mapNotNull { it.toLongOrNull() }?.sorted()
            ?: emptyList()
    }

    fun download(uid: Long): ByteArray {
        literal = null
        command("UID FETCH $uid BODY.PEEK[]")
        val mail = literal?.toString(Charsets.UTF_8) ?: throw Exception("Could not download backup")
        return Base64.decode(mail.substringAfter("\r\n\r\n"), Base64.DEFAULT)
    }

    fun trash(uid: Long) {
        command("UID STORE $uid +X-GM-LABELS (\\Trash)")
    }

    fun close() {
        try { command("LOGOUT") } catch (e: Exception) { }
        socket.close()
    }
}

object Backup {
    /** Set by the Stop button; checked between steps and between items. */
    @Volatile var stopRequested = false

    fun checkStop() {
        if (stopRequested) throw Exception("Stopped by you. Back up again to continue")
    }

    fun prefs(c: Context) = c.getSharedPreferences("backup", Context.MODE_PRIVATE)
    fun localFile(c: Context) = File(c.filesDir, "latest.sbk")

    private fun login(c: Context): Imap {
        val p = prefs(c)
        val user = p.getString("user", "") ?: ""
        val password = p.getString("password", "") ?: ""
        if (user.isEmpty() || password.isEmpty()) throw Exception("Enter Gmail and app password")
        return Imap(user, password)
    }

    /** Downloads the newest backup file from Gmail and keeps a copy on the phone. */
    @Synchronized
    fun download(c: Context): ByteArray {
        val imap = login(c)
        try {
            imap.createLabel(FOLDER)
            val last = imap.backups().lastOrNull() ?: throw Exception("No backup in Gmail yet")
            val data = imap.download(last)
            localFile(c).writeBytes(data)
            return data
        } finally {
            imap.close()
        }
    }

    private fun word(s: String) =
        "=?UTF-8?B?" + Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP) + "?="

    private fun time(date: Long) = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(Date(date))

    private fun fileMail(me: String, data: ByteArray): ByteArray {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
        val text = "From: $me\r\nTo: $me\r\nSubject: $SUBJECT $stamp\r\nDate: ${time(System.currentTimeMillis())}\r\n" +
            "MIME-Version: 1.0\r\nContent-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename=\"backup $stamp.sbk\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n\r\n" + Base64.encodeToString(data, Base64.CRLF)
        return text.toByteArray()
    }

    private fun readableMail(me: String, i: Item): ByteArray {
        val digits = i.number.filter { it.isDigit() }
        val kind = if (i.kind == "s") "SMS" else "Call"
        val thread = "$kind${normalize(i.number)}".toByteArray().joinToString("") { "%02x".format(it) }
        val other = "${word(i.name)} <${if (digits.isEmpty()) "unknown" else digits}@unknown.email>"
        val incoming = if (i.kind == "s") i.type == 1 else i.type != 2
        val body = if (i.kind == "s") i.body
        else "${i.seconds}s (${i.duration()}) ${i.number} (${i.callLabel()} call)"
        val text = "From: ${if (incoming) other else me}\r\nTo: ${if (incoming) me else other}\r\n" +
            "Subject: ${word("$kind with ${i.name}")}\r\nDate: ${time(i.date)}\r\n" +
            "Message-ID: <${i.date}.${i.type}.$thread@smsbackup.local>\r\n" +
            "References: <$thread@smsbackup.local>\r\n" +
            "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Transfer-Encoding: base64\r\n\r\n" + Base64.encodeToString(body.toByteArray(), Base64.CRLF)
        return text.toByteArray()
    }

    /** Backs up to Gmail. from/to limit which phone items are added; older backup data is always kept. */
    @Synchronized
    fun run(c: Context, from: Long = 0L, to: Long = Long.MAX_VALUE, progress: (String) -> Unit = {}): String {
        val p = prefs(c)
        val user = p.getString("user", "") ?: ""
        val secret = p.getString("secret", "") ?: ""
        if (secret.isEmpty()) throw Exception("Set a backup password")
        stopRequested = false
        val started = System.currentTimeMillis()
        val everything = from == 0L && to == Long.MAX_VALUE
        progress("Connecting...")
        val imap = login(c)
        var phone = listOf<Item>()
        var added = 0
        var summary = ""
        try {
            imap.createLabel(FOLDER)
            val files = imap.backups()
            checkStop()
            progress("Reading previous backup...")
            // If the old file cannot be opened we stop here, so nothing is replaced or removed
            val old = if (files.isEmpty()) emptyList() else Vault.open(imap.download(files.last()), secret)
            checkStop()
            progress("Reading phone...")
            phone = Phone.read(c).filter { it.date in from..to }
            val merged = LinkedHashMap<String, Item>()
            old.forEach { merged[it.key] = it }
            val before = merged.size
            phone.forEach { merged[it.key] = it }
            added = merged.size - before
            val all = merged.values.sortedBy { it.date }
            checkStop()
            progress("Protecting backup file...")
            val data = Vault.seal(all, secret)
            localFile(c).writeBytes(data)
            checkStop()
            if (added > 0 || files.isEmpty()) {
                progress("Uploading backup file...")
                imap.append(FOLDER, started, fileMail(user, data))
                imap.backups().dropLast(3).forEach { imap.trash(it) }
            }
            val stamp = SimpleDateFormat("dd-MMM-yyyy hh:mm a", Locale.US).format(Date())
            summary = "Last backup file: $stamp\nSMS in backup: ${all.count { it.kind == "s" }}\n" +
                "Calls in backup: ${all.count { it.kind == "c" }}\nNew this time: $added"
            // Saved now, so the record stays even if the emails below are stopped
            val edit = p.edit().putString("status", summary).remove("error")
            if (everything) edit.putLong("lastRun", started)
            edit.apply()
        } finally {
            imap.close()
        }
        if (p.getBoolean("readable", false)) {
            val count = sendEmails(c, user, phone, progress)
            summary += "\nReadable emails added: $count"
            p.edit().putString("status", summary).apply()
        }
        return summary
    }

    /** One email per SMS or call. What was sent is remembered, so it can stop and continue. */
    private fun sendEmails(c: Context, user: String, phone: List<Item>, progress: (String) -> Unit): Int {
        val p = prefs(c)
        val record = File(c.filesDir, "sent.txt")
        val sent = if (record.exists()) record.readLines().toHashSet() else hashSetOf()
        fun id(i: Item) = "${i.date}:${i.key.hashCode()}"
        // sentS / sentC come from the previous version of the app
        val waiting = phone.filter { it.date > p.getLong("sent${it.kind}", 0) && id(it) !in sent }
            .sortedWith(compareBy<Item> { it.kind != "s" }.thenBy { it.date })
        if (waiting.isEmpty()) return 0

        var imap = login(c)
        var done = 0
        try {
            imap.createLabel("SMS")
            imap.createLabel("Call log")
            for (item in waiting) {
                checkStop()
                val label = if (item.kind == "s") "SMS" else "Call log"
                var tries = 0
                while (true) {
                    try {
                        imap.append(label, item.date, readableMail(user, item))
                        break
                    } catch (e: Exception) {
                        checkStop()
                        if (++tries > 3) {
                            val hint = if (e.message?.contains("TRYCREATE") == true)
                                ". On a computer open Gmail Settings > Labels and tick Show in IMAP for $label" else ""
                            throw Exception("Emails stopped at label $label: ${e.message}$hint")
                        }
                        // Reconnect and make the label again, then retry this item
                        Thread.sleep(3000L * tries)
                        imap.close()
                        imap = login(c)
                        imap.createLabel(label)
                    }
                }
                record.appendText(id(item) + "\n")
                progress("Readable emails: ${++done} of ${waiting.size}")
            }
        } finally {
            imap.close()
        }
        return done
    }

    /** Text for the record screen. */
    fun record(c: Context): String {
        val p = prefs(c)
        var text = p.getString("status", "No backup yet") ?: ""
        try {
            val since = arrayOf(p.getLong("lastRun", 0).toString())
            var pending = 0
            for (uri in listOf("content://sms", "content://call_log/calls")) {
                c.contentResolver.query(android.net.Uri.parse(uri), arrayOf("date"), "date > ?", since, null)
                    ?.use { pending += it.count }
            }
            text += "\nPending: $pending"
        } catch (e: SecurityException) { }
        p.getString("error", null)?.let { text += "\nLast error: $it" }
        return text
    }
}

class BackupJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                Backup.run(applicationContext)
            } catch (e: Exception) {
                Backup.prefs(applicationContext).edit().putString("error", e.message).apply()
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?) = true
}
