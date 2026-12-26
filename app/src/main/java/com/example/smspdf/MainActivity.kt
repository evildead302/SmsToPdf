package com.example.smspdf

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {
    private lateinit var email: EditText
    private lateinit var appPassword: EditText
    private lateinit var secret: EditText
    private lateinit var secretAgain: EditText
    private lateinit var readable: CheckBox
    private lateinit var saveButton: Button
    private lateinit var auto: Switch
    private lateinit var every: Spinner
    private lateinit var stop: Button
    private lateinit var status: TextView
    private var locked = false
    private var busy = false
    private var next: (() -> Unit)? = null // runs after the current job ends
    private var from = 0L
    private var to = Long.MAX_VALUE
    private var fileData: ByteArray? = null
    private var afterPermission: () -> Unit = {}
    private var restoreData: ByteArray? = null
    private val periods = listOf("Daily", "Weekly", "Monthly")
    private val days = listOf(1L, 7L, 30L)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val p = Backup.prefs(this)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 48, 48, 48)

        fun heading(label: String) {
            val t = TextView(this)
            t.text = label
            t.textSize = 18f
            t.setPadding(0, 40, 0, 8)
            layout.addView(t)
        }
        fun field(hint: String, type: Int, value: String?): EditText {
            val e = EditText(this)
            e.hint = hint
            e.inputType = InputType.TYPE_CLASS_TEXT or type
            e.setText(value)
            layout.addView(e)
            return e
        }
        fun button(label: String, onTap: (Button) -> Unit): Button {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { onTap(b) }
            layout.addView(b)
            return b
        }

        heading("Settings")
        val hidden = InputType.TYPE_TEXT_VARIATION_PASSWORD
        email = field("Gmail address", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, p.getString("user", ""))
        appPassword = field("16-letter app password", hidden, p.getString("password", ""))
        secret = field("Backup password (your own, 8+ characters)", hidden, p.getString("secret", ""))
        secretAgain = field("Backup password again", hidden, p.getString("secret", ""))
        readable = CheckBox(this)
        readable.text = "Also add readable emails (not password protected)"
        readable.isChecked = p.getBoolean("readable", false)
        layout.addView(readable)
        saveButton = button("Save settings") {
            if (locked) lock(false) else if (save()) {
                lock(true)
                toast("Settings saved")
            }
        }
        lock(complete())

        heading("Auto backup to Gmail")
        auto = Switch(this)
        auto.text = "Auto backup"
        val running = getSystemService(JobScheduler::class.java).getPendingJob(1) != null
        auto.isChecked = running
        layout.addView(auto)
        every = Spinner(this)
        every.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, periods)
        every.setSelection(p.getInt("every", 0))
        layout.addView(every)
        auto.setOnClickListener { switchAuto() }
        every.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == Backup.prefs(this@MainActivity).getInt("every", 0)) return
                Backup.prefs(this@MainActivity).edit().putInt("every", position).apply()
                if (auto.isChecked) schedule()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        heading("Back up now (all, or choose dates)")
        val fromButton = button("From date: first") { b ->
            pickDate(false) { from = it; b.text = "From date: ${date(it)}" }
        }
        val toButton = button("To date: today") { b ->
            pickDate(true) { to = it; b.text = "To date: ${date(it)}" }
        }
        button("All dates") {
            from = 0L
            to = Long.MAX_VALUE
            fromButton.text = "From date: first"
            toButton.text = "To date: today"
        }
        button("Back up to Gmail") { if (save()) withAccess { backup() } }
        button("Back up to file (phone or Drive)") { if (save()) withAccess { makeFile() } }
        stop = button("STOP") {
            Backup.stopRequested = true
            status.text = "Stopping..."
        }
        stop.isEnabled = false
        status = TextView(this)
        layout.addView(status)

        heading("View and restore")
        button("View / search backup") { open("backup") }
        button("View / search phone") { withAccess { open("phone") } }
        button("Restore from Gmail") { if (save()) confirmRestore { fetchAndRestore() } }
        button("Restore from a file") { if (save()) confirmRestore { pickFile() } }

        val scroll = ScrollView(this)
        scroll.addView(layout)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        if (!busy) status.text = Backup.record(this)
    }

    private fun complete(): Boolean {
        val p = Backup.prefs(this)
        return listOf("user", "password", "secret").all { !p.getString(it, "").isNullOrEmpty() }
    }

    private fun lock(on: Boolean) {
        locked = on
        listOf<View>(email, appPassword, secret, secretAgain, readable).forEach { it.isEnabled = !on }
        saveButton.text = if (on) "Edit settings (saved)" else "Save settings"
    }

    private fun switchAuto() {
        if (!auto.isChecked) {
            getSystemService(JobScheduler::class.java).cancel(1)
            toast("Auto backup is off")
            return
        }
        auto.isChecked = false // turned on again once everything is ready
        if (save()) withAccess {
            schedule()
            auto.isChecked = true
        }
    }

    private fun schedule() {
        val position = every.selectedItemPosition
        val job = JobInfo.Builder(1, ComponentName(this, BackupJob::class.java))
            .setPeriodic(days[position] * 24 * 60 * 60 * 1000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        getSystemService(JobScheduler::class.java).schedule(job)
        toast("Auto backup: ${periods[position]}")
    }

    private fun date(time: Long) = SimpleDateFormat("dd-MMM-yyyy", Locale.US).format(Date(time))

    private fun pickDate(endOfDay: Boolean, done: (Long) -> Unit) {
        val now = Calendar.getInstance()
        DatePickerDialog(this, { _, year, month, day ->
            val c = Calendar.getInstance()
            if (endOfDay) c.set(year, month, day, 23, 59, 59) else c.set(year, month, day, 0, 0, 0)
            done(c.timeInMillis)
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun makeFile() = work {
        Backup.stopRequested = false
        val items = Phone.read(applicationContext).filter { it.date in from..to }
        if (items.isEmpty()) throw Exception("Nothing found for these dates")
        Backup.checkStop()
        val data = Vault.seal(items, Backup.prefs(this).getString("secret", "") ?: "")
        Backup.checkStop()
        runOnUiThread {
            fileData = data
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, "phone backup ${date(System.currentTimeMillis())}.sbk")
            startActivityForResult(intent, 2)
        }
        "${items.size} items ready. Choose where to save"
    }

    override fun onPause() {
        super.onPause()
        keep()
    }

    /** Stores what is typed, even if the backup password is not complete yet. */
    private fun keep() {
        val edit = Backup.prefs(this).edit()
            .putString("user", email.text.toString().trim())
            .putString("password", appPassword.text.toString().replace(" ", ""))
            .putBoolean("readable", readable.isChecked)
        val pass = secret.text.toString()
        if (pass.length >= 8 && pass == secretAgain.text.toString()) edit.putString("secret", pass)
        edit.apply()
    }

    private fun save(): Boolean {
        keep()
        val pass = secret.text.toString()
        if (pass.length < 8) {
            toast("Backup password needs 8 or more characters")
            return false
        }
        if (pass != secretAgain.text.toString()) {
            toast("Backup passwords do not match")
            return false
        }
        return true
    }

    private fun withAccess(extra: Array<String> = emptyArray(), then: () -> Unit) {
        val needed = arrayOf(
            Manifest.permission.READ_SMS, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS
        ) + extra
        if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return then()
        afterPermission = then
        requestPermissions(needed, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.isEmpty() || results.any { it != PackageManager.PERMISSION_GRANTED }) toast("Permission is needed")
        else afterPermission()
    }

    /** Runs slow work off the screen thread and shows its result. One job at a time. */
    private fun work(job: () -> String) {
        if (busy) return toast("Please wait, or tap STOP")
        busy = true
        stop.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = "Working..."
        Thread {
            val message = try {
                job()
            } catch (e: Exception) {
                Backup.prefs(this).edit().putString("error", e.message).apply()
                "Failed: ${e.message}"
            }
            runOnUiThread {
                busy = false
                stop.isEnabled = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                status.text = message
                val follow = next
                next = null
                follow?.invoke()
            }
        }.start()
    }

    private fun backup() = work {
        Backup.run(applicationContext, from, to) { step -> runOnUiThread { status.text = step } }
    }

    private fun open(source: String) {
        startActivity(Intent(this, ViewerActivity::class.java).putExtra("source", source))
    }

    private fun confirmRestore(then: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Restore")
            .setMessage(
                "To restore SMS, this app must be your default SMS app for a short time. " +
                    "Picture and chat messages arriving then may be lost. Change it back afterwards."
            )
            .setPositiveButton("Continue") { _, _ ->
                withAccess(arrayOf(Manifest.permission.WRITE_CALL_LOG), then)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fetchAndRestore() = work {
        Backup.stopRequested = false
        val data = Backup.download(applicationContext)
        Backup.checkStop()
        next = { askDefault(data) }
        "Backup downloaded"
    }

    private fun pickFile() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 3
        )
    }

    private fun askDefault(data: ByteArray) {
        restoreData = data
        if (Telephony.Sms.getDefaultSmsPackage(this) == packageName) return restore()
        val intent = if (Build.VERSION.SDK_INT >= 29)
            getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
        else Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
        startActivityForResult(intent, 4)
    }

    private fun restore() {
        val data = restoreData ?: return
        restoreData = null
        work {
            Backup.stopRequested = false
            val items = Vault.open(data, Backup.prefs(this).getString("secret", "") ?: "")
            val result = Phone.restore(applicationContext, items)
            runOnUiThread { changeBack() }
            result
        }
    }

    private fun changeBack() {
        if (Telephony.Sms.getDefaultSmsPackage(this) != packageName) return
        AlertDialog.Builder(this)
            .setTitle("Change SMS app back")
            .setMessage("Choose your usual Messages app as the default SMS app now.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent("android.settings.MANAGE_DEFAULT_APPS_SETTINGS"))
            }
            .setCancelable(false)
            .show()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == 4) return restore() // calls are restored even if the SMS role was refused
        val uri: Uri = data?.data ?: return
        if (result != RESULT_OK) return
        if (request == 2) work {
            val bytes = fileData ?: throw Exception("Please tap Back up to file again")
            contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            fileData = null
            "Backup file saved"
        }
        if (request == 3) work {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            Vault.open(bytes, Backup.prefs(this).getString("secret", "") ?: "") // check password first
            next = { askDefault(bytes) }
            "File opened"
        }
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    }
}
