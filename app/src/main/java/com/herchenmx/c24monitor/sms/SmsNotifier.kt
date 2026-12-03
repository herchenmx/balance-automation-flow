package com.herchenmx.c24monitor.sms

import android.content.Context
import android.telephony.SmsManager
import android.util.Log

object SmsNotifier {
    private const val TAG = "SmsNotifier"

    fun send(context: Context, phoneNumber: String, balanceAmount: String) {
        val message = "C24 Kontostand hat sich geändert. Der neue Kontostand ist €$balanceAmount"
        try {
            val smsManager = context.getSystemService(SmsManager::class.java)
                ?: @Suppress("DEPRECATION") SmsManager.getDefault()
            smsManager.sendTextMessage(phoneNumber, null, message, null, null)
            Log.i(TAG, "SMS sent to $phoneNumber")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send SMS: ${e.message}")
        }
    }
}
