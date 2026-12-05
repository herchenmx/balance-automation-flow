package com.herchenmx.c24monitor

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.herchenmx.c24monitor.data.AppPreferences
import com.herchenmx.c24monitor.data.YaxiRepository
import com.herchenmx.c24monitor.worker.WorkScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class UiState(
    val isAuthenticated: Boolean = false,
    val balance: String? = null,
    val lastSuccessfulPollMs: Long? = null,
    val lastError: String = "",
    val pollingEnabled: Boolean = false,
    val intervalMinutes: Int = 60,
    val phoneNumber: String = "",
    val iban: String = "",
    val mobileNumber: String = "",
    val pin: String = "",
    val activeHoursStart: Int = 6,
    val activeHoursEnd: Int = 24,
    val isLoading: Boolean = false,
    val pendingAuthUrl: String? = null,
    val toastMessage: String? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPreferences(app)
    private val repo = YaxiRepository(app)

    private val _loading = MutableStateFlow(false)
    private val _pendingAuthUrl = MutableStateFlow<String?>(null)
    private val _toast = MutableStateFlow<String?>(null)
    private val _dialogPending = MutableStateFlow(false)
    val isDialogPending: StateFlow<Boolean> = _dialogPending.asStateFlow()

    // Combine auth/poll state flows (5 max per combine)
    private val prefsFlow = combine(
        prefs.observe(AppPreferences.Keys.CONNECTION_DATA_JSON),
        prefs.observe(AppPreferences.Keys.LAST_BALANCE),
        prefs.observe(AppPreferences.Keys.LAST_SUCCESSFUL_POLL_MS),
        prefs.observeWithDefault(AppPreferences.Keys.LAST_ERROR, ""),
        prefs.observeWithDefault(AppPreferences.Keys.POLLING_ENABLED, false),
    ) { cd, bal, poll, err, enabled ->
        listOf<Any?>(cd, bal, poll, err, enabled)
    }

    private data class SettingsState(
        val intervalMinutes: Int,
        val phoneNumber: String,
        val iban: String,
        val mobileNumber: String,
        val pin: String,
        val activeHoursStart: Int = 6,
        val activeHoursEnd: Int = 24,
    )

    // Combine settings flows (nested to stay within 5-flow combine limit)
    private val settingsFlow = combine(
        combine(
            prefs.observeWithDefault(AppPreferences.Keys.POLL_INTERVAL_MINUTES, 60),
            prefs.observeWithDefault(AppPreferences.Keys.PHONE_NUMBER, ""),
            prefs.observeWithDefault(AppPreferences.Keys.IBAN, ""),
            prefs.observeWithDefault(AppPreferences.Keys.C24_MOBILE_NUMBER, ""),
            prefs.observeWithDefault(AppPreferences.Keys.C24_PIN, ""),
        ) { interval, phone, iban, mobile, pin -> SettingsState(interval, phone, iban, mobile, pin) },
        prefs.observeWithDefault(AppPreferences.Keys.ACTIVE_HOURS_START, 6),
        prefs.observeWithDefault(AppPreferences.Keys.ACTIVE_HOURS_END, 24),
    ) { base, start, end -> base.copy(activeHoursStart = start, activeHoursEnd = end) }

    val uiState: StateFlow<UiState> = combine(
        prefsFlow,
        settingsFlow,
        _loading,
        _pendingAuthUrl,
        _toast,
    ) { prefsList, settings, loading, authUrl, toast ->
        val connectionData = prefsList[0] as String?
        val balance = prefsList[1] as String?
        val lastPollMs = prefsList[2] as Long?
        val lastError = prefsList[3] as String
        val pollingEnabled = prefsList[4] as Boolean
        UiState(
            isAuthenticated = connectionData != null,
            balance = balance,
            lastSuccessfulPollMs = lastPollMs,
            lastError = lastError,
            pollingEnabled = pollingEnabled,
            intervalMinutes = settings.intervalMinutes,
            phoneNumber = settings.phoneNumber,
            iban = settings.iban,
            mobileNumber = settings.mobileNumber,
            pin = settings.pin,
            activeHoursStart = settings.activeHoursStart,
            activeHoursEnd = settings.activeHoursEnd,
            isLoading = loading,
            pendingAuthUrl = authUrl,
            toastMessage = toast,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, UiState())

    fun startAuth() {
        viewModelScope.launch {
            _loading.value = true
            try {
                val iban = prefs.get(AppPreferences.Keys.IBAN).orEmpty()
                val mobile = prefs.get(AppPreferences.Keys.C24_MOBILE_NUMBER).orEmpty()
                val pin = prefs.get(AppPreferences.Keys.C24_PIN).orEmpty()
                if (iban.isBlank()) {
                    _toast.value = "Please enter your IBAN first"
                    return@launch
                }
                if (mobile.isBlank()) {
                    _toast.value = "Please enter your C24 Mobilnummer first"
                    return@launch
                }
                if (pin.isBlank()) {
                    _toast.value = "Please enter your C24 PIN first"
                    return@launch
                }
                prefs.set(AppPreferences.Keys.LAST_ERROR, "")
                val url = repo.initiateAuth(iban, mobile, pin)
                when {
                    url == "dialog://" -> {
                        _dialogPending.value = true
                        prefs.set(AppPreferences.Keys.LAST_ERROR,
                            "Open your C24 app and approve the connection request, then tap 'Done' below.")
                    }
                    url.isEmpty() -> _toast.value = "Already connected"
                    else -> _pendingAuthUrl.value = url
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Auth start failed", e)
                val msg = "${e.javaClass.simpleName}: ${e.message}"
                prefs.set(AppPreferences.Keys.LAST_ERROR, msg)
                _toast.value = "Auth failed — see error below"
            } finally {
                _loading.value = false
            }
        }
    }

    fun handleAuthCallback(@Suppress("UNUSED_PARAMETER") uri: Uri) {
        viewModelScope.launch {
            _loading.value = true
            _pendingAuthUrl.value = null
            try {
                repo.completeAuth()
                prefs.set(AppPreferences.Keys.LAST_ERROR, "")
                _toast.value = "C24 connected"
            } catch (e: Exception) {
                Log.e("MainViewModel", "Auth complete failed", e)
                val msg = "${e.javaClass.simpleName}: ${e.message}"
                prefs.set(AppPreferences.Keys.LAST_ERROR, msg)
                _toast.value = "Connection failed — see error below"
            } finally {
                _loading.value = false
            }
        }
    }

    fun confirmDialogAuth() {
        viewModelScope.launch {
            _loading.value = true
            try {
                repo.completeAuth()
                _dialogPending.value = false
                prefs.set(AppPreferences.Keys.LAST_ERROR, "")
                _toast.value = "C24 connected"
            } catch (e: Exception) {
                Log.e("MainViewModel", "Dialog auth confirm failed", e)
                val msg = "${e.javaClass.simpleName}: ${e.message}"
                prefs.set(AppPreferences.Keys.LAST_ERROR, msg)
                _toast.value = "Connection failed — tap Done to retry or Disconnect to restart"
            } finally {
                _loading.value = false
            }
        }
    }

    fun clearPendingAuthUrl() { _pendingAuthUrl.value = null }
    fun clearToast() { _toast.value = null }

    fun setPollingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefs.set(AppPreferences.Keys.POLLING_ENABLED, enabled)
            val interval = prefs.get(AppPreferences.Keys.POLL_INTERVAL_MINUTES) ?: 60
            val ctx = getApplication<Application>()
            if (enabled) WorkScheduler.schedule(ctx, interval) else WorkScheduler.cancel(ctx)
        }
    }

    fun setInterval(minutes: Int) {
        viewModelScope.launch {
            prefs.set(AppPreferences.Keys.POLL_INTERVAL_MINUTES, minutes)
            val enabled = prefs.get(AppPreferences.Keys.POLLING_ENABLED) ?: false
            if (enabled) WorkScheduler.schedule(getApplication(), minutes)
        }
    }

    fun setPhoneNumber(phone: String) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.PHONE_NUMBER, phone) }
    }

    fun setIban(iban: String) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.IBAN, iban) }
    }

    fun setMobileNumber(mobile: String) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.C24_MOBILE_NUMBER, mobile) }
    }

    fun setPin(pin: String) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.C24_PIN, pin) }
    }

    fun setActiveHoursStart(hour: Int) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.ACTIVE_HOURS_START, hour.coerceIn(0, 23)) }
    }

    fun setActiveHoursEnd(hour: Int) {
        viewModelScope.launch { prefs.set(AppPreferences.Keys.ACTIVE_HOURS_END, hour.coerceIn(1, 24)) }
    }

    fun checkNow() {
        WorkScheduler.runOnce(getApplication())
        _toast.value = "Manual check queued"
    }

    fun disconnectC24() {
        viewModelScope.launch {
            _dialogPending.value = false
            WorkScheduler.cancel(getApplication())
            prefs.clearAuth()
            prefs.set(AppPreferences.Keys.POLLING_ENABLED, false)
        }
    }
}
