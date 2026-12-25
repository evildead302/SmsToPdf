package com.example.smspdf

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {
    private lateinit var input: EditText
    private var query = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        query = state?.getString("q") ?: ""
        input = EditText(this).apply { hint = "Sender name or number, e.g. 8558" }
        val button = Button(this).apply {
            text = "Save conversation as PDF"
            setOnClickListener { start() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(input)
            addView(button)
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("q", query)
    }

    private fun start() {
        query = input.text.toString().trim()
        if (query.isEmpty()) return toast("Enter a sender name or number")
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_SMS), 1)
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/pdf")
            .putExtra(Intent.EXTRA_TITLE, "SMS $query.pdf")
        startActivityForResult(intent, 2)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
        else toast("SMS permission is needed")
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request != 2 || result != RESULT_OK) return
        Thread {
            val message = try {
                "Saved ${export(uri)} messages"
            } catch (e: Exception) {
                "Failed: ${e.message}"
            }
            runOnUiThread { toast(message) }
        }.start()
    }

    private fun readMessages(): List<String> {
        // 03001234567 also matches +923001234567
        val digits = query.replace(" ", "")
        val key = if (digits.matches(Regex("0\\d{9,}"))) digits.drop(1) else query
        val format = SimpleDateFormat("dd-MMM-yyyy hh:mm a", Locale.US)
        val list = mutableListOf<String>()
        contentResolver.query(
            Uri.parse("content://sms"), arrayOf("address", "date", "type", "body"),
            "address LIKE ?", arrayOf("%$key%"), "date ASC"
        )?.use {
            while (it.moveToNext()) {
                val who = if (it.getInt(2) == 1) "From ${it.getString(0)}" else "Sent to ${it.getString(0)}"
                list.add("$who  |  ${format.format(Date(it.getLong(1)))}\n${it.getString(3) ?: ""}")
            }
        }
        return list
    }

    private fun export(uri: Uri): Int {
        val messages = readMessages()
        if (messages.isEmpty()) throw Exception("no messages found for $query")
        val paint = TextPaint().apply { textSize = 11f; isAntiAlias = true }
        val pdf = PdfDocument()
        var number = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, number).create())
        var y = 40f
        for (text in messages) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 515)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
            for (i in 0 until layout.lineCount) {
                val height = layout.getLineBottom(i) - layout.getLineTop(i)
                if (y + height > 802) {
                    pdf.finishPage(page)
                    number++
                    page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, number).create())
                    y = 40f
                }
                val line = text.substring(layout.getLineStart(i), layout.getLineEnd(i)).trimEnd()
                page.canvas.drawText(line, 40f, y + paint.textSize, paint)
                y += height
            }
            y += 14f
        }
        pdf.finishPage(page)
        contentResolver.openOutputStream(uri)!!.use { pdf.writeTo(it) }
        pdf.close()
        return messages.size
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
