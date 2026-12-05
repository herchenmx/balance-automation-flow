package com.herchenmx.c24monitor.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.herchenmx.c24monitor.R
import com.herchenmx.c24monitor.data.AppPreferences
import com.herchenmx.c24monitor.data.BankSessionException
import com.herchenmx.c24monitor.data.YaxiAuthException
import com.herchenmx.c24monitor.data.YaxiRepository
import com.herchenmx.c24monitor.sms.SmsNotifier

class BalanceCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private const val TAG = "BalanceCheckWorker"
        private const val NOTIF_CHANNEL = "c24_errors"
    }

    override suspend fun doWork(): Result {
        val prefs = AppPreferences(applicationContext)

        val activeStart = prefs.get(AppPreferences.Keys.ACTIVE_HOURS_START) ?: 6
        val activeEnd = prefs.get(AppPreferences.Keys.ACTIVE_HOURS_END) ?: 24
        val currentHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val inActiveWindow = activeStart >= activeEnd || currentHour in activeStart until activeEnd
        if (!inActiveWindow) {
            Log.d(TAG, "Outside active hours ($activeStart:00–$activeEnd:00) — skipping poll")
            return Result.success()
        }

        val connectionDataJson = prefs.get(AppPreferences.Keys.CONNECTION_DATA_JSON)
        if (connectionDataJson == null) {
            Log.w(TAG, "No C24 connection — skipping poll")
            return Result.failure()
        }

        val iban = prefs.get(AppPreferences.Keys.IBAN).orEmpty()
        if (iban.isBlank()) {
            Log.w(TAG, "No IBAN configured — skipping poll")
            return Result.failure()
        }

        return try {
            val repo = YaxiRepository(applicationContext)
            val (balance, updatedConnectionData) = repo.fetchBalance(connectionDataJson, iban)

            val lastBalance = prefs.get(AppPreferences.Keys.LAST_BALANCE)
            if (lastBalance != null && lastBalance != balance) {
                val phone = prefs.get(AppPreferences.Keys.PHONE_NUMBER).orEmpty()
                if (phone.isNotBlank()) {
                    SmsNotifier.send(applicationContext, phone, balance)
                    Log.i(TAG, "Balance changed $lastBalance → $balance, SMS sent")
                }
            }

            prefs.set(AppPreferences.Keys.LAST_BALANCE, balance)
            prefs.set(AppPreferences.Keys.LAST_SUCCESSFUL_POLL_MS, System.currentTimeMillis())
            prefs.set(AppPreferences.Keys.LAST_ERROR, "")
            if (updatedConnectionData != null) {
                prefs.set(AppPreferences.Keys.CONNECTION_DATA_JSON, updatedConnectionData)
            }

            Log.i(TAG, "Poll OK — balance: $balance")
            Result.success()

        } catch (e: YaxiAuthException) {
            Log.e(TAG, "YAXI auth error: HTTP ${e.httpCode}", e)
            prefs.set(AppPreferences.Keys.LAST_ERROR, "yaxi_auth")
            prefs.set(AppPreferences.Keys.POLLING_ENABLED, false)
            showErrorNotification("YAXI API key error", "Open app to fix")
            Result.failure()

        } catch (e: BankSessionException) {
            Log.e(TAG, "Bank session expired", e)
            prefs.set(AppPreferences.Keys.LAST_ERROR, "bank_session")
            prefs.set(AppPreferences.Keys.POLLING_ENABLED, false)
            showErrorNotification("C24 reconnection needed", "Open app to re-link C24")
            Result.failure()

        } catch (e: Exception) {
            Log.e(TAG, "Network/transient error", e)
            prefs.set(AppPreferences.Keys.LAST_ERROR, "network:${e.message}")
            Result.retry()
        }
    }

    private fun showErrorNotification(title: String, text: String) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(NOTIF_CHANNEL, "C24 Monitor Errors", NotificationManager.IMPORTANCE_HIGH)
        )
        val notif = NotificationCompat.Builder(applicationContext, NOTIF_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(1001, notif)
    }
}
