package com.example.smspdf

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.WindowManager
import android.widget.*

class MainActivity : Activity() {
    private lateinit var email: EditText
    private lateinit var appPassword: EditText
    private lateinit var secret: EditText
    private lateinit var secretAgain: EditText
    private lateinit var readable: CheckBox
    private lateinit var status: TextView
    private var afterPermission: () -> Unit = {}
    private var restoreData: ByteArray? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val p = Backup.prefs(this)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 48, 48, 48)

        fun field(hint: String, type: Int, value: String?): EditText {
            val e = EditText(this)
            e.hint = hint
            e.inputType = InputType.TYPE_CLASS_TEXT or type
            e.setText(value)
            layout.addView(e)
            return e
        }
        fun button(label: String, onTap: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { onTap() }
            layout.addView(b)
        }

        val hidden = InputType.TYPE_TEXT_VARIATION_PASSWORD
        email = field("Gmail address", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, p.getString("user", ""))
        appPassword = field("16-letter app password", hidden, p.getString("password", ""))
        secret = field("Backup password (your own, 8+ characters)", hidden, p.getString("secret", ""))
        secretAgain = field("Backup password again", hidden, p.getString("secret", ""))
        readable = CheckBox(this)
        readable.text = "Also add readable emails (not password protected)"
        readable.isChecked = p.getBoolean("readable", false)
        layout.addView(readable)
        status = TextView(this)

        button("Back up now") { if (save()) withAccess { backup() } }
        button("Turn on daily backup") { if (save()) withAccess { daily() } }
        button("Turn off daily backup") {
            getSystemService(JobScheduler::class.java).cancel(1)
            toast("Daily backup is off")
        }
        button("View / search backup") { open("backup") }
        button("View / search phone") { withAccess { open("phone") } }
        button("Save backup file (phone or Drive)") { saveFile() }
        button("Restore from Gmail") { if (save()) confirmRestore { fetchAndRestore() } }
        button("Restore from a file") { if (save()) confirmRestore { pickFile() } }
        layout.addView(status)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = keep()
        }
        listOf(email, appPassword, secret, secretAgain).forEach { it.addTextChangedListener(watcher) }
        readable.setOnClickListener { keep() }

        val scroll = ScrollView(this)
        scroll.addView(layout)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        status.text = Backup.record(this)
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

    /** Runs slow work off the screen thread and shows its result. */
    private fun work(job: () -> String) {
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
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                status.text = message
            }
        }.start()
    }

    private fun backup() = work {
        Backup.run(applicationContext) { step -> runOnUiThread { status.text = step } }
    }

    private fun daily() {
        val job = JobInfo.Builder(1, ComponentName(this, BackupJob::class.java))
            .setPeriodic(24 * 60 * 60 * 1000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        getSystemService(JobScheduler::class.java).schedule(job)
        toast("Daily backup is on")
    }

    private fun open(source: String) {
        startActivity(Intent(this, ViewerActivity::class.java).putExtra("source", source))
    }

    private fun saveFile() {
        if (!Backup.localFile(this).exists()) return toast("Back up first")
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "phone backup.sbk")
        startActivityForResult(intent, 2)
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
        val data = Backup.download(applicationContext)
        runOnUiThread { askDefault(data) }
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
            contentResolver.openOutputStream(uri)!!.use { it.write(Backup.localFile(this).readBytes()) }
            "Backup file saved"
        }
        if (request == 3) work {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            Vault.open(bytes, Backup.prefs(this).getString("secret", "") ?: "") // check password first
            runOnUiThread { askDefault(bytes) }
            "File opened"
        }
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    }
}
