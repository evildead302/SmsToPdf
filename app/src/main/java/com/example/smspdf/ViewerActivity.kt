package com.example.smspdf

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextWatcher
import android.view.View
import android.widget.*
import java.util.*

class ViewerActivity : Activity() {
    private var all = listOf<Item>()
    private var shown = listOf<Item>()
    private var loaded = false
    private var contact: String? = null
    private var from = 0L
    private var to = Long.MAX_VALUE
    private lateinit var search: EditText
    private lateinit var types: Spinner
    private lateinit var count: TextView
    private lateinit var list: ListView
    private val choices = listOf("All", "SMS", "Calls", "Incoming", "Outgoing", "Missed calls")

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(24, 24, 24, 24)

        search = EditText(this)
        search.hint = "Search name, number or words"
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = filter()
        })
        root.addView(search)

        types = Spinner(this)
        types.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, choices)
        types.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = filter()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        root.addView(types)

        val row = LinearLayout(this)
        fun button(parent: LinearLayout, label: String, onTap: (Button) -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { onTap(b) }
            parent.addView(b)
        }
        var fromButton: Button? = null
        var toButton: Button? = null
        button(row, "From date") { b -> fromButton = b; pickDate(false) { from = it; b.text = date(it); filter() } }
        button(row, "To date") { b -> toButton = b; pickDate(true) { to = it; b.text = date(it); filter() } }
        button(row, "Clear") {
            contact = null
            from = 0L
            to = Long.MAX_VALUE
            fromButton?.text = "From date"
            toButton?.text = "To date"
            search.setText("")
            types.setSelection(0)
            filter()
        }
        root.addView(row)
        button(root, "Save shown items as PDF") { askPdf() }
        count = TextView(this)
        count.text = "Loading..."
        root.addView(count)

        list = ListView(this)
        list.setOnItemClickListener { _, _, position, _ ->
            contact = normalize(shown[position].number)
            filter()
        }
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        load()
    }

    private fun date(time: Long) = java.text.SimpleDateFormat("dd-MMM-yy", Locale.US).format(Date(time))

    private fun pickDate(endOfDay: Boolean, done: (Long) -> Unit) {
        val now = Calendar.getInstance()
        DatePickerDialog(this, { _, year, month, day ->
            val c = Calendar.getInstance()
            if (endOfDay) c.set(year, month, day, 23, 59, 59) else c.set(year, month, day, 0, 0, 0)
            done(c.timeInMillis)
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun load() {
        val source = intent.getStringExtra("source")
        Thread {
            try {
                val items = if (source == "phone") Phone.read(applicationContext) else {
                    val file = Backup.localFile(this)
                    val data = if (file.exists()) file.readBytes() else Backup.download(applicationContext)
                    Vault.open(data, Backup.prefs(this).getString("secret", "") ?: "")
                }
                runOnUiThread {
                    all = items.sortedByDescending { it.date }
                    loaded = true
                    filter()
                }
            } catch (e: Exception) {
                runOnUiThread { count.text = "Failed: ${e.message}" }
            }
        }.start()
    }

    private fun filter() {
        if (!loaded || !::list.isInitialized) return
        val words = search.text.toString().trim()
        val type = types.selectedItemPosition
        shown = all.filter {
            (contact == null || normalize(it.number) == contact) &&
                it.date >= from && it.date <= to &&
                when (type) {
                    1 -> it.kind == "s"
                    2 -> it.kind == "c"
                    3 -> it.type == 1
                    4 -> it.type == 2
                    5 -> it.kind == "c" && it.type == 3
                    else -> true
                } &&
                (words.isEmpty() || it.name.contains(words, true) || it.number.contains(words) ||
                    it.body.contains(words, true))
        }
        count.text = "${shown.size} items (tap one to see only that contact)"
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, shown.map { it.text() })
    }

    private fun askPdf() {
        if (shown.isEmpty()) return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/pdf")
            .putExtra(Intent.EXTRA_TITLE, "messages.pdf")
        startActivityForResult(intent, 1)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        val texts = shown.reversed().map { it.text() } // oldest first
        Thread {
            val message = try {
                export(uri, texts)
                "PDF saved"
            } catch (e: Exception) {
                "Failed: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun export(uri: Uri, texts: List<String>) {
        val paint = TextPaint()
        paint.textSize = 11f
        paint.isAntiAlias = true
        val pdf = PdfDocument()
        var number = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, number).create())
        var y = 40f
        for (text in texts) {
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
    }
}
