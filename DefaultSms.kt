package com.example.smspdf

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.widget.Toast

// Android only lets the default SMS app write messages, so these are needed for restore.

/** Saves any SMS that arrives while this app is temporarily the default. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        val values = ContentValues()
        values.put("address", parts[0].originatingAddress)
        values.put("body", parts.joinToString("") { it.messageBody ?: "" })
        values.put("date", System.currentTimeMillis())
        values.put("type", 1)
        context.contentResolver.insert(Uri.parse("content://sms"), values)
        Toast.makeText(context, "New SMS saved. Change your SMS app back to read it", Toast.LENGTH_LONG).show()
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Toast.makeText(context, "Picture message arrived. Change your SMS app back", Toast.LENGTH_LONG).show()
    }
}

class ComposeActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Toast.makeText(this, "This app cannot send SMS. Change your SMS app back", Toast.LENGTH_LONG).show()
        finish()
    }
}

class RespondService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
