package com.herchenmx.c24monitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.herchenmx.c24monitor.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    private val requestSms = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val requestNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestPermissions()
        promptBatteryOptimization()
        checkDataSaver()
        setupUi()
        observeState()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val data = intent.data ?: return
        if (data.scheme == "c24monitor" && data.host == "auth") {
            viewModel.handleAuthCallback(data)
        }
    }

    // ── Permissions ───────────────────────────────────────────────────────────

    private fun requestPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            requestSms.launch(Manifest.permission.SEND_SMS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun promptBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }

    private fun checkDataSaver() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            cm.restrictBackgroundStatus
        } else {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        }
        if (status == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
            binding.dataSaverBanner.visibility = View.VISIBLE
        }
    }

    // ── UI setup ──────────────────────────────────────────────────────────────

    private fun setupUi() {
        // Interval seekbar: maps 0–21 steps to 15–120 minutes (step = 5 min)
        binding.intervalSeekbar.max = 21
        binding.intervalSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val minutes = 15 + progress * 5
                    binding.intervalLabel.text = getString(R.string.interval_label, minutes)
                    viewModel.setInterval(minutes)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        binding.phoneInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.setPhoneNumber(s?.toString().orEmpty())
            }
        })

        binding.ibanInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.setIban(s?.toString().orEmpty().replace(" ", "").uppercase())
            }
        })

        binding.mobileInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.setMobileNumber(s?.toString().orEmpty())
            }
        })

        binding.pinInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.setPin(s?.toString().orEmpty())
            }
        })

        binding.activeHoursStartSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) viewModel.setActiveHoursStart(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        binding.activeHoursEndSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) viewModel.setActiveHoursEnd(progress + 1)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        binding.connectButton.setOnClickListener {
            if (viewModel.isDialogPending.value) viewModel.confirmDialogAuth()
            else viewModel.startAuth()
        }
        binding.disconnectButton.setOnClickListener { viewModel.disconnectC24() }
        binding.checkNowButton.setOnClickListener { viewModel.checkNow() }

        binding.pollingToggle.setOnCheckedChangeListener { _, checked ->
            viewModel.setPollingEnabled(checked)
        }
    }

    // ── State observation ─────────────────────────────────────────────────────

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state -> render(state) }
            }
        }

        // Open Chrome Custom Tab when auth URL is ready
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState
                    .map { it.pendingAuthUrl }
                    .distinctUntilChanged()
                    .collect { url ->
                        if (url != null) {
                            openCustomTab(url)
                            viewModel.clearPendingAuthUrl()
                        }
                    }
            }
        }

        // Toast messages
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState
                    .map { it.toastMessage }
                    .distinctUntilChanged()
                    .collect { msg ->
                        if (msg != null) {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                            viewModel.clearToast()
                        }
                    }
            }
        }

        // Dialog pending — change connect button text
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.isDialogPending.collect { pending ->
                    binding.connectButton.text = getString(
                        if (pending) R.string.btn_dialog_done else R.string.btn_connect_c24
                    )
                }
            }
        }
    }

    private fun render(state: UiState) {
        // Balance
        binding.balanceText.text = if (state.balance != null) {
            getString(R.string.balance_value, state.balance)
        } else {
            getString(R.string.balance_unknown)
        }

        // Last poll time
        binding.lastPollText.text = if (state.lastSuccessfulPollMs != null) {
            val fmt = SimpleDateFormat("HH:mm, dd MMM", Locale.getDefault())
            getString(R.string.last_checked, fmt.format(Date(state.lastSuccessfulPollMs)))
        } else {
            getString(R.string.last_checked_never)
        }

        // Error banner
        val errorMsg = when {
            state.lastError == "yaxi_auth" ->
                getString(R.string.error_yaxi_auth)
            state.lastError == "bank_session" ->
                getString(R.string.error_bank_session)
            state.lastError.startsWith("network:") ->
                getString(R.string.error_network, state.lastError.removePrefix("network:"))
            state.lastError.isNotBlank() -> state.lastError
            else -> null
        }
        if (errorMsg != null) {
            binding.errorBanner.visibility = View.VISIBLE
            binding.errorText.text = errorMsg
        } else {
            binding.errorBanner.visibility = View.GONE
        }

        // Auth status
        binding.authStatusText.text = if (state.isAuthenticated) {
            getString(R.string.auth_connected)
        } else {
            getString(R.string.auth_not_connected)
        }
        binding.connectButton.visibility = if (state.isAuthenticated) View.GONE else View.VISIBLE
        binding.disconnectButton.visibility = if (state.isAuthenticated) View.VISIBLE else View.GONE
        binding.checkNowButton.isEnabled = state.isAuthenticated
        binding.pollingToggle.isEnabled = state.isAuthenticated

        // Loading
        binding.progressBar.visibility = if (state.isLoading) View.VISIBLE else View.GONE

        // Polling toggle — update without triggering listener
        if (binding.pollingToggle.isChecked != state.pollingEnabled) {
            binding.pollingToggle.setOnCheckedChangeListener(null)
            binding.pollingToggle.isChecked = state.pollingEnabled
            binding.pollingToggle.setOnCheckedChangeListener { _, checked ->
                viewModel.setPollingEnabled(checked)
            }
        }

        // Interval seekbar
        val progress = ((state.intervalMinutes - 15) / 5).coerceIn(0, 21)
        if (binding.intervalSeekbar.progress != progress) {
            binding.intervalSeekbar.progress = progress
        }
        binding.intervalLabel.text = getString(R.string.interval_label, state.intervalMinutes)

        // Active hours
        val startProgress = state.activeHoursStart.coerceIn(0, 23)
        if (binding.activeHoursStartSeekbar.progress != startProgress) {
            binding.activeHoursStartSeekbar.progress = startProgress
        }
        val endProgress = (state.activeHoursEnd - 1).coerceIn(0, 23)
        if (binding.activeHoursEndSeekbar.progress != endProgress) {
            binding.activeHoursEndSeekbar.progress = endProgress
        }
        binding.activeHoursLabel.text = getString(
            R.string.label_active_hours,
            formatHour(state.activeHoursStart),
            formatHour(state.activeHoursEnd),
        )

        // Phone number
        if (binding.phoneInput.text.toString() != state.phoneNumber) {
            binding.phoneInput.setText(state.phoneNumber)
        }

        // IBAN
        if (binding.ibanInput.text.toString() != state.iban) {
            binding.ibanInput.setText(state.iban)
        }

        // Mobilnummer
        if (binding.mobileInput.text.toString() != state.mobileNumber) {
            binding.mobileInput.setText(state.mobileNumber)
        }

        // PIN
        if (binding.pinInput.text.toString() != state.pin) {
            binding.pinInput.setText(state.pin)
        }
    }

    private fun formatHour(hour: Int): String = String.format("%02d:00", hour % 24)

    private fun openCustomTab(url: String) {
        CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))
    }
}
